package moe.flinty.oamail.mail

import java.io.IOException
import java.time.Clock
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

interface OpenArchiverApi {
    suspend fun sources(stamp: SessionStamp): List<SourceSummary>
    suspend fun page(stamp: SessionStamp, sourceId: String, page: Int, limit: Int): ArchivePage
    suspend fun search(stamp: SessionStamp, query: SearchQuery): SearchPage
    suspend fun facets(stamp: SessionStamp, field: String, query: String): List<String>
    suspend fun deleteEmail(stamp: SessionStamp, id: String): DeleteEmailOutcome =
        DeleteEmailOutcome.Failed(MailDeleteFailureReason.OTHER)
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
