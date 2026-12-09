package moe.flinty.oamail.mail

import java.io.IOException
import java.time.Clock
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
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.Source

interface OpenArchiverApi {
    suspend fun sources(stamp: SessionStamp): List<SourceSummary>
    suspend fun page(stamp: SessionStamp, sourceId: String, page: Int, limit: Int): ArchivePage
    suspend fun search(stamp: SessionStamp, query: SearchQuery): SearchPage
    suspend fun facets(stamp: SessionStamp, field: String, query: String): List<String>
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
