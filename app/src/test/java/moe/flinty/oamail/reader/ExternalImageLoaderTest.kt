package moe.flinty.oamail.reader

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import moe.flinty.oamail.cache.MIB
import moe.flinty.oamail.core.FetchPriority
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.core.SessionStamp
import moe.flinty.oamail.mail.DownloadCoordinator
import moe.flinty.oamail.mail.DownloadKey
import moe.flinty.oamail.state.ImagePermissionStore
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ExternalImageLoaderTest {
    private val identity = IdentityKey("https://archive.example/api/v1/", "img-user")
    private val stamp = SessionStamp(identity, 1L)
    private val mailKey = MailKey(identity, "m-img-1")

    private val onePxPng: ByteArray = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aK9sAAAAASUVORK5CYII=",
    )

    private class FakeImagePermissionStore(initial: Set<String> = emptySet()) : ImagePermissionStore {
        val state = MutableStateFlow(initial)
        override val allowed = state
        override suspend fun allow(sender: String) {
            state.value = state.value + sender
        }
        override suspend fun revoke(sender: String) {
            state.value = state.value - sender
        }
    }

    private fun createTlsPair(host: String): Pair<HandshakeCertificates, HandshakeCertificates> {
        val rootCa = HeldCertificate.Builder()
            .certificateAuthority(0)
            .commonName("Test Root CA")
            .build()
        val serverCert = HeldCertificate.Builder()
            .commonName(host)
            .addSubjectAlternativeName(host)
            .signedBy(rootCa)
            .build()
        val serverCerts = HandshakeCertificates.Builder()
            .heldCertificate(serverCert)
            .build()
        val clientCerts = HandshakeCertificates.Builder()
            .addTrustedCertificate(rootCa.certificate)
            .build()
        return serverCerts to clientCerts
    }

    private fun testSession(
        imageId: String = "image/11111111111111111111111111111111",
        url: String = "https://cdn.example.test/pic.png",
    ): BodySession {
        val sid = BodyResourceRouter.generateSessionId()
        val router = BodyResourceRouter(
            sessionId = sid,
            openDocument = { ByteArrayInputStream("<html></html>".toByteArray()) },
            externalImages = mapOf(imageId to url.toHttpUrl()),
        )
        return BodySession(sid, mailKey, router)
    }

    @Test
    fun consentPolicyBlocksByDefaultExpiresOnceConsentAndMatchesExactSenderOnly() = runTest {
        val store = FakeImagePermissionStore()
        val policyScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val revoked = mutableListOf<String>()
        val policy = ExternalImagePolicy(store.allowed, policyScope) { revoked += it }
        try {
            val sid = BodyResourceRouter.generateSessionId()
            assertFalse(policy.isAllowed(sid, "Alice+tag@example.test"))
            assertFalse(policy.isAllowed(sid, null))

            // Once consent is scoped strictly to this session and expires on close.
            policy.allowOnce(sid)
            assertTrue(policy.isAllowed(sid, null))
            assertFalse(policy.isAllowed(BodyResourceRouter.generateSessionId(), null))
            policy.close(sid)
            assertFalse(policy.isAllowed(sid, null))

            // Persistent sender consent matches exact local part + normalized domain only!
            store.allow("Alice+tag@example.test")
            assertTrue(policy.isAllowed(sid, "Alice+tag@EXAMPLE.TEST"))
            assertFalse("Different local-part case must not match", policy.isAllowed(sid, "alice+tag@example.test"))
            assertFalse("Different local-part suffix must not match", policy.isAllowed(sid, "Alice@example.test"))
            assertFalse("Same domain different user must not match", policy.isAllowed(sid, "Bob@example.test"))
            assertFalse("Multi-From (null uniqueSender) never gets persistent consent", policy.isAllowed(sid, null))

            // Revocation triggers callback and immediately revokes permission.
            store.revoke("Alice+tag@example.test")
            assertFalse(policy.isAllowed(sid, "Alice+tag@example.test"))
            assertEquals(listOf("Alice+tag@example.test"), revoked)
        } finally {
            policy.close()
            policyScope.cancel()
        }
    }

    @Test
    fun loadsAnonymouslyAcrossHttpsRedirectsWithoutAuthHeadersOrClientCert() = runTest {
        val host = "images.example.test"
        val (serverCerts, clientCerts) = createTlsPair(host)
        val server = MockWebServer()
        server.useHttps(serverCerts.sslSocketFactory(), false)
        server.requestClientAuth()
        server.start()

        val observedRequests = mutableListOf<RecordedRequest>()
        val store = FakeImagePermissionStore()
        val policyScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val policy = ExternalImagePolicy(store.allowed, policyScope)
        val testDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> =
                listOf(InetAddress.getByName("127.0.0.1"))
        }
        val loader = ExternalImageLoader(
            policy = policy,
            downloadCoordinator = DownloadCoordinator(maxDownloads = 2),
            stampProvider = { stamp },
            dns = testDns,
            sslSocketFactory = clientCerts.sslSocketFactory(),
            trustManager = clientCerts.trustManager,
        )

        try {
            // Queue 2 HTTPS redirects -> final valid PNG.
            val hop1Url = "https://$host:${server.port}/start.png".toHttpUrl()
            val hop2Url = "https://$host:${server.port}/hop2.png".toHttpUrl()
            val finalUrl = "https://$host:${server.port}/final.png".toHttpUrl()

            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    observedRequests += request
                    return when (request.path) {
                        "/start.png" -> MockResponse().setResponseCode(302).addHeader("Location", hop2Url.toString())
                        "/hop2.png" -> MockResponse().setResponseCode(307).addHeader("Location", finalUrl.toString())
                        "/final.png" -> MockResponse()
                            .setResponseCode(200)
                            .addHeader("Content-Type", "image/png")
                            .setBody(Buffer().write(onePxPng))
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }

            val imageId = "image/11111111111111111111111111111111"
            val session = testSession(imageId, hop1Url.toString())
            loader.attachSession(session, uniqueSender = "sender@example.test", visible = true)

            // Without consent -> ZERO network requests!
            val blocked = loader.load(session, imageId, hop1Url)
            assertTrue(blocked is ImageResult.Blocked)
            assertEquals(ImageBlockReason.NOT_CONSENTED, (blocked as ImageResult.Blocked).reason)
            assertEquals(0, observedRequests.size)
            assertEquals(403, session.resources.resolveUrl("${session.baseUrl}$imageId").statusCode)

            // Allow once -> loads cleanly across redirects with ZERO auth headers or client cert!
            policy.allowOnce(session.id)
            val loaded = loader.load(session, imageId, hop1Url)
            assertTrue("Expected Loaded, got $loaded", loaded is ImageResult.Loaded)
            val result = loaded as ImageResult.Loaded
            assertEquals("image/png", result.mimeType)
            assertArrayEquals(onePxPng, result.bytes)
            assertEquals(3, observedRequests.size)

            for (req in observedRequests) {
                assertNull("X-API-Key must never be sent", req.getHeader("X-API-Key"))
                assertNull("Authorization must never be sent", req.getHeader("Authorization"))
                assertNull("Cookie must never be sent", req.getHeader("Cookie"))
                assertNull("Referer must never be sent", req.getHeader("Referer"))
                assertNull("mTLS client certificate must never be presented", req.handshake?.peerPrincipal)
            }

            // BodyResourceRouter serves the consented image with 200 + Cache-Control: no-store.
            val routed = session.resources.resolveUrl("${session.baseUrl}$imageId")
            assertEquals(200, routed.statusCode)
            assertEquals("image/png", routed.mimeType)
            assertEquals("no-store", routed.headers["Cache-Control"])
            assertArrayEquals(onePxPng, routed.stream.use { it.readBytes() })

            // Closing session immediately invalidates once-consent & router mapping!
            loader.closeSession(session)
            assertEquals(403, session.resources.resolveUrl("${session.baseUrl}$imageId").statusCode)
            assertFalse(policy.isAllowed(session.id, "sender@example.test"))
        } finally {
            policy.close()
            policyScope.cancel()
            server.shutdown()
        }
    }

    @Test
    fun blocksPrivateDnsMixedDnsRebindingHttpDowngradeExcessRedirectsAndPolyglotOrOversizeImages() = runTest {
        val host = "public.example.test"
        val (serverCerts, clientCerts) = createTlsPair(host)
        val server = MockWebServer()
        server.useHttps(serverCerts.sslSocketFactory(), false)
        server.start()

        val store = FakeImagePermissionStore(setOf("sender@example.test"))
        val policyScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val policy = ExternalImagePolicy(store.allowed, policyScope)

        try {
            // 1. PublicOnlyDns rejects mixed public + private DNS results AND single private IP!
            val mixedDns = ExternalImageLoader.PublicOnlyDns(
                object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> =
                        listOf(InetAddress.getByName("93.184.216.34"), InetAddress.getByName("10.0.0.5"))
                },
            )
            var mixedRejected = false
            try {
                mixedDns.lookup("mixed.example.test")
            } catch (_: UnknownHostException) {
                mixedRejected = true
            }
            assertTrue("Mixed public/private DNS result must be rejected completely", mixedRejected)

            // 2. DNS rebinding: first hop resolves to public IP (test loopback), redirect hop rebinds to private 127.0.0.1!
            val dnsCalls = AtomicInteger(0)
            val rebindingDns = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = when {
                    hostname == host && dnsCalls.incrementAndGet() == 1 -> listOf(InetAddress.getByName("127.0.0.1"))
                    else -> ExternalImageLoader.PublicOnlyDns(
                        object : Dns {
                            override fun lookup(hostname: String): List<InetAddress> =
                                listOf(InetAddress.getByName("192.168.1.50"))
                        },
                    ).lookup(hostname)
                }
            }
            val rebindLoader = ExternalImageLoader(
                policy = policy,
                downloadCoordinator = DownloadCoordinator(2),
                stampProvider = { stamp },
                dns = rebindingDns,
                sslSocketFactory = clientCerts.sslSocketFactory(),
                trustManager = clientCerts.trustManager,
            )
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                    "/rebind" -> MockResponse().setResponseCode(302).addHeader("Location", "https://rebound.example.test/secret.png")
                    "/http-downgrade" -> MockResponse().setResponseCode(302).addHeader("Location", "http://$host:${server.port}/plain.png")
                    "/loop" -> MockResponse().setResponseCode(302).addHeader("Location", "https://$host:${server.port}/loop")
                    "/svg" -> MockResponse().setResponseCode(200).addHeader("Content-Type", "image/svg+xml").setBody("<svg/>")
                    "/html-polyglot" -> MockResponse().setResponseCode(200).addHeader("Content-Type", "image/png").setBody("<html>not png</html>")
                    "/huge-dims" -> MockResponse().setResponseCode(200).addHeader("Content-Type", "image/png")
                        .setBody(Buffer().write(fakePngHeader(width = 5000, height = 5000))) // 25 MP > 16 MP!
                    "/animated-gif" -> MockResponse().setResponseCode(200).addHeader("Content-Type", "image/gif")
                        .setBody(Buffer().write(twoFrameAnimatedGif()))
                    "/animated-png" -> MockResponse().setResponseCode(200).addHeader("Content-Type", "image/png")
                        .setBody(Buffer().write(sampleApng()))
                    else -> MockResponse().setResponseCode(404)
                }
            }

            val rebindSession = testSession()
            rebindLoader.attachSession(rebindSession, "sender@example.test", visible = true)
            val rebindRes = rebindLoader.load(rebindSession, "image/1", "https://$host:${server.port}/rebind".toHttpUrl())
            assertTrue(rebindRes is ImageResult.Blocked)
            assertEquals(ImageBlockReason.PRIVATE_NETWORK, (rebindRes as ImageResult.Blocked).reason)

            // 3. Standard test loopback loader for redirect downgrade, >5 hops, SVG, polyglot, >16 MP, animated GIF first-frame.
            val loader = ExternalImageLoader(
                policy = policy,
                downloadCoordinator = DownloadCoordinator(2),
                stampProvider = { stamp },
                dns = object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> =
                        listOf(InetAddress.getByName("127.0.0.1"))
                },
                sslSocketFactory = clientCerts.sslSocketFactory(),
                trustManager = clientCerts.trustManager,
            )
            val session = testSession()
            loader.attachSession(session, "sender@example.test", visible = true)

            // HTTP redirect downgrade blocked!
            val downgrade = loader.load(session, "image/2", "https://$host:${server.port}/http-downgrade".toHttpUrl())
            assertEquals(ImageBlockReason.INSECURE_SCHEME, (downgrade as ImageResult.Blocked).reason)

            // > 5 redirects blocked!
            val tooMany = loader.load(session, "image/3", "https://$host:${server.port}/loop".toHttpUrl())
            assertEquals(ImageBlockReason.TOO_MANY_REDIRECTS, (tooMany as ImageResult.Blocked).reason)

            // SVG blocked!
            val svg = loader.load(session, "image/4", "https://$host:${server.port}/svg".toHttpUrl())
            assertEquals(ImageBlockReason.UNSUPPORTED_FORMAT, (svg as ImageResult.Blocked).reason)

            // HTML claiming image/png (polyglot mismatch) blocked!
            val poly = loader.load(session, "image/5", "https://$host:${server.port}/html-polyglot".toHttpUrl())
            assertEquals(ImageBlockReason.UNSUPPORTED_FORMAT, (poly as ImageResult.Blocked).reason)

            // > 16 megapixels blocked!
            val hugeDims = loader.load(session, "image/6", "https://$host:${server.port}/huge-dims".toHttpUrl())
            assertEquals(ImageBlockReason.DIMENSION_LIMIT, (hugeDims as ImageResult.Blocked).reason)

            // Animated 2-frame GIF stripped to first frame only!
            val gif = loader.load(session, "image/7", "https://$host:${server.port}/animated-gif".toHttpUrl())
            assertTrue("Expected single-frame GIF, got $gif", gif is ImageResult.Loaded)
            val gifLoaded = gif as ImageResult.Loaded
            assertEquals("image/gif", gifLoaded.mimeType)
            assertFalse("Animated GIF must be stripped to single static frame", RasterImageInspector.isAnimatedGif(gifLoaded.bytes))
            assertTrue("Stripped GIF must be smaller than 2-frame source", gifLoaded.bytes.size < twoFrameAnimatedGif().size)

            // Animated PNG (APNG with acTL) stripped to static single-frame PNG!
            val apng = loader.load(session, "image/7b", "https://$host:${server.port}/animated-png".toHttpUrl())
            assertTrue("Expected static PNG from APNG, got $apng", apng is ImageResult.Loaded)
            val apngLoaded = apng as ImageResult.Loaded
            assertEquals("image/png", apngLoaded.mimeType)
            assertFalse("APNG must be stripped of acTL animation chunks", RasterImageInspector.isAnimatedPng(apngLoaded.bytes))
            assertTrue("Stripped PNG must be smaller than APNG source", apngLoaded.bytes.size < sampleApng().size)

            // IP literals (including Fake-IP literals) and URL credentials blocked BEFORE any network call!
            val loopbackLiteral = loader.load(session, "image/8", "https://127.0.0.1/secret.png".toHttpUrl())
            assertEquals(ImageBlockReason.PRIVATE_NETWORK, (loopbackLiteral as ImageResult.Blocked).reason)
            val ipv6Loopback = loader.load(session, "image/9", "https://[::1]/secret.png".toHttpUrl())
            assertEquals(ImageBlockReason.PRIVATE_NETWORK, (ipv6Loopback as ImageResult.Blocked).reason)
            val metadataIp = loader.load(session, "image/10", "https://169.254.169.254/latest".toHttpUrl())
            assertEquals(ImageBlockReason.PRIVATE_NETWORK, (metadataIp as ImageResult.Blocked).reason)
            val fakeIpv4Literal = loader.load(session, "image/10b", "https://198.18.0.36/secret.png".toHttpUrl())
            assertEquals(ImageBlockReason.PRIVATE_NETWORK, (fakeIpv4Literal as ImageResult.Blocked).reason)
            val fakeIpv6Literal = loader.load(session, "image/10c", "https://[2001:2::24]/secret.png".toHttpUrl())
            assertEquals(ImageBlockReason.PRIVATE_NETWORK, (fakeIpv6Literal as ImageResult.Blocked).reason)
            val fakeUlaLiteral = loader.load(session, "image/10d", "https://[fc00::1]/secret.png".toHttpUrl())
            assertEquals(ImageBlockReason.PRIVATE_NETWORK, (fakeUlaLiteral as ImageResult.Blocked).reason)
            val credsUrl = loader.load(session, "image/11", "https://user:pass@$host:${server.port}/x.png".toHttpUrl())
            assertEquals(ImageBlockReason.INVALID_URL, (credsUrl as ImageResult.Blocked).reason)
        } finally {
            policy.close()
            policyScope.cancel()
            server.shutdown()
        }
    }

    @Test
    fun revocationCancelsInFlightAndClearsSessionCacheAndHiddenSessionBlocksLoads() = runTest {
        val host = "revoke.example.test"
        val (serverCerts, clientCerts) = createTlsPair(host)
        val server = MockWebServer()
        server.useHttps(serverCerts.sslSocketFactory(), false)
        server.start()

        val store = FakeImagePermissionStore(setOf("alice@example.test"))
        val policyScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        lateinit var loader: ExternalImageLoader
        val policy = ExternalImagePolicy(store.allowed, policyScope) { revokedSender ->
            loader.cancelSender(revokedSender)
        }
        loader = ExternalImageLoader(
            policy = policy,
            downloadCoordinator = DownloadCoordinator(2),
            stampProvider = { stamp },
            dns = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    listOf(InetAddress.getByName("127.0.0.1"))
            },
            sslSocketFactory = clientCerts.sslSocketFactory(),
            trustManager = clientCerts.trustManager,
        )

        val requestArrived = CompletableDeferred<Unit>()
        val releaseSlowResponse = CompletableDeferred<Unit>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/fast.png" -> MockResponse().setResponseCode(200).addHeader("Content-Type", "image/png").setBody(Buffer().write(onePxPng))
                "/slow.png" -> {
                    requestArrived.complete(Unit)
                    kotlinx.coroutines.runBlocking { releaseSlowResponse.await() }
                    MockResponse().setResponseCode(200).addHeader("Content-Type", "image/png").setBody(Buffer().write(onePxPng))
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

        try {
            val fastId = "image/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
            val slowId = "image/bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
            val fastUrl = "https://$host:${server.port}/fast.png".toHttpUrl()
            val slowUrl = "https://$host:${server.port}/slow.png".toHttpUrl()
            val sid = BodyResourceRouter.generateSessionId()
            val router = BodyResourceRouter(
                sessionId = sid,
                openDocument = { ByteArrayInputStream("<html></html>".toByteArray()) },
                externalImages = mapOf(fastId to fastUrl, slowId to slowUrl),
            )
            val session = BodySession(sid, mailKey, router)
            loader.attachSession(session, uniqueSender = "alice@example.test", visible = true)

            // Hidden session blocks image loading without network call.
            loader.setSessionVisible(session.id, false)
            val hiddenBlocked = loader.load(session, fastId, fastUrl)
            assertEquals(ImageBlockReason.SESSION_INACTIVE, (hiddenBlocked as ImageResult.Blocked).reason)

            // Visible session loads fast image into session memory.
            loader.setSessionVisible(session.id, true)
            assertTrue(loader.load(session, fastId, fastUrl) is ImageResult.Loaded)
            assertEquals(200, router.resolveUrl("${session.baseUrl}$fastId").statusCode)

            // Start slow in-flight request, then revoke sender -> cancels in-flight, clears memory, blocks router!
            val slowDeferred = async(Dispatchers.IO) { loader.load(session, slowId, slowUrl) }
            requestArrived.await()
            store.revoke("alice@example.test")
            releaseSlowResponse.complete(Unit)
            val slowOutcome = slowDeferred.await()
            assertTrue("Revoked in-flight request must not succeed, got $slowOutcome", slowOutcome is ImageResult.Blocked)

            // Subsequent router & loader requests for fastId MUST now be blocked until re-consented!
            assertEquals(403, router.resolveUrl("${session.baseUrl}$fastId").statusCode)
            val retryAfterRevoke = loader.load(session, fastId, fastUrl)
            assertEquals(ImageBlockReason.NOT_CONSENTED, (retryAfterRevoke as ImageResult.Blocked).reason)
        } finally {
            releaseSlowResponse.complete(Unit)
            policy.close()
            policyScope.cancel()
            server.shutdown()
        }
    }

    @Test
    fun enforces8MibPerImageAnd32MibSessionAndDecodedMemoryBudgets() = runTest {
        val host = "budget.example.test"
        val (serverCerts, clientCerts) = createTlsPair(host)
        val server = MockWebServer()
        server.useHttps(serverCerts.sslSocketFactory(), false)
        server.start()

        val store = FakeImagePermissionStore(setOf("sender@example.test"))
        val policyScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val policy = ExternalImagePolicy(store.allowed, policyScope)
        // Use small custom budgets (1 KiB per image, 1.5 KiB session total, 64 bytes decoded) to test fast & deterministically.
        val loader = ExternalImageLoader(
            policy = policy,
            downloadCoordinator = DownloadCoordinator(2),
            stampProvider = { stamp },
            dns = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    listOf(InetAddress.getByName("127.0.0.1"))
            },
            sslSocketFactory = clientCerts.sslSocketFactory(),
            trustManager = clientCerts.trustManager,
            maxImageEncodedBytes = 1024L,
            maxSessionDownloadBytes = 1500L,
            maxConcurrentDecodedBytes = 64L, // 16 pixels max (4x4 = 64 bytes)
        )

        val oversizePng = fakePngHeader(1, 1) + ByteArray(1100)
        val mediumPng = fakePngHeader(3, 3) + ByteArray(700) // 3x3*4 = 36 bytes decoded, ~733 bytes encoded
        val tooManyDecodedPng = fakePngHeader(5, 5) // 5x5*4 = 100 bytes > 64 bytes decoded budget

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/over-img" -> MockResponse().setResponseCode(200).addHeader("Content-Type", "image/png").setBody(Buffer().write(oversizePng))
                "/med-1", "/med-2", "/med-3" -> MockResponse().setResponseCode(200).addHeader("Content-Type", "image/png").setBody(Buffer().write(mediumPng))
                "/over-dec" -> MockResponse().setResponseCode(200).addHeader("Content-Type", "image/png").setBody(Buffer().write(tooManyDecodedPng))
                else -> MockResponse().setResponseCode(404)
            }
        }

        try {
            val session = testSession()
            loader.attachSession(session, "sender@example.test", visible = true)

            // Single image > maxImageEncodedBytes blocked.
            val overImg = loader.load(session, "image/1", "https://$host:${server.port}/over-img".toHttpUrl())
            assertEquals(ImageBlockReason.SIZE_LIMIT, (overImg as ImageResult.Blocked).reason)

            // Single image > maxConcurrentDecodedBytes blocked.
            val overDec = loader.load(session, "image/2", "https://$host:${server.port}/over-dec".toHttpUrl())
            assertEquals(ImageBlockReason.DECODED_MEMORY_LIMIT, (overDec as ImageResult.Blocked).reason)

            // First medium image fits (36 decoded <= 64, ~733 downloaded <= 1500).
            assertTrue(loader.load(session, "image/3", "https://$host:${server.port}/med-1".toHttpUrl()) is ImageResult.Loaded)

            // Second medium image pushes decoded 36+36=72 > 64 -> blocked!
            val second = loader.load(session, "image/4", "https://$host:${server.port}/med-2".toHttpUrl())
            assertEquals(ImageBlockReason.DECODED_MEMORY_LIMIT, (second as ImageResult.Blocked).reason)

            // Third download pushes session downloaded bytes (~733 + ~733 + ~733 > 1500) -> SESSION_DOWNLOAD_LIMIT!
            val third = loader.load(session, "image/5", "https://$host:${server.port}/med-3".toHttpUrl())
            assertEquals(ImageBlockReason.SESSION_DOWNLOAD_LIMIT, (third as ImageResult.Blocked).reason)

            // Default production constants match Global Security Budgets exactly.
            assertEquals(8L * MIB, ExternalImageLoader.DEFAULT_MAX_IMAGE_ENCODED_BYTES)
            assertEquals(32L * MIB, ExternalImageLoader.DEFAULT_MAX_SESSION_DOWNLOAD_BYTES)
            assertEquals(16_000_000L, ExternalImageLoader.DEFAULT_MAX_IMAGE_PIXELS)
            assertEquals(32L * MIB, ExternalImageLoader.DEFAULT_MAX_CONCURRENT_DECODED_BYTES)
            assertEquals(5, ExternalImageLoader.MAX_REDIRECTS)
        } finally {
            policy.close()
            policyScope.cancel()
            server.shutdown()
        }
    }

    @Test
    fun sameOriginArchiveImageSendsNoAuthAndFailsOn401AndRespectsSharedDownloadConcurrency() = runTest {
        val archiveHost = "archive.example"
        val (serverCerts, clientCerts) = createTlsPair(archiveHost)
        val server = MockWebServer()
        server.useHttps(serverCerts.sslSocketFactory(), false)
        server.requestClientAuth()
        server.start()

        val observedRequests = mutableListOf<RecordedRequest>()
        val inFlight = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val gate = CompletableDeferred<Unit>()
        val twoArrived = CompletableDeferred<Unit>()

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                synchronized(observedRequests) { observedRequests += request }
                return when (request.path) {
                    "/api/v1/protected-img.png" -> MockResponse()
                        .setResponseCode(401)
                        .addHeader("WWW-Authenticate", "Bearer realm=\"archive\"")
                    "/slow/1.png", "/slow/2.png", "/slow/3.png" -> {
                        val current = inFlight.incrementAndGet()
                        maxConcurrent.accumulateAndGet(current, ::maxOf)
                        if (current >= 2) twoArrived.complete(Unit)
                        kotlinx.coroutines.runBlocking { gate.await() }
                        inFlight.decrementAndGet()
                        MockResponse()
                            .setResponseCode(200)
                            .addHeader("Content-Type", "image/png")
                            .setBody(Buffer().write(onePxPng))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val store = FakeImagePermissionStore(setOf("sender@example.test"))
        val policyScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val policy = ExternalImagePolicy(store.allowed, policyScope)
        val coordinator = DownloadCoordinator(maxDownloads = 2)
        val loader = ExternalImageLoader(
            policy = policy,
            downloadCoordinator = coordinator,
            stampProvider = { stamp },
            dns = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    listOf(InetAddress.getByName("127.0.0.1"))
            },
            sslSocketFactory = clientCerts.sslSocketFactory(),
            trustManager = clientCerts.trustManager,
        )

        try {
            val session = testSession()
            loader.attachSession(session, uniqueSender = "sender@example.test", visible = true)

            // Same-origin archive URL must still be anonymous and fail cleanly on 401 without retrying!
            val authRes = loader.load(session, "image/auth", "https://$archiveHost:${server.port}/api/v1/protected-img.png".toHttpUrl())
            assertEquals(ImageBlockReason.HTTP_ERROR, (authRes as ImageResult.Blocked).reason)
            assertEquals(1, observedRequests.size)
            val authReq = observedRequests.single()
            assertNull(authReq.getHeader("X-API-Key"))
            assertNull(authReq.getHeader("Authorization"))
            assertNull(authReq.getHeader("Cookie"))
            assertNull(authReq.getHeader("Referer"))
            assertNull(authReq.handshake?.peerPrincipal)

            // 3 concurrent external image loads share DownloadCoordinator(maxDownloads = 2) -> max in-flight <= 2!
            val d1 = async(Dispatchers.IO) {
                loader.load(session, "image/c1", "https://$archiveHost:${server.port}/slow/1.png".toHttpUrl())
            }
            val d2 = async(Dispatchers.IO) {
                loader.load(session, "image/c2", "https://$archiveHost:${server.port}/slow/2.png".toHttpUrl())
            }
            val d3 = async(Dispatchers.IO) {
                loader.load(session, "image/c3", "https://$archiveHost:${server.port}/slow/3.png".toHttpUrl())
            }
            twoArrived.await()
            Thread.sleep(50)
            assertTrue("Concurrent external image downloads must never exceed 2, was ${maxConcurrent.get()}", maxConcurrent.get() <= 2)
            gate.complete(Unit)
            assertTrue(d1.await() is ImageResult.Loaded)
            assertTrue(d2.await() is ImageResult.Loaded)
            assertTrue(d3.await() is ImageResult.Loaded)
            assertTrue("Max concurrent downloads must stay <= 2, was ${maxConcurrent.get()}", maxConcurrent.get() <= 2)

            // Multi-From and missing-From yield null uniqueSender (cannot use persistent consent).
            val singleFrom = MailHeaders(
                from = listOf(Mailbox("Alice@EXAMPLE.TEST", "Alice")),
                to = emptyList(),
                cc = emptyList(),
                bcc = emptyList(),
                subject = null,
                sentAt = null,
            )
            val multiFrom = singleFrom.copy(
                from = listOf(Mailbox("a@example.test", null), Mailbox("b@example.test", null)),
            )
            assertEquals("Alice@example.test", ExternalImagePolicy.extractUniqueSender(singleFrom))
            assertNull(ExternalImagePolicy.extractUniqueSender(multiFrom))
            assertNull(ExternalImagePolicy.extractUniqueSender(singleFrom.copy(from = emptyList())))
        } finally {
            gate.complete(Unit)
            loader.close()
            policy.close()
            policyScope.cancel()
            server.shutdown()
        }
    }

    private fun fakePngHeader(width: Int, height: Int): ByteArray {
        val out = ByteArrayOutputStream()
        // PNG signature (8 bytes)
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        // IHDR chunk length (13) + type ("IHDR")
        out.write(byteArrayOf(0, 0, 0, 13, 'I'.code.toByte(), 'H'.code.toByte(), 'D'.code.toByte(), 'R'.code.toByte()))
        // width (4 bytes BE)
        out.write((width ushr 24) and 0xFF)
        out.write((width ushr 16) and 0xFF)
        out.write((width ushr 8) and 0xFF)
        out.write(width and 0xFF)
        // height (4 bytes BE)
        out.write((height ushr 24) and 0xFF)
        out.write((height ushr 16) and 0xFF)
        out.write((height ushr 8) and 0xFF)
        out.write(height and 0xFF)
        // bitDepth=8, colorType=2, compression=0, filter=0, interlace=0 + 4-byte dummy CRC
        out.write(byteArrayOf(8, 2, 0, 0, 0, 0, 0, 0, 0))
        return out.toByteArray()
    }

    private fun twoFrameAnimatedGif(): ByteArray {
        val out = ByteArrayOutputStream()
        // Header GIF89a
        out.write("GIF89a".toByteArray(Charsets.US_ASCII))
        // Logical Screen Descriptor: 1x1, GCT flag (0x80) size 0 (2 colors = 6 bytes)
        out.write(byteArrayOf(1, 0, 1, 0, 0x80.toByte(), 0, 0))
        // Global Color Table: 2 RGB entries
        out.write(byteArrayOf(0, 0, 0, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()))
        // NETSCAPE2.0 Application Extension (looping)
        out.write(byteArrayOf(0x21, 0xFF.toByte(), 11))
        out.write("NETSCAPE2.0".toByteArray(Charsets.US_ASCII))
        out.write(byteArrayOf(3, 1, 0, 0, 0))
        // Frame 1 Graphic Control Extension + Image Descriptor + LZW data
        out.write(byteArrayOf(0x21, 0xF9.toByte(), 4, 0, 10, 0, 0, 0))
        out.write(byteArrayOf(0x2C, 0, 0, 0, 0, 1, 0, 1, 0, 0))
        out.write(byteArrayOf(2, 2, 0x4C, 0x01, 0))
        // Frame 2 Graphic Control Extension + Image Descriptor + LZW data
        out.write(byteArrayOf(0x21, 0xF9.toByte(), 4, 0, 10, 0, 0, 0))
        out.write(byteArrayOf(0x2C, 0, 0, 0, 0, 1, 0, 1, 0, 0))
        out.write(byteArrayOf(2, 2, 0x4C, 0x01, 0))
        // Trailer
        out.write(0x3B)
        return out.toByteArray()
    }

    private fun sampleApng(): ByteArray {
        // Insert an acTL chunk (8-byte payload: num_frames=2, num_plays=0) right after IHDR of onePxPng.
        val out = ByteArrayOutputStream()
        // PNG signature (8 bytes) + IHDR chunk (4 len + 4 type + 13 data + 4 crc = 25 bytes) = 33 bytes
        out.write(onePxPng, 0, 33)
        // acTL chunk: length=8, type="acTL", num_frames=2, num_plays=0, dummy CRC (4 bytes)
        out.write(byteArrayOf(0, 0, 0, 8, 'a'.code.toByte(), 'c'.code.toByte(), 'T'.code.toByte(), 'L'.code.toByte()))
        out.write(byteArrayOf(0, 0, 0, 2, 0, 0, 0, 0))
        out.write(byteArrayOf(0, 0, 0, 0))
        // Remainder of onePxPng (IDAT + IEND)
        out.write(onePxPng, 33, onePxPng.size - 33)
        return out.toByteArray()
    }

    @Test
    fun webpTranscoderSkippedWhenDecodedBudgetInsufficientAndRejectsOversizedTranscodedOutput() = runTest {
        val host = "webp.example.test"
        val (serverCerts, clientCerts) = createTlsPair(host)
        val server = MockWebServer()
        server.useHttps(serverCerts.sslSocketFactory(), false)
        server.start()

        val animatedWebp3x3 = sampleAnimatedWebp(width = 3, height = 3) // 3*3*4 = 36 bytes decoded
        val animatedWebp2x2 = sampleAnimatedWebp(width = 2, height = 2) // 2*2*4 = 16 bytes decoded
        val staticPng3x3 = fakePngHeader(width = 3, height = 3)        // 3*3*4 = 36 bytes decoded

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/fill.png" -> MockResponse().setResponseCode(200).addHeader("Content-Type", "image/png").setBody(Buffer().write(staticPng3x3))
                "/anim-big.webp" -> MockResponse().setResponseCode(200).addHeader("Content-Type", "image/webp").setBody(Buffer().write(animatedWebp3x3))
                "/anim-small.webp" -> MockResponse().setResponseCode(200).addHeader("Content-Type", "image/webp").setBody(Buffer().write(animatedWebp2x2))
                else -> MockResponse().setResponseCode(404)
            }
        }

        val store = FakeImagePermissionStore(setOf("sender@example.test"))
        val policyScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val policy = ExternalImagePolicy(store.allowed, policyScope)
        val transcoderCalls = AtomicInteger(0)
        var transcoderOutput: ByteArray = onePxPng
        val loader = ExternalImageLoader(
            policy = policy,
            downloadCoordinator = DownloadCoordinator(2),
            stampProvider = { stamp },
            dns = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    listOf(InetAddress.getByName("127.0.0.1"))
            },
            sslSocketFactory = clientCerts.sslSocketFactory(),
            trustManager = clientCerts.trustManager,
            maxImageEncodedBytes = 512L,
            maxSessionDownloadBytes = 8192L,
            maxConcurrentDecodedBytes = 64L, // Remaining budget after 3x3 (36 B) is 28 B!
            animatedWebpFirstFrameTranscoder = {
                transcoderCalls.incrementAndGet()
                transcoderOutput
            },
        )

        try {
            val session = testSession()
            loader.attachSession(session, "sender@example.test", visible = true)

            // 1. Consume 36 / 64 decoded bytes (28 bytes left).
            assertTrue(loader.load(session, "image/fill", "https://$host:${server.port}/fill.png".toHttpUrl()) is ImageResult.Loaded)

            // 2. Animated WebP needing 36 decoded bytes exceeds remaining 28 B -> MUST block BEFORE invoking transcoder!
            val blockedBudget = loader.load(session, "image/webp-over", "https://$host:${server.port}/anim-big.webp".toHttpUrl())
            assertEquals(ImageBlockReason.DECODED_MEMORY_LIMIT, (blockedBudget as ImageResult.Blocked).reason)
            assertEquals("Transcoder must NEVER run when remaining decoded budget is insufficient", 0, transcoderCalls.get())

            // 3. Animated WebP fitting remaining decoded budget (16 <= 28 B) whose transcoded PNG exceeds maxImageEncodedBytes (512 B)
            //    must be rejected with SIZE_LIMIT AND release its decoded reservation cleanly!
            transcoderOutput = ByteArray(600)
            val oversizedTranscode = loader.load(session, "image/webp-giant-out", "https://$host:${server.port}/anim-small.webp".toHttpUrl())
            assertEquals(ImageBlockReason.SIZE_LIMIT, (oversizedTranscode as ImageResult.Blocked).reason)
            assertEquals(1, transcoderCalls.get())

            // 4. Now return small valid PNG for a second 2x2 WebP (16 B <= 28 B still free because failed transcode released reservation!).
            transcoderOutput = onePxPng
            val smallOk = loader.load(session, "image/webp-ok", "https://$host:${server.port}/anim-small.webp".toHttpUrl())
            assertTrue("Decoded reservation must have been released after failed transcode, got $smallOk", smallOk is ImageResult.Loaded)
            assertEquals("image/png", (smallOk as ImageResult.Loaded).mimeType)
            assertEquals(2, transcoderCalls.get())
        } finally {
            loader.close()
            policy.close()
            policyScope.cancel()
            server.shutdown()
        }
    }

    @Test
    fun cancelSenderAndHideSessionImmediatelyCancelQueuedDownloadCoordinatorWaiters() = runTest {
        val host = "queue.example.test"
        val (serverCerts, clientCerts) = createTlsPair(host)
        val server = MockWebServer()
        server.useHttps(serverCerts.sslSocketFactory(), false)
        server.start()

        val serverRequests = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                serverRequests.incrementAndGet()
                return MockResponse().setResponseCode(200).addHeader("Content-Type", "image/png").setBody(Buffer().write(onePxPng))
            }
        }

        val store = FakeImagePermissionStore(setOf("alice@example.test", "bob@example.test"))
        val policyScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val policy = ExternalImagePolicy(store.allowed, policyScope)
        val coordinator = DownloadCoordinator(maxDownloads = 2)
        val loader = ExternalImageLoader(
            policy = policy,
            downloadCoordinator = coordinator,
            stampProvider = { stamp },
            dns = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    listOf(InetAddress.getByName("127.0.0.1"))
            },
            sslSocketFactory = clientCerts.sslSocketFactory(),
            trustManager = clientCerts.trustManager,
        )

        val slot1Started = CompletableDeferred<Unit>()
        val slot2Started = CompletableDeferred<Unit>()
        val releaseSlots = CompletableDeferred<Unit>()

        val blocker1 = async(Dispatchers.IO) {
            coordinator.run(DownloadKey(stamp, "mime:blocker-1"), FetchPriority.FOREGROUND) {
                slot1Started.complete(Unit)
                releaseSlots.await()
            }
        }
        val blocker2 = async(Dispatchers.IO) {
            coordinator.run(DownloadKey(stamp, "mime:blocker-2"), FetchPriority.FOREGROUND) {
                slot2Started.complete(Unit)
                releaseSlots.await()
            }
        }

        try {
            slot1Started.await()
            slot2Started.await()

            // A. Queued load for alice is IMMEDIATELY cancelled by revoking alice while coordinator slots remain full!
            val aliceSession = testSession()
            loader.attachSession(aliceSession, "alice@example.test", visible = true)
            val aliceQueued = async(Dispatchers.IO) {
                loader.load(aliceSession, "image/q1", "https://$host:${server.port}/a.png".toHttpUrl())
            }
            Thread.sleep(60L)
            store.revoke("alice@example.test")
            val aliceOutcome = withContext(Dispatchers.Default) {
                withTimeout(2_000L) { aliceQueued.await() }
            }
            assertEquals(ImageBlockReason.REVOKED_OR_CANCELLED, (aliceOutcome as ImageResult.Blocked).reason)

            // B. Queued load for bob is IMMEDIATELY cancelled by setSessionVisible(false) while coordinator slots remain full!
            val bobSession = testSession()
            loader.attachSession(bobSession, "bob@example.test", visible = true)
            val bobQueued = async(Dispatchers.IO) {
                loader.load(bobSession, "image/q2", "https://$host:${server.port}/b.png".toHttpUrl())
            }
            Thread.sleep(60L)
            loader.setSessionVisible(bobSession.id, false)
            val bobOutcome = withContext(Dispatchers.Default) {
                withTimeout(2_000L) { bobQueued.await() }
            }
            assertEquals(ImageBlockReason.REVOKED_OR_CANCELLED, (bobOutcome as ImageResult.Blocked).reason)

            // Neither queued request ever hit the network!
            assertEquals(0, serverRequests.get())
        } finally {
            releaseSlots.complete(Unit)
            blocker1.await()
            blocker2.await()
            loader.close()
            policy.close()
            policyScope.cancel()
            server.shutdown()
        }
    }

    @Test
    fun publicOnlyDnsAllowsBenchmarkingFakeIpAndPublicNat64HostnamesButRejectsLiteralsAndMixedPrivate() {
        val fakeIpResolved = listOf(
            InetAddress.getByName("198.18.0.36"),
            InetAddress.getByName("2001:2::24"),
        )
        val nat64Public = listOf(InetAddress.getByName("64:ff9b::93.184.216.34"))
        val nat64Private = listOf(InetAddress.getByName("64:ff9b::127.0.0.1"))
        val mixedFakeAndLan = listOf(
            InetAddress.getByName("198.18.0.36"),
            InetAddress.getByName("192.168.88.1"),
        )
        val delegateCalls = AtomicInteger(0)
        val dns = ExternalImageLoader.PublicOnlyDns(
            delegate = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    delegateCalls.incrementAndGet()
                    return when (hostname) {
                        "cdn.example.com" -> fakeIpResolved
                        "nat64-public.example.com" -> nat64Public
                        "nat64-private.example.com" -> nat64Private
                        "mixed-fake-lan.example.com" -> mixedFakeAndLan
                        else -> listOf(InetAddress.getByName("93.184.216.34"))
                    }
                }
            },
        )

        assertEquals(fakeIpResolved, dns.lookup("cdn.example.com"))
        assertEquals(nat64Public, dns.lookup("nat64-public.example.com"))

        for (blockedHost in listOf("nat64-private.example.com", "mixed-fake-lan.example.com")) {
            var rejected = false
            try {
                dns.lookup(blockedHost)
            } catch (_: PrivateAddressBlockedException) {
                rejected = true
            }
            assertTrue("Expected $blockedHost to be rejected", rejected)
        }

        // Explicit Fake-IP / NAT64 IP literals must be rejected BEFORE calling delegate DNS!
        val callsBeforeLiterals = delegateCalls.get()
        for (literal in listOf("198.18.0.36", "[2001:2::24]", "[fc00::1]", "[64:ff9b::93.184.216.34]")) {
            var rejected = false
            try {
                dns.lookup(literal)
            } catch (_: PrivateAddressBlockedException) {
                rejected = true
            }
            assertTrue("Expected literal $literal to be rejected before DNS", rejected)
        }
        assertEquals("Blocked IP literals must never invoke delegate DNS", callsBeforeLiterals, delegateCalls.get())

        // VPN-only IPv6 Fake-IP (fc00::/18) is allowed ONLY when isVpnActive() is true; fd00::/8 LAN ULA is always blocked.
        val mihomoFakeIp = listOf(
            InetAddress.getByName("198.18.0.36"),
            InetAddress.getByName("fc00::1"),
        )
        val mixedWithLanUla = listOf(
            InetAddress.getByName("198.18.0.36"),
            InetAddress.getByName("fd58:8680:b319::1"),
        )
        val ulaDelegate = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = when (hostname) {
                "mihomo.example.com" -> mihomoFakeIp
                "lan-ula.example.com" -> mixedWithLanUla
                else -> listOf(InetAddress.getByName("93.184.216.34"))
            }
        }
        val noVpnDns = ExternalImageLoader.PublicOnlyDns(delegate = ulaDelegate, isVpnActive = { false })
        val vpnDns = ExternalImageLoader.PublicOnlyDns(delegate = ulaDelegate, isVpnActive = { true })

        var fc00BlockedWithoutVpn = false
        try {
            noVpnDns.lookup("mihomo.example.com")
        } catch (_: PrivateAddressBlockedException) {
            fc00BlockedWithoutVpn = true
        }
        assertTrue("fc00::/18 must be blocked when VPN is inactive", fc00BlockedWithoutVpn)

        assertEquals(mihomoFakeIp, vpnDns.lookup("mihomo.example.com"))

        var lanUlaBlockedWithVpn = false
        try {
            vpnDns.lookup("lan-ula.example.com")
        } catch (_: PrivateAddressBlockedException) {
            lanUlaBlockedWithVpn = true
        }
        assertTrue("Real LAN ULA fd00::/8 must remain blocked even when VPN is active", lanUlaBlockedWithVpn)
    }

    private fun sampleAnimatedWebp(width: Int, height: Int): ByteArray {
        val wMinus1 = width - 1
        val hMinus1 = height - 1
        val out = ByteArrayOutputStream()
        out.write("RIFF".toByteArray(Charsets.US_ASCII))
        out.write(byteArrayOf(22, 0, 0, 0)) // RIFF chunk size
        out.write("WEBP".toByteArray(Charsets.US_ASCII))
        out.write("VP8X".toByteArray(Charsets.US_ASCII))
        out.write(byteArrayOf(10, 0, 0, 0)) // VP8X payload size = 10
        out.write(byteArrayOf(0x02, 0, 0, 0)) // flags: animation bit 0x02 set + 3 reserved bytes
        out.write(byteArrayOf((wMinus1 and 0xFF).toByte(), ((wMinus1 ushr 8) and 0xFF).toByte(), ((wMinus1 ushr 16) and 0xFF).toByte()))
        out.write(byteArrayOf((hMinus1 and 0xFF).toByte(), ((hMinus1 ushr 8) and 0xFF).toByte(), ((hMinus1 ushr 16) and 0xFF).toByte()))
        return out.toByteArray()
    }
}
