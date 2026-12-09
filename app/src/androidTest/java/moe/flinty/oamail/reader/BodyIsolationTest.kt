package moe.flinty.oamail.reader

import android.net.Uri
import android.os.Build
import android.util.Base64
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.widget.FrameLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import moe.flinty.oamail.MainActivity
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.MailKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BodyIsolationTest {
    private val identity = IdentityKey("https://archive.example/api/v1/", "isolation-user")
    private val mailKey = MailKey(identity, "mail-iso-1")

    private class LocalRecordingServer : AutoCloseable {
        val serverSocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port: Int get() = serverSocket.localPort
        val connectionCount = AtomicInteger(0)
        private val running = AtomicBoolean(true)
        private val thread = Thread {
            while (running.get()) {
                try {
                    val socket = serverSocket.accept()
                    connectionCount.incrementAndGet()
                    runCatching { socket.close() }
                } catch (_: SocketException) {
                    break
                } catch (_: Exception) {
                    if (!running.get()) break
                }
            }
        }.apply {
            isDaemon = true
            start()
        }

        override fun close() {
            running.set(false)
            runCatching { serverSocket.close() }
            runCatching { thread.join(1_000L) }
        }
    }

    @Test
    fun maliciousHtmlMakesZeroExternalRequestsLoadsOfflineCidAndRejectsClosedSession() {
        val onePxPng = Base64.decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aK9sAAAAASUVORK5CYII=",
            Base64.DEFAULT,
        )

        LocalRecordingServer().use { server ->
            val hostUrl = "http://127.0.0.1:${server.port}"
            val httpsHostUrl = "https://127.0.0.1:${server.port}"
            val maliciousHtml = """
                <html>
                <head>
                    <meta http-equiv="refresh" content="0;url=$hostUrl/meta-refresh">
                    <link rel="stylesheet" href="$hostUrl/sheet.css">
                    <style>
                        @font-face { font-family: LeakFont; src: url($hostUrl/font.woff2); }
                        body { background-image: url($hostUrl/style-bg.png); font-family: LeakFont; }
                    </style>
                </head>
                <body>
                    <script>fetch('$hostUrl/script-fetch'); location.href='$hostUrl/script-nav';</script>
                    <iframe src="$hostUrl/frame"></iframe>
                    <form action="$hostUrl/form-post" method="POST"><input name="x" value="1"></form>
                    <svg><image href="$hostUrl/svg-img.png"/></svg>
                    <div style="background:url($hostUrl/inline-bg.png)">Blocked inline CSS</div>
                    <img src="$httpsHostUrl/external-https.png" alt="ext-https">
                    <img src="$hostUrl/external-http.png" alt="ext-http">
                    <img src="file:///etc/hosts" alt="file">
                    <img src="content://moe.flinty.oamail.debug/secret" alt="content">
                    <img src="cid:offline-logo@example.test" alt="offline-cid">
                    <a href="$httpsHostUrl/redirect">Link</a>
                </body>
                </html>
            """.trimIndent()

            val sanitized = HtmlSanitizer().sanitize(maliciousHtml, setOf("offline-logo@example.test"))
            val cidPath = sanitized.cidResources.keys.single()
            val cidServedCount = AtomicInteger(0)

            val sessionId = BodyResourceRouter.generateSessionId()
            val router = BodyResourceRouter(
                sessionId = sessionId,
                openDocument = {
                    ByteArrayInputStream(sanitized.document.toByteArray(StandardCharsets.UTF_8))
                },
                cidResources = mapOf(
                    cidPath to CidResourceProvider("image/png") {
                        cidServedCount.incrementAndGet()
                        ByteArrayInputStream(onePxPng)
                    },
                ),
                externalImages = sanitized.externalImages,
            )
            val session = BodySession(sessionId, mailKey, router)

            val presentedCount = AtomicInteger(0)
            val presentedLatch = CountDownLatch(1)
            val externalLinks = mutableListOf<Uri>()
            val webViewRef = AtomicReference<SafeBodyWebView?>(null)

            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    val container = FrameLayout(activity)
                    activity.setContentView(
                        container,
                        ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        ),
                    )
                    val webView = SafeBodyWebView(
                        context = activity,
                        session = session,
                        onPresented = {
                            presentedCount.incrementAndGet()
                            presentedLatch.countDown()
                        },
                        onExternalLink = { uri -> externalLinks += uri },
                    )
                    webViewRef.set(webView)
                    container.addView(
                        webView,
                        FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        ),
                    )

                    // Verify hardened WebSettings and forbidden JS interface directly on the live WebView.
                    @Suppress("DEPRECATION")
                    with(webView.settings) {
                        assertFalse(javaScriptEnabled)
                        assertFalse(javaScriptCanOpenWindowsAutomatically)
                        assertFalse(allowFileAccess)
                        assertFalse(allowContentAccess)
                        assertFalse(allowFileAccessFromFileURLs)
                        assertFalse(allowUniversalAccessFromFileURLs)
                        assertFalse(domStorageEnabled)
                        assertFalse(databaseEnabled)
                        assertEquals(WebSettings.LOAD_NO_CACHE, cacheMode)
                        assertEquals(WebSettings.MIXED_CONTENT_NEVER_ALLOW, mixedContentMode)
                        assertFalse(supportMultipleWindows())
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            assertTrue(safeBrowsingEnabled)
                        }
                    }
                    assertFalse(CookieManager.getInstance().acceptCookie())
                    assertFalse(CookieManager.getInstance().acceptThirdPartyCookies(webView))
                    try {
                        webView.addJavascriptInterface(Any(), "bridge")
                        fail("Expected addJavascriptInterface to throw UnsupportedOperationException")
                    } catch (_: UnsupportedOperationException) {
                        // expected
                    }
                }

                assertTrue(
                    "SafeBodyWebView did not fire onPageCommitVisible for committed internal document",
                    presentedLatch.await(15, TimeUnit.SECONDS),
                )
                // Give Chromium renderer a brief settle window to ensure no delayed fetches or redirects leak.
                Thread.sleep(750L)

                assertEquals("Initial body load must make ZERO network requests", 0, server.connectionCount.get())
                assertEquals("onPresented must fire at most once", 1, presentedCount.get())
                assertTrue("Offline CID resource must be served through BodyResourceRouter", cidServedCount.get() >= 1)
                assertTrue("No automatic navigation may trigger onExternalLink", externalLinks.isEmpty())

                // Verify intercept(Uri) returns 200+no-store for active session CID and 403 for arbitrary external or empty-port URL.
                val activeDocResp = session.resources.intercept(Uri.parse(session.documentUrl))
                assertEquals(200, activeDocResp.statusCode)
                assertEquals("no-store", activeDocResp.responseHeaders["Cache-Control"])
                assertEquals(HtmlSanitizer.EXPECTED_CSP, activeDocResp.responseHeaders["Content-Security-Policy"])
                activeDocResp.data.close()

                val activeCidResp = session.resources.intercept(Uri.parse("${session.baseUrl}$cidPath"))
                assertEquals(200, activeCidResp.statusCode)
                assertEquals("no-store", activeCidResp.responseHeaders["Cache-Control"])
                activeCidResp.data.close()

                val emptyPortResp = session.resources.intercept(Uri.parse("https://body.oamail.invalid:/$sessionId/index.html"))
                assertEquals(403, emptyPortResp.statusCode)
                emptyPortResp.data.close()

                val blockedExtResp = session.resources.intercept(Uri.parse("$httpsHostUrl/direct"))
                assertNotNull(blockedExtResp)
                assertEquals(403, blockedExtResp.statusCode)
                blockedExtResp.data.close()

                // Close session and destroy WebView -> all old internal URLs MUST return 403 immediately.
                session.close()
                assertEquals(403, session.resources.intercept(Uri.parse(session.documentUrl)).statusCode)
                assertEquals(403, session.resources.intercept(Uri.parse("${session.baseUrl}$cidPath")).statusCode)

                scenario.onActivity {
                    webViewRef.get()?.destroySafely()
                }
            }
        }
    }
}
