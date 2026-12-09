package moe.flinty.oamail.reader

import android.net.Uri
import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.InputStream
import java.net.URI
import java.net.URISyntaxException
import java.security.SecureRandom
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import moe.flinty.oamail.core.MailKey
import okhttp3.HttpUrl

data class ResolvedBodyResource(
    val mimeType: String,
    val encoding: String? = null,
    val stream: InputStream,
)

data class CidResourceProvider(
    val mimeType: String,
    val openStream: () -> InputStream,
)

fun interface ExternalImageRequestHandler {
    fun resolve(sessionId: String, imageId: String, url: HttpUrl): ResolvedBodyResource?
}

internal data class RoutedResource(
    val statusCode: Int,
    val reasonPhrase: String,
    val mimeType: String,
    val encoding: String?,
    val headers: Map<String, String>,
    val stream: InputStream,
)

class BodyResourceRouter(
    val sessionId: String,
    private val openDocument: () -> InputStream,
    cidResources: Map<String, CidResourceProvider> = emptyMap(),
    externalImages: Map<String, HttpUrl> = emptyMap(),
    @Volatile
    private var externalImageHandler: ExternalImageRequestHandler? = null,
) : Closeable {
    init {
        require(SESSION_ID_REGEX.matches(sessionId)) { "Invalid BodyResourceRouter sessionId" }
    }

    private val cidEntries: Map<String, CidResourceProvider> = cidResources.toMap()
    private val externalImageMap: Map<String, HttpUrl> = externalImages.toMap()
    private val closed = AtomicBoolean(false)
    private val activeStreams = Collections.newSetFromMap(ConcurrentHashMap<InputStream, Boolean>())

    val baseUrl: String = "$INTERNAL_SCHEME://$INTERNAL_HOST/$sessionId/"
    val documentUrl: String = "$baseUrl$DOCUMENT_PATH"
    val isClosed: Boolean get() = closed.get()

    fun setExternalImageHandler(handler: ExternalImageRequestHandler?) {
        if (closed.get()) {
            externalImageHandler = null
            return
        }
        externalImageHandler = handler
    }

    fun hasExternalImage(imageId: String): Boolean = imageId in externalImageMap

    /**
     * Always returns a local [WebResourceResponse] (`200` for exact registered internal resources
     * with `Cache-Control: no-store`, or `403` empty response for everything else). Never returns `null`.
     */
    fun intercept(url: Uri): WebResourceResponse {
        if (closed.get()) return forbiddenWebResponse()
        // Defense-in-depth: validate Android Uri fields directly before strict java.net.URI routing.
        if (url.scheme != INTERNAL_SCHEME ||
            url.host != INTERNAL_HOST ||
            url.encodedAuthority != INTERNAL_HOST ||
            url.port != -1 ||
            url.userInfo != null ||
            url.encodedQuery != null ||
            url.encodedFragment != null
        ) {
            return forbiddenWebResponse()
        }
        val routed = resolveUrl(url.toString())
        return WebResourceResponse(
            routed.mimeType,
            routed.encoding,
            routed.statusCode,
            routed.reasonPhrase,
            routed.headers,
            routed.stream,
        )
    }

    internal fun resolveUrl(rawUrl: String): RoutedResource {
        if (closed.get()) return forbiddenResource()
        val relativePath = extractVerifiedRelativePath(rawUrl) ?: return forbiddenResource()

        return when {
            relativePath == DOCUMENT_PATH -> {
                val stream = openTrackedStream(openDocument) ?: return forbiddenResource()
                okResource(
                    mimeType = "text/html",
                    encoding = "UTF-8",
                    stream = stream,
                    headers = DOCUMENT_HEADERS,
                )
            }

            relativePath in cidEntries -> {
                val provider = cidEntries.getValue(relativePath)
                val safeMime = sanitizeCidMimeType(provider.mimeType) ?: return forbiddenResource()
                val stream = openTrackedStream(provider.openStream) ?: return forbiddenResource()
                okResource(mimeType = safeMime, encoding = null, stream = stream)
            }

            relativePath in externalImageMap -> {
                val handler = externalImageHandler ?: return forbiddenResource()
                if (closed.get()) return forbiddenResource()
                val targetUrl = externalImageMap.getValue(relativePath)
                val resolved = runCatching { handler.resolve(sessionId, relativePath, targetUrl) }
                    .getOrNull() ?: return forbiddenResource()
                if (closed.get()) {
                    runCatching { resolved.stream.close() }
                    return forbiddenResource()
                }
                val safeMime = sanitizeCidMimeType(resolved.mimeType) ?: run {
                    runCatching { resolved.stream.close() }
                    return forbiddenResource()
                }
                val tracked = TrackedInputStream(resolved.stream)
                if (closed.get()) {
                    runCatching { tracked.close() }
                    return forbiddenResource()
                }
                okResource(mimeType = safeMime, encoding = resolved.encoding, stream = tracked)
            }

            else -> forbiddenResource()
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        externalImageHandler = null
        val snapshot = activeStreams.toList()
        activeStreams.clear()
        snapshot.forEach { stream ->
            runCatching { stream.close() }
        }
    }

    private fun extractVerifiedRelativePath(rawUrl: String): String? {
        if (rawUrl.isEmpty() || rawUrl.length > MAX_INTERNAL_URL_CHARS) return null
        // Reject whitespace, control chars, percent-encoding, backslashes, query, fragment, userinfo.
        for (ch in rawUrl) {
            if (ch.code <= 0x20 || ch.code == 0x7F) return null
            if (ch == '%' || ch == '\\' || ch == '?' || ch == '#' || ch == '@') return null
        }

        val uri = try {
            URI(rawUrl)
        } catch (_: URISyntaxException) {
            return null
        }
        if (uri.scheme != INTERNAL_SCHEME) return null
        if (uri.host != INTERNAL_HOST) return null
        if (uri.rawAuthority != INTERNAL_HOST) return null
        if (uri.port != -1) return null
        if (uri.rawUserInfo != null) return null
        if (uri.rawQuery != null) return null
        if (uri.rawFragment != null) return null

        val rawPath = uri.rawPath ?: return null
        val expectedPrefix = "/$sessionId/"
        if (!rawPath.startsWith(expectedPrefix)) return null

        val relative = rawPath.substring(expectedPrefix.length)
        if (relative.isEmpty()) return null
        if (relative.startsWith('/') || relative.endsWith('/')) return null
        if (relative.contains("..") || relative.contains("//")) return null
        return relative
    }

    private fun openTrackedStream(opener: () -> InputStream): InputStream? {
        if (closed.get()) return null
        val raw = runCatching { opener() }.getOrNull() ?: return null
        val tracked = TrackedInputStream(raw)
        if (closed.get()) {
            runCatching { tracked.close() }
            return null
        }
        return tracked
    }

    private inner class TrackedInputStream(
        private val delegate: InputStream,
    ) : InputStream() {
        private val streamClosed = AtomicBoolean(false)

        init {
            activeStreams.add(this)
        }

        override fun read(): Int {
            if (closed.get() || streamClosed.get()) return -1
            return delegate.read()
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (closed.get() || streamClosed.get()) return -1
            return delegate.read(b, off, len)
        }

        override fun close() {
            if (streamClosed.compareAndSet(false, true)) {
                activeStreams.remove(this)
                delegate.close()
            }
        }
    }

    private fun okResource(
        mimeType: String,
        encoding: String?,
        stream: InputStream,
        headers: Map<String, String> = NO_STORE_HEADERS,
    ): RoutedResource =
        RoutedResource(
            statusCode = 200,
            reasonPhrase = "OK",
            mimeType = mimeType,
            encoding = encoding,
            headers = headers,
            stream = stream,
        )

    private fun forbiddenResource(): RoutedResource = RoutedResource(
        statusCode = 403,
        reasonPhrase = "Forbidden",
        mimeType = "text/plain",
        encoding = "UTF-8",
        headers = NO_STORE_HEADERS,
        stream = ByteArrayInputStream(ByteArray(0)),
    )

    private fun forbiddenWebResponse(): WebResourceResponse = WebResourceResponse(
        "text/plain",
        "UTF-8",
        403,
        "Forbidden",
        NO_STORE_HEADERS,
        ByteArrayInputStream(ByteArray(0)),
    )

    override fun toString(): String = "BodyResourceRouter(redacted)"

    companion object {
        const val INTERNAL_SCHEME: String = "https"
        const val INTERNAL_HOST: String = "body.oamail.invalid"
        const val DOCUMENT_PATH: String = "index.html"

        private const val SESSION_TOKEN_BYTES = 16
        private const val MAX_INTERNAL_URL_CHARS = 512
        private val SESSION_ID_REGEX = Regex("^[0-9a-f]{32}$")
        private val HEX_CHARS = charArrayOf(
            '0', '1', '2', '3', '4', '5', '6', '7',
            '8', '9', 'a', 'b', 'c', 'd', 'e', 'f',
        )

        private val NO_STORE_HEADERS: Map<String, String> = mapOf(
            "Cache-Control" to "no-store",
            "Pragma" to "no-cache",
            "X-Content-Type-Options" to "nosniff",
        )

        private val DOCUMENT_HEADERS: Map<String, String> = NO_STORE_HEADERS + (
            "Content-Security-Policy" to HtmlSanitizer.EXPECTED_CSP
        )

        // Strictly allow safe raster image MIME types for CID/image serving (never SVG, HTML, or script).
        private val SAFE_RASTER_IMAGE_MIMES = setOf(
            "image/png",
            "image/jpeg",
            "image/jpg",
            "image/gif",
            "image/webp",
            "image/bmp",
            "image/x-icon",
            "image/vnd.microsoft.icon",
            "image/avif",
            "image/heif",
            "image/heic",
        )

        fun generateSessionId(random: SecureRandom = SecureRandom()): String {
            val bytes = ByteArray(SESSION_TOKEN_BYTES)
            random.nextBytes(bytes)
            val chars = CharArray(bytes.size * 2)
            bytes.forEachIndexed { index, b ->
                val unsigned = b.toInt() and 0xFF
                chars[index * 2] = HEX_CHARS[unsigned ushr 4]
                chars[index * 2 + 1] = HEX_CHARS[unsigned and 0x0F]
            }
            return String(chars)
        }

        internal fun sanitizeCidMimeType(rawMime: String): String? {
            val base = rawMime.substringBefore(';').trim().lowercase(Locale.ROOT)
            if (base == "image/jpg") return "image/jpeg"
            return base.takeIf { it in SAFE_RASTER_IMAGE_MIMES }
        }
    }
}

data class BodySession(
    val id: String,
    val key: MailKey,
    val resources: BodyResourceRouter,
) : Closeable {
    init {
        require(id == resources.sessionId) { "BodySession id must match BodyResourceRouter sessionId" }
    }

    val documentUrl: String get() = resources.documentUrl
    val baseUrl: String get() = resources.baseUrl
    val isClosed: Boolean get() = resources.isClosed

    override fun close() {
        resources.close()
    }
}
