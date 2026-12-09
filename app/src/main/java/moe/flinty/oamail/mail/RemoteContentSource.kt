package moe.flinty.oamail.mail

import java.io.IOException
import java.time.Clock
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import moe.flinty.oamail.cache.KIB
import moe.flinty.oamail.cache.StaleCacheGenerationException
import moe.flinty.oamail.connection.SessionNetwork
import moe.flinty.oamail.connection.StaleSessionException
import moe.flinty.oamail.connection.awaitResponse
import moe.flinty.oamail.connection.classifyTransportFailure
import moe.flinty.oamail.connection.httpFailure
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.LimitCause
import moe.flinty.oamail.core.SessionStamp
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.Buffer
import okio.Sink
import okio.Source

class RemoteContentSource(
    private val clientFor: suspend (SessionStamp) -> OkHttpClient,
    private val clock: Clock = Clock.systemUTC(),
) {
    constructor(
        sessionNetwork: SessionNetwork,
        clock: Clock = Clock.systemUTC(),
    ) : this(
        clientFor = sessionNetwork::client,
        clock = clock,
    )

    suspend fun detail(
        stamp: SessionStamp,
        id: String,
        limits: ContentLimits,
        mimeSink: Sink,
    ): DecodedDetail {
        requireOpaqueSegment(id)
        val url = validatedApiBase(stamp).newBuilder()
            .addPathSegment("archived-emails")
            .addPathSegment(id)
            .build()
        return try {
            withContext(Dispatchers.IO) {
                coroutineScope {
                    currentCoroutineContext().ensureActive()
                    val client = clientFor(stamp)
                    val call = client.newCall(
                        Request.Builder()
                            .url(url)
                            .header("Accept", "application/json")
                            .get()
                            .build(),
                    )
                    val cancellation = launch(start = CoroutineStart.UNDISPATCHED) {
                        suspendCancellableCoroutine<Nothing> { signal ->
                            signal.invokeOnCancellation { call.cancel() }
                        }
                    }
                    try {
                        call.awaitResponse().use { response ->
                            try {
                                currentCoroutineContext().ensureActive()
                                val failure = response.httpFailure(now = clock.instant(), expectJson = true)
                                currentCoroutineContext().ensureActive()
                                if (failure != null) {
                                    throw AppFailureException(
                                        failure = failure,
                                        limitCause = if (failure == AppFailure.Limit) LimitCause.CONTENT_SIZE else LimitCause.UNSPECIFIED,
                                    )
                                }
                                val body = response.body ?: throw AppFailureException(AppFailure.CorruptContent)
                                val context = currentCoroutineContext()
                                val decoded = DetailStreamDecoder(stamp.identity).decode(
                                    input = NonClosingSource(body.source()),
                                    mimeSink = mimeSink,
                                    limits = limits,
                                    checkActive = { context.ensureActive() },
                                    wrapTransportIo = true,
                                )
                                if (decoded.summary.key.id != id) {
                                    throw AppFailureException(AppFailure.CorruptContent)
                                }
                                decoded
                            } catch (error: Throwable) {
                                // Cancel before response.close() so OkHttp does not drain remaining bytes.
                                call.cancel()
                                throw error
                            }
                        }
                    } catch (error: Throwable) {
                        call.cancel()
                        throw error
                    } finally {
                        cancellation.cancel()
                    }
                }
            }
        } catch (error: Throwable) {
            runCatching { mimeSink.close() }
            throw translateFailure(error)
        }
    }

    /**
     * Streams a storage object identified by the server-issued opaque [storagePath] into [sink].
     *
     * Passing `maxBytes = null` is ONLY permitted for direct user SAF export (Stage 04) and MUST
     * NEVER be used for managed cache writes.
     */
    suspend fun storage(
        stamp: SessionStamp,
        storagePath: String,
        sink: Sink,
        maxBytes: Long?,
    ): Long {
        require(storagePath.isNotBlank()) { "Storage path must not be blank" }
        require(maxBytes == null || maxBytes >= 0L) { "maxBytes must be non-negative" }
        val url = validatedApiBase(stamp).newBuilder()
            .addPathSegment("storage")
            .addPathSegment("download")
            .addQueryParameter("path", storagePath)
            .build()
        return try {
            withContext(Dispatchers.IO) {
                coroutineScope {
                    currentCoroutineContext().ensureActive()
                    val client = clientFor(stamp)
                    val call = client.newCall(
                        Request.Builder()
                            .url(url)
                            .get()
                            .build(),
                    )
                    val cancellation = launch(start = CoroutineStart.UNDISPATCHED) {
                        suspendCancellableCoroutine<Nothing> { signal ->
                            signal.invokeOnCancellation { call.cancel() }
                        }
                    }
                    try {
                        call.awaitResponse().use { response ->
                            try {
                                currentCoroutineContext().ensureActive()
                                val failure = storageHttpFailure(response, clock.instant())
                                currentCoroutineContext().ensureActive()
                                if (failure != null) {
                                    throw AppFailureException(
                                        failure = failure,
                                        limitCause = if (failure == AppFailure.Limit) LimitCause.CONTENT_SIZE else LimitCause.UNSPECIFIED,
                                    )
                                }
                                val body = response.body ?: throw AppFailureException(AppFailure.CorruptContent)
                                val context = currentCoroutineContext()
                                val checkActive: () -> Unit = { context.ensureActive() }
                                val readSource: Source = if (maxBytes != null) {
                                    BoundedSource(
                                        delegate = body.source(),
                                        maxBytes = maxBytes,
                                        checkActive = checkActive,
                                        wrapTransportIo = true,
                                    )
                                } else {
                                    body.source()
                                }
                                val buffer = Buffer()
                                var totalBytes = 0L
                                while (true) {
                                    checkActive()
                                    val count = try {
                                        readSource.read(buffer, STORAGE_CHUNK_BYTES)
                                    } catch (error: AppFailureException) {
                                        throw error
                                    } catch (error: StaleSessionException) {
                                        throw error
                                    } catch (error: StaleCacheGenerationException) {
                                        throw error
                                    } catch (error: IOException) {
                                        checkActive()
                                        throw AppFailureException(classifyTransportFailure(error))
                                    }
                                    checkActive()
                                    if (count == -1L) break
                                    totalBytes = Math.addExact(totalBytes, count)
                                    try {
                                        sink.write(buffer, count)
                                    } catch (error: Throwable) {
                                        buffer.clear()
                                        throw mapSinkFailure(error)
                                    }
                                }
                                try {
                                    sink.flush()
                                } catch (error: Throwable) {
                                    throw mapSinkFailure(error)
                                }
                                totalBytes
                            } catch (error: Throwable) {
                                // Cancel before response.close() so OkHttp does not drain remaining bytes.
                                call.cancel()
                                throw error
                            }
                        }
                    } catch (error: Throwable) {
                        call.cancel()
                        throw error
                    } finally {
                        cancellation.cancel()
                    }
                }
            }
        } catch (error: Throwable) {
            runCatching { sink.close() }
            throw translateFailure(error)
        }
    }

    private fun storageHttpFailure(response: Response, now: Instant): AppFailure? {
        if (response.isSuccessful) return null
        if (response.code == 404 || response.code == 410) {
            val prefix = try {
                if (response.body == null) {
                    ""
                } else {
                    response.peekBody(512).use { it.string() }
                        .trimStart { it.isWhitespace() || it == '\ufeff' }
                }
            } catch (failure: IOException) {
                return classifyTransportFailure(failure)
            }
            // OpenArchiver storage.controller.ts returns plain localized text via Express res.send(string),
            // which sets Content-Type: text/html without HTML markup; actual HTML gateway pages start with '<'.
            return if (prefix.startsWith("<")) AppFailure.Gateway else AppFailure.ResourceUnconfirmed
        }
        return response.httpFailure(now = now, expectJson = false)
    }

    private suspend fun translateFailure(error: Throwable): Throwable = when (error) {
        is CancellationException -> error
        is StaleSessionException -> StaleSessionException()
        is StaleCacheGenerationException -> StaleCacheGenerationException()
        is InvalidBufferException -> {
            currentCoroutineContext().ensureActive()
            AppFailureException(AppFailure.CorruptContent)
        }
        is AppFailureException -> {
            currentCoroutineContext().ensureActive()
            AppFailureException(error.failure, error.limitCause)
        }
        is IOException -> {
            currentCoroutineContext().ensureActive()
            AppFailureException(classifyTransportFailure(error))
        }
        else -> error
    }

    private companion object {
        const val STORAGE_CHUNK_BYTES = 64L * KIB
    }
}
