package moe.flinty.oamail.reader

import android.net.Uri
import android.util.Base64
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.room.Room
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.SocketException
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import moe.flinty.oamail.MainActivity
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.core.SessionStamp
import moe.flinty.oamail.mail.DownloadCoordinator
import moe.flinty.oamail.state.DefaultImagePermissionStore
import moe.flinty.oamail.state.UserStateDatabase
import okhttp3.Dns
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ImageConsentTest {
    private val identity = IdentityKey("https://archive.example/api/v1/", "consent-user")
    private val stamp = SessionStamp(identity, 1L)
    private val mailKey = MailKey(identity, "mail-consent-1")

    private val onePxPng: ByteArray = Base64.decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aK9sAAAAASUVORK5CYII=",
        Base64.DEFAULT,
    )

    private data class RecordedTlsRequest(
        val path: String,
        val headers: Map<String, String>,
        val presentedClientCert: Boolean,
    )

    private class LocalTlsImageServer(
        private val host: String,
        private val pngBytes: ByteArray,
    ) : AutoCloseable {
        val clientCertificates: HandshakeCertificates
        private val serverSocket: SSLServerSocket
        val port: Int get() = serverSocket.localPort
        val recordedRequests = CopyOnWriteArrayList<RecordedTlsRequest>()
        private val running = AtomicBoolean(true)
        private val onPicServed = AtomicReference<CountDownLatch?>(null)
        private val acceptThread: Thread

        init {
            val rootCa = HeldCertificate.Builder()
                .certificateAuthority(0)
                .commonName("OA Mail Test Root CA")
                .build()
            val serverCert = HeldCertificate.Builder()
                .commonName(host)
                .addSubjectAlternativeName(host)
                .signedBy(rootCa)
                .build()
            val serverCerts = HandshakeCertificates.Builder()
                .heldCertificate(serverCert)
                .build()
            clientCertificates = HandshakeCertificates.Builder()
                .addTrustedCertificate(rootCa.certificate)
                .build()

            serverSocket = (
                serverCerts.sslContext().serverSocketFactory.createServerSocket(
                    0,
                    50,
                    InetAddress.getByName("127.0.0.1"),
                ) as SSLServerSocket
                ).apply {
                wantClientAuth = true
            }

            acceptThread = Thread {
                while (running.get()) {
                    val socket = try {
                        serverSocket.accept() as SSLSocket
                    } catch (_: SocketException) {
                        break
                    } catch (_: Exception) {
                        if (!running.get()) break else continue
                    }
                    Thread { handleClient(socket) }.apply {
                        isDaemon = true
                        start()
                    }
                }
            }.apply {
                isDaemon = true
                start()
            }
        }

        fun awaitNextPicRequest(): CountDownLatch {
            val latch = CountDownLatch(1)
            onPicServed.set(latch)
            return latch
        }

        private fun handleClient(socket: SSLSocket) {
            socket.use { tls ->
                runCatching {
                    tls.soTimeout = 5_000
                    tls.startHandshake()
                    val presentedClientCert = runCatching {
                        tls.session.peerCertificates.isNotEmpty()
                    }.getOrDefault(false)

                    val reader = BufferedReader(InputStreamReader(tls.inputStream, StandardCharsets.US_ASCII))
                    val requestLine = reader.readLine() ?: return
                    val parts = requestLine.split(' ')
                    val path = parts.getOrNull(1) ?: "/"
                    val headers = LinkedHashMap<String, String>()
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        val colon = line.indexOf(':')
                        if (colon > 0) {
                            val name = line.substring(0, colon).trim().lowercase(Locale.ROOT)
                            val value = line.substring(colon + 1).trim()
                            headers[name] = value
                        }
                    }

                    recordedRequests.add(RecordedTlsRequest(path, headers, presentedClientCert))
                    val out = tls.outputStream
                    when (path) {
                        "/redirect.png" -> {
                            val resp = buildString {
                                append("HTTP/1.1 302 Found\r\n")
                                append("Location: https://").append(host).append(':').append(port).append("/pic.png\r\n")
                                append("Content-Length: 0\r\n")
                                append("Connection: close\r\n\r\n")
                            }
                            out.write(resp.toByteArray(StandardCharsets.US_ASCII))
                            out.flush()
                        }
                        "/pic.png" -> {
                            val header = buildString {
                                append("HTTP/1.1 200 OK\r\n")
                                append("Content-Type: image/png\r\n")
                                append("Content-Length: ").append(pngBytes.size).append("\r\n")
                                append("Connection: close\r\n\r\n")
                            }
                            out.write(header.toByteArray(StandardCharsets.US_ASCII))
                            out.write(pngBytes)
                            out.flush()
                            onPicServed.get()?.countDown()
                        }
                        else -> {
                            val resp = "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                            out.write(resp.toByteArray(StandardCharsets.US_ASCII))
                            out.flush()
                        }
                    }
                }
            }
        }

        override fun close() {
            running.set(false)
            runCatching { serverSocket.close() }
            runCatching { acceptThread.join(1_000L) }
        }
    }

    @Test
    fun noConsentMakesZeroRequestsAndOnceConsentLoadsAnonymouslyAndExpiresOnClose() {
        val host = "images.example.test"
        LocalTlsImageServer(host, onePxPng).use { server ->
            val html = """<html><body><img src="https://$host:${server.port}/redirect.png" alt="ext"></body></html>"""
            val sanitized = HtmlSanitizer().sanitize(html, emptySet())
            val imagePath = sanitized.externalImages.keys.single()

            val sid = BodyResourceRouter.generateSessionId()
            val router = BodyResourceRouter(
                sessionId = sid,
                openDocument = { ByteArrayInputStream(sanitized.document.toByteArray(StandardCharsets.UTF_8)) },
                externalImages = sanitized.externalImages,
            )
            val session = BodySession(sid, mailKey, router)

            val policyScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val allowedFlow = MutableStateFlow(emptySet<String>())
            val policy = ExternalImagePolicy(allowedFlow, policyScope)
            val loader = ExternalImageLoader(
                policy = policy,
                downloadCoordinator = DownloadCoordinator(maxDownloads = 2),
                stampProvider = { stamp },
                dns = object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> =
                        listOf(InetAddress.getByName("127.0.0.1"))
                },
                sslSocketFactory = server.clientCertificates.sslSocketFactory(),
                trustManager = server.clientCertificates.trustManager,
            )
            loader.attachSession(session, uniqueSender = "sender@example.test", visible = true)

            val presentedLatch = CountDownLatch(1)
            val webViewRef = AtomicReference<SafeBodyWebView?>(null)

            try {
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
                            onPresented = { presentedLatch.countDown() },
                            onExternalLink = {},
                        )
                        webViewRef.set(webView)
                        container.addView(
                            webView,
                            FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT,
                            ),
                        )
                    }

                    assertTrue(presentedLatch.await(15, TimeUnit.SECONDS))
                    Thread.sleep(600L)
                    assertEquals("Without consent, external images must make ZERO network requests", 0, server.recordedRequests.size)
                    assertEquals(403, router.intercept(Uri.parse("${session.baseUrl}$imagePath")).statusCode)

                    // Grant one-time session consent and reload body -> loads across HTTPS redirect anonymously.
                    val picLatch = server.awaitNextPicRequest()
                    policy.allowOnce(session.id)
                    scenario.onActivity { webViewRef.get()?.reloadBody() }

                    assertTrue("Consented external image did not reach TLS server", picLatch.await(15, TimeUnit.SECONDS))
                    Thread.sleep(300L)

                    assertTrue("Expected redirect + final pic requests", server.recordedRequests.size >= 2)
                    for (req in server.recordedRequests) {
                        assertNull("X-API-Key must never be sent", req.headers["x-api-key"])
                        assertNull("Authorization must never be sent", req.headers["authorization"])
                        assertNull("Cookie must never be sent", req.headers["cookie"])
                        assertNull("Referer must never be sent", req.headers["referer"])
                        assertFalse("mTLS client cert must never be presented", req.presentedClientCert)
                    }

                    val served = router.intercept(Uri.parse("${session.baseUrl}$imagePath"))
                    assertEquals(200, served.statusCode)
                    assertEquals("no-store", served.responseHeaders["Cache-Control"])
                    served.data.close()

                    // Closing the session immediately invalidates one-time consent and old resource mappings.
                    loader.closeSession(session)
                    session.close()
                    assertFalse(policy.isAllowed(session.id, "sender@example.test"))
                    assertEquals(403, router.intercept(Uri.parse("${session.baseUrl}$imagePath")).statusCode)

                    scenario.onActivity { webViewRef.get()?.destroySafely() }
                }
            } finally {
                loader.close()
                policy.close()
                policyScope.cancel()
            }
        }
    }

    @Test
    fun persistentConsentMatchesExactSenderOnlyAndRevocationImmediatelyStopsRequests() {
        val host = "persist.example.test"
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val userStateDb = Room.inMemoryDatabaseBuilder(context, UserStateDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val store = DefaultImagePermissionStore(identity, userStateDb)
        val policyScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val policy = ExternalImagePolicy(store, policyScope)

        LocalTlsImageServer(host, onePxPng).use { server ->
            val loader = ExternalImageLoader(
                policy = policy,
                downloadCoordinator = DownloadCoordinator(maxDownloads = 2),
                stampProvider = { stamp },
                dns = object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> =
                        listOf(InetAddress.getByName("127.0.0.1"))
                },
                sslSocketFactory = server.clientCertificates.sslSocketFactory(),
                trustManager = server.clientCertificates.trustManager,
            )

            try {
                runBlocking { store.allow("Alice+news@example.test") }
                awaitCondition(5_000L) { policy.isPersistedAllowed("Alice+news@EXAMPLE.TEST") }
                assertFalse("Different local-part case must not be permitted", policy.isPersistedAllowed("alice+news@example.test"))

                // Session with non-matching local-part case gets 403 and makes ZERO requests.
                val html = """<html><body><img src="https://$host:${server.port}/pic.png" alt="ext"></body></html>"""
                val sanitized = HtmlSanitizer().sanitize(html, emptySet())
                val imagePath = sanitized.externalImages.keys.single()

                val mismatchSid = BodyResourceRouter.generateSessionId()
                val mismatchRouter = BodyResourceRouter(
                    sessionId = mismatchSid,
                    openDocument = { ByteArrayInputStream(sanitized.document.toByteArray(StandardCharsets.UTF_8)) },
                    externalImages = sanitized.externalImages,
                )
                val mismatchSession = BodySession(mismatchSid, mailKey, mismatchRouter)
                loader.attachSession(mismatchSession, uniqueSender = "alice+news@example.test", visible = true)
                assertEquals(403, mismatchRouter.intercept(Uri.parse("${mismatchSession.baseUrl}$imagePath")).statusCode)
                assertEquals(0, server.recordedRequests.size)
                loader.closeSession(mismatchSession)
                mismatchSession.close()

                // Session with exact sender loads via real WebView; revoking stops subsequent loads immediately.
                val matchSid = BodyResourceRouter.generateSessionId()
                val matchRouter = BodyResourceRouter(
                    sessionId = matchSid,
                    openDocument = { ByteArrayInputStream(sanitized.document.toByteArray(StandardCharsets.UTF_8)) },
                    externalImages = sanitized.externalImages,
                )
                val matchSession = BodySession(matchSid, mailKey, matchRouter)
                loader.attachSession(matchSession, uniqueSender = "Alice+news@EXAMPLE.TEST", visible = true)

                val picLatch = server.awaitNextPicRequest()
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
                            session = matchSession,
                            onPresented = {},
                            onExternalLink = {},
                        )
                        webViewRef.set(webView)
                        container.addView(
                            webView,
                            FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT,
                            ),
                        )
                    }

                    assertTrue("Persisted exact-sender image did not load", picLatch.await(15, TimeUnit.SECONDS))
                    val requestsBeforeRevoke = server.recordedRequests.size
                    assertTrue(requestsBeforeRevoke >= 1)

                    // Revoke sender -> in-memory session images cleared and router immediately returns 403.
                    runBlocking { store.revoke("Alice+news@example.test") }
                    awaitCondition(5_000L) { !policy.isPersistedAllowed("Alice+news@example.test") }
                    assertEquals(403, matchRouter.intercept(Uri.parse("${matchSession.baseUrl}$imagePath")).statusCode)

                    // Reloading WebView after revocation makes ZERO additional network requests!
                    scenario.onActivity { webViewRef.get()?.reloadBody() }
                    Thread.sleep(600L)
                    assertEquals(requestsBeforeRevoke, server.recordedRequests.size)

                    scenario.onActivity { webViewRef.get()?.destroySafely() }
                }

                loader.closeSession(matchSession)
                matchSession.close()
            } finally {
                loader.close()
                policy.close()
                policyScope.cancel()
                userStateDb.close()
            }
        }
    }

    private fun awaitCondition(timeoutMs: Long, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return
            Thread.sleep(25L)
        }
        assertTrue("Condition was not satisfied within ${timeoutMs}ms", predicate())
    }
}
