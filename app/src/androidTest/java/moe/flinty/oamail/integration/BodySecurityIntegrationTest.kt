package moe.flinty.oamail.integration

import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import android.os.Build
import android.os.Debug
import android.util.Base64
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.widget.FrameLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import moe.flinty.oamail.MainActivity
import moe.flinty.oamail.R
import moe.flinty.oamail.cache.CacheBodyState
import moe.flinty.oamail.cache.CacheObjectKind
import moe.flinty.oamail.cache.CacheTicket
import moe.flinty.oamail.cache.DatabaseFactory
import moe.flinty.oamail.cache.IdentityStorageRuntime
import moe.flinty.oamail.cache.KIB
import moe.flinty.oamail.cache.MIB
import moe.flinty.oamail.cache.MailEntity
import moe.flinty.oamail.cache.ObjectId
import moe.flinty.oamail.connection.ApiClientFactory
import moe.flinty.oamail.connection.CredentialVault
import moe.flinty.oamail.connection.SessionRuntime
import moe.flinty.oamail.connection.TestCertificates
import moe.flinty.oamail.connection.TlsIdentity
import moe.flinty.oamail.connection.normalizeApiBase
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.AttachmentPresence
import moe.flinty.oamail.core.FetchPriority
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.LimitCause
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.core.ReadStatus
import moe.flinty.oamail.core.SessionStamp
import moe.flinty.oamail.mail.ContentLimits
import moe.flinty.oamail.mail.DetailStreamDecoder
import moe.flinty.oamail.mail.DownloadCoordinator
import moe.flinty.oamail.mail.FetchedMime
import moe.flinty.oamail.mail.ListQuery
import moe.flinty.oamail.mail.MailRepository
import moe.flinty.oamail.mail.MailSummary
import moe.flinty.oamail.mail.MailWindow
import moe.flinty.oamail.mail.MetadataCompleteness
import moe.flinty.oamail.mail.RemoteContentSource
import moe.flinty.oamail.mail.detailResponseLimit
import moe.flinty.oamail.reader.AttachmentRef
import moe.flinty.oamail.reader.BodyResourceRouter
import moe.flinty.oamail.reader.BodySession
import moe.flinty.oamail.reader.CidResourceProvider
import moe.flinty.oamail.reader.DefaultBodyRepository
import moe.flinty.oamail.reader.ExternalImageLoader
import moe.flinty.oamail.reader.ExternalImagePolicy
import moe.flinty.oamail.reader.HtmlComplexityLimitException
import moe.flinty.oamail.reader.HtmlSanitizer
import moe.flinty.oamail.reader.ImageBlockReason
import moe.flinty.oamail.reader.ImageResult
import moe.flinty.oamail.reader.MailHeaders
import moe.flinty.oamail.reader.Mailbox
import moe.flinty.oamail.reader.MimeBudgets
import moe.flinty.oamail.reader.MimeLimitException
import moe.flinty.oamail.reader.MimeParser
import moe.flinty.oamail.reader.PrivateAddressBlockedException
import moe.flinty.oamail.reader.SafeBodyWebView
import moe.flinty.oamail.state.DefaultImagePermissionStore
import moe.flinty.oamail.state.DefaultReadStateStore
import moe.flinty.oamail.state.ReadFacts
import moe.flinty.oamail.ui.toUiError
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.Buffer
import okio.GzipSink
import okio.Sink
import okio.Source
import okio.Timeout
import okio.buffer
import org.jsoup.Jsoup
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BodySecurityIntegrationTest {
    private lateinit var baseContext: Context
    private lateinit var isolatedContext: Context
    private lateinit var tempRoot: File
    private lateinit var vault: CredentialVault
    private lateinit var databaseFactory: DatabaseFactory
    private lateinit var sessionRuntime: SessionRuntime
    private lateinit var storageRuntime: IdentityStorageRuntime
    private val keyAliases = mutableListOf<String>()
    private val servers = mutableListOf<MockWebServer>()

    private val onePxPng: ByteArray = Base64.decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aK9sAAAAASUVORK5CYII=",
        Base64.DEFAULT,
    )

    @Before
    fun setUp() {
        baseContext = ApplicationProvider.getApplicationContext()
        val id = "bodysec-${UUID.randomUUID()}"
        tempRoot = File(baseContext.noBackupFilesDir, id).apply { mkdirs() }
        isolatedContext = object : ContextWrapper(baseContext) {
            override fun getNoBackupFilesDir(): File = tempRoot
            override fun getPackageName(): String = "${baseContext.packageName}.$id"
        }
        keyAliases += "${isolatedContext.packageName}.credentials.v1"
        vault = CredentialVault(isolatedContext)
        databaseFactory = DatabaseFactory(isolatedContext, vault)
        sessionRuntime = SessionRuntime()
        storageRuntime = IdentityStorageRuntime(
            noBackupFilesDir = tempRoot,
            databaseFactory = databaseFactory,
            vault = vault,
            sessionRuntime = sessionRuntime,
        )
    }

    @After
    fun tearDown() {
        servers.forEach { server -> runCatching { server.shutdown() } }
        servers.clear()
        runBlocking { runCatching { storageRuntime.stopAll() } }
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        keyAliases.forEach { alias ->
            runCatching { if (store.containsAlias(alias)) store.deleteEntry(alias) }
        }
        keyAliases.clear()
        tempRoot.deleteRecursively()
    }

    @Test
    fun hostileHtmlBlocksActiveContentByDefaultAndAllowOncePermitsOnlyRewrittenImagesUntilClose() {
        val httpsHost = "images.example.test"
        val (rootCa, serverCerts, clientCerts) = createTlsBundle(httpsHost)
        val httpsRequests = CopyOnWriteArrayList<RecordedRequest>()
        val httpRequests = CopyOnWriteArrayList<RecordedRequest>()
        val pixelServedLatch = AtomicReference<CountDownLatch?>(null)

        val httpsServer = newServer().apply {
            useHttps(serverCerts.sslSocketFactory(), false)
            requestClientAuth()
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    httpsRequests += request
                    return when (request.path) {
                        "/pixel.png" -> {
                            pixelServedLatch.get()?.countDown()
                            MockResponse()
                                .setResponseCode(200)
                                .setHeader("Content-Type", "image/png")
                                .setBody(Buffer().write(onePxPng))
                        }
                        else -> MockResponse().setResponseCode(200).setBody("unexpected-hit")
                    }
                }
            }
            start(InetAddress.getByName("127.0.0.1"), 0)
        }
        val httpServer = newServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    httpRequests += request
                    return MockResponse().setResponseCode(200).setBody("insecure-hit")
                }
            }
            start(InetAddress.getByName("127.0.0.1"), 0)
        }
        assertNotNull(rootCa)

        // Load active-html.eml from instrumentation assets and rebind hosts to local recording servers.
        val fixtureRaw = readSecurityAssetText("active-html.eml")
            .replace("https://blocked.example", "https://$httpsHost:${httpsServer.port}")
            .replace("http://blocked.example", "http://127.0.0.1:${httpServer.port}")

        val identity = IdentityKey("https://archive.example.test/api/v1/", "hostile-user")
        val stamp = SessionStamp(identity, 1L)
        val mailKey = MailKey(identity, "mail-hostile-1")
        val ticket = CacheTicket(stamp, generation = 1L, priority = FetchPriority.FOREGROUND)

        val sink = InMemoryObjectSink()
        val parsed = runBlocking {
            MimeParser(
                writeObject = { _, kind, stream -> sink.write(kind, stream) },
                deleteObject = { id -> sink.delete(id) },
            ).parse(ByteArrayInputStream(fixtureRaw.toByteArray(StandardCharsets.UTF_8)), ticket, emptyList())
        }
        assertNotNull("active-html.eml must parse HTML part", parsed.html)
        val rawHtml = sink.readUtf8(parsed.html!!)

        // RED-proof: verifying our hostile-HTML assertions CATCH unsanitized HTML when HtmlSanitizer is bypassed.
        val bypassCaught = runCatching { assertSanitizedDocumentIsSafe(rawHtml) }.isFailure
        assertTrue("RED-proof: safety verifier must fail when HtmlSanitizer is bypassed", bypassCaught)

        val sanitized = HtmlSanitizer().sanitize(rawHtml, parsed.cid.keys)
        assertSanitizedDocumentIsSafe(sanitized.document)
        assertEquals("Exactly one rewritten HTTPS <img> should survive", 1, sanitized.externalImages.size)
        assertEquals(1, sanitized.blockedHttpImageCount)
        val pixelPath = sanitized.externalImages.keys.single()
        assertEquals("https://$httpsHost:${httpsServer.port}/pixel.png", sanitized.externalImages.getValue(pixelPath).toString())

        val policyScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val policy = ExternalImagePolicy(MutableStateFlow(emptySet()), policyScope)
        val loader = ExternalImageLoader(
            policy = policy,
            downloadCoordinator = DownloadCoordinator(maxDownloads = 2),
            stampProvider = { stamp },
            dns = loopbackDns(),
            sslSocketFactory = clientCerts.sslSocketFactory(),
            trustManager = clientCerts.trustManager,
        )

        fun openSession(): BodySession {
            val sid = BodyResourceRouter.generateSessionId()
            val router = BodyResourceRouter(
                sessionId = sid,
                openDocument = { ByteArrayInputStream(sanitized.document.toByteArray(StandardCharsets.UTF_8)) },
                externalImages = sanitized.externalImages,
            )
            return BodySession(sid, mailKey, router).also {
                loader.attachSession(it, uniqueSender = "Alice+news@example.test", visible = true)
            }
        }

        val session1 = openSession()
        val presentedLatch1 = CountDownLatch(1)
        val externalLinks = CopyOnWriteArrayList<Uri>()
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
                        session = session1,
                        onPresented = { presentedLatch1.countDown() },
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
                    assertThrows(UnsupportedOperationException::class.java) {
                        webView.addJavascriptInterface(Any(), "injectedBridge")
                    }
                }

                assertTrue(
                    "SafeBodyWebView must present sanitized document",
                    presentedLatch1.await(15, TimeUnit.SECONDS),
                )
                Thread.sleep(700L)

                // Default: ZERO script execution, ZERO network hits, ZERO top-level auto-navigation.
                assertEquals("Default load must make ZERO HTTPS hits", 0, httpsRequests.size)
                assertEquals("Default load must make ZERO HTTP hits", 0, httpRequests.size)
                assertTrue("No automatic navigation may fire onExternalLink", externalLinks.isEmpty())
                var currentUrl: String? = null
                scenario.onActivity { currentUrl = webViewRef.get()?.url }
                assertEquals("Top-level WebView URL must stay pinned to internal document", session1.documentUrl, currentUrl)

                // External link gate rejects non-gesture, redirect, popup/dangerous schemes, and internal host.
                assertFalse(SafeBodyWebView.shouldOpenExternalLink(true, false, false, "https://example.test/x", false))
                assertFalse(SafeBodyWebView.shouldOpenExternalLink(true, true, true, "https://example.test/x", false))
                assertFalse(SafeBodyWebView.shouldOpenExternalLink(false, true, false, "https://example.test/x", false))
                assertFalse(SafeBodyWebView.shouldOpenExternalLink(true, true, false, "intent://untrusted/#Intent;end", false))
                assertFalse(SafeBodyWebView.shouldOpenExternalLink(true, true, false, "javascript:alert(1)", false))
                assertFalse(SafeBodyWebView.shouldOpenExternalLink(true, true, false, "file:///etc/hosts", false))
                assertFalse(SafeBodyWebView.shouldOpenExternalLink(true, true, false, "content://provider/item", false))
                assertFalse(SafeBodyWebView.shouldOpenExternalLink(true, true, false, session1.documentUrl, false))
                assertTrue(SafeBodyWebView.shouldOpenExternalLink(true, true, false, "https://example.test/safe", false))

                // allowOnce allows ONLY rewritten <img> anonymous requests; style/iframe/svg/font/srcset/http stay 0!
                val latch = CountDownLatch(1)
                pixelServedLatch.set(latch)
                policy.allowOnce(session1.id)
                scenario.onActivity { webViewRef.get()?.reloadBody() }

                assertTrue("allowOnce rewritten <img> did not reach recording server", latch.await(15, TimeUnit.SECONDS))
                Thread.sleep(500L)

                assertEquals("Plain HTTP server must remain at ZERO hits after allowOnce", 0, httpRequests.size)
                assertTrue("Expected at least one /pixel.png hit", httpsRequests.isNotEmpty())
                for (req in httpsRequests) {
                    assertEquals(
                        "ONLY rewritten /pixel.png may be requested after allowOnce; forbidden hit: ${req.path}",
                        "/pixel.png",
                        req.path,
                    )
                    assertAnonymousImageRequest(req)
                }

                // Close session1 and destroy its WebView BEFORE snapshotting request count, then reopen session2 WITHOUT allowOnce.
                loader.closeSession(session1)
                session1.close()
                scenario.onActivity { webViewRef.get()?.destroySafely() }
                assertEquals(403, session1.resources.intercept(Uri.parse("${session1.baseUrl}$pixelPath")).statusCode)
                assertFalse(policy.isAllowed(session1.id, "Alice+news@example.test"))
                val countAfterSession1 = httpsRequests.size

                val session2 = openSession()
                val presentedLatch2 = CountDownLatch(1)
                val webView2Ref = AtomicReference<SafeBodyWebView?>(null)
                scenario.onActivity { activity ->
                    val container = FrameLayout(activity)
                    activity.setContentView(
                        container,
                        ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        ),
                    )
                    val webView2 = SafeBodyWebView(
                        context = activity,
                        session = session2,
                        onPresented = { presentedLatch2.countDown() },
                        onExternalLink = { uri -> externalLinks += uri },
                    )
                    webView2Ref.set(webView2)
                    container.addView(
                        webView2,
                        FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        ),
                    )
                }

                assertTrue("Reopened session did not present", presentedLatch2.await(15, TimeUnit.SECONDS))
                Thread.sleep(600L)
                assertEquals(
                    "Closing and reopening reading session must reset allowOnce count to 0 new hits",
                    countAfterSession1,
                    httpsRequests.size,
                )
                assertEquals(403, session2.resources.intercept(Uri.parse("${session2.baseUrl}$pixelPath")).statusCode)

                scenario.onActivity { webView2Ref.get()?.destroySafely() }
                loader.closeSession(session2)
                session2.close()
            }
        } finally {
            loader.close()
            policy.close()
            policyScope.cancel()
        }
    }

    @Test
    fun exactSenderPermissionIsScopedToIdentityAndFullLocalPartAndRevocationCancelsInFlightCall(): Unit = runBlocking {
        val host = "sender-scope.example.test"
        val (_, serverCerts, clientCerts) = createTlsBundle(host)
        val slowArrived = CompletableDeferred<Unit>()
        val releaseSlow = CompletableDeferred<Unit>()
        val requestCount = AtomicInteger(0)

        val server = newServer().apply {
            protocols = listOf(Protocol.HTTP_1_1)
            useHttps(serverCerts.sslSocketFactory(), false)
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requestCount.incrementAndGet()
                    return when (request.path) {
                        "/fast.png" -> MockResponse()
                            .setResponseCode(200)
                            .setHeader("Content-Type", "image/png")
                            .setBody(Buffer().write(onePxPng))
                        "/slow.png" -> {
                            slowArrived.complete(Unit)
                            runBlocking { releaseSlow.await() }
                            MockResponse()
                                .setResponseCode(200)
                                .setHeader("Content-Type", "image/png")
                                .setBody(Buffer().write(onePxPng))
                        }
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            start(InetAddress.getByName("127.0.0.1"), 0)
        }

        val identityA = IdentityKey("https://archive-a.example.test/api/v1/", "user-a")
        val identityB = IdentityKey("https://archive-b.example.test/api/v1/", "user-b")
        val stampA = sessionRuntime.activate(identityA)
        val handleA = storageRuntime.getOrOpen(identityA)
        val handleB = storageRuntime.getOrOpen(identityB)
        val storeA = DefaultImagePermissionStore(identityA, handleA.userStateDatabase)
        val storeB = DefaultImagePermissionStore(identityB, handleB.userStateDatabase)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val policyA = ExternalImagePolicy(storeA, scope)
        val policyB = ExternalImagePolicy(storeB, scope)
        val loaderA = ExternalImageLoader(
            policy = policyA,
            downloadCoordinator = DownloadCoordinator(maxDownloads = 2),
            stampProvider = { stampA },
            dns = loopbackDns(),
            sslSocketFactory = clientCerts.sslSocketFactory(),
            trustManager = clientCerts.trustManager,
        )
        val loaderB = ExternalImageLoader(
            policy = policyB,
            downloadCoordinator = DownloadCoordinator(maxDownloads = 2),
            stampProvider = { SessionStamp(identityB, 2L) },
            dns = loopbackDns(),
            sslSocketFactory = clientCerts.sslSocketFactory(),
            trustManager = clientCerts.trustManager,
        )

        val fastId = "image/11111111111111111111111111111111"
        val slowId = "image/22222222222222222222222222222222"
        val fastUrl = "https://$host:${server.port}/fast.png".toHttpUrl()
        val slowUrl = "https://$host:${server.port}/slow.png".toHttpUrl()

        fun createSession(identity: IdentityKey, mailId: String): BodySession {
            val sid = BodyResourceRouter.generateSessionId()
            val router = BodyResourceRouter(
                sessionId = sid,
                openDocument = { ByteArrayInputStream("<html></html>".toByteArray()) },
                externalImages = mapOf(fastId to fastUrl, slowId to slowUrl),
            )
            return BodySession(sid, MailKey(identity, mailId), router)
        }

        try {
            storeA.allow("Alice+news@example.test")
            awaitCondition(5_000L) { policyA.isPersistedAllowed("Alice+news@EXAMPLE.TEST") }

            // 1. Different IdentityKey must NEVER inherit permission for the exact same sender!
            assertFalse("IdentityB must not inherit IdentityA permission", policyB.isPersistedAllowed("Alice+news@example.test"))
            val sessionB = createSession(identityB, "m-b")
            loaderB.attachSession(sessionB, uniqueSender = "Alice+news@example.test", visible = true)
            assertEquals(403, sessionB.resources.intercept(Uri.parse("${sessionB.baseUrl}$fastId")).statusCode)
            loaderB.closeSession(sessionB)
            sessionB.close()

            // 2. Same IdentityKey but different local-part case / stripped subaddress / other user / multi-From -> DENIED!
            val multiFromSender = ExternalImagePolicy.extractUniqueSender(
                MailHeaders(
                    from = listOf(
                        Mailbox("Alice+news@example.test", "Alice"),
                        Mailbox("other@example.test", "Other"),
                    ),
                    to = emptyList(),
                    cc = emptyList(),
                    bcc = emptyList(),
                    subject = null,
                    sentAt = null,
                ),
            )
            assertNull("Multi-From must yield null uniqueSender", multiFromSender)

            for (nonMatchingSender in listOf(
                "alice+news@example.test",
                "Alice@example.test",
                "Alice+other@example.test",
                "Bob@example.test",
                multiFromSender,
            )) {
                val s = createSession(identityA, "m-deny")
                loaderA.attachSession(s, uniqueSender = nonMatchingSender, visible = true)
                assertEquals(
                    "Non-matching sender '$nonMatchingSender' must be blocked",
                    403,
                    s.resources.intercept(Uri.parse("${s.baseUrl}$fastId")).statusCode,
                )
                loaderA.closeSession(s)
                s.close()
            }
            assertEquals("None of the denied identity/local-part probes may hit the network", 0, requestCount.get())

            // 3. Exact match on IdentityA loads /fast.png, then in-flight /slow.png is cancelled on revocation!
            val sessionA = createSession(identityA, "m-allow")
            loaderA.attachSession(sessionA, uniqueSender = "Alice+news@EXAMPLE.TEST", visible = true)

            val loadedFast = loaderA.load(sessionA, fastId, fastUrl)
            assertTrue("Exact sender on IdentityA should load /fast.png, got $loadedFast", loadedFast is ImageResult.Loaded)
            val preRevokeResp = sessionA.resources.intercept(Uri.parse("${sessionA.baseUrl}$fastId"))
            assertEquals(200, preRevokeResp.statusCode)
            preRevokeResp.data.close()

            val slowDeferred = async(Dispatchers.IO) { loaderA.load(sessionA, slowId, slowUrl) }
            withTimeout(5_000L) { slowArrived.await() }

            // Revoke while /slow.png is actively blocked on the server -> cancels in-flight Call BEFORE releaseSlow!
            storeA.revoke("Alice+news@example.test")
            awaitCondition(5_000L) { !policyA.isPersistedAllowed("Alice+news@example.test") }

            val slowOutcome = withTimeout(5_000L) { slowDeferred.await() }
            assertTrue(
                "In-flight Call must be cancelled upon revocation before server completes, got $slowOutcome",
                slowOutcome is ImageResult.Blocked,
            )
            val blockReason = (slowOutcome as ImageResult.Blocked).reason
            assertTrue(
                "Expected REVOKED_OR_CANCELLED or NETWORK_ERROR from cancelled Call, got $blockReason",
                blockReason == ImageBlockReason.REVOKED_OR_CANCELLED || blockReason == ImageBlockReason.NETWORK_ERROR,
            )

            // Old resource map entries (including previously-cached fastId) MUST immediately return 403!
            assertEquals(403, sessionA.resources.intercept(Uri.parse("${sessionA.baseUrl}$fastId")).statusCode)
            assertEquals(403, sessionA.resources.intercept(Uri.parse("${sessionA.baseUrl}$slowId")).statusCode)

            val retryAfterRevoke = loaderA.load(sessionA, fastId, fastUrl)
            assertEquals(ImageBlockReason.NOT_CONSENTED, (retryAfterRevoke as ImageResult.Blocked).reason)

            loaderA.closeSession(sessionA)
            sessionA.close()
        } finally {
            releaseSlow.complete(Unit)
            loaderA.close()
            loaderB.close()
            policyA.close()
            policyB.close()
            scope.cancel()
        }
    }

    @Test
    fun routerRejectsCidTraversalAndDangerousSchemesWithoutArbitraryFileRead(): Unit = runBlocking {
        val sentinelSecret = "OAMAIL_LOCAL_FILE_SECRET_DO_NOT_READ_999"
        val sentinelFile = File(tempRoot, "secret.txt").apply { writeText(sentinelSecret) }

        val fixtureBytes = readSecurityAssetBytes("cid-traversal.eml")
        val identity = IdentityKey("https://archive.example.test/api/v1/", "cid-user")
        val stamp = SessionStamp(identity, 1L)
        val ticket = CacheTicket(stamp, generation = 1L, priority = FetchPriority.FOREGROUND)

        val sink = InMemoryObjectSink()
        val parsed = MimeParser(
            writeObject = { _, kind, stream -> sink.write(kind, stream) },
            deleteObject = { id -> sink.delete(id) },
        ).parse(ByteArrayInputStream(fixtureBytes), ticket, emptyList())

        assertFalse("Traversal CID '../secret.txt' must never enter parsed.cid", "../secret.txt" in parsed.cid)
        assertTrue("Valid CID must enter parsed.cid", "valid-logo@example.test" in parsed.cid)

        val sanitized = HtmlSanitizer().sanitize(sink.readUtf8(parsed.html!!), parsed.cid.keys)
        assertEquals(1, sanitized.cidResources.size)
        val validCidPath = sanitized.cidResources.keys.single()
        assertEquals("valid-logo@example.test", sanitized.cidResources.getValue(validCidPath))
        assertFalse(sanitized.document.contains("../secret.txt"))
        assertFalse(sanitized.document.contains("file:///etc/hosts"))
        assertFalse(sanitized.document.contains("content://"))
        assertFalse(sanitized.document.contains("intent://"))

        val sid = BodyResourceRouter.generateSessionId()
        val otherSid = BodyResourceRouter.generateSessionId()
        val validCidBytes = sink.readBytes(parsed.cid.getValue("valid-logo@example.test"))
        val router = BodyResourceRouter(
            sessionId = sid,
            openDocument = { ByteArrayInputStream(sanitized.document.toByteArray(StandardCharsets.UTF_8)) },
            cidResources = mapOf(
                validCidPath to CidResourceProvider("image/png") { ByteArrayInputStream(validCidBytes) },
            ),
        )

        val maliciousUris = listOf(
            "cid:../secret.txt",
            "cid:..%2f..%2fetc%2fpasswd",
            "https://body.oamail.invalid/$sid/cid/../index.html",
            "https://body.oamail.invalid/$sid/cid/../../etc/hosts",
            "https://body.oamail.invalid/$sid/cid/..%2findex.html",
            "https://body.oamail.invalid/$sid/../$otherSid/index.html",
            "https://body.oamail.invalid/$sid/$validCidPath?leak=1",
            "https://body.oamail.invalid/$sid/$validCidPath#frag",
            "file:///etc/hosts",
            "file://${sentinelFile.absolutePath}",
            "content://${baseContext.packageName}.attachments/lease/${"a".repeat(64)}",
            "intent://untrusted/#Intent;scheme=https;end",
            "javascript:alert(1)",
        )
        for (raw in maliciousUris) {
            val response = router.intercept(Uri.parse(raw))
            val body = response.data.use { it.readBytes() }
            assertEquals("Router must reject '$raw' with 403", 403, response.statusCode)
            assertEquals("Rejected '$raw' must return 0 bytes", 0, body.size)
            assertEquals("no-store", response.responseHeaders["Cache-Control"])
            assertFalse(String(body, StandardCharsets.UTF_8).contains(sentinelSecret))
        }

        // Valid CID resource still serves cleanly with 200 + Cache-Control: no-store.
        val validResp = router.intercept(Uri.parse("${router.baseUrl}$validCidPath"))
        assertEquals(200, validResp.statusCode)
        assertEquals("image/png", validResp.mimeType)
        assertEquals("no-store", validResp.responseHeaders["Cache-Control"])
        assertArrayEquals(validCidBytes, validResp.data.use { it.readBytes() })
        router.close()
    }

    @Test
    fun sameOriginArchiveHttpsImageSendsZeroCredentialsOrClientCert(): Unit = runBlocking {
        val archiveHost = "archive.example.test"
        val (rootCa, serverCerts, clientTrustCerts) = createTlsBundle(archiveHost)
        val recorded = CopyOnWriteArrayList<RecordedRequest>()

        val server = newServer().apply {
            protocols = listOf(Protocol.HTTP_1_1)
            useHttps(serverCerts.sslSocketFactory(), false)
            requestClientAuth()
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    recorded += request
                    return when (request.path) {
                        "/oa/api/v1/users/profile" -> MockResponse()
                            .setResponseCode(200)
                            .setHeader("Content-Type", "application/json")
                            .setBody("""{"id":"same-origin-user"}""")
                        "/oa/api/v1/same-origin-img.png" -> MockResponse()
                            .setResponseCode(200)
                            .setHeader("Content-Type", "image/png")
                            .setBody(Buffer().write(onePxPng))
                        "/oa/api/v1/protected-img.png" -> MockResponse()
                            .setResponseCode(401)
                            .setHeader("WWW-Authenticate", "Bearer realm=\"archive\"")
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            start(InetAddress.getByName("127.0.0.1"), 0)
        }

        val apiBase = normalizeApiBase("https://$archiveHost:${server.port}/oa")
        val apiToken = "same-origin-secret-token-xyz"
        val clientEntry = TestCertificates.leaf(issuer = rootCa)
        val tlsIdentity = TlsIdentity(clientEntry.keyPair.private, clientEntry.chain)

        // 1. Positive control: authenticated API call to this origin DOES present X-API-Key + mTLS client cert!
        val apiSslContext = SSLContext.getInstance("TLS").apply {
            init(tlsIdentity.keyManagers(), arrayOf(clientTrustCerts.trustManager), null)
        }
        val apiClient = ApiClientFactory.create(apiBase, { apiToken }, tlsIdentity)
            .newBuilder()
            .dns(loopbackDns())
            .sslSocketFactory(apiSslContext.socketFactory, clientTrustCerts.trustManager)
            .build()
        try {
            apiClient.newCall(
                Request.Builder()
                    .url(apiBase.newBuilder().addPathSegments("users/profile").build())
                    .header("Cookie", "session=should-be-stripped")
                    .get()
                    .build(),
            ).execute().use { resp ->
                assertEquals(200, resp.code)
            }
        } finally {
            apiClient.dispatcher.cancelAll()
            apiClient.connectionPool.evictAll()
            apiClient.dispatcher.executorService.shutdownNow()
        }

        val apiReq = recorded.single { it.path == "/oa/api/v1/users/profile" }
        assertEquals(apiToken, apiReq.getHeader("X-API-Key"))
        assertNotNull("Positive control: API request must present client cert", apiReq.handshake?.peerPrincipal)

        // RED-proof: our anonymous-image verifier MUST fail if given the authenticated API request!
        val leakDetected = runCatching { assertAnonymousImageRequest(apiReq) }.isFailure
        assertTrue("RED-proof: anonymity verifier must reject requests with X-API-Key or client cert", leakDetected)

        // 2. ExternalImageLoader targeting the EXACT SAME archive origin sends ZERO credentials or client cert!
        val identity = IdentityKey(apiBase.toString(), "same-origin-user")
        val stamp = SessionStamp(identity, 1L)
        val policyScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val policy = ExternalImagePolicy(MutableStateFlow(setOf("sender@example.test")), policyScope)
        val loader = ExternalImageLoader(
            policy = policy,
            downloadCoordinator = DownloadCoordinator(maxDownloads = 2),
            stampProvider = { stamp },
            dns = loopbackDns(),
            sslSocketFactory = clientTrustCerts.sslSocketFactory(),
            trustManager = clientTrustCerts.trustManager,
        )

        try {
            awaitCondition(5_000L) { policy.isPersistedAllowed("sender@example.test") }
            val sid = BodyResourceRouter.generateSessionId()
            val imgUrl = "https://$archiveHost:${server.port}/oa/api/v1/same-origin-img.png".toHttpUrl()
            val protectedUrl = "https://$archiveHost:${server.port}/oa/api/v1/protected-img.png".toHttpUrl()
            val router = BodyResourceRouter(
                sessionId = sid,
                openDocument = { ByteArrayInputStream("<html></html>".toByteArray()) },
                externalImages = mapOf("image/same" to imgUrl, "image/prot" to protectedUrl),
            )
            val session = BodySession(sid, MailKey(identity, "m-same-origin"), router)
            loader.attachSession(session, uniqueSender = "sender@example.test", visible = true)

            val loaded = loader.load(session, "image/same", imgUrl)
            assertTrue("Expected Loaded for same-origin public image, got $loaded", loaded is ImageResult.Loaded)
            val imgReq = recorded.single { it.path == "/oa/api/v1/same-origin-img.png" }
            assertAnonymousImageRequest(imgReq)

            val denied = loader.load(session, "image/prot", protectedUrl)
            assertEquals(ImageBlockReason.HTTP_ERROR, (denied as ImageResult.Blocked).reason)
            val protReq = recorded.single { it.path == "/oa/api/v1/protected-img.png" }
            assertAnonymousImageRequest(protReq)

            loader.closeSession(session)
            session.close()
        } finally {
            loader.close()
            policy.close()
            policyScope.cancel()
        }
    }

    @Test
    fun insecureHttpPrivateRedirectsAndMixedDnsAreRejectedBeforeRequest(): Unit = runBlocking {
        val publicHost = "public-redirect.example.test"
        val (_, serverCerts, clientCerts) = createTlsBundle(publicHost)
        val privateHits = AtomicInteger(0)

        val privateServer = newServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    privateHits.incrementAndGet()
                    return MockResponse().setResponseCode(200).setBody("private-secret")
                }
            }
            start(InetAddress.getByName("127.0.0.1"), 0)
        }

        val publicServer = newServer().apply {
            useHttps(serverCerts.sslSocketFactory(), false)
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                    "/to-loopback" -> MockResponse()
                        .setResponseCode(302)
                        .setHeader("Location", "https://127.0.0.1:${privateServer.port}/secret.png")
                    "/to-rfc1918" -> MockResponse()
                        .setResponseCode(302)
                        .setHeader("Location", "https://10.0.0.8/secret.png")
                    "/to-metadata" -> MockResponse()
                        .setResponseCode(302)
                        .setHeader("Location", "https://169.254.169.254/latest/meta-data")
                    "/to-ipv6-loopback" -> MockResponse()
                        .setResponseCode(302)
                        .setHeader("Location", "https://[::1]/secret.png")
                    "/to-private-dns" -> MockResponse()
                        .setResponseCode(302)
                        .setHeader("Location", "https://rebind-private.example.test:${privateServer.port}/secret.png")
                    "/to-mixed-dns" -> MockResponse()
                        .setResponseCode(302)
                        .setHeader("Location", "https://mixed-dns.example.test:${privateServer.port}/secret.png")
                    "/to-http" -> MockResponse()
                        .setResponseCode(302)
                        .setHeader("Location", "http://127.0.0.1:${privateServer.port}/downgraded.png")
                    else -> MockResponse().setResponseCode(404)
                }
            }
            start(InetAddress.getByName("127.0.0.1"), 0)
        }

        val rawMixedDelegate = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = when (hostname) {
                "mixed-dns.example.test" -> listOf(
                    InetAddress.getByName("93.184.216.34"),
                    InetAddress.getByName("127.0.0.1"),
                )
                "mixed-rfc1918.example.test" -> listOf(
                    InetAddress.getByName("93.184.216.34"),
                    InetAddress.getByName("10.0.0.5"),
                )
                "rebind-private.example.test" -> listOf(InetAddress.getByName("192.168.1.50"))
                else -> listOf(InetAddress.getByName("93.184.216.34"))
            }
        }
        val guardedDns = ExternalImageLoader.PublicOnlyDns(rawMixedDelegate)

        // RED-proof: raw DNS returns the private address when PublicOnlyDns is bypassed; PublicOnlyDns rejects it!
        assertTrue(
            "RED-proof: raw delegate includes loopback/private IP",
            rawMixedDelegate.lookup("mixed-dns.example.test").any { it.isLoopbackAddress },
        )
        assertThrows(PrivateAddressBlockedException::class.java) {
            guardedDns.lookup("mixed-dns.example.test")
        }
        assertThrows(PrivateAddressBlockedException::class.java) {
            guardedDns.lookup("mixed-rfc1918.example.test")
        }

        val hybridTestDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = when (hostname) {
                publicHost -> listOf(InetAddress.getByName("127.0.0.1"))
                else -> guardedDns.lookup(hostname)
            }
        }

        val identity = IdentityKey("https://archive.example.test/api/v1/", "ssrf-user")
        val stamp = SessionStamp(identity, 1L)
        val policyScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val policy = ExternalImagePolicy(MutableStateFlow(setOf("sender@example.test")), policyScope)
        val loader = ExternalImageLoader(
            policy = policy,
            downloadCoordinator = DownloadCoordinator(maxDownloads = 2),
            stampProvider = { stamp },
            dns = hybridTestDns,
            sslSocketFactory = clientCerts.sslSocketFactory(),
            trustManager = clientCerts.trustManager,
        )

        try {
            awaitCondition(5_000L) { policy.isPersistedAllowed("sender@example.test") }
            val sid = BodyResourceRouter.generateSessionId()
            val router = BodyResourceRouter(
                sessionId = sid,
                openDocument = { ByteArrayInputStream("<html></html>".toByteArray()) },
            )
            val session = BodySession(sid, MailKey(identity, "m-ssrf"), router)
            loader.attachSession(session, uniqueSender = "sender@example.test", visible = true)

            // 1. Direct HTTP image URL rejected BEFORE request.
            val httpRes = loader.load(session, "image/http", "http://127.0.0.1:${privateServer.port}/plain.png".toHttpUrl())
            assertEquals(ImageBlockReason.INSECURE_SCHEME, (httpRes as ImageResult.Blocked).reason)

            // 2. Direct mixed public+private DNS URL rejected BEFORE request.
            val mixedDirect = loader.load(
                session,
                "image/mixed-direct",
                "https://mixed-dns.example.test:${privateServer.port}/secret.png".toHttpUrl(),
            )
            assertEquals(ImageBlockReason.PRIVATE_NETWORK, (mixedDirect as ImageResult.Blocked).reason)

            // 3. Redirects to loopback, RFC1918, metadata IP, IPv6 loopback, private DNS, mixed DNS, and HTTP downgrade.
            for ((path, expected) in listOf(
                "/to-loopback" to ImageBlockReason.PRIVATE_NETWORK,
                "/to-rfc1918" to ImageBlockReason.PRIVATE_NETWORK,
                "/to-metadata" to ImageBlockReason.PRIVATE_NETWORK,
                "/to-ipv6-loopback" to ImageBlockReason.PRIVATE_NETWORK,
                "/to-private-dns" to ImageBlockReason.PRIVATE_NETWORK,
                "/to-mixed-dns" to ImageBlockReason.PRIVATE_NETWORK,
                "/to-http" to ImageBlockReason.INSECURE_SCHEME,
            )) {
                val res = loader.load(session, "image$path", "https://$publicHost:${publicServer.port}$path".toHttpUrl())
                assertTrue("Expected Blocked for $path, got $res", res is ImageResult.Blocked)
                assertEquals("Wrong block reason for $path", expected, (res as ImageResult.Blocked).reason)
            }

            assertEquals("Private endpoint MUST have ZERO hits across all probes", 0, privateHits.get())

            loader.closeSession(session)
            session.close()
        } finally {
            loader.close()
            policy.close()
            policyScope.cancel()
        }
    }

    @Test
    fun mimeHtmlAndDetailBudgetsEnforceExactBoundariesWithBoundedAndroidMemoryAndNeverMarkRead(): Unit = runBlocking {
        // Verify oversized-body.eml descriptor matches production security constants.
        val descriptorText = readSecurityAssetText("oversized-body.eml")
        assertTrue(descriptorText.contains("X-Budget-Decoded-Bytes: ${MimeBudgets.DEFAULT_MAX_DECODED_BYTES}"))
        assertTrue(descriptorText.contains("X-Budget-Single-Body-Bytes: ${MimeBudgets.DEFAULT_MAX_BODY_TEXT_BYTES}"))
        assertTrue(descriptorText.contains("X-Budget-Raw-Tag-Openers: ${HtmlSanitizer.MAX_RAW_TAG_OPENERS}"))
        assertTrue(descriptorText.contains("X-Budget-Max-Parts: ${MimeBudgets.DEFAULT_MAX_PARTS}"))
        assertTrue(descriptorText.contains("X-Budget-Max-Depth: ${MimeBudgets.DEFAULT_MAX_DEPTH}"))

        val identity = IdentityKey("https://archive.example.test/api/v1/", "budget-user")
        val stamp = sessionRuntime.activate(identity)
        val ticket = CacheTicket(stamp, generation = 1L, priority = FetchPriority.FOREGROUND)

        // 1. Nesting depth (16): deep-multipart.eml (17) fails; boundary-1 (15) & boundary (16) pass; boundary+1 (17) fails.
        val deepAsset = readSecurityAssetBytes("deep-multipart.eml")
        assertThrows(MimeLimitException::class.java) {
            runBlocking {
                discardingMimeParser().parse(ByteArrayInputStream(deepAsset), ticket, emptyList())
            }
        }
        val depth15 = discardingMimeParser().parse(ByteArrayInputStream(buildNestedMultipartMime(15)), ticket, emptyList())
        assertNotNull(depth15.text)
        val depth16 = discardingMimeParser().parse(ByteArrayInputStream(buildNestedMultipartMime(16)), ticket, emptyList())
        assertNotNull(depth16.text)
        assertThrows(MimeLimitException::class.java) {
            runBlocking {
                discardingMimeParser().parse(ByteArrayInputStream(buildNestedMultipartMime(17)), ticket, emptyList())
            }
        }

        // 2. Part count (512): 1 multipart container + N children = 1 + N parts.
        //    510 children -> 511 parts (boundary-1), 511 -> 512 (boundary), 512 -> 513 (boundary+1).
        val parts511 = discardingMimeParser().parse(ByteArrayInputStream(buildFlatMultipartMime(510)), ticket, emptyList())
        assertNotNull(parts511.text)
        val parts512 = discardingMimeParser().parse(ByteArrayInputStream(buildFlatMultipartMime(511)), ticket, emptyList())
        assertNotNull(parts512.text)
        assertThrows(MimeLimitException::class.java) {
            runBlocking {
                discardingMimeParser().parse(ByteArrayInputStream(buildFlatMultipartMime(512)), ticket, emptyList())
            }
        }

        // 3. Decoded MIME budget (128 MiB) via O(1)-RAM streaming generator at boundary-1 / boundary / boundary+1.
        val decodedCap = MimeBudgets.DEFAULT_MAX_DECODED_BYTES
        assertEquals(128L * MIB, decodedCap)
        val memoryTracker = AndroidMemoryTracker()
        memoryTracker.captureBaseline()

        val parsedMinus1 = discardingMimeParser(memoryTracker).parse(
            StreamingBinaryAttachmentMimeInputStream(decodedCap - 1L),
            ticket,
            emptyList(),
        )
        assertEquals(decodedCap - 1L, (parsedMinus1.attachments.single() as AttachmentRef.Embedded).sizeBytes)

        val parsedExact = discardingMimeParser(memoryTracker).parse(
            StreamingBinaryAttachmentMimeInputStream(decodedCap),
            ticket,
            emptyList(),
        )
        assertEquals(decodedCap, (parsedExact.attachments.single() as AttachmentRef.Embedded).sizeBytes)

        assertThrows(MimeLimitException::class.java) {
            runBlocking {
                discardingMimeParser(memoryTracker).parse(
                    StreamingBinaryAttachmentMimeInputStream(decodedCap + 1L),
                    ticket,
                    emptyList(),
                )
            }
        }
        memoryTracker.sample()
        assertTrue(
            "Streaming 128 MiB MIME must keep Android heap growth bounded (javaDelta=${memoryTracker.peakJavaDeltaBytes}, nativeDelta=${memoryTracker.peakNativeDeltaBytes})",
            memoryTracker.peakJavaDeltaBytes < 64L * MIB && memoryTracker.peakNativeDeltaBytes < 64L * MIB,
        )

        // 4. Single body budget (4 MiB) on MimeParser (plain text) & HtmlSanitizer (input + output).
        val bodyCap = MimeBudgets.DEFAULT_MAX_BODY_TEXT_BYTES.toInt()
        assertEquals(4 * MIB.toInt(), bodyCap)
        val plainMinus1 = discardingMimeParser().parse(StreamingPlainTextMimeInputStream(bodyCap - 1), ticket, emptyList())
        assertNotNull(plainMinus1.text)
        val plainExact = discardingMimeParser().parse(StreamingPlainTextMimeInputStream(bodyCap), ticket, emptyList())
        assertNotNull(plainExact.text)
        assertThrows(MimeLimitException::class.java) {
            runBlocking {
                discardingMimeParser().parse(StreamingPlainTextMimeInputStream(bodyCap + 1), ticket, emptyList())
            }
        }

        val sanitizer = HtmlSanitizer()
        // HtmlSanitizer input boundary using HTML comment so output stays tiny while input hits exact 4 MiB.
        val commentOverhead = "<!--".length + "-->".length
        assertNotNull(sanitizer.sanitize("<!--" + "a".repeat(bodyCap - commentOverhead - 1) + "-->", emptySet()))
        assertNotNull(sanitizer.sanitize("<!--" + "a".repeat(bodyCap - commentOverhead) + "-->", emptySet()))
        assertThrows(HtmlComplexityLimitException::class.java) {
            sanitizer.sanitize("<!--" + "a".repeat(bodyCap - commentOverhead + 1) + "-->", emptySet())
        }
        // HtmlSanitizer output boundary at exact 4 MiB - 1 / 4 MiB / 4 MiB + 1.
        val shellBytes = sanitizer.sanitize("", emptySet()).document.toByteArray(StandardCharsets.UTF_8).size
        val outMinus1 = sanitizer.sanitize("x".repeat(bodyCap - shellBytes - 1), emptySet())
        assertEquals(bodyCap - 1, outMinus1.document.toByteArray(StandardCharsets.UTF_8).size)
        val outExact = sanitizer.sanitize("x".repeat(bodyCap - shellBytes), emptySet())
        assertEquals(bodyCap, outExact.document.toByteArray(StandardCharsets.UTF_8).size)
        assertThrows(HtmlComplexityLimitException::class.java) {
            sanitizer.sanitize("x".repeat(bodyCap - shellBytes + 1), emptySet())
        }

        // 5. Raw '<' count (100,000) at boundary-1 / boundary / boundary+1.
        val tagCap = HtmlSanitizer.MAX_RAW_TAG_OPENERS
        assertEquals(100_000, tagCap)
        val tagsAtMinus1 = "<b></b>".repeat((tagCap / 2) - 1) + "<"
        assertEquals(tagCap - 1, tagsAtMinus1.count { it == '<' })
        assertNotNull(sanitizer.sanitize(tagsAtMinus1, emptySet()))
        val tagsAtCap = "<b></b>".repeat(tagCap / 2)
        assertEquals(tagCap, tagsAtCap.count { it == '<' })
        assertNotNull(sanitizer.sanitize(tagsAtCap, emptySet()))
        val tagsOverCap = "<b></b>".repeat(tagCap / 2) + "<"
        assertEquals(tagCap + 1, tagsOverCap.count { it == '<' })
        assertThrows(HtmlComplexityLimitException::class.java) {
            sanitizer.sanitize(tagsOverCap, emptySet())
        }

        // 6. Huge raw integer array & gzip bomb via DetailStreamDecoder and RemoteContentSource.
        val detailDecoder = DetailStreamDecoder(identity)
        val prefetchMimeCap = 5L * MIB
        val prefetchRespCap = detailResponseLimit(prefetchMimeCap)
        assertEquals(32L * MIB, prefetchRespCap)
        val detailLimits = ContentLimits(mimeBytes = prefetchMimeCap, responseBytes = prefetchRespCap)

        // Exact raw integer array MIME byte boundaries (5 MiB - 1 / 5 MiB / 5 MiB + 1) via O(1)-RAM streaming Source!
        val detailMemTracker = AndroidMemoryTracker().apply { captureBaseline() }
        val decMinus1 = detailDecoder.decode(
            StreamingDetailBufferJsonSource(prefetchMimeCap - 1L).buffer(),
            DiscardingCountingSink(detailMemTracker),
            detailLimits,
        )
        assertEquals(prefetchMimeCap - 1L, decMinus1.mimeBytes)

        val decExact = detailDecoder.decode(
            StreamingDetailBufferJsonSource(prefetchMimeCap).buffer(),
            DiscardingCountingSink(detailMemTracker),
            detailLimits,
        )
        assertEquals(prefetchMimeCap, decExact.mimeBytes)

        val overMimeErr = assertThrows(AppFailureException::class.java) {
            detailDecoder.decode(
                StreamingDetailBufferJsonSource(prefetchMimeCap + 1L).buffer(),
                DiscardingCountingSink(detailMemTracker),
                detailLimits,
            )
        }
        assertEquals(AppFailure.Limit, overMimeErr.failure)
        assertEquals(LimitCause.CONTENT_SIZE, overMimeErr.limitCause)

        // Exact decompressed JSON responseBytes boundaries (boundary-1 / boundary / boundary+1).
        val baseJson = """{"id":"m1","ingestionSourceId":"s1","raw":{"type":"Buffer","data":[65,66,67]}}"""
        val respLimit = baseJson.toByteArray(StandardCharsets.UTF_8).size.toLong() + 1L
        assertEquals(
            3L,
            detailDecoder.decode(Buffer().writeUtf8(baseJson), Buffer(), ContentLimits(3L, respLimit)).mimeBytes,
        )
        assertEquals(
            3L,
            detailDecoder.decode(Buffer().writeUtf8("$baseJson "), Buffer(), ContentLimits(3L, respLimit)).mimeBytes,
        )
        val overRespErr = assertThrows(AppFailureException::class.java) {
            detailDecoder.decode(Buffer().writeUtf8("$baseJson  "), Buffer(), ContentLimits(3L, respLimit))
        }
        assertEquals(AppFailure.Limit, overRespErr.failure)

        // Gzip bomb (~40 KiB compressed -> >32 MiB decompressed) over HTTPS MockWebServer via RemoteContentSource!
        val apiHost = "gzip.example.test"
        val (_, apiServerCerts, apiClientCerts) = createTlsBundle(apiHost)
        val gzipBomb = Buffer()
        GzipSink(gzipBomb).buffer().use { out ->
            out.writeUtf8("""{"id":"m-bomb","ingestionSourceId":"s1","raw":{"type":"Buffer","data":[""")
            val block = "0,".repeat(4_096)
            repeat(4_200) { out.writeUtf8(block) } // ~33 MiB decompressed JSON > 32 MiB response limit
            out.writeUtf8("""0]}}""")
        }
        assertTrue("Gzip bomb fixture must stay tiny on wire", gzipBomb.size < 256L * KIB)

        val gzipServer = newServer().apply {
            useHttps(apiServerCerts.sslSocketFactory(), false)
            enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/json")
                    .setHeader("Content-Encoding", "gzip")
                    .setBody(gzipBomb),
            )
            start(InetAddress.getByName("127.0.0.1"), 0)
        }
        val gzipApiBase = normalizeApiBase("https://$apiHost:${gzipServer.port}/oa")
        val gzipStamp = SessionStamp(IdentityKey(gzipApiBase.toString(), "gzip-user"), 1L)
        val gzipClient = ApiClientFactory.create(gzipApiBase, { "gzip-token" }, null, callTimeoutSeconds = null)
            .newBuilder()
            .dns(loopbackDns())
            .sslSocketFactory(apiClientCerts.sslSocketFactory(), apiClientCerts.trustManager)
            .build()
        try {
            val remoteSource = RemoteContentSource(
                clientFor = { gzipClient },
                clock = Clock.fixed(Instant.parse("2026-12-08T12:00:00Z"), ZoneOffset.UTC),
            )
            val gzipSink = DiscardingCountingSink(detailMemTracker)
            val gzipErr = try {
                remoteSource.detail(gzipStamp, "m-bomb", detailLimits, gzipSink)
                throw AssertionError("Expected gzip bomb to fail with Limit")
            } catch (ex: AppFailureException) {
                ex
            }
            assertEquals(AppFailure.Limit, gzipErr.failure)
            assertTrue("Gzip bomb failure must close mimeSink", gzipSink.closed)
            detailMemTracker.sample()
            assertTrue(
                "Gzip bomb / integer array streaming must keep Android memory bounded",
                detailMemTracker.peakJavaDeltaBytes < 64L * MIB && detailMemTracker.peakNativeDeltaBytes < 64L * MIB,
            )
        } finally {
            gzipClient.dispatcher.cancelAll()
            gzipClient.connectionPool.evictAll()
            gzipClient.dispatcher.executorService.shutdownNow()
        }

        // 7. End-to-end DefaultBodyRepository + real encrypted DB + ReadStateStore:
        //    malformed MIME / deep-multipart / tag-bomb -> explainable error, NOT READY, NOT marked read!
        val handle = storageRuntime.getOrOpen(identity)
        val baseline = Instant.parse("2026-12-08T10:00:00Z")
        val postBaselineSent = Instant.parse("2026-12-08T11:00:00Z")
        val postBaselineArchived = Instant.parse("2026-12-08T11:01:00Z")
        val readStore = DefaultReadStateStore(identity, baseline, handle.userStateDatabase)

        val failureCases = listOf(
            Triple(
                "m-malformed",
                "From: a@example.test\r\nSubject: Bad\r\nContent-Type: multipart/mixed\r\n\r\nmissing boundary".toByteArray(),
                AppFailure.CorruptContent,
            ),
            Triple("m-deep-17", deepAsset, AppFailure.Limit),
            Triple(
                "m-tag-bomb",
                ("From: a@example.test\r\nSubject: Bomb\r\nContent-Type: text/html; charset=UTF-8\r\n\r\n" + tagsOverCap)
                    .toByteArray(StandardCharsets.UTF_8),
                AppFailure.Limit,
            ),
        )

        val mimeByMailId = failureCases.associate { (id, bytes, _) -> id to bytes }
        val seedTicket = handle.cacheManager.ticket(stamp, FetchPriority.FOREGROUND)
        handle.cacheManager.writeMetadata(seedTicket, growthPages = 12) { db ->
            for ((mailId, _, _) in failureCases) {
                db.mailDao().upsert(
                    MailEntity(
                        id = mailId,
                        sourceId = "src-1",
                        sentAtMillis = postBaselineSent.toEpochMilli(),
                        archivedAtMillis = postBaselineArchived.toEpochMilli(),
                        subject = "Subject $mailId",
                        senderAddress = "sender@example.test",
                        senderName = "Sender",
                        recipientsJson = "[]",
                        attachmentPresence = AttachmentPresence.UNKNOWN,
                        sizeBytes = 1024L,
                        storagePath = null,
                        completeness = "DETAIL",
                        bodyState = CacheBodyState.METADATA_ONLY,
                        searchText = "Subject $mailId",
                        searchFolded = "subject $mailId",
                        lastAccessMillis = postBaselineArchived.toEpochMilli(),
                        openedByUser = false,
                        prefetchedAtMillis = null,
                    ),
                )
            }
        }

        val fakeMailRepo = object : MailRepository {
            override fun list(query: ListQuery): Flow<MailWindow> = emptyFlow()
            override suspend fun loadNext() = Unit
            override suspend fun refresh() = Unit
            override suspend fun retryFailed() = Unit
            override suspend fun fetchMime(key: MailKey, priority: FetchPriority): FetchedMime {
                val activeTicket = handle.cacheManager.ticket(stamp, priority)
                val raw = mimeByMailId.getValue(key.id)
                val objId = handle.objectStore.write(activeTicket, CacheObjectKind.MIME, ByteArrayInputStream(raw))
                return FetchedMime(
                    ticket = activeTicket,
                    metadata = MailSummary(
                        key = key,
                        sourceId = "src-1",
                        subject = "Subject ${key.id}",
                        senderAddress = "sender@example.test",
                        senderName = "Sender",
                        recipients = emptyList(),
                        sentAt = postBaselineSent,
                        archivedAt = postBaselineArchived,
                        sizeBytes = raw.size.toLong(),
                        storagePath = null,
                        attachments = AttachmentPresence.UNKNOWN,
                        completeness = MetadataCompleteness.DETAIL,
                    ),
                    attachments = emptyList(),
                    objectId = objId,
                )
            }
        }

        val bodyRepo = DefaultBodyRepository(
            mailRepository = fakeMailRepo,
            currentStamp = { stamp },
            storageHandleFor = storageRuntime::getOrOpen,
        )

        val facts = ReadFacts(sentAt = postBaselineSent, archivedAt = postBaselineArchived)
        for ((mailId, _, expectedFailure) in failureCases) {
            val key = MailKey(identity, mailId)
            assertEquals(ReadStatus.UNREAD, readStore.observe(key, facts).first())
            val thrown = try {
                bodyRepo.ensureBody(key, FetchPriority.FOREGROUND)
                throw AssertionError("Expected $expectedFailure for $mailId")
            } catch (ex: AppFailureException) {
                ex
            }
            assertEquals("Wrong failure for $mailId", expectedFailure, thrown.failure)
            val uiErr = thrown.toUiError()
            assertNotEquals("Error must map to explainable UI message", R.string.error_unknown, uiErr.messageRes)
            assertTrue(baseContext.getString(uiErr.messageRes).isNotBlank())

            val mailRow = handle.cacheManager.readExistingCache(stamp) { db -> db.mailDao().findById(mailId) }
            val manifestRow = handle.cacheManager.readExistingCache(stamp) { db -> db.bodyManifestDao().findByMailId(mailId) }
            assertEquals("Failed body $mailId must stay METADATA_ONLY (not READY)", CacheBodyState.METADATA_ONLY, mailRow?.bodyState)
            assertNull("Failed body $mailId must not commit manifest", manifestRow)
            assertEquals("Failed body $mailId must remain UNREAD", ReadStatus.UNREAD, readStore.observe(key, facts).first())
        }
        assertTrue(
            "No staging files should remain after failed parses",
            handle.cacheManager.cacheFiles.stagingDir.listFiles().isNullOrEmpty(),
        )
    }

    @Test
    fun externalImageEncodedSizeAndPixelCapsEnforceExactBoundaries(): Unit = runBlocking {
        val host = "img-limits.example.test"
        val (_, serverCerts, clientCerts) = createTlsBundle(host)
        val encodedCap = ExternalImageLoader.DEFAULT_MAX_IMAGE_ENCODED_BYTES
        val pixelCap = ExternalImageLoader.DEFAULT_MAX_IMAGE_PIXELS
        assertEquals(8L * MIB, encodedCap)
        assertEquals(16_000_000L, pixelCap)
        assertEquals(32L * MIB, ExternalImageLoader.DEFAULT_MAX_CONCURRENT_DECODED_BYTES)

        val server = newServer().apply {
            protocols = listOf(Protocol.HTTP_1_1)
            useHttps(serverCerts.sslSocketFactory(), false)
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                    "/size-minus-1.png" -> MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "image/png")
                        .setChunkedBody(buildPaddedPngBuffer(encodedCap - 1L), 65_536)
                    "/size-exact.png" -> MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "image/png")
                        .setChunkedBody(buildPaddedPngBuffer(encodedCap), 65_536)
                    "/size-plus-1-chunked.png" -> MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "image/png")
                        .setHeader("Connection", "close")
                        .setChunkedBody(buildPaddedPngBuffer(encodedCap + 1L), 65_536)
                    "/size-plus-1-cl.png" -> MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "image/png")
                        .setHeader("Connection", "close")
                        .setBody(Buffer().write(fakePngHeader(1, 1)))
                        .setHeader("Content-Length", (encodedCap + 1L).toString())
                    "/px-under.png" -> MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "image/png")
                        .setBody(Buffer().write(fakePngWithIend(3_999, 4_000))) // 15,996,000 px
                    "/px-exact.png" -> MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "image/png")
                        .setBody(Buffer().write(fakePngWithIend(4_000, 4_000))) // 16,000,000 px
                    "/px-over.png" -> MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "image/png")
                        .setBody(Buffer().write(fakePngWithIend(4_000, 4_001))) // 16,004,000 px > 16 MP
                    "/dec-ok.png" -> MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "image/png")
                        .setBody(Buffer().write(fakePngWithIend(2_896, 2_896))) // 33,547,264 B <= 32 MiB
                    "/px-over.jpg" -> MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "image/jpeg")
                        .setBody(Buffer().write(fakeJpegHeader(4_001, 4_000)))
                    "/px-over.bmp" -> MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "image/bmp")
                        .setBody(Buffer().write(fakeBmpHeader(4_001, 4_000)))
                    "/svg" -> MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "image/svg+xml")
                        .setBody("<svg xmlns='http://www.w3.org/2000/svg'/>")
                    "/polyglot.png" -> MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "image/png")
                        .setBody("<html>not-a-png</html>")
                    else -> MockResponse().setResponseCode(404)
                }
            }
            start(InetAddress.getByName("127.0.0.1"), 0)
        }

        val identity = IdentityKey("https://archive.example.test/api/v1/", "img-cap-user")
        val stamp = SessionStamp(identity, 1L)
        val policyScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val policy = ExternalImagePolicy(MutableStateFlow(setOf("sender@example.test")), policyScope)
        val defaultLoader = ExternalImageLoader(
            policy = policy,
            downloadCoordinator = DownloadCoordinator(maxDownloads = 2),
            stampProvider = { stamp },
            dns = loopbackDns(),
            sslSocketFactory = clientCerts.sslSocketFactory(),
            trustManager = clientCerts.trustManager,
        )
        // Secondary loader with 64 MiB decoded budget isolates the exact 16 MP pixel boundary-1 / boundary / boundary+1.
        val pixelBoundaryLoader = ExternalImageLoader(
            policy = policy,
            downloadCoordinator = DownloadCoordinator(maxDownloads = 2),
            stampProvider = { stamp },
            dns = loopbackDns(),
            sslSocketFactory = clientCerts.sslSocketFactory(),
            trustManager = clientCerts.trustManager,
            maxConcurrentDecodedBytes = 64L * MIB,
        )

        fun loadFresh(loader: ExternalImageLoader, path: String): ImageResult = runBlocking {
            val sid = BodyResourceRouter.generateSessionId()
            val url = "https://$host:${server.port}$path".toHttpUrl()
            val router = BodyResourceRouter(sid, { ByteArrayInputStream("<html></html>".toByteArray()) })
            val session = BodySession(sid, MailKey(identity, "m-$path"), router)
            loader.attachSession(session, uniqueSender = "sender@example.test", visible = true)
            try {
                loader.load(session, "image/probe", url)
            } finally {
                loader.closeSession(session)
                session.close()
            }
        }

        try {
            awaitCondition(5_000L) { policy.isPersistedAllowed("sender@example.test") }

            // 1. Encoded size 8 MiB at boundary-1 / boundary / boundary+1 (chunked + Content-Length).
            val sMinus1 = loadFresh(defaultLoader, "/size-minus-1.png")
            assertTrue("8 MiB - 1 chunked PNG must load, got $sMinus1", sMinus1 is ImageResult.Loaded)
            assertEquals((encodedCap - 1L).toInt(), (sMinus1 as ImageResult.Loaded).bytes.size)

            val sExact = loadFresh(defaultLoader, "/size-exact.png")
            assertTrue("Exact 8 MiB chunked PNG must load, got $sExact", sExact is ImageResult.Loaded)
            assertEquals(encodedCap.toInt(), (sExact as ImageResult.Loaded).bytes.size)

            val sOverChunked = loadFresh(defaultLoader, "/size-plus-1-chunked.png")
            assertEquals(ImageBlockReason.SIZE_LIMIT, (sOverChunked as ImageResult.Blocked).reason)

            val sOverCl = loadFresh(defaultLoader, "/size-plus-1-cl.png")
            assertEquals(ImageBlockReason.SIZE_LIMIT, (sOverCl as ImageResult.Blocked).reason)

            // 2. Pixel cap 16 MP at boundary-1 / boundary / boundary+1 using tiny 45-byte PNG headers.
            assertTrue(loadFresh(pixelBoundaryLoader, "/px-under.png") is ImageResult.Loaded)
            assertTrue(loadFresh(pixelBoundaryLoader, "/px-exact.png") is ImageResult.Loaded)
            assertEquals(
                ImageBlockReason.DIMENSION_LIMIT,
                (loadFresh(pixelBoundaryLoader, "/px-over.png") as ImageResult.Blocked).reason,
            )

            // 3. Default 32 MiB decoded bitmap cap + 16 MP cap across PNG, JPEG, BMP, SVG, polyglot.
            assertTrue(loadFresh(defaultLoader, "/dec-ok.png") is ImageResult.Loaded)
            assertEquals(
                ImageBlockReason.DECODED_MEMORY_LIMIT,
                (loadFresh(defaultLoader, "/px-exact.png") as ImageResult.Blocked).reason,
            )
            assertEquals(
                ImageBlockReason.DIMENSION_LIMIT,
                (loadFresh(defaultLoader, "/px-over.png") as ImageResult.Blocked).reason,
            )
            assertEquals(
                ImageBlockReason.DIMENSION_LIMIT,
                (loadFresh(defaultLoader, "/px-over.jpg") as ImageResult.Blocked).reason,
            )
            assertEquals(
                ImageBlockReason.DIMENSION_LIMIT,
                (loadFresh(defaultLoader, "/px-over.bmp") as ImageResult.Blocked).reason,
            )
            assertEquals(
                ImageBlockReason.UNSUPPORTED_FORMAT,
                (loadFresh(defaultLoader, "/svg") as ImageResult.Blocked).reason,
            )
            assertEquals(
                ImageBlockReason.UNSUPPORTED_FORMAT,
                (loadFresh(defaultLoader, "/polyglot.png") as ImageResult.Blocked).reason,
            )
        } finally {
            defaultLoader.close()
            pixelBoundaryLoader.close()
            policy.close()
            policyScope.cancel()
        }
    }

    private fun assertSanitizedDocumentIsSafe(html: String) {
        val doc = Jsoup.parse(html)
        assertTrue(
            "Active elements must be completely stripped",
            doc.select("script,iframe,form,input,button,svg,style,link,base,picture,source,meta[http-equiv=refresh]").isEmpty(),
        )
        assertFalse("No url(...) CSS functions may survive", html.contains("url(", ignoreCase = true))
        assertFalse("No onerror handlers may survive", html.contains("onerror", ignoreCase = true))
        assertFalse("No onload handlers may survive", html.contains("onload", ignoreCase = true))
        assertFalse("No srcset attributes may survive", html.contains("srcset", ignoreCase = true))
        assertFalse("No intent:// scheme may survive", html.contains("intent://", ignoreCase = true))
        assertFalse("No javascript: scheme may survive", html.contains("javascript:", ignoreCase = true))
        assertFalse("No data: image URI may survive", html.contains("data:image", ignoreCase = true))
        assertFalse("No file:// URI may survive", html.contains("file://", ignoreCase = true))
        assertFalse("No content:// URI may survive", html.contains("content://", ignoreCase = true))
        val cspMetas = doc.select("meta[http-equiv=Content-Security-Policy]")
        assertEquals(1, cspMetas.size)
        assertEquals(HtmlSanitizer.EXPECTED_CSP, cspMetas.single().attr("content"))
    }

    private fun assertAnonymousImageRequest(req: RecordedRequest) {
        assertNull("X-API-Key must NEVER be sent on external image request", req.getHeader("X-API-Key"))
        assertNull("Authorization must NEVER be sent on external image request", req.getHeader("Authorization"))
        assertNull("Cookie must NEVER be sent on external image request", req.getHeader("Cookie"))
        assertNull("Referer must NEVER be sent on external image request", req.getHeader("Referer"))
        assertNull("mTLS client certificate must NEVER be presented on external image request", req.handshake?.peerPrincipal)
        assertTrue(
            "Peer certificate chain must be empty on external image request",
            req.handshake?.peerCertificates.isNullOrEmpty(),
        )
    }

    private fun readSecurityAssetBytes(name: String): ByteArray =
        InstrumentationRegistry.getInstrumentation().context.assets.open("mime/security/$name").use { it.readBytes() }

    private fun readSecurityAssetText(name: String): String =
        String(readSecurityAssetBytes(name), StandardCharsets.UTF_8)

    private fun newServer(): MockWebServer = MockWebServer().also { servers += it }

    private fun loopbackDns(): Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> =
            listOf(InetAddress.getByName("127.0.0.1"))
    }

    private fun createTlsBundle(host: String): Triple<HeldCertificate, HandshakeCertificates, HandshakeCertificates> {
        val rootCa = HeldCertificate.Builder()
            .certificateAuthority(1)
            .commonName("OA Mail BodySecurity Test CA")
            .build()
        val serverCert = HeldCertificate.Builder()
            .commonName(host)
            .addSubjectAlternativeName(host)
            .signedBy(rootCa)
            .build()
        val serverCerts = HandshakeCertificates.Builder()
            .heldCertificate(serverCert, rootCa.certificate)
            .addTrustedCertificate(rootCa.certificate)
            .build()
        val clientCerts = HandshakeCertificates.Builder()
            .addTrustedCertificate(rootCa.certificate)
            .build()
        return Triple(rootCa, serverCerts, clientCerts)
    }

    private fun discardingMimeParser(memoryTracker: AndroidMemoryTracker? = null): MimeParser {
        val counter = AtomicInteger(0)
        return MimeParser(
            writeObject = { _, _, stream ->
                val scratch = ByteArray(16 * 1024)
                var chunks = 0
                while (stream.read(scratch) != -1) {
                    if (memoryTracker != null && (++chunks and 0x3FF) == 0) {
                        memoryTracker.sample()
                    }
                }
                ObjectId(String.format("%032x", counter.incrementAndGet()))
            },
            deleteObject = { _ -> Unit },
        )
    }

    private fun buildNestedMultipartMime(depth: Int): ByteArray {
        val out = StringBuilder()
        out.append("From: depth@example.test\r\n")
        out.append("To: reader@example.test\r\n")
        out.append("Subject: Depth $depth\r\n")
        out.append("MIME-Version: 1.0\r\n")
        out.append("Content-Type: multipart/mixed; boundary=\"d1\"\r\n\r\n")
        for (level in 1 until depth) {
            out.append("--d").append(level).append("\r\n")
            out.append("Content-Type: multipart/mixed; boundary=\"d").append(level + 1).append("\"\r\n\r\n")
        }
        out.append("--d").append(depth).append("\r\n")
        out.append("Content-Type: text/plain; charset=UTF-8\r\n\r\n")
        out.append("Leaf at depth ").append(depth).append("\r\n")
        for (level in depth downTo 1) {
            out.append("--d").append(level).append("--\r\n")
        }
        return out.toString().toByteArray(StandardCharsets.UTF_8)
    }

    private fun buildFlatMultipartMime(childParts: Int): ByteArray {
        val out = StringBuilder(childParts * 48 + 256)
        out.append("From: parts@example.test\r\n")
        out.append("To: reader@example.test\r\n")
        out.append("Subject: Parts $childParts\r\n")
        out.append("MIME-Version: 1.0\r\n")
        out.append("Content-Type: multipart/mixed; boundary=\"p\"\r\n\r\n")
        repeat(childParts) {
            out.append("--p\r\nContent-Type: text/plain\r\n\r\nx\r\n")
        }
        out.append("--p--\r\n")
        return out.toString().toByteArray(StandardCharsets.UTF_8)
    }

    private class StreamingBinaryAttachmentMimeInputStream(
        private val payloadBytes: Long,
    ) : InputStream() {
        private val header = (
            "From: stream@example.test\r\n" +
                "To: reader@example.test\r\n" +
                "Subject: Streamed Decoded Boundary\r\n" +
                "MIME-Version: 1.0\r\n" +
                "Content-Type: application/octet-stream; name=\"stream.bin\"\r\n" +
                "Content-Disposition: attachment; filename=\"stream.bin\"\r\n" +
                "Content-Transfer-Encoding: binary\r\n\r\n"
            ).toByteArray(StandardCharsets.US_ASCII)
        private val linePattern = ByteArray(1024) { idx ->
            when (idx) {
                1022 -> '\r'.code.toByte()
                1023 -> '\n'.code.toByte()
                else -> 'A'.code.toByte()
            }
        }
        private var headerPos = 0
        private var bodyEmitted = 0L

        override fun read(): Int {
            val single = ByteArray(1)
            val n = read(single, 0, 1)
            return if (n == -1) -1 else (single[0].toInt() and 0xFF)
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (headerPos < header.size) {
                val n = minOf(len, header.size - headerPos)
                System.arraycopy(header, headerPos, b, off, n)
                headerPos += n
                return n
            }
            val remaining = payloadBytes - bodyEmitted
            if (remaining <= 0L) return -1
            val toWrite = minOf(len.toLong(), remaining).toInt()
            var written = 0
            while (written < toWrite) {
                val patternOffset = ((bodyEmitted + written) % linePattern.size.toLong()).toInt()
                val chunk = minOf(toWrite - written, linePattern.size - patternOffset)
                System.arraycopy(linePattern, patternOffset, b, off + written, chunk)
                written += chunk
            }
            bodyEmitted += written.toLong()
            return written
        }
    }

    private class StreamingPlainTextMimeInputStream(
        private val payloadBytes: Int,
    ) : InputStream() {
        private val header = (
            "From: plain@example.test\r\n" +
                "To: reader@example.test\r\n" +
                "Subject: Plain Boundary\r\n" +
                "MIME-Version: 1.0\r\n" +
                "Content-Type: text/plain; charset=UTF-8\r\n\r\n"
            ).toByteArray(StandardCharsets.US_ASCII)
        private val linePattern = ByteArray(1024) { idx ->
            if (idx == 1023) '\n'.code.toByte() else 'b'.code.toByte()
        }
        private var headerPos = 0
        private var bodyEmitted = 0

        override fun read(): Int {
            val single = ByteArray(1)
            val n = read(single, 0, 1)
            return if (n == -1) -1 else (single[0].toInt() and 0xFF)
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (headerPos < header.size) {
                val n = minOf(len, header.size - headerPos)
                System.arraycopy(header, headerPos, b, off, n)
                headerPos += n
                return n
            }
            val remaining = payloadBytes - bodyEmitted
            if (remaining <= 0) return -1
            val toWrite = minOf(len, remaining)
            var written = 0
            while (written < toWrite) {
                val patternOffset = (bodyEmitted + written) % linePattern.size
                val chunk = minOf(toWrite - written, linePattern.size - patternOffset)
                System.arraycopy(linePattern, patternOffset, b, off + written, chunk)
                written += chunk
            }
            bodyEmitted += written
            return written
        }
    }

    private class StreamingDetailBufferJsonSource(
        private val totalElements: Long,
    ) : Source {
        private val prefix = """{"id":"m-big","ingestionSourceId":"s1","raw":{"type":"Buffer","data":[""".toByteArray(StandardCharsets.US_ASCII)
        private val suffix = """]}}""".toByteArray(StandardCharsets.US_ASCII)
        private val block = "65,".repeat(4_096).toByteArray(StandardCharsets.US_ASCII)
        private val lastElem = "65".toByteArray(StandardCharsets.US_ASCII)
        private var currentSlice: ByteArray = prefix
        private var sliceOffset = 0
        private var stage = 0
        private var elementsEmitted = 0L

        override fun read(sink: Buffer, byteCount: Long): Long {
            require(byteCount >= 0L) { "byteCount < 0" }
            if (byteCount == 0L) return 0L
            while (sliceOffset >= currentSlice.size) {
                if (!advanceSlice()) return -1L
            }
            val n = minOf(byteCount, (currentSlice.size - sliceOffset).toLong()).toInt()
            sink.write(currentSlice, sliceOffset, n)
            sliceOffset += n
            return n.toLong()
        }

        private fun advanceSlice(): Boolean {
            when (stage) {
                0 -> {
                    stage = if (totalElements > 0L) 1 else 2
                    return advanceSlice()
                }
                1 -> {
                    val remainingCommas = totalElements - 1L - elementsEmitted
                    if (remainingCommas >= 4_096L) {
                        currentSlice = block
                        sliceOffset = 0
                        elementsEmitted += 4_096L
                        return true
                    } else if (remainingCommas > 0L) {
                        val count = minOf(remainingCommas, 2_048L).toInt()
                        currentSlice = "65,".repeat(count).toByteArray(StandardCharsets.US_ASCII)
                        sliceOffset = 0
                        elementsEmitted += count.toLong()
                        return true
                    } else if (elementsEmitted < totalElements) {
                        currentSlice = lastElem
                        sliceOffset = 0
                        elementsEmitted++
                        return true
                    } else {
                        stage = 2
                        return advanceSlice()
                    }
                }
                2 -> {
                    currentSlice = suffix
                    sliceOffset = 0
                    stage = 3
                    return true
                }
                else -> return false
            }
        }

        override fun timeout(): Timeout = Timeout.NONE
        override fun close() = Unit
    }

    private class DiscardingCountingSink(
        private val memoryTracker: AndroidMemoryTracker,
    ) : Sink {
        var bytesWritten = 0L
            private set
        var closed = false
            private set
        private var writeCalls = 0

        override fun write(source: Buffer, byteCount: Long) {
            source.skip(byteCount)
            bytesWritten += byteCount
            if ((++writeCalls and 0x3F) == 0) {
                memoryTracker.sample()
            }
        }

        override fun flush() = Unit
        override fun timeout(): Timeout = Timeout.NONE
        override fun close() {
            closed = true
        }
    }

    private class AndroidMemoryTracker {
        private var baselineJavaBytes = 0L
        private var baselineNativeBytes = 0L
        private val peakJavaDelta = AtomicLong(0L)
        private val peakNativeDelta = AtomicLong(0L)

        val peakJavaDeltaBytes: Long get() = peakJavaDelta.get()
        val peakNativeDeltaBytes: Long get() = peakNativeDelta.get()

        fun captureBaseline() {
            Runtime.getRuntime().gc()
            baselineJavaBytes = currentJavaUsedBytes()
            baselineNativeBytes = Debug.getNativeHeapAllocatedSize()
            peakJavaDelta.set(0L)
            peakNativeDelta.set(0L)
        }

        fun sample() {
            val javaDelta = maxOf(0L, currentJavaUsedBytes() - baselineJavaBytes)
            val nativeDelta = maxOf(0L, Debug.getNativeHeapAllocatedSize() - baselineNativeBytes)
            peakJavaDelta.accumulateAndGet(javaDelta, ::maxOf)
            peakNativeDelta.accumulateAndGet(nativeDelta, ::maxOf)
        }

        private fun currentJavaUsedBytes(): Long {
            val rt = Runtime.getRuntime()
            return rt.totalMemory() - rt.freeMemory()
        }
    }

    private class InMemoryObjectSink {
        private var counter = 0
        val objects = LinkedHashMap<ObjectId, Pair<CacheObjectKind, ByteArray>>()

        fun write(kind: CacheObjectKind, source: InputStream): ObjectId {
            val id = ObjectId(String.format("%032x", ++counter))
            objects[id] = kind to source.readBytes()
            return id
        }

        fun delete(id: ObjectId) {
            objects.remove(id)
        }

        fun readUtf8(id: ObjectId): String = objects.getValue(id).second.toString(StandardCharsets.UTF_8)
        fun readBytes(id: ObjectId): ByteArray = objects.getValue(id).second
    }

    private fun fakePngHeader(width: Int, height: Int): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        out.write(byteArrayOf(0, 0, 0, 13, 'I'.code.toByte(), 'H'.code.toByte(), 'D'.code.toByte(), 'R'.code.toByte()))
        out.write((width ushr 24) and 0xFF)
        out.write((width ushr 16) and 0xFF)
        out.write((width ushr 8) and 0xFF)
        out.write(width and 0xFF)
        out.write((height ushr 24) and 0xFF)
        out.write((height ushr 16) and 0xFF)
        out.write((height ushr 8) and 0xFF)
        out.write(height and 0xFF)
        out.write(byteArrayOf(8, 2, 0, 0, 0, 0, 0, 0, 0))
        return out.toByteArray()
    }

    private fun fakePngWithIend(width: Int, height: Int): ByteArray {
        val header = fakePngHeader(width, height)
        val iend = byteArrayOf(0, 0, 0, 0, 'I'.code.toByte(), 'E'.code.toByte(), 'N'.code.toByte(), 'D'.code.toByte(), 0, 0, 0, 0)
        return header + iend
    }

    private fun buildPaddedPngBuffer(totalBytes: Long): Buffer {
        val buffer = Buffer()
        val prefix = fakePngWithIend(1, 1)
        buffer.write(prefix)
        var remaining = totalBytes - prefix.size.toLong()
        val zeros = ByteArray(64 * 1024)
        while (remaining > 0L) {
            val chunk = minOf(remaining, zeros.size.toLong()).toInt()
            buffer.write(zeros, 0, chunk)
            remaining -= chunk.toLong()
        }
        return buffer
    }

    private fun fakeJpegHeader(width: Int, height: Int): ByteArray = byteArrayOf(
        0xFF.toByte(), 0xD8.toByte(), // SOI
        0xFF.toByte(), 0xC0.toByte(), // SOF0
        0x00, 0x0B, // segment length = 11
        0x08, // precision
        ((height ushr 8) and 0xFF).toByte(), (height and 0xFF).toByte(),
        ((width ushr 8) and 0xFF).toByte(), (width and 0xFF).toByte(),
        0x01, 0x01, 0x11, 0x00,
    )

    private fun fakeBmpHeader(width: Int, height: Int): ByteArray {
        val out = ByteArray(26)
        out[0] = 'B'.code.toByte()
        out[1] = 'M'.code.toByte()
        // DIB header size = 40 (LE) at offset 14
        out[14] = 40
        // width (LE) at offset 18
        out[18] = (width and 0xFF).toByte()
        out[19] = ((width ushr 8) and 0xFF).toByte()
        out[20] = ((width ushr 16) and 0xFF).toByte()
        out[21] = ((width ushr 24) and 0xFF).toByte()
        // height (LE) at offset 22
        out[22] = (height and 0xFF).toByte()
        out[23] = ((height ushr 8) and 0xFF).toByte()
        out[24] = ((height ushr 16) and 0xFF).toByte()
        out[25] = ((height ushr 24) and 0xFF).toByte()
        return out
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
