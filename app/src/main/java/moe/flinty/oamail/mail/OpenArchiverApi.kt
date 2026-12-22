package moe.flinty.oamail.mail

import java.io.IOException
import java.time.Clock
import java.time.DateTimeException
import java.time.Duration
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import moe.flinty.oamail.connection.SessionNetwork
import moe.flinty.oamail.connection.StaleSessionException
import moe.flinty.oamail.connection.awaitResponse
import moe.flinty.oamail.connection.classifyTransportFailure
import moe.flinty.oamail.connection.httpFailure
import moe.flinty.oamail.connection.normalizeApiBase
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.SessionStamp
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Source

enum class MailDeleteFailureReason {
    /** HTTP 400: server deletion is disabled (`ENABLE_DELETION=false`) or the email cannot be deleted. */
    DELETION_DISABLED_OR_BLOCKED,
    /** HTTP 403: missing `delete:archive` permission or email protected by Legal Hold / policy. */
    PERMISSION_DENIED_OR_LEGAL_HOLD,
    /** HTTP 401: API token is invalid or expired. */
    AUTH_FAILED,
    /** HTTP 429: server rate limit hit. */
    RATE_LIMITED,
    /** Offline, timeout, DNS, or TLS transport failure. */
    NETWORK,
    /** Server-side 5xx or gateway HTML error. */
    SERVER_ERROR,
    /** Redirect or unexpected client/server contract failure. */
    OTHER,
}

sealed interface DeleteEmailOutcome {
    data object Deleted : DeleteEmailOutcome
    data object AlreadyDeleted : DeleteEmailOutcome
    data class Failed(
        val reason: MailDeleteFailureReason,
        val isLikelyPerItem: Boolean = false,
    ) : DeleteEmailOutcome
}

enum class RemoteSyncTriggerFailureReason {
    AUTH_REQUIRED,
    PERMISSION_DENIED,
    NOT_FOUND,
    UNSUPPORTED_SOURCE,
    RATE_LIMITED,
    OFFLINE,
    SERVER_ERROR,
    CLIENT_ERROR,
    UNKNOWN,
}

sealed interface TriggerSourceSyncOutcome {
    data object Accepted : TriggerSourceSyncOutcome
    data class Failed(
        val reason: RemoteSyncTriggerFailureReason,
        val retryAfterSeconds: Long? = null,
        val failure: AppFailure? = null,
    ) : TriggerSourceSyncOutcome
}

interface OpenArchiverApi {
    suspend fun sources(stamp: SessionStamp): List<SourceSummary>
    suspend fun page(stamp: SessionStamp, sourceId: String, page: Int, limit: Int): ArchivePage
    suspend fun search(stamp: SessionStamp, query: SearchQuery): SearchPage
    suspend fun facets(stamp: SessionStamp, field: String, query: String): List<String>
    suspend fun deleteEmail(stamp: SessionStamp, id: String): DeleteEmailOutcome =
        DeleteEmailOutcome.Failed(MailDeleteFailureReason.OTHER)
    suspend fun triggerSourceSync(stamp: SessionStamp, sourceId: String): TriggerSourceSyncOutcome =
        TriggerSourceSyncOutcome.Failed(RemoteSyncTriggerFailureReason.UNKNOWN)
}

class DefaultOpenArchiverApi(
    private val clientFor: suspend (SessionStamp) -> OkHttpClient,
    private val clock: Clock = Clock.systemUTC(),
) : OpenArchiverApi {
    constructor(
        sessionNetwork: SessionNetwork,
        clock: Clock = Clock.systemUTC(),
    ) : this(
        clientFor = sessionNetwork::client,
        clock = clock,
    )

    override suspend fun sources(stamp: SessionStamp): List<SourceSummary> {
        val url = validatedApiBase(stamp).newBuilder()
            .addPathSegment("ingestion-sources")
            .build()
        return executeJson(stamp, url) { bodySource, checkActive ->
            MetadataDecoder(stamp.identity).sources(bodySource, checkActive = checkActive, wrapTransportIo = true)
        }
    }

    override suspend fun page(
        stamp: SessionStamp,
        sourceId: String,
        page: Int,
        limit: Int,
    ): ArchivePage {
        requireOpaqueSegment(sourceId)
        require(page >= 1) { "Page must be at least 1" }
        require(limit in 1..MAX_PAGE_LIMIT) { "Limit must be in 1..$MAX_PAGE_LIMIT" }
        val url = validatedApiBase(stamp).newBuilder()
            .addPathSegment("archived-emails")
            .addPathSegment("ingestion-source")
            .addPathSegment(sourceId)
            .addQueryParameter("page", page.toString())
            .addQueryParameter("limit", limit.toString())
            .build()
        return executeJson(stamp, url) { bodySource, checkActive ->
            MetadataDecoder(stamp.identity).page(bodySource, checkActive = checkActive, wrapTransportIo = true)
        }
    }

    override suspend fun search(stamp: SessionStamp, query: SearchQuery): SearchPage {
        val url = query.toUrl(validatedApiBase(stamp))
        return executeJson(stamp, url) { bodySource, checkActive ->
            MetadataDecoder(stamp.identity).search(bodySource, checkActive = checkActive, wrapTransportIo = true)
        }
    }

    override suspend fun facets(
        stamp: SessionStamp,
        field: String,
        query: String,
    ): List<String> {
        require(field == "mailboxes" || field == "from") { "Unsupported facet field" }
        val url = validatedApiBase(stamp).newBuilder()
            .addPathSegment("search")
            .addPathSegment("facets")
            .addQueryParameter("field", field)
            .addQueryParameter("query", query)
            .build()
        return executeJson(stamp, url) { bodySource, checkActive ->
            MetadataDecoder(stamp.identity).facets(bodySource, checkActive = checkActive, wrapTransportIo = true)
        }
    }

    override suspend fun deleteEmail(stamp: SessionStamp, id: String): DeleteEmailOutcome {
        requireOpaqueSegment(id)
        val url = validatedApiBase(stamp).newBuilder()
            .addPathSegment("archived-emails")
            .addPathSegment(id)
            .build()
        return withContext(Dispatchers.IO) {
            coroutineScope {
                currentCoroutineContext().ensureActive()
                val client = clientFor(stamp)
                val request = Request.Builder()
                    .url(url)
                    .header("Accept", "application/json")
                    .delete()
                    .build()
                val call = client.newCall(request)
                val cancellation = launch(start = CoroutineStart.UNDISPATCHED) {
                    suspendCancellableCoroutine<Nothing> { signal ->
                        signal.invokeOnCancellation { call.cancel() }
                    }
                }
                try {
                    call.awaitResponse().use { response ->
                        try {
                            currentCoroutineContext().ensureActive()
                            val outcome = classifyDeleteResponse(response)
                            currentCoroutineContext().ensureActive()
                            outcome
                        } catch (error: Throwable) {
                            call.cancel()
                            throw error
                        }
                    }
                } catch (cancelled: CancellationException) {
                    call.cancel()
                    throw cancelled
                } catch (_: StaleSessionException) {
                    call.cancel()
                    throw StaleSessionException()
                } catch (failure: AppFailureException) {
                    call.cancel()
                    currentCoroutineContext().ensureActive()
                    DeleteEmailOutcome.Failed(mapAppFailureToDeleteReason(failure.failure))
                } catch (failure: IOException) {
                    call.cancel()
                    currentCoroutineContext().ensureActive()
                    DeleteEmailOutcome.Failed(mapAppFailureToDeleteReason(classifyTransportFailure(failure)))
                } finally {
                    cancellation.cancel()
                }
            }
        }
    }

    override suspend fun triggerSourceSync(
        stamp: SessionStamp,
        sourceId: String,
    ): TriggerSourceSyncOutcome {
        requireOpaqueSegment(sourceId)
        val url = validatedApiBase(stamp).newBuilder()
            .addPathSegment("ingestion-sources")
            .addPathSegment(sourceId)
            .addPathSegment("sync")
            .build()
        return withContext(Dispatchers.IO) {
            coroutineScope {
                currentCoroutineContext().ensureActive()
                val client = try {
                    clientFor(stamp)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: StaleSessionException) {
                    throw StaleSessionException()
                } catch (failure: AppFailureException) {
                    currentCoroutineContext().ensureActive()
                    return@coroutineScope mapAppFailureToTriggerSyncOutcome(failure.failure)
                } catch (failure: IOException) {
                    currentCoroutineContext().ensureActive()
                    return@coroutineScope mapAppFailureToTriggerSyncOutcome(classifyTransportFailure(failure))
                }
                val request = Request.Builder()
                    .url(url)
                    .header("Accept", "application/json")
                    .post(EMPTY_REQUEST_BODY)
                    .build()
                val call = client.newCall(request)
                val cancellation = launch(start = CoroutineStart.UNDISPATCHED) {
                    suspendCancellableCoroutine<Nothing> { signal ->
                        signal.invokeOnCancellation { call.cancel() }
                    }
                }
                try {
                    call.awaitResponse().use { response ->
                        try {
                            currentCoroutineContext().ensureActive()
                            val outcome = classifyTriggerSyncResponse(response)
                            currentCoroutineContext().ensureActive()
                            outcome
                        } catch (error: Throwable) {
                            call.cancel()
                            throw error
                        }
                    }
                } catch (cancelled: CancellationException) {
                    call.cancel()
                    throw cancelled
                } catch (_: StaleSessionException) {
                    call.cancel()
                    throw StaleSessionException()
                } catch (failure: AppFailureException) {
                    call.cancel()
                    currentCoroutineContext().ensureActive()
                    mapAppFailureToTriggerSyncOutcome(failure.failure)
                } catch (failure: IOException) {
                    call.cancel()
                    currentCoroutineContext().ensureActive()
                    mapAppFailureToTriggerSyncOutcome(classifyTransportFailure(failure))
                } finally {
                    cancellation.cancel()
                }
            }
        }
    }

    private fun classifyTriggerSyncResponse(response: Response): TriggerSourceSyncOutcome {
        val code = response.code
        if (code == 204) return TriggerSourceSyncOutcome.Accepted
        if (code in 300..399) return TriggerSourceSyncOutcome.Failed(RemoteSyncTriggerFailureReason.UNKNOWN)
        if (code == 429) {
            return TriggerSourceSyncOutcome.Failed(
                reason = RemoteSyncTriggerFailureReason.RATE_LIMITED,
                retryAfterSeconds = parseRetryAfterSeconds(response),
            )
        }
        if (code == 408) return TriggerSourceSyncOutcome.Failed(RemoteSyncTriggerFailureReason.OFFLINE)
        if (code in 500..599) return TriggerSourceSyncOutcome.Failed(RemoteSyncTriggerFailureReason.SERVER_ERROR)

        val mediaType = response.header("Content-Type")?.toMediaTypeOrNull()
        val isHtmlContentType = mediaType?.subtype == "html" || mediaType?.subtype == "xhtml+xml"
        if (isHtmlContentType) {
            return TriggerSourceSyncOutcome.Failed(RemoteSyncTriggerFailureReason.SERVER_ERROR)
        }

        val prefix = try {
            if (response.body == null) {
                ""
            } else {
                response.peekBody(DELETE_ERROR_PEEK_BYTES).use { it.string() }
                    .trimStart { it.isWhitespace() || it == '\ufeff' }
            }
        } catch (failure: IOException) {
            return mapAppFailureToTriggerSyncOutcome(classifyTransportFailure(failure))
        }
        if (prefix.startsWith("<")) {
            return TriggerSourceSyncOutcome.Failed(RemoteSyncTriggerFailureReason.SERVER_ERROR)
        }

        if (code == 202 || code == 200) {
            return TriggerSourceSyncOutcome.Accepted
        }

        val isJson = mediaType?.type == "application" &&
            (mediaType.subtype == "json" || mediaType.subtype.endsWith("+json")) &&
            (prefix.startsWith("{") || prefix.startsWith("["))

        return when (code) {
            401 -> if (isJson || prefix.isEmpty()) {
                TriggerSourceSyncOutcome.Failed(RemoteSyncTriggerFailureReason.AUTH_REQUIRED)
            } else {
                TriggerSourceSyncOutcome.Failed(RemoteSyncTriggerFailureReason.SERVER_ERROR)
            }
            403 -> if (isJson || prefix.isEmpty()) {
                TriggerSourceSyncOutcome.Failed(RemoteSyncTriggerFailureReason.PERMISSION_DENIED)
            } else {
                TriggerSourceSyncOutcome.Failed(RemoteSyncTriggerFailureReason.SERVER_ERROR)
            }
            404 -> if (isJson || prefix.isEmpty()) {
                TriggerSourceSyncOutcome.Failed(RemoteSyncTriggerFailureReason.NOT_FOUND)
            } else {
                TriggerSourceSyncOutcome.Failed(RemoteSyncTriggerFailureReason.SERVER_ERROR)
            }
            400 -> if (isJson || prefix.isEmpty()) {
                TriggerSourceSyncOutcome.Failed(RemoteSyncTriggerFailureReason.UNSUPPORTED_SOURCE)
            } else {
                TriggerSourceSyncOutcome.Failed(RemoteSyncTriggerFailureReason.SERVER_ERROR)
            }
            in 400..499 -> if (isJson || prefix.isEmpty()) {
                TriggerSourceSyncOutcome.Failed(RemoteSyncTriggerFailureReason.CLIENT_ERROR)
            } else {
                TriggerSourceSyncOutcome.Failed(RemoteSyncTriggerFailureReason.SERVER_ERROR)
            }
            else -> TriggerSourceSyncOutcome.Failed(RemoteSyncTriggerFailureReason.UNKNOWN)
        }
    }

    private fun parseRetryAfterSeconds(response: Response): Long? {
        parseRetryAfterHeader(response.header("Retry-After"))?.let { return it }
        return parseRateLimitResetHeader(response.header("RateLimit-Reset"))
    }

    private fun parseRetryAfterHeader(raw: String?): Long? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        if (text.all { it in '0'..'9' }) {
            return text.toLongOrNull()
        }
        return try {
            val retryInstant = ZonedDateTime.parse(text, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()
            val deltaSeconds = Duration.between(clock.instant(), retryInstant).seconds
            if (deltaSeconds >= 0L) deltaSeconds else null
        } catch (_: DateTimeException) {
            null
        } catch (_: ArithmeticException) {
            null
        }
    }

    private fun parseRateLimitResetHeader(raw: String?): Long? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty() || !text.all { it in '0'..'9' }) return null
        val value = text.toLongOrNull() ?: return null
        return if (value >= EPOCH_SECONDS_THRESHOLD) {
            (value - clock.instant().epochSecond).coerceAtLeast(0L)
        } else {
            value
        }
    }

    private fun mapAppFailureToTriggerSyncOutcome(failure: AppFailure): TriggerSourceSyncOutcome.Failed = when (failure) {
        AppFailure.Authentication -> TriggerSourceSyncOutcome.Failed(
            reason = RemoteSyncTriggerFailureReason.AUTH_REQUIRED,
            failure = failure,
        )
        AppFailure.CapabilityDenied -> TriggerSourceSyncOutcome.Failed(
            reason = RemoteSyncTriggerFailureReason.PERMISSION_DENIED,
            failure = failure,
        )
        AppFailure.ResourceUnconfirmed -> TriggerSourceSyncOutcome.Failed(
            reason = RemoteSyncTriggerFailureReason.NOT_FOUND,
            failure = failure,
        )
        AppFailure.Network -> TriggerSourceSyncOutcome.Failed(
            reason = RemoteSyncTriggerFailureReason.OFFLINE,
            failure = failure,
        )
        AppFailure.ServerTls,
        AppFailure.ClientTlsUncertain,
        -> TriggerSourceSyncOutcome.Failed(
            reason = RemoteSyncTriggerFailureReason.UNKNOWN,
            failure = failure,
        )
        is AppFailure.RateLimited -> {
            val seconds = failure.retryAt?.let { retryAt ->
                try {
                    Duration.between(clock.instant(), retryAt).seconds.coerceAtLeast(0L)
                } catch (_: ArithmeticException) {
                    null
                }
            }
            TriggerSourceSyncOutcome.Failed(
                reason = RemoteSyncTriggerFailureReason.RATE_LIMITED,
                retryAfterSeconds = seconds,
                failure = failure,
            )
        }
        AppFailure.Server,
        AppFailure.Gateway,
        -> TriggerSourceSyncOutcome.Failed(
            reason = RemoteSyncTriggerFailureReason.SERVER_ERROR,
            failure = failure,
        )
        else -> TriggerSourceSyncOutcome.Failed(
            reason = RemoteSyncTriggerFailureReason.UNKNOWN,
            failure = failure,
        )
    }

    private fun classifyDeleteResponse(response: Response): DeleteEmailOutcome {
        val code = response.code
        if (code == 204) return DeleteEmailOutcome.Deleted
        if (code in 300..399) return DeleteEmailOutcome.Failed(MailDeleteFailureReason.OTHER)
        if (code == 429) return DeleteEmailOutcome.Failed(MailDeleteFailureReason.RATE_LIMITED)
        if (code == 408) return DeleteEmailOutcome.Failed(MailDeleteFailureReason.NETWORK)
        if (code in 500..599) return DeleteEmailOutcome.Failed(MailDeleteFailureReason.SERVER_ERROR)

        val mediaType = response.header("Content-Type")?.toMediaTypeOrNull()
        val isHtmlContentType = mediaType?.subtype == "html" || mediaType?.subtype == "xhtml+xml"
        if (isHtmlContentType) return DeleteEmailOutcome.Failed(MailDeleteFailureReason.SERVER_ERROR)

        val prefix = try {
            if (response.body == null) {
                ""
            } else {
                response.peekBody(DELETE_ERROR_PEEK_BYTES).use { it.string() }
                    .trimStart { it.isWhitespace() || it == '\ufeff' }
            }
        } catch (failure: IOException) {
            return DeleteEmailOutcome.Failed(mapAppFailureToDeleteReason(classifyTransportFailure(failure)))
        }
        if (prefix.startsWith("<")) {
            return DeleteEmailOutcome.Failed(MailDeleteFailureReason.SERVER_ERROR)
        }

        if (code == 200 || code == 202) {
            return DeleteEmailOutcome.Deleted
        }

        val isJson = mediaType?.type == "application" &&
            (mediaType.subtype == "json" || mediaType.subtype.endsWith("+json")) &&
            (prefix.startsWith("{") || prefix.startsWith("["))

        return when (code) {
            404, 410 -> if (isJson || prefix.isEmpty()) {
                DeleteEmailOutcome.AlreadyDeleted
            } else {
                DeleteEmailOutcome.Failed(MailDeleteFailureReason.SERVER_ERROR)
            }
            401 -> if (isJson || prefix.isEmpty()) {
                DeleteEmailOutcome.Failed(MailDeleteFailureReason.AUTH_FAILED)
            } else {
                DeleteEmailOutcome.Failed(MailDeleteFailureReason.SERVER_ERROR)
            }
            400 -> if (isJson || prefix.isEmpty()) {
                DeleteEmailOutcome.Failed(
                    reason = MailDeleteFailureReason.DELETION_DISABLED_OR_BLOCKED,
                    isLikelyPerItem = hintsPerItemProtection(prefix),
                )
            } else {
                DeleteEmailOutcome.Failed(MailDeleteFailureReason.SERVER_ERROR)
            }
            403 -> if (isJson || prefix.isEmpty()) {
                DeleteEmailOutcome.Failed(
                    reason = MailDeleteFailureReason.PERMISSION_DENIED_OR_LEGAL_HOLD,
                    isLikelyPerItem = hintsPerItemProtection(prefix),
                )
            } else {
                DeleteEmailOutcome.Failed(MailDeleteFailureReason.SERVER_ERROR)
            }
            else -> DeleteEmailOutcome.Failed(MailDeleteFailureReason.OTHER)
        }
    }

    private fun hintsPerItemProtection(redactedPrefix: String): Boolean {
        if (redactedPrefix.isEmpty()) return false
        val lower = redactedPrefix.lowercase(Locale.ROOT)
        return "legal hold" in lower ||
            "legal_hold" in lower ||
            "legalhold" in lower ||
            "retention" in lower
    }

    private fun mapAppFailureToDeleteReason(failure: AppFailure): MailDeleteFailureReason = when (failure) {
        AppFailure.Authentication -> MailDeleteFailureReason.AUTH_FAILED
        AppFailure.CapabilityDenied -> MailDeleteFailureReason.PERMISSION_DENIED_OR_LEGAL_HOLD
        AppFailure.Network,
        AppFailure.ServerTls,
        AppFailure.ClientTlsUncertain,
        -> MailDeleteFailureReason.NETWORK
        is AppFailure.RateLimited -> MailDeleteFailureReason.RATE_LIMITED
        AppFailure.Server,
        AppFailure.Gateway,
        -> MailDeleteFailureReason.SERVER_ERROR
        else -> MailDeleteFailureReason.OTHER
    }

    private suspend fun <T> executeJson(
        stamp: SessionStamp,
        url: HttpUrl,
        decode: (Source, () -> Unit) -> T,
    ): T = withContext(Dispatchers.IO) {
        coroutineScope {
            currentCoroutineContext().ensureActive()
            val client = clientFor(stamp)
            val request = Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .get()
                .build()
            val call = client.newCall(request)
            // Keep call cancellation wired after response headers arrive so blocked reads abort immediately.
            val cancellation = launch(start = CoroutineStart.UNDISPATCHED) {
                suspendCancellableCoroutine<Nothing> { signal ->
                    signal.invokeOnCancellation { call.cancel() }
                }
            }
            try {
                call.awaitResponse().use { response ->
                    try {
                        currentCoroutineContext().ensureActive()
                        val httpFailure = response.httpFailure(now = clock.instant(), expectJson = true)
                        // If cancellation interrupted peekBody(), propagate CancellationException rather than Network.
                        currentCoroutineContext().ensureActive()
                        if (httpFailure != null) {
                            throw AppFailureException(httpFailure)
                        }
                        val body = response.body ?: throw AppFailureException(AppFailure.CorruptContent)
                        val context = currentCoroutineContext()
                        decode(NonClosingSource(body.source())) { context.ensureActive() }
                    } catch (error: Throwable) {
                        // Cancel before response.close() so OkHttp does not drain remaining body bytes.
                        call.cancel()
                        throw error
                    }
                }
            } catch (cancelled: CancellationException) {
                call.cancel()
                throw cancelled
            } catch (_: StaleSessionException) {
                call.cancel()
                throw StaleSessionException()
            } catch (failure: AppFailureException) {
                call.cancel()
                currentCoroutineContext().ensureActive()
                throw AppFailureException(failure.failure, failure.limitCause)
            } catch (failure: IOException) {
                call.cancel()
                currentCoroutineContext().ensureActive()
                throw AppFailureException(classifyTransportFailure(failure))
            } finally {
                cancellation.cancel()
            }
        }
    }

    private companion object {
        const val MAX_PAGE_LIMIT = 100
        const val DELETE_ERROR_PEEK_BYTES = 512L
        const val EPOCH_SECONDS_THRESHOLD = 1_000_000_000L
        val EMPTY_REQUEST_BODY = ByteArray(0).toRequestBody(null)
    }
}

internal fun validatedApiBase(stamp: SessionStamp): HttpUrl {
    val normalized = normalizeApiBase(stamp.identity.apiBase)
    require(normalized.toString() == stamp.identity.apiBase) { "API base URL must already be normalized" }
    return normalized
}

internal fun requireOpaqueSegment(segment: String) {
    // HttpUrl normalizes even percent-encoded dot segments; never allow route escape.
    require(segment.isNotBlank() && segment != "." && segment != "..") {
        "Invalid opaque identifier segment"
    }
}
