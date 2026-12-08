package moe.flinty.oamail.connection

import com.squareup.moshi.JsonDataException
import com.squareup.moshi.JsonEncodingException
import com.squareup.moshi.JsonReader
import java.io.EOFException
import java.io.IOException
import java.time.Clock
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.IdentityKey
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.Buffer
import okio.ForwardingSource
import okio.Source
import okio.buffer

class ConnectionVerifier internal constructor(
    private val clock: Clock,
    // Owns a fresh client for each run. Only internal callers (including HTTPS fixtures) can replace it.
    private val createClient: (HttpUrl, () -> String, TlsIdentity?) -> OkHttpClient,
) {
    constructor(clock: Clock = Clock.systemUTC()) : this(clock, ApiClientFactory::create)

    suspend fun verify(draft: ConnectionDraft): VerifiedConnection = try {
        withContext(Dispatchers.IO) {
            try {
                currentCoroutineContext().ensureActive()
                val client = createClient(draft.apiBase, { draft.token }, draft.tls)
                try {
                    val profile = request(client, draft, listOf("users", "profile")) { response, json ->
                        val userId = json.profile()
                        val serverDate = profileDate(response)
                        Profile(userId, serverDate ?: clock.instant(), serverDate == null)
                    }
                    var sourcesFailure: AppFailure? = null
                    val sources = try {
                        request(client, draft, listOf("ingestion-sources")) { _, json -> json.sources() }
                    } catch (failure: AppFailureException) {
                        if (failure.failure != AppFailure.CapabilityDenied) throw failure
                        sourcesFailure = failure.failure
                        null
                    }
                    var archive = Capability.UNVERIFIED
                    var archiveFailure: AppFailure? = null
                    if (sources != null) {
                        try {
                            for (source in sources) {
                                val mail = request(client, draft, listOf("archived-emails", "ingestion-source", source),
                                    paged = true) { _, json -> json.firstMail() }
                                if (mail != null) {
                                    try {
                                        request(client, draft, listOf("archived-emails", mail),
                                            limit = DETAIL_BYTES, stringLimit = DETAIL_STRING_BYTES) { _, json ->
                                            json.detail(mail)
                                        }
                                        archive = Capability.AVAILABLE
                                    } catch (failure: AppFailureException) {
                                        archive = when (failure.failure) {
                                            AppFailure.CapabilityDenied -> Capability.DENIED
                                            AppFailure.ResourceUnconfirmed, AppFailure.Limit -> Capability.UNVERIFIED
                                            else -> throw failure
                                        }
                                        archiveFailure = failure.failure
                                    }
                                    break // At most one detail, including when that detail fails.
                                }
                            }
                        } catch (failure: AppFailureException) {
                            archive = when (failure.failure) {
                                AppFailure.CapabilityDenied -> Capability.DENIED
                                AppFailure.ResourceUnconfirmed -> Capability.UNVERIFIED
                                else -> throw failure
                            }
                            archiveFailure = failure.failure
                        }
                    }
                    var searchFailure: AppFailure? = null
                    val search = try {
                        request(client, draft, listOf("search"), paged = true,
                            dateTo = LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC).toString()) { _, json -> json.search() }
                        Capability.AVAILABLE
                    } catch (failure: AppFailureException) {
                        searchFailure = failure.failure
                        when (failure.failure) {
                            AppFailure.CapabilityDenied -> Capability.DENIED
                            AppFailure.Network, AppFailure.Limit, AppFailure.Server, is AppFailure.RateLimited -> Capability.UNVERIFIED
                            else -> throw failure
                        }
                    }
                    currentCoroutineContext().ensureActive()
                    VerifiedConnection(draft.draftId, draft.revision,
                        IdentityKey(draft.apiBase.toString(), profile.userId),
                        ConnectionCapabilities(if (sources == null) Capability.DENIED else Capability.AVAILABLE, archive, search),
                        profile.baseline, profile.fallback, sourcesFailure, archiveFailure, searchFailure)
                } finally {
                    client.dispatcher.cancelAll()
                    client.connectionPool.evictAll()
                    client.dispatcher.executorService.shutdown()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: StaleSessionException) {
                throw StaleSessionException()
            } catch (failure: IOException) {
                currentCoroutineContext().ensureActive()
                // Never retain parser paths, body fragments, request URLs or transport exception causes.
                throw AppFailureException(classifyTransportFailure(failure, draft.tls != null))
            }
        }
    } catch (_: StaleSessionException) {
        throw StaleSessionException()
    }

    private suspend fun <T> request(
        client: OkHttpClient,
        draft: ConnectionDraft,
        path: List<String>,
        paged: Boolean = false,
        dateTo: String? = null,
        limit: Long = SMALL_BYTES,
        stringLimit: Int = SMALL_STRING_BYTES,
        parse: (Response, ProbeJson) -> T,
    ): T = coroutineScope {
        // HttpUrl normalizes even percent-encoded dot segments. Never let server IDs change routes.
        valid(path.none { it == "." || it == ".." })
        val url = draft.apiBase.newBuilder().apply {
            path.forEach { addPathSegment(it) }
            if (dateTo != null) addQueryParameter("dateTo", dateTo)
            if (paged) { addQueryParameter("page", "1"); addQueryParameter("limit", "1") }
        }.build()
        val call = client.newCall(Request.Builder().url(url).header("Accept", "application/json").get().build())
        // Keep socket cancellation active after headers arrive, while body reads may still block.
        val cancellation = launch(start = CoroutineStart.UNDISPATCHED) {
            suspendCancellableCoroutine<Nothing> { signal -> signal.invokeOnCancellation { call.cancel() } }
        }
        try {
            call.awaitResponse().use { response ->
                currentCoroutineContext().ensureActive()
                response.httpFailure(clock.instant(), clientIdentityConfigured = draft.tls != null)?.let { throw AppFailureException(it) }
                val body = response.body ?: corrupt()
                val context = currentCoroutineContext()
                JsonReader.of(JsonBudgetSource(body.source(), limit, stringLimit, context, draft.tls != null).buffer()).use { reader ->
                    val json = ProbeJson(reader, context)
                    val result = parse(response, json)
                    json.endDocument()
                    result
                }
            }
        } catch (failure: JsonDataException) {
            corrupt()
        } catch (failure: JsonEncodingException) {
            corrupt()
        } catch (failure: EOFException) {
            corrupt()
        } catch (_: StaleSessionException) {
            throw StaleSessionException()
        } catch (failure: IOException) {
            currentCoroutineContext().ensureActive()
            throw AppFailureException(classifyTransportFailure(failure, draft.tls != null))
        } finally {
            cancellation.cancel()
        }
    }

    private fun profileDate(response: Response): Instant? {
        if (!response.request.url.isHttps || response.cacheResponse != null) return null
        val date = response.headers.values("Date").singleOrNull() ?: return null
        if (!HTTP_DATE.matches(date)) return null
        return try {
            ZonedDateTime.parse(date, DateTimeFormatter.RFC_1123_DATE_TIME.withResolverStyle(ResolverStyle.STRICT)).toInstant()
        } catch (_: DateTimeException) { null }
    }

    private data class Profile(val userId: String, val baseline: Instant, val fallback: Boolean)

    private companion object {
        const val SMALL_BYTES = 8L * 1024 * 1024
        const val DETAIL_BYTES = 32L * 1024 * 1024
        const val SMALL_STRING_BYTES = 64 * 1024
        const val DETAIL_STRING_BYTES = 4 * 1024 * 1024
        val HTTP_DATE = Regex("(?:Mon|Tue|Wed|Thu|Fri|Sat|Sun), [0-9]{1,2} (?:Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec) [0-9]{4} [0-9]{2}:[0-9]{2}:[0-9]{2} GMT")
    }
}

private fun corrupt(): Nothing = throw AppFailureException(AppFailure.CorruptContent)
private fun limited(): Nothing = throw AppFailureException(AppFailure.Limit)
private fun valid(condition: Boolean) { if (!condition) corrupt() }

private class ProbeJson(private val reader: JsonReader, private val context: CoroutineContext) {
    private var depth = 0

    fun profile(): String {
        var id: String? = null
        obj { name ->
            if (name == "id") { valid(id == null); id = id() } else skip()
        }
        return id ?: corrupt()
    }

    fun sources(): List<String> {
        val ids = mutableListOf<String>()
        array {
            var id: String? = null
            var named = false
            obj { name ->
                when (name) {
                    "id" -> { valid(id == null); id = id() }
                    "name" -> { valid(!named); string(); named = true }
                    else -> skip()
                }
            }
            valid(named)
            ids += id ?: corrupt()
        }
        return ids
    }

    fun firstMail(): String? {
        var items = false
        var mail: String? = null
        var count = 0
        var total: Long? = null
        var page: Long? = null
        var limit: Long? = null
        obj { name ->
            when (name) {
                "items" -> {
                    valid(!items); items = true
                    array {
                        valid(++count <= 1)
                        mail = profile()
                    }
                }
                "total" -> { valid(total == null); total = nonnegativeInteger() }
                "page" -> { valid(page == null); page = nonnegativeInteger() }
                "limit" -> { valid(limit == null); limit = nonnegativeInteger() }
                else -> skip()
            }
        }
        valid(items && total != null && total >= count && page == 1L && limit == 1L)
        return mail
    }

    fun detail(expectedId: String) {
        var id: String? = null
        var raw = false
        obj { name ->
            when (name) {
                "id" -> { valid(id == null); id = id() }
                "raw" -> { valid(!raw); raw = true; skipBuffer() }
                else -> skip() // READ audit data is not local read-state.
            }
        }
        valid(id == expectedId && raw)
    }

    private fun skipBuffer() {
        var type = false
        var data = false
        obj { name ->
            when (name) {
                "type" -> { valid(!type && string() == "Buffer"); type = true }
                "data" -> {
                    valid(!data); data = true
                    // Consume one scalar at a time. Never allocate a Buffer array, List or ByteArray.
                    array { valid(nonnegativeInteger() <= 255) }
                }
                else -> skip()
            }
        }
        valid(type && data)
    }

    fun search() {
        var hits = false
        var total: Long? = null
        var page: Long? = null
        var limit: Long? = null
        var pages: Long? = null
        var timing = false
        obj { name ->
            when (name) {
                "hits" -> { valid(!hits); hits = true; array { obj { skip() } } }
                "total" -> { valid(total == null); total = nonnegativeInteger() }
                "page" -> { valid(page == null); page = nonnegativeInteger() }
                "limit" -> { valid(limit == null); limit = nonnegativeInteger() }
                "totalPages" -> { valid(pages == null); pages = nonnegativeInteger() }
                "processingTimeMs" -> {
                    valid(!timing && reader.peek() == JsonReader.Token.NUMBER)
                    val value = reader.nextDouble()
                    valid(value.isFinite() && value >= 0)
                    timing = true
                }
                else -> skip()
            }
        }
        valid(hits && total != null && page == 1L && limit == 1L && pages != null && timing)
    }

    fun endDocument() { context.ensureActive(); valid(reader.peek() == JsonReader.Token.END_DOCUMENT) }
    private fun id(): String = string().also { valid(it.isNotBlank()) }
    private fun string(): String {
        valid(reader.peek() == JsonReader.Token.STRING)
        return reader.nextString()
    }
    private fun nonnegativeInteger(): Long {
        valid(reader.peek() == JsonReader.Token.NUMBER)
        val text = reader.nextString()
        valid(text.isNotEmpty() && text.all { it in '0'..'9' })
        return text.toLongOrNull()?.also { valid(it >= 0) } ?: corrupt()
    }
    private fun enter() { context.ensureActive(); if (++depth > 64) limited() }
    private fun obj(field: (String) -> Unit) {
        enter(); reader.beginObject()
        while (reader.hasNext()) { context.ensureActive(); field(reader.nextName()) }
        reader.endObject(); depth--
    }
    private fun array(item: () -> Unit) {
        enter(); reader.beginArray()
        while (reader.hasNext()) { context.ensureActive(); item() }
        reader.endArray(); depth--
    }
    private fun skip() {
        context.ensureActive()
        when (reader.peek()) {
            JsonReader.Token.BEGIN_OBJECT -> obj { skip() }
            JsonReader.Token.BEGIN_ARRAY -> array { skip() }
            // The source enforces decoded string budgets even for skipped strings and field names.
            JsonReader.Token.STRING, JsonReader.Token.NUMBER, JsonReader.Token.BOOLEAN, JsonReader.Token.NULL -> reader.skipValue()
            else -> corrupt()
        }
    }
}

// Enforce budgets before JsonReader can buffer oversized tokens, including skipped values.
private class JsonBudgetSource(
    source: Source,
    private val limit: Long,
    private val stringLimit: Int,
    private val context: CoroutineContext,
    private val clientIdentityConfigured: Boolean,
) : ForwardingSource(source) {
    private var total = 0L
    private var quoted = false
    private var escaped = false
    private var unicodeDigits = 0
    private var unicode = 0
    private var highSurrogate = false
    private var stringBytes = 0
    private var tokenBytes = 0
    private var utf8Remaining = 0
    private var codePoint = 0
    private var minimumCodePoint = 0
    private val chunk = Buffer()

    override fun read(sink: Buffer, byteCount: Long): Long {
        context.ensureActive()
        if (byteCount == 0L) return 0
        val count = try {
            super.read(chunk, minOf(byteCount, 8192L, limit - total + 1))
        } catch (failure: IOException) {
            context.ensureActive()
            // Distinguish a broken wire (including transport EOF) from JsonReader's malformed JSON EOF.
            throw AppFailureException(classifyTransportFailure(failure, clientIdentityConfigured))
        }
        context.ensureActive()
        if (count == -1L) {
            if (quoted) corrupt()
            return -1
        }
        total += count
        if (total > limit) limited()
        for (index in 0 until count) scan(chunk[index].toInt() and 0xff)
        sink.write(chunk, count)
        return count
    }

    private fun scan(byte: Int) {
        if (!quoted) {
            if (byte == '"'.code) { quoted = true; stringBytes = 0; tokenBytes = 0 }
            else {
                valid(byte < 128)
                if (byte == 32 || byte in 9..13 || byte == 91 || byte == 93 || byte == 123 || byte == 125 || byte == 58 || byte == 44) tokenBytes = 0
                else if (++tokenBytes > 65536) limited()
            }
            return
        }
        if (unicodeDigits > 0) {
            val digit = when (byte) {
                in 48..57 -> byte - 48
                in 65..70 -> byte - 55
                in 97..102 -> byte - 87
                else -> corrupt()
            }
            unicode = unicode * 16 + digit
            if (--unicodeDigits == 0) {
                when {
                    highSurrogate -> { valid(unicode in 0xdc00..0xdfff); highSurrogate = false; addBytes(4) }
                    unicode in 0xd800..0xdbff -> highSurrogate = true
                    unicode in 0xdc00..0xdfff -> corrupt()
                    else -> addBytes(if (unicode < 0x80) 1 else if (unicode < 0x800) 2 else 3)
                }
            }
            return
        }
        if (escaped) {
            escaped = false
            if (byte == 'u'.code) { unicodeDigits = 4; unicode = 0 }
            else {
                valid(!highSurrogate && byte in listOf(34, 92, 47, 98, 102, 110, 114, 116))
                addBytes(1)
            }
            return
        }
        if (utf8Remaining > 0) {
            valid(byte in 0x80..0xbf)
            codePoint = (codePoint shl 6) or (byte and 0x3f)
            if (--utf8Remaining == 0) valid(codePoint >= minimumCodePoint && codePoint <= 0x10ffff && codePoint !in 0xd800..0xdfff)
            addBytes(1)
            return
        }
        if (byte == 92) { escaped = true; return }
        valid(!highSurrogate)
        if (byte == 34) { quoted = false; return }
        valid(byte >= 32)
        when (byte) {
            in 0..0x7f -> Unit
            in 0xc2..0xdf -> { utf8Remaining = 1; codePoint = byte and 0x1f; minimumCodePoint = 0x80 }
            in 0xe0..0xef -> { utf8Remaining = 2; codePoint = byte and 0x0f; minimumCodePoint = 0x800 }
            in 0xf0..0xf4 -> { utf8Remaining = 3; codePoint = byte and 7; minimumCodePoint = 0x10000 }
            else -> corrupt()
        }
        addBytes(1)
    }

    private fun addBytes(count: Int) { stringBytes += count; if (stringBytes > stringLimit) limited() }
}
