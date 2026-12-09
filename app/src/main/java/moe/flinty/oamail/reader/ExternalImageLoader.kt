package moe.flinty.oamail.reader

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import moe.flinty.oamail.cache.MIB
import moe.flinty.oamail.core.FetchPriority
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.core.SessionStamp
import moe.flinty.oamail.mail.DownloadCoordinator
import moe.flinty.oamail.mail.DownloadKey
import moe.flinty.oamail.state.normalizeSenderAddress
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.Buffer

enum class ImageBlockReason {
    NOT_CONSENTED,
    SESSION_INACTIVE,
    INSECURE_SCHEME,
    INVALID_URL,
    PRIVATE_NETWORK,
    TOO_MANY_REDIRECTS,
    HTTP_ERROR,
    NETWORK_ERROR,
    SIZE_LIMIT,
    SESSION_DOWNLOAD_LIMIT,
    UNSUPPORTED_FORMAT,
    DIMENSION_LIMIT,
    DECODED_MEMORY_LIMIT,
    REVOKED_OR_CANCELLED,
}

sealed interface ImageResult {
    data class Loaded(
        val bytes: ByteArray,
        val mimeType: String,
        val width: Int,
        val height: Int,
    ) : ImageResult {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Loaded) return false
            return mimeType == other.mimeType &&
                width == other.width &&
                height == other.height &&
                bytes.contentEquals(other.bytes)
        }

        override fun hashCode(): Int {
            var result = bytes.contentHashCode()
            result = 31 * result + mimeType.hashCode()
            result = 31 * result + width
            result = 31 * result + height
            return result
        }
    }

    data class Blocked(val reason: ImageBlockReason) : ImageResult
}

internal class PrivateAddressBlockedException : UnknownHostException("Blocked non-public address")

/**
 * Anonymous, credential-free, private-network-blocking loader for consented external HTTPS images.
 *
 * Security boundaries:
 * - Independent [OkHttpClient] builder — NEVER clones or shares connection pools with API clients.
 * - Zero `X-API-Key`, `Authorization`, `Cookie`, `Referer`, or mTLS client certificates (even if the
 *   image URL points at the OpenArchiver origin).
 * - Automatic redirects and system proxy disabled; manual redirect loop enforces HTTPS-only,
 *   zero URL credentials, max 5 hops, and public-only DNS on every hop.
 * - Validated raster bytes stay strictly in session RAM (never persisted to cache DB, temp files,
 *   or WebView disk cache).
 */
class ExternalImageLoader internal constructor(
    private val policy: ExternalImagePolicy,
    private val downloadCoordinator: DownloadCoordinator,
    private val stampProvider: () -> SessionStamp,
    dns: Dns,
    sslSocketFactory: SSLSocketFactory? = null,
    trustManager: X509TrustManager? = null,
    private val maxImageEncodedBytes: Long = DEFAULT_MAX_IMAGE_ENCODED_BYTES,
    private val maxSessionDownloadBytes: Long = DEFAULT_MAX_SESSION_DOWNLOAD_BYTES,
    private val maxImagePixels: Long = DEFAULT_MAX_IMAGE_PIXELS,
    private val maxConcurrentDecodedBytes: Long = DEFAULT_MAX_CONCURRENT_DECODED_BYTES,
    private val animatedWebpFirstFrameTranscoder: ((ByteArray) -> ByteArray?)? = null,
) : Closeable {
    constructor(
        policy: ExternalImagePolicy,
        downloadCoordinator: DownloadCoordinator,
        stampProvider: () -> SessionStamp,
        isVpnActive: () -> Boolean = { false },
    ) : this(
        policy = policy,
        downloadCoordinator = downloadCoordinator,
        stampProvider = stampProvider,
        dns = PublicOnlyDns(Dns.SYSTEM, isVpnActive = isVpnActive),
        sslSocketFactory = null,
        trustManager = null,
    )

    init {
        require(maxImageEncodedBytes > 0L) { "maxImageEncodedBytes must be positive" }
        require(maxSessionDownloadBytes > 0L) { "maxSessionDownloadBytes must be positive" }
        require(maxImagePixels > 0L) { "maxImagePixels must be positive" }
        require(maxConcurrentDecodedBytes > 0L) { "maxConcurrentDecodedBytes must be positive" }
    }

    private val client: OkHttpClient = OkHttpClient.Builder()
        .cookieJar(CookieJar.NO_COOKIES)
        .authenticator(Authenticator.NONE)
        .proxyAuthenticator(Authenticator.NONE)
        .cache(null)
        .followRedirects(false)
        .followSslRedirects(false)
        .proxy(Proxy.NO_PROXY)
        .connectionPool(ConnectionPool(4, 30, TimeUnit.SECONDS))
        .dns(dns)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .apply {
            if (sslSocketFactory != null && trustManager != null) {
                sslSocketFactory(sslSocketFactory, trustManager)
            }
        }
        .build()

    private class CachedEntry(
        val result: ImageResult.Loaded,
        val decodedBytes: Long,
    )

    private class SessionState(
        val session: BodySession,
        val uniqueSender: String?,
        @Volatile var visible: Boolean,
    ) {
        val lock = Any()
        @Volatile var closed: Boolean = false
        var revocationGeneration: Long = 0L
        var downloadedBytes: Long = 0L
        var decodedBytes: Long = 0L
        val cachedImages = HashMap<String, CachedEntry>()
        val activeCalls: MutableSet<Call> = Collections.newSetFromMap(ConcurrentHashMap<Call, Boolean>())
        val activeJobs: MutableSet<Job> = Collections.newSetFromMap(ConcurrentHashMap<Job, Boolean>())
    }

    private val sessions = ConcurrentHashMap<String, SessionState>()
    private val closedSessionIds: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val loaderClosed = AtomicBoolean(false)
    private val policySubscription: Closeable = policy.addRevocationListener { revokedSender ->
        cancelSender(revokedSender)
    }

    fun attachSession(
        session: BodySession,
        uniqueSender: String?,
        visible: Boolean = true,
    ) {
        val normalizedSender = uniqueSender?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
            runCatching { normalizeSenderAddress(raw) }.getOrNull()
        }
        val state = SessionState(
            session = session,
            uniqueSender = normalizedSender,
            visible = visible,
        )
        sessions[session.id] = state
        session.resources.setExternalImageHandler { _, imageId, url ->
            handleRouterIntercept(session, state, imageId, url)
        }
    }

    fun setSessionVisible(sessionId: String, visible: Boolean) {
        val state = sessions[sessionId] ?: return
        val callsToCancel: List<Call>
        val jobsToCancel: List<Job>
        synchronized(state.lock) {
            state.visible = visible
            if (!visible) {
                callsToCancel = state.activeCalls.toList()
                jobsToCancel = state.activeJobs.toList()
            } else {
                callsToCancel = emptyList()
                jobsToCancel = emptyList()
            }
        }
        callsToCancel.forEach { runCatching { it.cancel() } }
        jobsToCancel.forEach { it.cancel() }
    }

    suspend fun load(
        session: BodySession,
        imageId: String,
        url: HttpUrl,
    ): ImageResult {
        if (loaderClosed.get() || session.isClosed || session.id in closedSessionIds) {
            return ImageResult.Blocked(ImageBlockReason.SESSION_INACTIVE)
        }
        val state = sessions[session.id] ?: sessions.computeIfAbsent(session.id) {
            SessionState(session = session, uniqueSender = null, visible = true)
        }

        val loadJob = Job(currentCoroutineContext()[Job])
        val startRevocationGen: Long
        synchronized(state.lock) {
            if (state.closed || session.isClosed || !state.visible || session.id in closedSessionIds) {
                loadJob.complete()
                return ImageResult.Blocked(ImageBlockReason.SESSION_INACTIVE)
            }
            if (!policy.isAllowed(session.id, state.uniqueSender)) {
                loadJob.complete()
                return ImageResult.Blocked(ImageBlockReason.NOT_CONSENTED)
            }
            state.cachedImages[imageId]?.let { cached ->
                loadJob.complete()
                return cached.result
            }
            startRevocationGen = state.revocationGeneration
            state.activeJobs.add(loadJob)
        }

        return try {
            withContext(loadJob) {
                val initialUrlFailure = validateHopUrl(url)
                if (initialUrlFailure != null) {
                    return@withContext ImageResult.Blocked(initialUrlFailure)
                }

                val stamp = runCatching { stampProvider() }.getOrNull()
                    ?: return@withContext ImageResult.Blocked(ImageBlockReason.SESSION_INACTIVE)

                downloadCoordinator.run(
                    key = DownloadKey(stamp, "image:${session.id}:$imageId"),
                    priority = FetchPriority.FOREGROUND,
                ) {
                    val runnerJob = currentCoroutineContext()[Job]
                    val canProceed = synchronized(state.lock) {
                        val active = !loaderClosed.get() &&
                            !state.closed &&
                            !session.isClosed &&
                            state.visible &&
                            session.id !in closedSessionIds &&
                            state.revocationGeneration == startRevocationGen &&
                            policy.isAllowed(session.id, state.uniqueSender)
                        if (active && runnerJob != null) {
                            state.activeJobs.add(runnerJob)
                        }
                        active
                    }
                    if (!canProceed) {
                        return@run ImageResult.Blocked(ImageBlockReason.REVOKED_OR_CANCELLED)
                    }
                    try {
                        loadUnderCoordinator(state, imageId, url, startRevocationGen)
                    } finally {
                        if (runnerJob != null) {
                            state.activeJobs.remove(runnerJob)
                        }
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            // Re-throw only when the caller's own coroutine was cancelled; revocation/hide returns Blocked.
            currentCoroutineContext().ensureActive()
            ImageResult.Blocked(ImageBlockReason.REVOKED_OR_CANCELLED)
        } finally {
            state.activeJobs.remove(loadJob)
            loadJob.complete()
        }
    }

    fun cancelSender(sender: String) {
        val normalized = runCatching { normalizeSenderAddress(sender.trim()) }.getOrNull() ?: return
        for (state in sessions.values) {
            if (state.uniqueSender == normalized) {
                val calls: List<Call>
                val jobs: List<Job>
                synchronized(state.lock) {
                    state.revocationGeneration++
                    state.cachedImages.clear()
                    state.decodedBytes = 0L
                    policy.close(state.session.id)
                    calls = state.activeCalls.toList()
                    jobs = state.activeJobs.toList()
                }
                calls.forEach { runCatching { it.cancel() } }
                jobs.forEach { it.cancel() }
            }
        }
    }

    fun closeSession(session: BodySession) {
        closedSessionIds.add(session.id)
        val state = sessions.remove(session.id)
        policy.close(session.id)
        session.resources.setExternalImageHandler(null)
        if (state != null) {
            val calls: List<Call>
            val jobs: List<Job>
            synchronized(state.lock) {
                state.closed = true
                state.visible = false
                state.revocationGeneration++
                state.cachedImages.clear()
                state.decodedBytes = 0L
                calls = state.activeCalls.toList()
                jobs = state.activeJobs.toList()
            }
            calls.forEach { runCatching { it.cancel() } }
            jobs.forEach { it.cancel() }
        }
    }

    fun closeIdentitySessions(identity: IdentityKey) {
        val matching = sessions.values.filter { it.session.key.identity == identity }
        matching.forEach { state -> closeSession(state.session) }
    }

    fun closeMailSessions(key: MailKey) {
        val matching = sessions.values.filter { it.session.key == key }
        matching.forEach { state -> closeSession(state.session) }
    }

    fun closeAllSessions() {
        val snapshot = sessions.values.toList()
        snapshot.forEach { state -> closeSession(state.session) }
        client.connectionPool.evictAll()
    }

    override fun close() {
        if (!loaderClosed.compareAndSet(false, true)) return
        policySubscription.close()
        val snapshot = sessions.values.toList()
        snapshot.forEach { state -> closeSession(state.session) }
        closedSessionIds.clear()
        client.dispatcher.cancelAll()
        client.connectionPool.evictAll()
    }

    private fun handleRouterIntercept(
        session: BodySession,
        state: SessionState,
        imageId: String,
        url: HttpUrl,
    ): ResolvedBodyResource? {
        if (loaderClosed.get() || state.closed || session.isClosed || !state.visible) return null
        if (!policy.isAllowed(session.id, state.uniqueSender)) return null

        synchronized(state.lock) {
            if (state.closed || session.isClosed || !state.visible) return null
            if (!policy.isAllowed(session.id, state.uniqueSender)) return null
            state.cachedImages[imageId]?.let { cached ->
                return ResolvedBodyResource(
                    mimeType = cached.result.mimeType,
                    encoding = null,
                    stream = ByteArrayInputStream(cached.result.bytes),
                )
            }
        }

        val outcome = try {
            runBlocking(Dispatchers.IO) {
                load(session, imageId, url)
            }
        } catch (_: Throwable) {
            return null
        }

        if (outcome !is ImageResult.Loaded) {
            if (outcome is ImageResult.Blocked) {
                logBlockedReason(outcome.reason)
            }
            return null
        }
        synchronized(state.lock) {
            if (state.closed || session.isClosed || !state.visible) return null
            if (!policy.isAllowed(session.id, state.uniqueSender)) return null
        }
        return ResolvedBodyResource(
            mimeType = outcome.mimeType,
            encoding = null,
            stream = ByteArrayInputStream(outcome.bytes),
        )
    }

    private suspend fun loadUnderCoordinator(
        state: SessionState,
        imageId: String,
        initialUrl: HttpUrl,
        startRevocationGen: Long,
    ): ImageResult = withContext(Dispatchers.IO) {
        if (!isStillConsentedAndActive(state, startRevocationGen)) {
            return@withContext ImageResult.Blocked(ImageBlockReason.REVOKED_OR_CANCELLED)
        }
        synchronized(state.lock) {
            state.cachedImages[imageId]?.let { return@withContext it.result }
        }

        var currentUrl = initialUrl
        var redirects = 0

        while (true) {
            currentCoroutineContext().ensureActive()
            if (!isStillConsentedAndActive(state, startRevocationGen)) {
                return@withContext ImageResult.Blocked(ImageBlockReason.REVOKED_OR_CANCELLED)
            }
            val urlBlock = validateHopUrl(currentUrl)
            if (urlBlock != null) {
                return@withContext ImageResult.Blocked(urlBlock)
            }

            val request = Request.Builder()
                .url(currentUrl)
                .header("Accept", ACCEPT_RASTER_HEADER)
                .header("Cache-Control", "no-store")
                .get()
                .build()

            val call = client.newCall(request)
            val callRegistered = synchronized(state.lock) {
                val active = !loaderClosed.get() &&
                    !state.closed &&
                    !state.session.isClosed &&
                    state.visible &&
                    state.session.id !in closedSessionIds &&
                    state.revocationGeneration == startRevocationGen &&
                    policy.isAllowed(state.session.id, state.uniqueSender)
                if (active) {
                    state.activeCalls.add(call)
                }
                active
            }
            if (!callRegistered) {
                return@withContext ImageResult.Blocked(ImageBlockReason.REVOKED_OR_CANCELLED)
            }
            val responseResult: Pair<HttpUrl?, ImageResult?> = try {
                coroutineScope {
                    val cancelWatcher = launch(start = CoroutineStart.UNDISPATCHED) {
                        suspendCancellableCoroutine<Nothing> { cont ->
                            cont.invokeOnCancellation { call.cancel() }
                        }
                    }
                    try {
                        call.awaitAnonymousResponse().use { response ->
                            if (!isStillConsentedAndActive(state, startRevocationGen)) {
                                call.cancel()
                                return@use null to ImageResult.Blocked(ImageBlockReason.REVOKED_OR_CANCELLED)
                            }
                            if (response.code in REDIRECT_STATUS_CODES) {
                                val location = response.header("Location")?.trim()
                                    ?: return@use null to ImageResult.Blocked(ImageBlockReason.INVALID_URL)
                                redirects++
                                if (redirects > MAX_REDIRECTS) {
                                    return@use null to ImageResult.Blocked(ImageBlockReason.TOO_MANY_REDIRECTS)
                                }
                                val nextUrl = currentUrl.resolve(location)
                                    ?: return@use null to ImageResult.Blocked(ImageBlockReason.INVALID_URL)
                                return@use nextUrl to null
                            }

                            if (response.code != 200) {
                                return@use null to ImageResult.Blocked(ImageBlockReason.HTTP_ERROR)
                            }

                            val declaredMime = parseSafeDeclaredImageMime(response.header("Content-Type"))
                                ?: run {
                                    call.cancel()
                                    return@use null to ImageResult.Blocked(ImageBlockReason.UNSUPPORTED_FORMAT)
                                }

                            val body = response.body
                                ?: return@use null to ImageResult.Blocked(ImageBlockReason.UNSUPPORTED_FORMAT)
                            val contentLength = body.contentLength()
                            if (contentLength > maxImageEncodedBytes) {
                                call.cancel()
                                return@use null to ImageResult.Blocked(ImageBlockReason.SIZE_LIMIT)
                            }
                            if (contentLength > 0L) {
                                val remainingSession = synchronized(state.lock) {
                                    maxSessionDownloadBytes - state.downloadedBytes
                                }
                                if (contentLength > remainingSession) {
                                    call.cancel()
                                    return@use null to ImageResult.Blocked(ImageBlockReason.SESSION_DOWNLOAD_LIMIT)
                                }
                            }

                            val downloaded = readBoundedImageBytes(
                                source = body.source(),
                                state = state,
                                startRevocationGen = startRevocationGen,
                                onAbort = { call.cancel() },
                            )
                            val rawBytes = when (downloaded) {
                                is DownloadOutcome.Bytes -> downloaded.data
                                is DownloadOutcome.Blocked -> {
                                    call.cancel()
                                    return@use null to ImageResult.Blocked(downloaded.reason)
                                }
                            }

                            val inspected = RasterImageInspector.inspect(rawBytes, declaredMime)
                                ?: return@use null to ImageResult.Blocked(ImageBlockReason.UNSUPPORTED_FORMAT)

                            val pixels = try {
                                Math.multiplyExact(inspected.width.toLong(), inspected.height.toLong())
                            } catch (_: ArithmeticException) {
                                return@use null to ImageResult.Blocked(ImageBlockReason.DIMENSION_LIMIT)
                            }
                            if (pixels > maxImagePixels) {
                                return@use null to ImageResult.Blocked(ImageBlockReason.DIMENSION_LIMIT)
                            }

                            val decodedBytes = try {
                                Math.multiplyExact(pixels, BYTES_PER_ARGB_PIXEL)
                            } catch (_: ArithmeticException) {
                                return@use null to ImageResult.Blocked(ImageBlockReason.DECODED_MEMORY_LIMIT)
                            }
                            if (decodedBytes > maxConcurrentDecodedBytes) {
                                return@use null to ImageResult.Blocked(ImageBlockReason.DECODED_MEMORY_LIMIT)
                            }

                            // Reserve decoded-bitmap memory BEFORE any frame decode / transcoding allocation.
                            var reservedDecodedBytes = false
                            synchronized(state.lock) {
                                if (state.closed ||
                                    state.session.isClosed ||
                                    !state.visible ||
                                    state.session.id in closedSessionIds ||
                                    state.revocationGeneration != startRevocationGen ||
                                    !policy.isAllowed(state.session.id, state.uniqueSender)
                                ) {
                                    return@use null to ImageResult.Blocked(ImageBlockReason.REVOKED_OR_CANCELLED)
                                }
                                state.cachedImages[imageId]?.let { existing ->
                                    return@use null to existing.result
                                }
                                if (decodedBytes > maxConcurrentDecodedBytes - state.decodedBytes) {
                                    return@use null to ImageResult.Blocked(ImageBlockReason.DECODED_MEMORY_LIMIT)
                                }
                                state.decodedBytes += decodedBytes
                                reservedDecodedBytes = true
                            }

                            try {
                                val (finalBytes, finalMime) = normalizeStaticFirstFrame(rawBytes, inspected)
                                    ?: return@use null to ImageResult.Blocked(ImageBlockReason.UNSUPPORTED_FORMAT)
                                if (finalBytes.size.toLong() > maxImageEncodedBytes) {
                                    return@use null to ImageResult.Blocked(ImageBlockReason.SIZE_LIMIT)
                                }

                                val loaded = ImageResult.Loaded(
                                    bytes = finalBytes,
                                    mimeType = finalMime,
                                    width = inspected.width,
                                    height = inspected.height,
                                )

                                synchronized(state.lock) {
                                    if (state.closed ||
                                        state.session.isClosed ||
                                        !state.visible ||
                                        state.session.id in closedSessionIds ||
                                        state.revocationGeneration != startRevocationGen ||
                                        !policy.isAllowed(state.session.id, state.uniqueSender)
                                    ) {
                                        return@use null to ImageResult.Blocked(ImageBlockReason.REVOKED_OR_CANCELLED)
                                    }
                                    state.cachedImages[imageId]?.let { existing ->
                                        return@use null to existing.result
                                    }
                                    // Transfer ownership of the decodedBytes reservation to cachedImages.
                                    state.cachedImages[imageId] = CachedEntry(loaded, decodedBytes)
                                    reservedDecodedBytes = false
                                }
                                null to loaded
                            } finally {
                                if (reservedDecodedBytes) {
                                    synchronized(state.lock) {
                                        if (state.revocationGeneration == startRevocationGen) {
                                            state.decodedBytes = maxOf(0L, state.decodedBytes - decodedBytes)
                                        }
                                    }
                                }
                            }
                        }
                    } finally {
                        cancelWatcher.cancel()
                    }
                }
            } catch (error: Throwable) {
                call.cancel()
                val mapped = when {
                    error is CancellationException -> ImageBlockReason.REVOKED_OR_CANCELLED
                    hasCause<PrivateAddressBlockedException>(error) -> ImageBlockReason.PRIVATE_NETWORK
                    !isStillConsentedAndActive(state, startRevocationGen) -> ImageBlockReason.REVOKED_OR_CANCELLED
                    else -> ImageBlockReason.NETWORK_ERROR
                }
                null to ImageResult.Blocked(mapped)
            } finally {
                state.activeCalls.remove(call)
            }

            val (nextHop, terminalResult) = responseResult
            if (terminalResult != null) {
                return@withContext terminalResult
            }
            currentUrl = nextHop ?: return@withContext ImageResult.Blocked(ImageBlockReason.INVALID_URL)
        }
        @Suppress("UNREACHABLE_CODE")
        ImageResult.Blocked(ImageBlockReason.NETWORK_ERROR)
    }

    private sealed interface DownloadOutcome {
        data class Bytes(val data: ByteArray) : DownloadOutcome
        data class Blocked(val reason: ImageBlockReason) : DownloadOutcome
    }

    private suspend fun readBoundedImageBytes(
        source: okio.BufferedSource,
        state: SessionState,
        startRevocationGen: Long,
        onAbort: () -> Unit,
    ): DownloadOutcome {
        val out = ByteArrayOutputStream()
        val chunk = Buffer()
        val scratch = ByteArray(STREAM_CHUNK_BYTES)
        var imageTotal = 0L

        while (true) {
            currentCoroutineContext().ensureActive()
            if (!isStillConsentedAndActive(state, startRevocationGen)) {
                onAbort()
                return DownloadOutcome.Blocked(ImageBlockReason.REVOKED_OR_CANCELLED)
            }
            val readCount = source.read(chunk, STREAM_CHUNK_BYTES.toLong())
            if (readCount == -1L) break
            if (readCount == 0L) continue

            if (readCount > maxImageEncodedBytes - imageTotal) {
                chunk.clear()
                onAbort()
                return DownloadOutcome.Blocked(ImageBlockReason.SIZE_LIMIT)
            }

            val sessionAllowed = synchronized(state.lock) {
                if (state.closed ||
                    state.session.isClosed ||
                    !state.visible ||
                    state.revocationGeneration != startRevocationGen ||
                    !policy.isAllowed(state.session.id, state.uniqueSender)
                ) {
                    null
                } else if (readCount > maxSessionDownloadBytes - state.downloadedBytes) {
                    false
                } else {
                    state.downloadedBytes += readCount
                    true
                }
            }
            when (sessionAllowed) {
                null -> {
                    chunk.clear()
                    onAbort()
                    return DownloadOutcome.Blocked(ImageBlockReason.REVOKED_OR_CANCELLED)
                }
                false -> {
                    chunk.clear()
                    onAbort()
                    return DownloadOutcome.Blocked(ImageBlockReason.SESSION_DOWNLOAD_LIMIT)
                }
                true -> {
                    imageTotal += readCount
                    var remaining = readCount.toInt()
                    while (remaining > 0) {
                        val copied = chunk.read(scratch, 0, minOf(remaining, scratch.size))
                        if (copied == -1) break
                        out.write(scratch, 0, copied)
                        remaining -= copied
                    }
                }
            }
        }
        return DownloadOutcome.Bytes(out.toByteArray())
    }

    private fun normalizeStaticFirstFrame(
        rawBytes: ByteArray,
        inspected: RasterImageInfo,
    ): Pair<ByteArray, String>? {
        if (!inspected.animated) {
            return rawBytes to inspected.canonicalMimeType
        }
        return when (inspected.canonicalMimeType) {
            "image/gif" -> {
                val staticGif = RasterImageInspector.extractFirstFrameGif(rawBytes) ?: return null
                staticGif to "image/gif"
            }
            "image/png" -> {
                val staticPng = RasterImageInspector.stripApngAnimationChunks(rawBytes) ?: return null
                staticPng to "image/png"
            }
            "image/webp" -> {
                val staticPng = if (animatedWebpFirstFrameTranscoder != null) {
                    animatedWebpFirstFrameTranscoder.invoke(rawBytes)
                } else {
                    transcodeAnimatedWebpFirstFrameToPng(
                        rawBytes = rawBytes,
                        maxPixels = maxImagePixels,
                        maxDecodedBytes = maxConcurrentDecodedBytes,
                    )
                } ?: return null
                staticPng to "image/png"
            }
            else -> rawBytes to inspected.canonicalMimeType
        }
    }

    private fun isStillConsentedAndActive(state: SessionState, expectedGen: Long): Boolean {
        if (loaderClosed.get() || state.closed || state.session.isClosed || !state.visible) return false
        synchronized(state.lock) {
            if (state.revocationGeneration != expectedGen) return false
        }
        return policy.isAllowed(state.session.id, state.uniqueSender)
    }

    private fun validateHopUrl(url: HttpUrl): ImageBlockReason? {
        if (url.scheme != "https") return ImageBlockReason.INSECURE_SCHEME
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) return ImageBlockReason.INVALID_URL
        if (!PublicAddressPolicy.isAllowedHostname(url.host)) return ImageBlockReason.PRIVATE_NETWORK
        return null
    }

    private fun parseSafeDeclaredImageMime(rawContentType: String?): String? {
        if (rawContentType.isNullOrBlank()) return null
        val base = rawContentType.substringBefore(';').trim().lowercase(Locale.ROOT)
        return when (base) {
            "image/png" -> "image/png"
            "image/jpeg", "image/jpg" -> "image/jpeg"
            "image/gif" -> "image/gif"
            "image/webp" -> "image/webp"
            "image/bmp", "image/x-ms-bmp" -> "image/bmp"
            else -> null
        }
    }

    private inline fun <reified T : Throwable> hasCause(error: Throwable): Boolean {
        var current: Throwable? = error
        var depth = 0
        while (current != null && depth < 16) {
            if (current is T) return true
            current = current.cause
            depth++
        }
        return false
    }

    /**
     * Public-only OkHttp [Dns] wrapper: resolves once via [delegate], validates EVERY returned
     * [InetAddress] against [PublicAddressPolicy.isAllowedDnsResolution], rejects the entire result
     * if any single address is forbidden, and hands the exact validated list directly to OkHttp
     * (no second lookup).
     */
    class PublicOnlyDns(
        private val delegate: Dns = Dns.SYSTEM,
        private val isVpnActive: () -> Boolean = { false },
    ) : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            if (!PublicAddressPolicy.isAllowedHostname(hostname)) {
                throw PrivateAddressBlockedException()
            }
            val resolved = delegate.lookup(hostname)
            if (resolved.isEmpty()) {
                throw UnknownHostException("Empty DNS lookup")
            }
            val vpnActive = runCatching { isVpnActive() }.getOrDefault(false)
            for (addr in resolved) {
                if (!PublicAddressPolicy.isAllowedDnsResolution(addr, vpnActive = vpnActive)) {
                    throw PrivateAddressBlockedException()
                }
            }
            return resolved
        }
    }

    private fun logBlockedReason(reason: ImageBlockReason) {
        if (reason == ImageBlockReason.NOT_CONSENTED ||
            reason == ImageBlockReason.SESSION_INACTIVE ||
            reason == ImageBlockReason.REVOKED_OR_CANCELLED
        ) {
            return
        }
        // Strictly redacted diagnostic category (zero URL, host, query, sender, or body data).
        runCatching { Log.w(LOG_TAG, "Blocked external image: reason=${reason.name}") }
    }

    override fun toString(): String = "ExternalImageLoader(redacted)"

    companion object {
        private const val LOG_TAG: String = "OAMail.ImageLoader"
        const val DEFAULT_MAX_IMAGE_ENCODED_BYTES: Long = 8L * MIB
        const val DEFAULT_MAX_SESSION_DOWNLOAD_BYTES: Long = 32L * MIB
        const val DEFAULT_MAX_IMAGE_PIXELS: Long = 16_000_000L
        const val DEFAULT_MAX_CONCURRENT_DECODED_BYTES: Long = 32L * MIB
        const val MAX_REDIRECTS: Int = 5

        private const val BYTES_PER_ARGB_PIXEL: Long = 4L
        private const val STREAM_CHUNK_BYTES: Int = 8_192
        private const val ACCEPT_RASTER_HEADER: String =
            "image/png,image/jpeg,image/gif,image/webp,image/bmp"
        private val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)

        private suspend fun Call.awaitAnonymousResponse(): Response =
            suspendCancellableCoroutine { continuation ->
                continuation.invokeOnCancellation { cancel() }
                enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (continuation.isActive) {
                            continuation.resumeWith(Result.failure(e))
                        }
                    }

                    override fun onResponse(call: Call, response: Response) {
                        continuation.resume(response) { _, undelivered, _ ->
                            undelivered.close()
                        }
                    }
                })
            }

        private fun transcodeAnimatedWebpFirstFrameToPng(
            rawBytes: ByteArray,
            maxPixels: Long,
            maxDecodedBytes: Long,
        ): ByteArray? = runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, bounds)
            val w = bounds.outWidth
            val h = bounds.outHeight
            if (w <= 0 || h <= 0) return null
            val pixels = try {
                Math.multiplyExact(w.toLong(), h.toLong())
            } catch (_: ArithmeticException) {
                return null
            }
            if (pixels > maxPixels) return null
            val projectedBytes = try {
                Math.multiplyExact(pixels, BYTES_PER_ARGB_PIXEL)
            } catch (_: ArithmeticException) {
                return null
            }
            if (projectedBytes > maxDecodedBytes) return null

            val decodeOptions = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inMutable = false
            }
            val bitmap = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, decodeOptions) ?: return null
            try {
                if (bitmap.byteCount.toLong() > maxDecodedBytes) return null
                val out = ByteArrayOutputStream()
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) return null
                out.toByteArray()
            } finally {
                bitmap.recycle()
            }
        }.getOrNull()
    }
}

internal data class RasterImageInfo(
    val canonicalMimeType: String,
    val width: Int,
    val height: Int,
    val animated: Boolean,
)

/**
 * Pure Kotlin magic-byte + header dimension inspector for safe raster formats (PNG, JPEG, GIF,
 * WebP, BMP). Validates that binary magic matches the declared Content-Type (blocking SVG, HTML,
 * and polyglots) and extracts dimensions BEFORE any bitmap allocation.
 */
internal object RasterImageInspector {
    private val PNG_MAGIC = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

    fun inspect(bytes: ByteArray, expectedMimeType: String): RasterImageInfo? {
        if (bytes.size < 10) return null
        val detected = when {
            startsWith(bytes, PNG_MAGIC) -> inspectPng(bytes)
            bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() -> inspectJpeg(bytes)
            isGifHeader(bytes) -> inspectGif(bytes)
            isWebpHeader(bytes) -> inspectWebp(bytes)
            bytes[0] == 'B'.code.toByte() && bytes[1] == 'M'.code.toByte() -> inspectBmp(bytes)
            else -> null
        } ?: return null

        if (detected.canonicalMimeType != expectedMimeType) return null
        if (detected.width <= 0 || detected.height <= 0) return null
        return detected
    }

    fun isAnimatedGif(bytes: ByteArray): Boolean {
        if (!isGifHeader(bytes)) return false
        return countGifFrames(bytes) > 1
    }

    /**
     * Rewrites an animated GIF87a/GIF89a into a valid single-frame non-looping GIF by retaining
     * only Header + Logical Screen Descriptor + optional Global Color Table + first frame's
     * optional Graphic Control Extension + first Image Descriptor/Data + Trailer (`0x3B`).
     */
    fun extractFirstFrameGif(bytes: ByteArray): ByteArray? {
        if (!isGifHeader(bytes) || bytes.size < 14) return null
        val out = ByteArrayOutputStream(minOf(bytes.size, 65_536))
        // Copy Header (6) + Logical Screen Descriptor (7) = 13 bytes.
        out.write(bytes, 0, 13)
        var pos = 13
        val packed = bytes[10].toInt() and 0xFF
        if ((packed and 0x80) != 0) {
            val gctSize = 3 * (1 shl ((packed and 0x07) + 1))
            if (pos + gctSize > bytes.size) return null
            out.write(bytes, pos, gctSize)
            pos += gctSize
        }

        var pendingGceStart = -1
        var pendingGceEnd = -1
        while (pos < bytes.size) {
            when (bytes[pos].toInt() and 0xFF) {
                0x3B -> return null // Trailer before any image frame
                0x21 -> {
                    if (pos + 2 >= bytes.size) return null
                    val label = bytes[pos + 1].toInt() and 0xFF
                    val blockStart = pos
                    pos += 2
                    pos = skipGifSubBlocks(bytes, pos) ?: return null
                    if (label == 0xF9) {
                        // Remember GCE immediately preceding the first image frame (drop NETSCAPE2.0 loop extensions).
                        pendingGceStart = blockStart
                        pendingGceEnd = pos
                    }
                }
                0x2C -> {
                    if (pos + 10 > bytes.size) return null
                    val frameStart = pos
                    val lctPacked = bytes[pos + 9].toInt() and 0xFF
                    pos += 10
                    if ((lctPacked and 0x80) != 0) {
                        val lctSize = 3 * (1 shl ((lctPacked and 0x07) + 1))
                        if (pos + lctSize > bytes.size) return null
                        pos += lctSize
                    }
                    if (pos >= bytes.size) return null
                    pos++ // LZW minimum code size
                    pos = skipGifSubBlocks(bytes, pos) ?: return null
                    if (pendingGceStart >= 0 && pendingGceEnd > pendingGceStart) {
                        out.write(bytes, pendingGceStart, pendingGceEnd - pendingGceStart)
                    }
                    out.write(bytes, frameStart, pos - frameStart)
                    out.write(0x3B) // GIF Trailer
                    return out.toByteArray()
                }
                else -> return null
            }
        }
        return null
    }

    fun isAnimatedPng(bytes: ByteArray): Boolean {
        if (!startsWith(bytes, PNG_MAGIC) || bytes.size < 24) return false
        return hasApngActlChunk(bytes)
    }

    /**
     * Converts an APNG into a static single-frame PNG by stripping `acTL`, `fcTL`, and `fdAT`
     * animation chunks while preserving the standard PNG header, palette/transparency, default
     * `IDAT` image chunks, and `IEND`.
     */
    fun stripApngAnimationChunks(bytes: ByteArray): ByteArray? {
        if (!startsWith(bytes, PNG_MAGIC) || bytes.size < 24) return null
        val out = ByteArrayOutputStream(bytes.size)
        out.write(bytes, 0, 8)
        var pos = 8
        var sawIdat = false
        var sawIend = false
        while (pos + 12 <= bytes.size) {
            val chunkLen = ByteBuffer.wrap(bytes, pos, 4).order(ByteOrder.BIG_ENDIAN).int
            if (chunkLen < 0) return null
            val totalChunkBytes = 12L + chunkLen.toLong()
            if (pos.toLong() + totalChunkBytes > bytes.size.toLong()) return null
            val type = String(bytes, pos + 4, 4, Charsets.US_ASCII)
            val isAnimChunk = type == "acTL" || type == "fcTL" || type == "fdAT"
            if (!isAnimChunk) {
                out.write(bytes, pos, totalChunkBytes.toInt())
                if (type == "IDAT") sawIdat = true
                if (type == "IEND") {
                    sawIend = true
                    break
                }
            }
            pos += totalChunkBytes.toInt()
        }
        return if (sawIdat && sawIend) out.toByteArray() else null
    }

    private fun inspectPng(bytes: ByteArray): RasterImageInfo? {
        if (bytes.size < 24) return null
        if (bytes[12] != 'I'.code.toByte() ||
            bytes[13] != 'H'.code.toByte() ||
            bytes[14] != 'D'.code.toByte() ||
            bytes[15] != 'R'.code.toByte()
        ) {
            return null
        }
        val bb = ByteBuffer.wrap(bytes, 16, 8).order(ByteOrder.BIG_ENDIAN)
        val width = bb.int
        val height = bb.int
        return RasterImageInfo("image/png", width, height, animated = hasApngActlChunk(bytes))
    }

    private fun hasApngActlChunk(bytes: ByteArray): Boolean {
        var pos = 8
        while (pos + 12 <= bytes.size) {
            val chunkLen = ByteBuffer.wrap(bytes, pos, 4).order(ByteOrder.BIG_ENDIAN).int
            if (chunkLen < 0) return false
            val totalChunkBytes = 12L + chunkLen.toLong()
            if (pos.toLong() + totalChunkBytes > bytes.size.toLong()) return false
            val type = String(bytes, pos + 4, 4, Charsets.US_ASCII)
            if (type == "acTL") return true
            if (type == "IDAT" || type == "IEND") return false
            pos += totalChunkBytes.toInt()
        }
        return false
    }

    private fun inspectJpeg(bytes: ByteArray): RasterImageInfo? {
        var pos = 2
        while (pos + 4 <= bytes.size) {
            while (pos < bytes.size && (bytes[pos].toInt() and 0xFF) == 0xFF) {
                pos++
            }
            if (pos >= bytes.size) return null
            val marker = bytes[pos++].toInt() and 0xFF
            if (marker == 0xD9 || marker == 0xDA) return null // EOI / SOS before SOF
            if (marker == 0x01 || marker in 0xD0..0xD8) continue // standalone markers
            if (pos + 2 > bytes.size) return null
            val segLen = ((bytes[pos].toInt() and 0xFF) shl 8) or (bytes[pos + 1].toInt() and 0xFF)
            if (segLen < 2 || pos + segLen > bytes.size) return null
            if (marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC) {
                if (segLen < 7) return null
                val height = ((bytes[pos + 3].toInt() and 0xFF) shl 8) or (bytes[pos + 4].toInt() and 0xFF)
                val width = ((bytes[pos + 5].toInt() and 0xFF) shl 8) or (bytes[pos + 6].toInt() and 0xFF)
                return RasterImageInfo("image/jpeg", width, height, animated = false)
            }
            pos += segLen
        }
        return null
    }

    private fun inspectGif(bytes: ByteArray): RasterImageInfo? {
        if (bytes.size < 13) return null
        val width = (bytes[6].toInt() and 0xFF) or ((bytes[7].toInt() and 0xFF) shl 8)
        val height = (bytes[8].toInt() and 0xFF) or ((bytes[9].toInt() and 0xFF) shl 8)
        val frames = countGifFrames(bytes)
        if (frames <= 0) return null
        return RasterImageInfo("image/gif", width, height, animated = frames > 1)
    }

    private fun inspectWebp(bytes: ByteArray): RasterImageInfo? {
        if (bytes.size < 30) return null
        val chunkTag = String(bytes, 12, 4, Charsets.US_ASCII)
        return when (chunkTag) {
            "VP8 " -> {
                if (bytes.size < 30) return null
                if ((bytes[23].toInt() and 0xFF) != 0x9D ||
                    (bytes[24].toInt() and 0xFF) != 0x01 ||
                    (bytes[25].toInt() and 0xFF) != 0x2A
                ) {
                    return null
                }
                val rawW = (bytes[26].toInt() and 0xFF) or ((bytes[27].toInt() and 0xFF) shl 8)
                val rawH = (bytes[28].toInt() and 0xFF) or ((bytes[29].toInt() and 0xFF) shl 8)
                RasterImageInfo("image/webp", rawW and 0x3FFF, rawH and 0x3FFF, animated = false)
            }
            "VP8L" -> {
                if (bytes.size < 25 || (bytes[20].toInt() and 0xFF) != 0x2F) return null
                val b0 = bytes[21].toInt() and 0xFF
                val b1 = bytes[22].toInt() and 0xFF
                val b2 = bytes[23].toInt() and 0xFF
                val b3 = bytes[24].toInt() and 0xFF
                val width = 1 + (b0 or ((b1 and 0x3F) shl 8))
                val height = 1 + ((b1 ushr 6) or (b2 shl 2) or ((b3 and 0x0F) shl 10))
                RasterImageInfo("image/webp", width, height, animated = false)
            }
            "VP8X" -> {
                if (bytes.size < 30) return null
                val flags = bytes[20].toInt() and 0xFF
                val animated = (flags and 0x02) != 0
                val width = 1 + (
                    (bytes[24].toInt() and 0xFF) or
                        ((bytes[25].toInt() and 0xFF) shl 8) or
                        ((bytes[26].toInt() and 0xFF) shl 16)
                    )
                val height = 1 + (
                    (bytes[27].toInt() and 0xFF) or
                        ((bytes[28].toInt() and 0xFF) shl 8) or
                        ((bytes[29].toInt() and 0xFF) shl 16)
                    )
                RasterImageInfo("image/webp", width, height, animated = animated)
            }
            else -> null
        }
    }

    private fun inspectBmp(bytes: ByteArray): RasterImageInfo? {
        if (bytes.size < 26) return null
        val dibHeaderSize = ByteBuffer.wrap(bytes, 14, 4).order(ByteOrder.LITTLE_ENDIAN).int
        return if (dibHeaderSize == 12) {
            if (bytes.size < 22) return null
            val bb = ByteBuffer.wrap(bytes, 18, 4).order(ByteOrder.LITTLE_ENDIAN)
            val width = bb.short.toInt() and 0xFFFF
            val height = bb.short.toInt() and 0xFFFF
            RasterImageInfo("image/bmp", width, height, animated = false)
        } else if (dibHeaderSize >= 40) {
            val bb = ByteBuffer.wrap(bytes, 18, 8).order(ByteOrder.LITTLE_ENDIAN)
            val width = bb.int
            val rawHeight = bb.int
            if (rawHeight == Int.MIN_VALUE) return null
            val height = if (rawHeight < 0) -rawHeight else rawHeight
            RasterImageInfo("image/bmp", width, height, animated = false)
        } else {
            null
        }
    }

    private fun isGifHeader(bytes: ByteArray): Boolean =
        bytes.size >= 13 &&
            bytes[0] == 'G'.code.toByte() &&
            bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() &&
            bytes[3] == '8'.code.toByte() &&
            (bytes[4] == '7'.code.toByte() || bytes[4] == '9'.code.toByte()) &&
            bytes[5] == 'a'.code.toByte()

    private fun isWebpHeader(bytes: ByteArray): Boolean =
        bytes.size >= 16 &&
            bytes[0] == 'R'.code.toByte() &&
            bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() &&
            bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() &&
            bytes[9] == 'E'.code.toByte() &&
            bytes[10] == 'B'.code.toByte() &&
            bytes[11] == 'P'.code.toByte()

    private fun countGifFrames(bytes: ByteArray): Int {
        var pos = 13
        val packed = bytes[10].toInt() and 0xFF
        if ((packed and 0x80) != 0) {
            val gctSize = 3 * (1 shl ((packed and 0x07) + 1))
            pos += gctSize
            if (pos > bytes.size) return 0
        }
        var frames = 0
        while (pos < bytes.size) {
            when (bytes[pos].toInt() and 0xFF) {
                0x3B -> return frames
                0x21 -> {
                    if (pos + 2 >= bytes.size) return frames
                    pos += 2
                    pos = skipGifSubBlocks(bytes, pos) ?: return frames
                }
                0x2C -> {
                    if (pos + 10 > bytes.size) return frames
                    frames++
                    if (frames >= 2) return frames // Only need to distinguish 0, 1, or >1 frames.
                    val lctPacked = bytes[pos + 9].toInt() and 0xFF
                    pos += 10
                    if ((lctPacked and 0x80) != 0) {
                        val lctSize = 3 * (1 shl ((lctPacked and 0x07) + 1))
                        pos += lctSize
                        if (pos > bytes.size) return frames
                    }
                    if (pos >= bytes.size) return frames
                    pos++ // LZW minimum code size
                    pos = skipGifSubBlocks(bytes, pos) ?: return frames
                }
                else -> return frames
            }
        }
        return frames
    }

    private fun skipGifSubBlocks(bytes: ByteArray, start: Int): Int? {
        var pos = start
        while (pos < bytes.size) {
            val blockSize = bytes[pos++].toInt() and 0xFF
            if (blockSize == 0) return pos
            if (pos + blockSize > bytes.size) return null
            pos += blockSize
        }
        return null
    }

    private fun startsWith(bytes: ByteArray, prefix: ByteArray): Boolean {
        if (bytes.size < prefix.size) return false
        for (i in prefix.indices) {
            if (bytes[i] != prefix[i]) return false
        }
        return true
    }
}
