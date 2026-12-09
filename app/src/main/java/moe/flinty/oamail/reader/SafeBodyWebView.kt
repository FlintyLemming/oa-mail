package moe.flinty.oamail.reader

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Canvas
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.view.View
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Presentation theme applied exclusively at render time inside [SafeBodyWebView].
 * Kept outside [HtmlSanitizer] and [BodyResourceRouter] so cached sanitized HTML stays
 * theme-agnostic and security/sanitizer contracts remain untouched.
 */
data class BodyRenderTheme(
    val backgroundColorArgb: Int,
    val textColorArgb: Int,
    val linkColorArgb: Int,
    val isDark: Boolean,
    val dividerColorArgb: Int = textColorArgb,
)

/**
 * Isolated HTML mail body renderer backed by a locked-down [WebView].
 *
 * Defense-in-depth layers:
 * 1. Pre-sanitized HTML document + strict CSP.
 * 2. Hardened [WebSettings] (JS off, file/content/storage/cookies/popups/mixed-content off, Safe Browsing on).
 * 3. Total interception via [BodyResourceRouter.intercept] — never returns `null`.
 * 4. Main-frame user-gesture-only HTTP/HTTPS external link handoff (`shouldOverrideUrlLoading` always returns `true`).
 * 5. Single-fire `onPresented` callback gated on committed body, current generation, exact document URL,
 *    zero main-frame load errors, and visible view/Activity state.
 */
@SuppressLint("ViewConstructor")
class SafeBodyWebView(
    context: Context,
    private val session: BodySession,
    private val onPresented: () -> Unit,
    private val onExternalLink: (Uri) -> Unit,
    private val isBodyCommitted: () -> Boolean = { true },
    private val isCurrentGeneration: () -> Boolean = { true },
    initialRenderTheme: BodyRenderTheme? = null,
    private val onVisualReady: () -> Unit = {},
) : WebView(context) {
    private var destroyed = false
    private var presentedFired = false
    private var pageCommittedVisible = false
    private var pageErrorOccurred = false
    private var visualReady = false
    private var visualRequestId = 0L

    @Volatile
    private var currentRenderTheme: BodyRenderTheme? = initialRenderTheme

    init {
        clipToOutline = true
        isVerticalScrollBarEnabled = false
        overScrollMode = View.OVER_SCROLL_NEVER
        applyHardenedSettings()
        applyRenderThemeSettings(initialRenderTheme)
        webChromeClient = LockedDownChromeClient()
        webViewClient = IsolatedWebViewClient()
        loadDocumentInternal()
    }

    /**
     * Updates the render theme dynamically. Returns `true` if the theme changed so the caller can
     * trigger [reloadBody] with its visual cover active.
     */
    fun updateRenderTheme(theme: BodyRenderTheme): Boolean {
        if (destroyed || currentRenderTheme == theme) return false
        currentRenderTheme = theme
        applyRenderThemeSettings(theme)
        return true
    }

    fun reloadBody() {
        if (destroyed || session.isClosed) return
        pageErrorOccurred = false
        pageCommittedVisible = false
        visualReady = false
        visualRequestId++
        loadDocumentInternal()
    }

    override fun draw(canvas: Canvas) {
        // Guard against unbounded canvas.drawColor() calls from Chromium AwContents before first
        // compositor frame bleeding out of Compose AndroidView into sibling composables (Issue #314821744).
        val saveCount = canvas.save()
        canvas.clipRect(scrollX, scrollY, scrollX + width, scrollY + height)
        try {
            super.draw(canvas)
        } finally {
            canvas.restoreToCount(saveCount)
        }
    }

    override fun onDraw(canvas: Canvas) {
        val saveCount = canvas.save()
        canvas.clipRect(scrollX, scrollY, scrollX + width, scrollY + height)
        try {
            super.onDraw(canvas)
        } finally {
            canvas.restoreToCount(saveCount)
        }
    }

    override fun requestRectangleOnScreen(rectangle: Rect?, immediate: Boolean): Boolean {
        // Prevent WebView mount/initial layout from triggering BringIntoView scroll jumps in Compose.
        if (!visualReady) return false
        return super.requestRectangleOnScreen(rectangle, immediate)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        tryNotifyPresented()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == View.VISIBLE) {
            tryNotifyPresented()
        }
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == View.VISIBLE) {
            tryNotifyPresented()
        }
    }

    fun destroySafely() {
        if (destroyed) return
        destroyed = true
        pageCommittedVisible = false
        visualReady = false
        visualRequestId++
        stopLoading()
        clearHistory()
        setDownloadListener(null)
        removeAllViews()
        destroy()
    }

    override fun addJavascriptInterface(`object`: Any, name: String) {
        throw UnsupportedOperationException("JavaScript interfaces are forbidden in SafeBodyWebView")
    }

    @Suppress("DEPRECATION")
    private fun applyHardenedSettings() {
        with(settings) {
            javaScriptEnabled = false
            javaScriptCanOpenWindowsAutomatically = false
            allowFileAccess = false
            allowContentAccess = false
            allowFileAccessFromFileURLs = false
            allowUniversalAccessFromFileURLs = false
            domStorageEnabled = false
            databaseEnabled = false
            cacheMode = WebSettings.LOAD_NO_CACHE
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            setSupportMultipleWindows(false)
            setGeolocationEnabled(false)
            mediaPlaybackRequiresUserGesture = true
            loadsImagesAutomatically = true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                safeBrowsingEnabled = true
            }
        }
        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(false)
        cookieManager.setAcceptThirdPartyCookies(this, false)
        setDownloadListener(null)
    }

    private fun applyRenderThemeSettings(theme: BodyRenderTheme?) {
        if (theme == null) return
        setBackgroundColor(theme.backgroundColorArgb)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            settings.isAlgorithmicDarkeningAllowed = theme.isDark
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            @Suppress("DEPRECATION")
            settings.forceDark = if (theme.isDark) {
                WebSettings.FORCE_DARK_ON
            } else {
                WebSettings.FORCE_DARK_OFF
            }
        }
    }

    private fun loadDocumentInternal() {
        if (destroyed || session.isClosed) return
        loadUrl(session.documentUrl)
    }

    private fun isViewAndActivityVisible(): Boolean {
        if (!isAttachedToWindow || visibility != View.VISIBLE || windowVisibility != View.VISIBLE || !isShown) {
            return false
        }
        val activity = findActivity(context)
        if (activity != null && (activity.isFinishing || activity.isDestroyed)) {
            return false
        }
        return true
    }

    private fun tryNotifyPresented() {
        if (destroyed || presentedFired || pageErrorOccurred || !pageCommittedVisible) return
        if (session.isClosed) return
        if (!isBodyCommitted() || !isCurrentGeneration()) return
        if (!isViewAndActivityVisible()) return
        presentedFired = true
        onPresented()
    }

    private fun scheduleVisualReady() {
        if (destroyed || visualReady) return
        val token = ++visualRequestId
        postVisualStateCallback(
            token,
            object : VisualStateCallback() {
                override fun onComplete(requestId: Long) {
                    if (destroyed || requestId != visualRequestId) return
                    notifyVisualReadyOnce()
                }
            },
        )
    }

    private fun notifyVisualReadyOnce() {
        if (destroyed || visualReady) return
        if (Looper.myLooper() != Looper.getMainLooper()) {
            post { notifyVisualReadyOnce() }
            return
        }
        visualReady = true
        onVisualReady()
    }

    private inner class IsolatedWebViewClient : WebViewClient() {
        override fun shouldInterceptRequest(
            view: WebView,
            request: WebResourceRequest,
        ): WebResourceResponse {
            val response = session.resources.intercept(request.url)
            val theme = currentRenderTheme ?: return response
            if (!request.isForMainFrame) return response
            if (request.url?.toString() != session.documentUrl) return response
            if (response.statusCode != 200 || response.mimeType != "text/html") return response
            return wrapDocumentWithThemeStyle(response, theme)
        }

        override fun shouldOverrideUrlLoading(
            view: WebView,
            request: WebResourceRequest,
        ): Boolean {
            if (destroyed) return true
            val uri = request.url
            val allowExternal = shouldOpenExternalLink(
                isForMainFrame = request.isForMainFrame,
                hasGesture = request.hasGesture(),
                isRedirect = request.isRedirect,
                rawUrl = uri?.toString(),
                sessionClosed = session.isClosed,
            )
            if (allowExternal && uri != null) {
                onExternalLink(uri)
            }
            // Always return true so the WebView never navigates away from the internal document.
            return true
        }

        override fun onReceivedError(
            view: WebView,
            request: WebResourceRequest,
            error: WebResourceError,
        ) {
            if (request.isForMainFrame) {
                pageErrorOccurred = true
                pageCommittedVisible = false
                notifyVisualReadyOnce()
            }
        }

        override fun onReceivedHttpError(
            view: WebView,
            request: WebResourceRequest,
            errorResponse: WebResourceResponse,
        ) {
            if (request.isForMainFrame && errorResponse.statusCode >= 400) {
                pageErrorOccurred = true
                pageCommittedVisible = false
                notifyVisualReadyOnce()
            }
        }

        override fun onPageCommitVisible(view: WebView, url: String?) {
            if (destroyed || pageErrorOccurred) return
            if (session.isClosed) return
            if (url != session.documentUrl) return
            if (!presentedFired) {
                pageCommittedVisible = true
                tryNotifyPresented()
            }
            scheduleVisualReady()
        }

        override fun onPageFinished(view: WebView, url: String?) {
            if (destroyed || pageErrorOccurred || visualReady) return
            if (session.isClosed) return
            if (url != session.documentUrl) return
            scheduleVisualReady()
        }
    }

    private class LockedDownChromeClient : WebChromeClient() {
        override fun onCreateWindow(
            view: WebView?,
            isDialog: Boolean,
            isUserGesture: Boolean,
            resultMsg: Message?,
        ): Boolean = false

        override fun onJsAlert(
            view: WebView?,
            url: String?,
            message: String?,
            result: JsResult?,
        ): Boolean {
            result?.cancel()
            return true
        }

        override fun onJsConfirm(
            view: WebView?,
            url: String?,
            message: String?,
            result: JsResult?,
        ): Boolean {
            result?.cancel()
            return true
        }

        override fun onJsPrompt(
            view: WebView?,
            url: String?,
            message: String?,
            defaultValue: String?,
            result: JsPromptResult?,
        ): Boolean {
            result?.cancel()
            return true
        }

        override fun onJsBeforeUnload(
            view: WebView?,
            url: String?,
            message: String?,
            result: JsResult?,
        ): Boolean {
            result?.cancel()
            return true
        }

        override fun onGeolocationPermissionsShowPrompt(
            origin: String?,
            callback: GeolocationPermissions.Callback?,
        ) {
            callback?.invoke(origin, false, false)
        }

        override fun onPermissionRequest(request: PermissionRequest?) {
            request?.deny()
        }
    }

    private class PrefixedInputStream(
        private val prefix: ByteArray,
        private val tail: InputStream,
    ) : InputStream() {
        private var pos = 0

        override fun read(): Int {
            if (pos < prefix.size) {
                return prefix[pos++].toInt() and 0xFF
            }
            return tail.read()
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (pos < prefix.size) {
                val count = minOf(len, prefix.size - pos)
                System.arraycopy(prefix, pos, b, off, count)
                pos += count
                return count
            }
            return tail.read(b, off, len)
        }

        override fun close() {
            tail.close()
        }
    }

    companion object {
        private const val STYLE_PEEK_BYTES = 2048
        private val warmedUp = AtomicBoolean(false)

        /**
         * Warms up Android's WebView provider on a main-thread idle slot so the first email open
         * does not stall on synchronous Chromium package loading.
         * Idempotent, failure-tolerant, and performs zero network, URL, or cookie writes.
         */
        fun warmUp(context: Context) {
            if (!warmedUp.compareAndSet(false, true)) return
            val appContext = context.applicationContext ?: context
            val enqueueIdle = {
                runCatching {
                    Looper.myQueue().addIdleHandler {
                        runCatching {
                            WebSettings.getDefaultUserAgent(appContext)
                            CookieManager.getInstance().setAcceptCookie(false)
                        }
                        false
                    }
                }
            }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                enqueueIdle()
            } else {
                Handler(Looper.getMainLooper()).post { enqueueIdle() }
            }
        }

        internal fun shouldOpenExternalLink(
            isForMainFrame: Boolean,
            hasGesture: Boolean,
            isRedirect: Boolean,
            rawUrl: String?,
            sessionClosed: Boolean,
        ): Boolean {
            if (sessionClosed || !isForMainFrame || !hasGesture || isRedirect) return false
            val trimmed = rawUrl?.trim().orEmpty()
            if (trimmed.isEmpty()) return false
            for (ch in trimmed) {
                if (ch.code <= 0x1F || ch.code == 0x7F) return false
            }
            val url = trimmed.toHttpUrlOrNull() ?: return false
            if (url.scheme != "http" && url.scheme != "https") return false
            if (url.host.isBlank() || url.host.equals(BodyResourceRouter.INTERNAL_HOST, ignoreCase = true)) {
                return false
            }
            if (url.username.isNotEmpty() || url.password.isNotEmpty()) return false
            return true
        }

        private fun wrapDocumentWithThemeStyle(
            response: WebResourceResponse,
            theme: BodyRenderTheme,
        ): WebResourceResponse {
            val upstream = response.data ?: return response
            val prefixBuffer = ByteArray(STYLE_PEEK_BYTES)
            var prefixLen = 0
            try {
                while (prefixLen < prefixBuffer.size) {
                    val read = upstream.read(prefixBuffer, prefixLen, prefixBuffer.size - prefixLen)
                    if (read <= 0) break
                    prefixLen += read
                }
            } catch (_: Exception) {
                runCatching { upstream.close() }
                return response
            }
            val styleBytes = buildThemeStyleTag(theme).toByteArray(StandardCharsets.UTF_8)
            val patchedPrefix = spliceStyleBytes(prefixBuffer, prefixLen, styleBytes)
            val combinedStream = PrefixedInputStream(patchedPrefix, upstream)
            return WebResourceResponse(
                response.mimeType,
                response.encoding,
                response.statusCode,
                response.reasonPhrase,
                response.responseHeaders,
                combinedStream,
            )
        }

        /**
         * Builds a static, app-controlled stylesheet strictly from ARGB color ints.
         * Intentionally omits CSS `color-scheme: dark` so API 33+ WebView algorithmic darkening
         * remains active for inline light backgrounds / dark text authored inside HTML emails.
         */
        internal fun buildThemeStyleTag(theme: BodyRenderTheme): String {
            val textHex = formatRgbHex(theme.textColorArgb)
            val linkHex = formatRgbHex(theme.linkColorArgb)
            val dividerHex = formatRgbHex(theme.dividerColorArgb)
            return "<style>" +
                "html,body{background-color:transparent;color:$textHex;margin:0;padding:8px 16px 16px 16px;" +
                "font-family:sans-serif;font-size:15px;line-height:1.5;word-wrap:break-word;overflow-wrap:anywhere;}" +
                "a{color:$linkHex;}" +
                "img{max-width:100%;height:auto;}" +
                "table{max-width:100%;}" +
                "pre,code{white-space:pre-wrap;word-break:break-word;}" +
                "blockquote{margin:8px 0;padding-left:12px;border-left:3px solid $dividerHex;}" +
                "hr{border:none;border-top:1px solid $dividerHex;}" +
                "</style>"
        }

        internal fun spliceStyleBytes(
            prefix: ByteArray,
            length: Int,
            styleBytes: ByteArray,
        ): ByteArray {
            if (length == 0) return styleBytes
            val insertAt = findAsciiIndexIgnoreCase(prefix, length, "</head>")
                ?: findAsciiIndexIgnoreCase(prefix, length, "<body")
                ?: findDoctypeEnd(prefix, length)
                ?: 0
            val out = ByteArray(length + styleBytes.size)
            System.arraycopy(prefix, 0, out, 0, insertAt)
            System.arraycopy(styleBytes, 0, out, insertAt, styleBytes.size)
            System.arraycopy(prefix, insertAt, out, insertAt + styleBytes.size, length - insertAt)
            return out
        }

        private fun findAsciiIndexIgnoreCase(
            bytes: ByteArray,
            length: Int,
            asciiNeedle: String,
        ): Int? {
            val needleLen = asciiNeedle.length
            if (needleLen == 0 || needleLen > length) return null
            val limit = length - needleLen
            for (i in 0..limit) {
                var matched = true
                for (j in 0 until needleLen) {
                    val b = bytes[i + j].toInt() and 0xFF
                    val lower = if (b in 'A'.code..'Z'.code) b + 32 else b
                    if (lower != asciiNeedle[j].code) {
                        matched = false
                        break
                    }
                }
                if (matched) return i
            }
            return null
        }

        private fun findDoctypeEnd(bytes: ByteArray, length: Int): Int? {
            val start = findAsciiIndexIgnoreCase(bytes, length, "<!doctype") ?: return null
            for (i in start until length) {
                if (bytes[i] == '>'.code.toByte()) {
                    return i + 1
                }
            }
            return null
        }

        private fun formatRgbHex(argb: Int): String =
            String.format(Locale.ROOT, "#%06X", argb and 0xFFFFFF)

        private fun findActivity(context: Context): Activity? {
            var current: Context? = context
            var hops = 0
            while (current != null && hops < 16) {
                if (current is Activity) return current
                current = (current as? ContextWrapper)?.baseContext
                hops++
            }
            return null
        }
    }
}
