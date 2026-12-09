package moe.flinty.oamail.reader

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import android.os.Build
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
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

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
) : WebView(context) {
    private var destroyed = false
    private var presentedFired = false
    private var pageCommittedVisible = false
    private var pageErrorOccurred = false

    init {
        applyHardenedSettings()
        webChromeClient = LockedDownChromeClient()
        webViewClient = IsolatedWebViewClient()
        loadDocumentInternal()
    }

    fun reloadBody() {
        if (destroyed || session.isClosed) return
        pageErrorOccurred = false
        pageCommittedVisible = false
        loadDocumentInternal()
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

    private inner class IsolatedWebViewClient : WebViewClient() {
        override fun shouldInterceptRequest(
            view: WebView,
            request: WebResourceRequest,
        ): WebResourceResponse = session.resources.intercept(request.url)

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
            }
        }

        override fun onPageCommitVisible(view: WebView, url: String?) {
            if (destroyed || presentedFired || pageErrorOccurred) return
            if (session.isClosed) return
            if (url != session.documentUrl) return
            pageCommittedVisible = true
            tryNotifyPresented()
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

    companion object {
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
