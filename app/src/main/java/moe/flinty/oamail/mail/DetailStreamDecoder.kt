package moe.flinty.oamail.mail

import com.squareup.moshi.JsonDataException
import com.squareup.moshi.JsonEncodingException
import com.squareup.moshi.JsonReader
import java.io.EOFException
import java.io.IOException
import kotlinx.coroutines.CancellationException
import moe.flinty.oamail.cache.KIB
import moe.flinty.oamail.cache.MIB
import moe.flinty.oamail.cache.StaleCacheGenerationException
import moe.flinty.oamail.connection.StaleSessionException
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.AttachmentPresence
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.LimitCause
import moe.flinty.oamail.core.MailKey
import okio.Buffer
import okio.BufferedSource
import okio.Sink
import okio.Source
import okio.buffer

data class ContentLimits(
    val mimeBytes: Long,
    val responseBytes: Long,
) {
    init {
        require(mimeBytes >= 0L) { "mimeBytes must be non-negative" }
        require(responseBytes >= 0L) { "responseBytes must be non-negative" }
    }
}

fun detailResponseLimit(mimeBytes: Long): Long {
    require(mimeBytes >= 0L) { "mimeBytes must be non-negative" }
    return Math.addExact(Math.multiplyExact(6L, mimeBytes), 2L * MIB)
}

data class RemoteAttachment(
    val id: String,
    val filename: String,
    val mimeType: String?,
    val sizeBytes: Long?,
    val storagePath: String,
)

data class DecodedDetail(
    val summary: MailSummary,
    val attachments: List<RemoteAttachment>,
    val mimeBytes: Long,
)

/**
 * Thrown when a detail payload's `raw` field is missing, duplicated, or not a strict
 * Node Buffer JSON object (`{"type":"Buffer","data":[0..255]}`).
 * Intentionally carries a fixed message so raw email payloads can never leak into diagnostics.
 */
class InvalidBufferException : RuntimeException("Invalid buffer payload")

private val BUFFER_BYTE_REGEX = Regex("0|[1-9][0-9]{0,2}")

fun decodeBufferByte(token: String): Byte {
    if (!BUFFER_BYTE_REGEX.matches(token)) throw InvalidBufferException()
    val value = token.toInt()
    if (value > 255) throw InvalidBufferException()
    return value.toByte()
}

class DetailStreamDecoder(
    private val identity: IdentityKey,
) {
    fun decode(
        input: BufferedSource,
        mimeSink: Sink,
        limits: ContentLimits,
    ): DecodedDetail = decode(
        input = input,
        mimeSink = mimeSink,
        limits = limits,
        checkActive = {},
        wrapTransportIo = false,
    )

    internal fun decode(
        input: Source,
        mimeSink: Sink,
        limits: ContentLimits,
        checkActive: () -> Unit,
        wrapTransportIo: Boolean,
    ): DecodedDetail {
        val budgetSource = JsonTokenBudgetSource(
            delegate = input,
            maxBytes = limits.responseBytes,
            maxStringBytes = MAX_JSON_STRING_BYTES,
            maxUnquotedTokenBytes = MAX_JSON_UNQUOTED_TOKEN_BYTES,
            checkActive = checkActive,
            wrapTransportIo = wrapTransportIo,
        )
        return try {
            JsonReader.of(budgetSource.buffer()).use { reader ->
                val parser = BoundedJsonParser(reader, checkActive, MAX_JSON_NESTING_DEPTH)
                parseDetail(parser, mimeSink, limits, checkActive)
            }
        } catch (error: InvalidBufferException) {
            throw error
        } catch (error: AppFailureException) {
            throw error
        } catch (error: CancellationException) {
            throw error
        } catch (error: StaleSessionException) {
            throw error
        } catch (error: StaleCacheGenerationException) {
            throw error
        } catch (_: JsonDataException) {
            corruptJson()
        } catch (_: JsonEncodingException) {
            corruptJson()
        } catch (_: EOFException) {
            corruptJson()
        }
    }

    private fun parseDetail(
        json: BoundedJsonParser,
        mimeSink: Sink,
        limits: ContentLimits,
        checkActive: () -> Unit,
    ): DecodedDetail {
        var id: String? = null
        var ingestionSourceId: String? = null
        var joinedSourceSeen = false
        var joinedSourceId: String? = null
        var subjectSeen = false
        var subject: String? = null
        var senderEmailSeen = false
        var senderEmail: String? = null
        var senderNameSeen = false
        var senderName: String? = null
        var recipientsSeen = false
        var recipients: List<RecipientDto> = emptyList()
        var sentAtSeen = false
        var sentAt: String? = null
        var archivedAtSeen = false
        var archivedAt: String? = null
        var sizeBytesSeen = false
        var sizeBytes: Long? = null
        var storagePathSeen = false
        var storagePath: String? = null
        var hasAttachmentsSeen = false
        var hasAttachments: Boolean? = null
        var attachmentsSeen = false
        var attachments: List<RemoteAttachment> = emptyList()
        var rawSeen = false
        var streamedMimeBytes = 0L

        json.obj { field ->
            when (field) {
                "id" -> {
                    requireJson(id == null)
                    id = json.requiredId()
                }
                "ingestionSourceId" -> {
                    requireJson(ingestionSourceId == null)
                    ingestionSourceId = json.requiredId()
                }
                "ingestionSource" -> {
                    requireJson(!joinedSourceSeen)
                    joinedSourceSeen = true
                    joinedSourceId = parseJoinedSourceId(json)
                }
                "subject" -> {
                    requireJson(!subjectSeen)
                    subjectSeen = true
                    subject = json.nullableString()
                }
                "senderEmail" -> {
                    requireJson(!senderEmailSeen)
                    senderEmailSeen = true
                    senderEmail = json.nullableString()
                }
                "senderName" -> {
                    requireJson(!senderNameSeen)
                    senderNameSeen = true
                    senderName = json.nullableString()
                }
                "recipients" -> {
                    requireJson(!recipientsSeen)
                    recipientsSeen = true
                    recipients = json.nullableRecipients()
                }
                "sentAt" -> {
                    requireJson(!sentAtSeen)
                    sentAtSeen = true
                    sentAt = json.nullableString()
                }
                "archivedAt" -> {
                    requireJson(!archivedAtSeen)
                    archivedAtSeen = true
                    archivedAt = json.nullableString()
                }
                "sizeBytes" -> {
                    requireJson(!sizeBytesSeen)
                    sizeBytesSeen = true
                    sizeBytes = json.nullableNonNegativeLong()
                }
                "storagePath" -> {
                    requireJson(!storagePathSeen)
                    storagePathSeen = true
                    storagePath = json.nullableString()
                }
                "hasAttachments" -> {
                    requireJson(!hasAttachmentsSeen)
                    hasAttachmentsSeen = true
                    hasAttachments = json.nullableBoolean()
                }
                "attachments" -> {
                    requireJson(!attachmentsSeen)
                    attachmentsSeen = true
                    attachments = parseAttachments(json)
                }
                "raw" -> {
                    if (rawSeen) throw InvalidBufferException()
                    rawSeen = true
                    streamedMimeBytes = parseRawBuffer(json, mimeSink, limits.mimeBytes, checkActive)
                }
                else -> json.skip()
            }
        }

        json.endDocument()

        if (!rawSeen) throw InvalidBufferException()
        val resolvedId = id ?: corruptJson()
        if (ingestionSourceId != null && joinedSourceId != null) {
            requireJson(ingestionSourceId == joinedSourceId)
        }
        val resolvedSourceId = ingestionSourceId ?: joinedSourceId ?: corruptJson()

        try {
            mimeSink.flush()
        } catch (error: Throwable) {
            throw mapSinkFailure(error)
        }

        val presence = when {
            hasAttachments == true -> AttachmentPresence.YES
            attachments.isNotEmpty() -> AttachmentPresence.YES
            hasAttachments == false -> AttachmentPresence.NO
            else -> AttachmentPresence.UNKNOWN
        }
        val summary = MailSummary(
            key = MailKey(identity, resolvedId),
            sourceId = resolvedSourceId,
            subject = subject,
            senderAddress = senderEmail,
            senderName = senderName,
            recipients = recipients.mapNotNull { it.email?.takeIf(String::isNotBlank) },
            sentAt = parseServerInstant(sentAt),
            archivedAt = parseServerInstant(archivedAt),
            sizeBytes = sizeBytes,
            storagePath = storagePath?.takeIf(String::isNotBlank),
            attachments = presence,
            completeness = MetadataCompleteness.DETAIL,
        )
        return DecodedDetail(
            summary = summary,
            attachments = attachments,
            mimeBytes = streamedMimeBytes,
        )
    }

    private fun parseJoinedSourceId(json: BoundedJsonParser): String? = when (json.reader.peek()) {
        JsonReader.Token.NULL -> {
            json.reader.nextNull<Unit>()
            null
        }
        JsonReader.Token.BEGIN_OBJECT -> {
            var sourceId: String? = null
            json.obj { field ->
                when (field) {
                    "id" -> {
                        requireJson(sourceId == null)
                        sourceId = json.requiredId()
                    }
                    else -> json.skip()
                }
            }
            sourceId ?: corruptJson()
        }
        else -> corruptJson()
    }

    private fun parseAttachments(json: BoundedJsonParser): List<RemoteAttachment> = when (json.reader.peek()) {
        JsonReader.Token.NULL -> {
            json.reader.nextNull<Unit>()
            emptyList()
        }
        JsonReader.Token.BEGIN_ARRAY -> {
            val result = mutableListOf<RemoteAttachment>()
            json.array {
                if (result.size >= MAX_DETAIL_ATTACHMENTS) {
                    throw AppFailureException(AppFailure.Limit, LimitCause.CONTENT_SIZE)
                }
                var id: String? = null
                var filename: String? = null
                var mimeTypeSeen = false
                var mimeType: String? = null
                var sizeBytesSeen = false
                var sizeBytes: Long? = null
                var storagePath: String? = null
                json.obj { field ->
                    when (field) {
                        "id" -> {
                            requireJson(id == null)
                            id = json.requiredId()
                        }
                        "filename" -> {
                            requireJson(filename == null)
                            filename = json.string()
                        }
                        "mimeType" -> {
                            requireJson(!mimeTypeSeen)
                            mimeTypeSeen = true
                            mimeType = json.nullableString()
                        }
                        "sizeBytes" -> {
                            requireJson(!sizeBytesSeen)
                            sizeBytesSeen = true
                            sizeBytes = json.nullableNonNegativeLong()
                        }
                        "storagePath" -> {
                            requireJson(storagePath == null)
                            storagePath = json.requiredId()
                        }
                        else -> json.skip()
                    }
                }
                result += RemoteAttachment(
                    id = id ?: corruptJson(),
                    filename = filename ?: corruptJson(),
                    mimeType = mimeType,
                    sizeBytes = sizeBytes,
                    storagePath = storagePath ?: corruptJson(),
                )
            }
            result
        }
        else -> corruptJson()
    }

    private fun parseRawBuffer(
        json: BoundedJsonParser,
        mimeSink: Sink,
        maxMimeBytes: Long,
        checkActive: () -> Unit,
    ): Long {
        val reader = json.reader
        return try {
            if (reader.peek() != JsonReader.Token.BEGIN_OBJECT) {
                throw InvalidBufferException()
            }
            var sawType = false
            var typeIsBuffer = false
            var sawData = false
            var totalMimeBytes = 0L

            json.enter()
            reader.beginObject()
            while (reader.hasNext()) {
                checkActive()
                when (reader.nextName()) {
                    "type" -> {
                        if (sawType) throw InvalidBufferException()
                        sawType = true
                        if (reader.peek() != JsonReader.Token.STRING) throw InvalidBufferException()
                        if (reader.nextString() != "Buffer") throw InvalidBufferException()
                        typeIsBuffer = true
                    }
                    "data" -> {
                        if (sawData) throw InvalidBufferException()
                        sawData = true
                        totalMimeBytes = streamBufferData(json, mimeSink, maxMimeBytes, checkActive)
                    }
                    else -> json.skip()
                }
            }
            reader.endObject()
            json.exit()

            if (!sawType || !typeIsBuffer || !sawData) {
                throw InvalidBufferException()
            }
            totalMimeBytes
        } catch (error: InvalidBufferException) {
            throw error
        } catch (error: AppFailureException) {
            throw error
        } catch (error: CancellationException) {
            throw error
        } catch (error: StaleSessionException) {
            throw error
        } catch (error: StaleCacheGenerationException) {
            throw error
        } catch (_: JsonDataException) {
            throw InvalidBufferException()
        } catch (_: JsonEncodingException) {
            throw InvalidBufferException()
        } catch (_: EOFException) {
            throw InvalidBufferException()
        }
    }

    private fun streamBufferData(
        json: BoundedJsonParser,
        mimeSink: Sink,
        maxMimeBytes: Long,
        checkActive: () -> Unit,
    ): Long {
        val reader = json.reader
        if (reader.peek() != JsonReader.Token.BEGIN_ARRAY) {
            throw InvalidBufferException()
        }
        json.enter()
        reader.beginArray()

        val chunk = ByteArray(RAW_CHUNK_BYTES)
        val transfer = Buffer()
        var buffered = 0
        var mimeBytes = 0L

        while (reader.hasNext()) {
            checkActive()
            if (reader.peek() != JsonReader.Token.NUMBER) {
                throw InvalidBufferException()
            }
            val decoded = decodeBufferByte(reader.nextString())
            if (mimeBytes >= maxMimeBytes) {
                throw AppFailureException(AppFailure.Limit, LimitCause.CONTENT_SIZE)
            }
            mimeBytes++
            chunk[buffered++] = decoded
            if (buffered == chunk.size) {
                writeChunk(mimeSink, transfer, chunk, buffered)
                buffered = 0
            }
        }
        reader.endArray()
        json.exit()

        if (buffered > 0) {
            writeChunk(mimeSink, transfer, chunk, buffered)
        }
        return mimeBytes
    }

    private fun writeChunk(
        mimeSink: Sink,
        transfer: Buffer,
        chunk: ByteArray,
        length: Int,
    ) {
        transfer.write(chunk, 0, length)
        try {
            mimeSink.write(transfer, length.toLong())
        } catch (error: Throwable) {
            transfer.clear()
            throw mapSinkFailure(error)
        }
    }

    private companion object {
        const val RAW_CHUNK_BYTES = 64 * KIB.toInt()
        const val MAX_DETAIL_ATTACHMENTS = 512
    }
}

internal fun mapSinkFailure(error: Throwable): Throwable = when (error) {
    is CancellationException,
    is AppFailureException,
    is StaleSessionException,
    is StaleCacheGenerationException,
    -> error
    is IOException -> AppFailureException(AppFailure.Storage)
    else -> error
}
