package moe.flinty.oamail.mail

import com.squareup.moshi.JsonReader
import java.io.IOException
import moe.flinty.oamail.cache.KIB
import moe.flinty.oamail.cache.MIB
import moe.flinty.oamail.cache.StaleCacheGenerationException
import moe.flinty.oamail.connection.StaleSessionException
import moe.flinty.oamail.connection.classifyTransportFailure
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.LimitCause
import okio.Buffer
import okio.ForwardingSource
import okio.Source

internal const val SMALL_JSON_MAX_BYTES: Long = 8L * MIB
internal const val MAX_JSON_STRING_BYTES: Int = 64 * KIB.toInt()
internal const val MAX_JSON_NESTING_DEPTH: Int = 32
internal const val MAX_JSON_UNQUOTED_TOKEN_BYTES: Int = 128
internal const val MAX_RECIPIENTS_PER_EMAIL: Int = 4_096

/**
 * Prevents streaming parsers from closing an OkHttp response body before the caller can cancel
 * the underlying [okhttp3.Call] on limit/decode errors; the enclosing `response.use` always closes
 * the real response body.
 */
internal class NonClosingSource(delegate: Source) : ForwardingSource(delegate) {
    override fun close() = Unit
}

/**
 * Counting [Source] that enforces a strict upper bound on read bytes without delivering any byte
 * beyond [maxBytes] to downstream consumers.
 */
class BoundedSource(
    delegate: Source,
    val maxBytes: Long,
    private val checkActive: () -> Unit = {},
    private val wrapTransportIo: Boolean = false,
) : ForwardingSource(delegate) {
    init {
        require(maxBytes >= 0L) { "maxBytes must be non-negative" }
    }

    var bytesRead: Long = 0L
        private set

    private val chunk = Buffer()

    override fun read(sink: Buffer, byteCount: Long): Long {
        require(byteCount >= 0L) { "byteCount must be non-negative" }
        checkActive()
        if (byteCount == 0L) return 0L
        val remaining = maxBytes - bytesRead
        if (remaining < 0L) {
            throw AppFailureException(AppFailure.Limit, LimitCause.CONTENT_SIZE)
        }
        val toRead = if (remaining == Long.MAX_VALUE) {
            minOf(byteCount, CHUNK_SIZE)
        } else {
            minOf(byteCount, CHUNK_SIZE, remaining + 1L)
        }
        val count = try {
            super.read(chunk, toRead)
        } catch (error: AppFailureException) {
            throw error
        } catch (error: StaleSessionException) {
            throw error
        } catch (error: StaleCacheGenerationException) {
            throw error
        } catch (error: IOException) {
            checkActive()
            if (wrapTransportIo) {
                throw AppFailureException(classifyTransportFailure(error))
            }
            throw error
        }
        checkActive()
        if (count == -1L) return -1L
        bytesRead += count
        if (bytesRead > maxBytes) {
            chunk.clear()
            throw AppFailureException(AppFailure.Limit, LimitCause.CONTENT_SIZE)
        }
        sink.write(chunk, count)
        return count
    }

    private companion object {
        const val CHUNK_SIZE = 8_192L
    }
}

/**
 * Streaming JSON byte validator & limiter placed underneath Moshi's [JsonReader].
 * Enforces total decompressed byte budget, decoded UTF-8 single-string token budget (including
 * field names and skipped unknown string values), and unquoted scalar token length BEFORE Moshi
 * can buffer or materialize any token.
 */
internal class JsonTokenBudgetSource(
    delegate: Source,
    maxBytes: Long,
    private val maxStringBytes: Int = MAX_JSON_STRING_BYTES,
    private val maxUnquotedTokenBytes: Int = MAX_JSON_UNQUOTED_TOKEN_BYTES,
    private val checkActive: () -> Unit = {},
    wrapTransportIo: Boolean = false,
) : ForwardingSource(BoundedSource(delegate, maxBytes, checkActive, wrapTransportIo)) {
    init {
        require(maxStringBytes >= 0) { "maxStringBytes must be non-negative" }
        require(maxUnquotedTokenBytes > 0) { "maxUnquotedTokenBytes must be positive" }
    }

    private val chunk = Buffer()
    private val scratch = ByteArray(CHUNK_SIZE.toInt())

    private var quoted = false
    private var escaped = false
    private var unicodeDigits = 0
    private var unicode = 0
    private var highSurrogate = false
    private var stringBytes = 0
    private var unquotedTokenBytes = 0
    private var utf8Remaining = 0
    private var codePoint = 0
    private var minimumCodePoint = 0

    override fun read(sink: Buffer, byteCount: Long): Long {
        require(byteCount >= 0L) { "byteCount must be non-negative" }
        checkActive()
        if (byteCount == 0L) return 0L
        val count = super.read(chunk, minOf(byteCount, CHUNK_SIZE))
        checkActive()
        if (count == -1L) {
            if (quoted || escaped || unicodeDigits > 0 || highSurrogate || utf8Remaining > 0) {
                corruptJson()
            }
            return -1L
        }
        val length = count.toInt()
        var offset = 0
        while (offset < length) {
            val copied = chunk.read(scratch, offset, length - offset)
            if (copied == -1) break
            offset += copied
        }
        for (i in 0 until offset) {
            scan(scratch[i].toInt() and 0xFF)
        }
        sink.write(scratch, 0, offset)
        return offset.toLong()
    }

    private fun scan(byte: Int) {
        if (!quoted) {
            if (byte == '"'.code) {
                quoted = true
                stringBytes = 0
                unquotedTokenBytes = 0
            } else {
                if (byte >= 0x80) corruptJson()
                if (isStructuralOrWhitespace(byte)) {
                    unquotedTokenBytes = 0
                } else if (++unquotedTokenBytes > maxUnquotedTokenBytes) {
                    throw AppFailureException(AppFailure.Limit, LimitCause.CONTENT_SIZE)
                }
            }
            return
        }
        if (unicodeDigits > 0) {
            val digit = when (byte) {
                in '0'.code..'9'.code -> byte - '0'.code
                in 'A'.code..'F'.code -> byte - 'A'.code + 10
                in 'a'.code..'f'.code -> byte - 'a'.code + 10
                else -> corruptJson()
            }
            unicode = (unicode shl 4) or digit
            if (--unicodeDigits == 0) {
                when {
                    highSurrogate -> {
                        if (unicode !in 0xDC00..0xDFFF) corruptJson()
                        highSurrogate = false
                        addStringBytes(4)
                    }
                    unicode in 0xD800..0xDBFF -> highSurrogate = true
                    unicode in 0xDC00..0xDFFF -> corruptJson()
                    else -> addStringBytes(
                        when {
                            unicode < 0x80 -> 1
                            unicode < 0x800 -> 2
                            else -> 3
                        },
                    )
                }
            }
            return
        }
        if (escaped) {
            escaped = false
            if (byte == 'u'.code) {
                unicodeDigits = 4
                unicode = 0
            } else {
                if (highSurrogate) corruptJson()
                when (byte) {
                    '"'.code, '\\'.code, '/'.code, 'b'.code, 'f'.code, 'n'.code, 'r'.code, 't'.code -> addStringBytes(1)
                    else -> corruptJson()
                }
            }
            return
        }
        if (utf8Remaining > 0) {
            if (byte !in 0x80..0xBF) corruptJson()
            codePoint = (codePoint shl 6) or (byte and 0x3F)
            if (--utf8Remaining == 0) {
                if (codePoint < minimumCodePoint || codePoint > 0x10FFFF || codePoint in 0xD800..0xDFFF) {
                    corruptJson()
                }
            }
            addStringBytes(1)
            return
        }
        if (byte == '\\'.code) {
            escaped = true
            return
        }
        if (highSurrogate) corruptJson()
        if (byte == '"'.code) {
            quoted = false
            return
        }
        if (byte < 0x20) corruptJson()
        when (byte) {
            in 0x20..0x7F -> Unit
            in 0xC2..0xDF -> {
                utf8Remaining = 1
                codePoint = byte and 0x1F
                minimumCodePoint = 0x80
            }
            in 0xE0..0xEF -> {
                utf8Remaining = 2
                codePoint = byte and 0x0F
                minimumCodePoint = 0x800
            }
            in 0xF0..0xF4 -> {
                utf8Remaining = 3
                codePoint = byte and 0x07
                minimumCodePoint = 0x10000
            }
            else -> corruptJson()
        }
        addStringBytes(1)
    }

    private fun isStructuralOrWhitespace(byte: Int): Boolean =
        byte == 0x20 || byte == 0x09 || byte == 0x0A || byte == 0x0D ||
            byte == '{'.code || byte == '}'.code ||
            byte == '['.code || byte == ']'.code ||
            byte == ':'.code || byte == ','.code

    private fun addStringBytes(count: Int) {
        stringBytes += count
        if (stringBytes > maxStringBytes) {
            throw AppFailureException(AppFailure.Limit, LimitCause.CONTENT_SIZE)
        }
    }

    private companion object {
        const val CHUNK_SIZE = 8_192L
    }
}

internal fun corruptJson(): Nothing = throw AppFailureException(AppFailure.CorruptContent)

internal fun requireJson(condition: Boolean) {
    if (!condition) corruptJson()
}

internal class BoundedJsonParser(
    val reader: JsonReader,
    private val checkActive: () -> Unit = {},
    private val maxDepth: Int = MAX_JSON_NESTING_DEPTH,
) {
    private var depth = 0

    fun enter() {
        checkActive()
        if (++depth > maxDepth) {
            throw AppFailureException(AppFailure.Limit, LimitCause.CONTENT_SIZE)
        }
    }

    fun exit() {
        depth--
    }

    fun obj(onField: (String) -> Unit) {
        requireJson(reader.peek() == JsonReader.Token.BEGIN_OBJECT)
        enter()
        reader.beginObject()
        while (reader.hasNext()) {
            checkActive()
            onField(reader.nextName())
        }
        reader.endObject()
        exit()
    }

    fun array(onItem: () -> Unit) {
        requireJson(reader.peek() == JsonReader.Token.BEGIN_ARRAY)
        enter()
        reader.beginArray()
        while (reader.hasNext()) {
            checkActive()
            onItem()
        }
        reader.endArray()
        exit()
    }

    fun skip() {
        checkActive()
        when (reader.peek()) {
            JsonReader.Token.BEGIN_OBJECT -> obj { skip() }
            JsonReader.Token.BEGIN_ARRAY -> array { skip() }
            JsonReader.Token.STRING,
            JsonReader.Token.NUMBER,
            JsonReader.Token.BOOLEAN,
            JsonReader.Token.NULL,
            -> reader.skipValue()
            else -> corruptJson()
        }
    }

    fun endDocument() {
        checkActive()
        requireJson(reader.peek() == JsonReader.Token.END_DOCUMENT)
    }

    fun requiredId(): String = string().also { requireJson(it.isNotBlank()) }

    fun string(): String {
        requireJson(reader.peek() == JsonReader.Token.STRING)
        return reader.nextString()
    }

    fun nullableString(): String? = when (reader.peek()) {
        JsonReader.Token.NULL -> {
            reader.nextNull<Unit>()
            null
        }
        JsonReader.Token.STRING -> reader.nextString()
        else -> corruptJson()
    }

    fun nullableBoolean(): Boolean? = when (reader.peek()) {
        JsonReader.Token.NULL -> {
            reader.nextNull<Unit>()
            null
        }
        JsonReader.Token.BOOLEAN -> reader.nextBoolean()
        else -> corruptJson()
    }

    fun nonNegativeLong(): Long {
        requireJson(reader.peek() == JsonReader.Token.NUMBER)
        val text = reader.nextString()
        requireJson(text.isNotEmpty() && text.all { it in '0'..'9' })
        return text.toLongOrNull()?.also { requireJson(it >= 0L) } ?: corruptJson()
    }

    fun nullableNonNegativeLong(): Long? = when (reader.peek()) {
        JsonReader.Token.NULL -> {
            reader.nextNull<Unit>()
            null
        }
        JsonReader.Token.NUMBER -> nonNegativeLong()
        else -> corruptJson()
    }

    fun nullableSignedLong(): Long? = when (reader.peek()) {
        JsonReader.Token.NULL -> {
            reader.nextNull<Unit>()
            null
        }
        JsonReader.Token.NUMBER -> {
            val text = reader.nextString()
            val digits = if (text.startsWith('-')) text.substring(1) else text
            requireJson(digits.isNotEmpty() && digits.all { it in '0'..'9' })
            text.toLongOrNull() ?: corruptJson()
        }
        else -> corruptJson()
    }

    fun positiveInt(): Int {
        val value = nonNegativeLong()
        requireJson(value in 1L..Int.MAX_VALUE.toLong())
        return value.toInt()
    }

    fun nonNegativeDouble(): Double {
        requireJson(reader.peek() == JsonReader.Token.NUMBER)
        val value = reader.nextDouble()
        requireJson(value.isFinite() && value >= 0.0)
        return value
    }

    fun nullableStringList(maxItems: Int = MAX_RECIPIENTS_PER_EMAIL): List<String> = when (reader.peek()) {
        JsonReader.Token.NULL -> {
            reader.nextNull<Unit>()
            emptyList()
        }
        JsonReader.Token.BEGIN_ARRAY -> {
            val values = mutableListOf<String>()
            array {
                if (values.size >= maxItems) {
                    throw AppFailureException(AppFailure.Limit, LimitCause.CONTENT_SIZE)
                }
                values += string()
            }
            values
        }
        else -> corruptJson()
    }

    fun nullableRecipients(maxItems: Int = MAX_RECIPIENTS_PER_EMAIL): List<RecipientDto> = when (reader.peek()) {
        JsonReader.Token.NULL -> {
            reader.nextNull<Unit>()
            emptyList()
        }
        JsonReader.Token.BEGIN_ARRAY -> {
            val values = mutableListOf<RecipientDto>()
            array {
                if (values.size >= maxItems) {
                    throw AppFailureException(AppFailure.Limit, LimitCause.CONTENT_SIZE)
                }
                when (reader.peek()) {
                    JsonReader.Token.BEGIN_OBJECT -> {
                        var emailSeen = false
                        var nameSeen = false
                        var email: String? = null
                        var name: String? = null
                        obj { field ->
                            when (field) {
                                "email" -> {
                                    requireJson(!emailSeen)
                                    emailSeen = true
                                    email = nullableString()
                                }
                                "name" -> {
                                    requireJson(!nameSeen)
                                    nameSeen = true
                                    name = nullableString()
                                }
                                else -> skip()
                            }
                        }
                        values += RecipientDto(email = email, name = name)
                    }
                    JsonReader.Token.STRING -> {
                        values += RecipientDto(email = reader.nextString(), name = null)
                    }
                    else -> corruptJson()
                }
            }
            values
        }
        else -> corruptJson()
    }
}
