package moe.flinty.oamail.connection

import java.net.InetAddress
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.ResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.Buffer
import okio.ForwardingSource
import okio.GzipSink
import okio.buffer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class ConnectionVerifierTest {
    private lateinit var server: MockWebServer
    private lateinit var verifier: ConnectionVerifier
    private lateinit var draft: ConnectionDraft
    private val clients = CopyOnWriteArrayList<OkHttpClient>()
    private val calls = CopyOnWriteArrayList<Call>()
    private val bodies = CopyOnWriteArrayList<AtomicBoolean>()
    private var bodyRead: CountDownLatch? = null
    private var bodyReadAfterBytes = 0L
    private var bodyReadPath: String? = null

    @Before fun setup() {
        server = MockWebServer().apply {
            val certificates = HandshakeCertificates.Builder().heldCertificate(leaf, ca.certificate)
                .addTrustedCertificate(ca.certificate).build()
            useHttps(certificates.sslSocketFactory(), false)
            start(InetAddress.getByAddress("localhost", byteArrayOf(127, 0, 0, 1)), 0)
        }
        draft = ConnectionDraft("fixture-draft", 7, normalizeApiBase(
            server.url("/proxy/oa").newBuilder().host("localhost").build().toString()), TOKEN, null)
        verifier = ConnectionVerifier(clock) { base, token, tls ->
            val trust = HandshakeCertificates.Builder().addTrustedCertificate(ca.certificate).build()
            val context = javax.net.ssl.SSLContext.getInstance("TLS").apply {
                init(tls?.keyManagers(), arrayOf(trust.trustManager), null)
            }
            ApiClientFactory.create(base, token, tls).newBuilder()
                .sslSocketFactory(context.socketFactory, trust.trustManager)
                .eventListener(object : EventListener() {
                    override fun callStart(call: Call) { calls += call }
                })
                // Observe closure of the actual decompressed network response, not a fabricated body.
                .addInterceptor { chain ->
                    val response = chain.proceed(chain.request())
                    val original = response.body!!
                    val closed = AtomicBoolean()
                    bodies += closed
                    val source = object : ForwardingSource(original.source()) {
                        private var bytesRead = 0L
                        override fun read(sink: Buffer, byteCount: Long): Long {
                            if (bytesRead >= bodyReadAfterBytes &&
                                (bodyReadPath == null || response.request.url.encodedPath.endsWith(bodyReadPath!!))) {
                                bodyRead?.countDown()
                            }
                            return super.read(sink, byteCount).also { if (it > 0) bytesRead += it }
                        }
                        override fun close() { closed.set(true); super.close() }
                    }.buffer()
                    response.newBuilder().body(object : ResponseBody() {
                        override fun contentType() = original.contentType()
                        override fun contentLength() = original.contentLength()
                        override fun source() = source
                    }).build()
                }.build().also { clients += it }
        }
    }

    @After fun teardown() {
        clients.forEach {
            it.dispatcher.cancelAll()
            it.connectionPool.evictAll()
            it.dispatcher.executorService.shutdownNow()
        }
        server.shutdown()
    }

    @Test fun profileAloneDoesNotProveArchiveRead() = runBlocking {
        enqueueEmptyArchive()
        val result = verifier.verify(draft)
        assertEquals(ConnectionCapabilities(Capability.AVAILABLE, Capability.UNVERIFIED, Capability.AVAILABLE), result.capabilities)
        assertEquals("u1", result.identity.userId)
        assertEquals(draft.apiBase.toString(), result.identity.apiBase)
        assertEquals("fixture-draft", result.draftId)
        assertEquals(7L, result.revision)
        assertEquals(listOf("users/profile", "ingestion-sources", "archived-emails/ingestion-source/source-1?page=1&limit=1",
            "search?dateTo=2026-12-08&page=1&limit=1"), paths())
        assertReleased(4)
    }

    @Test fun probesEmptySourcesBeforeOneDetailWithEncodedIdsAndExactHeaders() = runBlocking {
        server.enqueue(json("""{"id":"  original-user  "}"""))
        server.enqueue(json("""[{"id":"empty","name":"Empty"},{"id":"empty-2","name":"Also empty"},{"id":"a/b ?%雪","name":"Inbox"},{"id":"unused","name":"Unused"}]"""))
        server.enqueue(json(EMPTY_LIST)); server.enqueue(json(EMPTY_LIST))
        server.enqueue(json("""{"items":[{"id":"mail/a ?%雪"}],"total":1,"page":1,"limit":1}"""))
        server.enqueue(json("""{"id":"mail/a ?%雪","raw":{"type":"Buffer","data":[0,127,255]},"audit":{"event":"READ"}}"""))
        server.enqueue(json(SEARCH))
        val result = verifier.verify(draft)
        assertEquals("  original-user  ", result.identity.userId)
        assertEquals(Capability.AVAILABLE, result.capabilities.archive)
        assertEquals(listOf("users/profile", "ingestion-sources", "archived-emails/ingestion-source/empty?page=1&limit=1",
            "archived-emails/ingestion-source/empty-2?page=1&limit=1",
            "archived-emails/ingestion-source/a%2Fb%20%3F%25%E9%9B%AA?page=1&limit=1",
            "archived-emails/mail%2Fa%20%3F%25%E9%9B%AA", "search?dateTo=2026-12-08&page=1&limit=1"), paths())
        assertReleased(7)
    }

    @Test fun source403IsDeniedNotAnEmptySourceSuccess() = runBlocking {
        server.enqueue(json(PROFILE)); server.enqueue(json("{}", 403)); server.enqueue(json(SEARCH))
        val result = verifier.verify(draft)
        assertEquals(Capability.DENIED, result.capabilities.sources)
        assertEquals(Capability.UNVERIFIED, result.capabilities.archive)
        assertEquals(AppFailure.CapabilityDenied, result.sourcesFailure)
        assertEquals(3, paths().size)
        assertReleased(3)
    }

    @Test fun list403DeniesArchive() = runBlocking {
        enqueueThroughSources(); server.enqueue(json("{}", 403)); server.enqueue(json(SEARCH))
        val result = verifier.verify(draft)
        assertEquals(Capability.DENIED, result.capabilities.archive)
        assertEquals(AppFailure.CapabilityDenied, result.archiveFailure)
        assertReleased(4)
    }

    @Test fun detail403DeniesArchive() = runBlocking {
        enqueueThroughList(); server.enqueue(json("{}", 403)); server.enqueue(json(SEARCH))
        val result = verifier.verify(draft)
        assertEquals(Capability.DENIED, result.capabilities.archive)
        assertEquals(AppFailure.CapabilityDenied, result.archiveFailure)
        assertReleased(5)
    }

    @Test fun detail404IsUnconfirmedAndNeverTriesAnotherDetail() = runBlocking {
        enqueueThroughList(); server.enqueue(json("{}", 404)); server.enqueue(json(SEARCH))
        val result = verifier.verify(draft)
        assertEquals(Capability.UNVERIFIED, result.capabilities.archive)
        assertEquals(AppFailure.ResourceUnconfirmed, result.archiveFailure)
        assertEquals(1, paths().count { it == "archived-emails/mail-1" })
        assertReleased(5)
    }

    @Test fun search403PreservesUsableBrowsing() = runBlocking {
        enqueueThroughList(); server.enqueue(json(DETAIL)); server.enqueue(json("{}", 403))
        val result = verifier.verify(draft)
        assertEquals(ConnectionCapabilities(Capability.AVAILABLE, Capability.AVAILABLE, Capability.DENIED), result.capabilities)
        assertEquals(AppFailure.CapabilityDenied, result.searchFailure)
        assertReleased(5)
    }

    @Test fun searchNetworkFailureIsUnverifiedNotDenied() = runBlocking {
        enqueueThroughList(); server.enqueue(json(DETAIL))
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        val result = verifier.verify(draft)
        assertEquals(Capability.AVAILABLE, result.capabilities.archive)
        assertEquals(Capability.UNVERIFIED, result.capabilities.search)
        assertEquals(AppFailure.Network, result.searchFailure)
        assertReleased(4)
    }

    @Test fun searchBodyNetworkFailureAfterSniffingIsUnverified() = runBlocking {
        server.protocols = listOf(okhttp3.Protocol.HTTP_1_1)
        enqueueBefore(4)
        server.enqueue(json(SEARCH + " ".repeat(32 * 1024))
            .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY))
        val result = verifier.verify(draft)
        assertEquals(Capability.UNVERIFIED, result.capabilities.search)
        assertEquals(AppFailure.Network, result.searchFailure)
        assertReleased(5)
    }

    @Test fun dotSegmentSourceIdCannotEscapeItsEndpoint() = runBlocking {
        server.enqueue(json(PROFILE))
        server.enqueue(json("""[{"id":"..","name":"Inbox"}]"""))
        // A wrong normalized route receives a well-formed reply, so failure cannot be accidental IO.
        server.enqueue(json(EMPTY_LIST)); server.enqueue(json(SEARCH))
        expectFailure(AppFailure.CorruptContent)
        assertEquals(2, server.requestCount)
        assertReleased(2)
    }

    @Test fun draftRejectsBasesThatAreNotAlreadyNormalized() {
        for (base in listOf(draft.apiBase.newBuilder().encodedPath("/proxy/oa/").build(),
            draft.apiBase.newBuilder().scheme("http").build(),
            draft.apiBase.newBuilder().query("fixture-secret").build())) {
            val error = assertThrows(IllegalArgumentException::class.java) {
                ConnectionDraft("fixture-draft", 7, base, TOKEN, null)
            }
            assertSanitized(error)
        }
    }

    @Test fun html403IsGatewayAtEveryStage() = runBlocking {
        for (stage in 0..4) {
            enqueueBefore(stage)
            server.enqueue(MockResponse().setResponseCode(403).setHeader("Content-Type", "text/html")
                .setBody("<html>fixture-private fixture-secret</html>"))
            expectFailure(AppFailure.Gateway)
        }
        assertReleased(15)
    }

    @Test fun authenticationFailureIsFatalAtEveryStage() = runBlocking {
        for (stage in 0..4) {
            enqueueBefore(stage); server.enqueue(json("{}", 401))
            expectFailure(AppFailure.Authentication)
        }
        assertReleased(15)
    }

    @Test fun productionDefaultRejectsFixtureCaInsteadOfOfferingTrustBypass() = runBlocking {
        try {
            ConnectionVerifier(clock).verify(draft)
            fail("Untrusted HTTPS must fail")
        } catch (error: AppFailureException) {
            assertEquals(AppFailure.ServerTls, error.failure)
            assertSanitized(error)
        }
        assertEquals(0, server.requestCount)
    }

    @Test fun generatedClientIdentityIsUsedByRealHttpsProbes() = runBlocking {
        server.requireClientAuth()
        val clientCertificate = HeldCertificate.Builder().commonName("fixture-client").signedBy(ca).build()
        val tls = TlsIdentity(clientCertificate.keyPair.private, listOf(clientCertificate.certificate, ca.certificate))
        val selected = ConnectionDraft("fixture-selected", 8, draft.apiBase, TOKEN, tls)
        enqueueEmptyArchive()
        val result = verifier.verify(selected)
        assertEquals("fixture-selected", result.draftId)
        assertEquals(8L, result.revision)
        repeat(4) {
            val request = server.takeRequest(1, TimeUnit.SECONDS)!!
            assertEquals(clientCertificate.certificate, request.handshake!!.peerCertificates.first())
            assertEquals(TOKEN, request.getHeader("X-API-Key"))
        }
        assertReleased(4)
    }

    @Test fun validProfileDateIsOnlyBaselineCandidate() = runBlocking {
        enqueueEmptyArchive("Tue, 8 Dec 2026 11:22:33 GMT")
        val result = verifier.verify(draft)
        assertEquals(Instant.parse("2026-12-08T11:22:33Z"), result.baselineCandidate)
        assertFalse(result.deviceClockFallback)
        assertReleased(4)
    }

    @Test fun absentProfileDateUsesClockNotOtherResponses() = runBlocking {
        enqueueEmptyArchive()
        val result = verifier.verify(draft)
        assertEquals(NOW, result.baselineCandidate)
        assertTrue(result.deviceClockFallback)
    }

    @Test fun invalidProfileDateUsesClock() = runBlocking {
        for (date in listOf("fixture-secret", "Tue, 30 Feb 2027 11:22:33 GMT", "Tue, 8 Dec 2026 25:00:00 GMT")) {
            enqueueEmptyArchive(date)
            val result = verifier.verify(draft)
            assertEquals(NOW, result.baselineCandidate)
            assertTrue(result.deviceClockFallback)
        }
        assertReleased(12)
    }

    @Test fun noVisibleSourcesLeavesArchiveUnverifiedButStillProbesSearch() = runBlocking {
        server.enqueue(json(PROFILE)); server.enqueue(json("[]")); server.enqueue(json(SEARCH))
        val result = verifier.verify(draft)
        assertEquals(Capability.AVAILABLE, result.capabilities.sources)
        assertEquals(Capability.UNVERIFIED, result.capabilities.archive)
        assertEquals(3, paths().size)
        assertReleased(3)
    }

    @Test fun malformedOrNonconformingProfileNeverAuthenticates() = runBlocking {
        for (body in listOf("", "{}", "[]", "{\"id\":1}", "{\"id\":\"\"}", "{\"data\":{\"id\":\"u1\"}}",
            "{\"id\":\"u1\",\"id\":\"u2\"}", "{\"id\":\"u1\"}{}", "{\"id\":\"u1\",}", "{\"id\":\"u1\"", "{\"id\":\"u1\",\"unknown\":NaN}")) {
            server.enqueue(json(body)); expectFailure(AppFailure.CorruptContent)
        }
        assertReleased(11)
    }

    @Test fun sourcesMustBeAnArrayOfIdentifiedNamedObjects() = runBlocking {
        for (body in listOf("{}", "[null]", "[{\"name\":\"Inbox\"}]", "[{\"id\":\"s\",\"name\":3}]", "[] false")) {
            server.enqueue(json(PROFILE)); server.enqueue(json(body)); expectFailure(AppFailure.CorruptContent)
        }
        assertReleased(10)
    }

    @Test fun listMustContainValidItemsAndPagination() = runBlocking {
        for (body in listOf("{}", "{\"items\":{}}", "{\"items\":[{}],\"total\":1,\"page\":1,\"limit\":1}",
            "{\"items\":[],\"total\":-1,\"page\":1,\"limit\":1}", "{\"items\":[],\"total\":0,\"page\":1,\"limit\":1}[]")) {
            enqueueThroughSources(); server.enqueue(json(body)); expectFailure(AppFailure.CorruptContent)
        }
        assertReleased(15)
    }

    @Test fun detailMustBeMatchingEmailWithValidBufferNotJustHttp200() = runBlocking {
        for (body in listOf("{}", "{\"id\":\"wrong\",\"raw\":{\"type\":\"Buffer\",\"data\":[]}}",
            "{\"id\":\"mail-1\"}", "{\"id\":\"mail-1\",\"raw\":[]}",
            "{\"id\":\"mail-1\",\"raw\":{\"type\":\"Buffer\",\"data\":[256]}}", DETAIL + "{}")) {
            enqueueThroughList(); server.enqueue(json(body)); expectFailure(AppFailure.CorruptContent)
        }
        assertReleased(24)
    }

    @Test fun searchRequiresHitsArrayAndRejectsMalformedSuccess() = runBlocking {
        for (body in listOf("{}", "{\"hits\":null}", "{\"hits\":{}}", SEARCH + "false", "{\"hits\":[}")) {
            enqueueBefore(4); server.enqueue(json(body)); expectFailure(AppFailure.CorruptContent)
        }
        assertReleased(25)
    }

    @Test fun decompressedSmallJsonLimitIgnoresCompressedContentLength() = runBlocking {
        server.enqueue(gzip("{\"id\":\"u1\",\"padding\":[" + "0,".repeat(4 * 1024 * 1024) + "0]}"))
        expectFailure(AppFailure.Limit)
        assertReleased(1)
    }

    @Test fun chunkedSmallJsonLimitUsesActualBytesWithoutContentLength() = runBlocking {
        // MockWebServer's chunked fixture writes HTTP/1 transfer framing, not HTTP/2 DATA.
        server.protocols = listOf(okhttp3.Protocol.HTTP_1_1)
        server.enqueue(json("{\"id\":\"u1\"}" + " ".repeat(8 * 1024 * 1024)).setChunkedBody(
            "{\"id\":\"u1\"}" + " ".repeat(8 * 1024 * 1024), 4096))
        expectFailure(AppFailure.Limit)
        assertReleased(1)
    }

    @Test fun exactSmallBodyBudgetIsAccepted() = runBlocking {
        val profile = PROFILE + " ".repeat(8 * 1024 * 1024 - PROFILE.toByteArray().size)
        server.enqueue(gzip(profile)); server.enqueue(json("[]")); server.enqueue(json(SEARCH))
        assertEquals("u1", verifier.verify(draft).identity.userId)
        assertReleased(3)
    }

    @Test fun stringBudgetCountsDecodedUtf8IncludingSkippedUnknownValuesAndNames() = runBlocking {
        val cases = listOf(
            "{\"id\":\"" + "a".repeat(65537) + "\"}",
            "{\"id\":\"u1\",\"unknown\":[{\"value\":\"" + "雪".repeat(21846) + "\"}]}",
            "{\"id\":\"u1\",\"unknown\":\"" + "\\u0061".repeat(65537) + "\"}",
            "{\"id\":\"u1\",\"" + "n".repeat(65537) + "\":0}",
            "{\"id\":\"u1\",\"unknown\":\"" + "\\ud83d\\ude00".repeat(16385) + "\"}",
        )
        for (body in cases) { server.enqueue(gzip(body)); expectFailure(AppFailure.Limit) }
        assertReleased(5)
    }

    @Test fun exactDecodedStringBudgetAllowsEscapedStrings() = runBlocking {
        server.enqueue(gzip("{\"id\":\"u1\",\"unknown\":\"" + "\\u0061".repeat(65536) + "\"}"))
        server.enqueue(json("[]")); server.enqueue(json(SEARCH))
        assertEquals("u1", verifier.verify(draft).identity.userId)
        assertReleased(3)
    }

    @Test fun sourcesListAndSearchUseTheSameActualByteAndStringLimits() = runBlocking {
        for ((stage, body) in listOf(1 to SOURCES, 2 to ONE_LIST)) {
            enqueueBefore(stage)
            server.enqueue(gzip(body + " ".repeat(8 * 1024 * 1024)))
            expectFailure(AppFailure.Limit)
            enqueueBefore(stage)
            val oversized = "x".repeat(65537)
            val withString = if (stage == 1) """[{"id":"s","name":"$oversized"}]"""
                else body.dropLast(1) + ",\"unknown\":\"$oversized\"}"
            server.enqueue(gzip(withString))
            expectFailure(AppFailure.Limit)
        }
        enqueueBefore(4)
        server.enqueue(gzip(SEARCH + " ".repeat(8 * 1024 * 1024)))
        val oversizedSearchBody = verifier.verify(draft)
        assertEquals(Capability.AVAILABLE, oversizedSearchBody.capabilities.archive)
        assertEquals(Capability.UNVERIFIED, oversizedSearchBody.capabilities.search)
        assertEquals(AppFailure.Limit, oversizedSearchBody.searchFailure)

        enqueueBefore(4)
        server.enqueue(gzip(SEARCH.dropLast(1) + ",\"unknown\":\"" + "x".repeat(65537) + "\"}"))
        val oversizedSearchString = verifier.verify(draft)
        assertEquals(Capability.AVAILABLE, oversizedSearchString.capabilities.archive)
        assertEquals(Capability.UNVERIFIED, oversizedSearchString.capabilities.search)
        assertEquals(AppFailure.Limit, oversizedSearchString.searchFailure)
        assertReleased(20)
    }

    @Test fun searchServerAndRateLimitDegradeToUnverifiedWithoutBlockingBrowsing() = runBlocking {
        enqueueBefore(4)
        server.enqueue(json("{}", 503))
        val serverDown = verifier.verify(draft)
        assertEquals(Capability.AVAILABLE, serverDown.capabilities.sources)
        assertEquals(Capability.AVAILABLE, serverDown.capabilities.archive)
        assertEquals(Capability.UNVERIFIED, serverDown.capabilities.search)
        assertEquals(AppFailure.Server, serverDown.searchFailure)

        enqueueBefore(4)
        server.enqueue(json("{}", 429).setHeader("Retry-After", "60"))
        val rateLimited = verifier.verify(draft)
        assertEquals(Capability.AVAILABLE, rateLimited.capabilities.archive)
        assertEquals(Capability.UNVERIFIED, rateLimited.capabilities.search)
        assertTrue(rateLimited.searchFailure is AppFailure.RateLimited)
        assertReleased(10)
    }

    @Test fun malformedUnknownStringEncodingAndEscapesAreNotSkippedAsSuccess() = runBlocking {
        val prefix = "{\"id\":\"u1\",\"unknown\":\""
        for (invalid in listOf("\\x00", "\\ud800", "\\udc00", "unescaped\nnewline")) {
            server.enqueue(json(prefix + invalid + "\"}"))
            expectFailure(AppFailure.CorruptContent)
        }
        val malformedUtf8 = Buffer().writeUtf8(prefix).writeByte(0xc0).writeByte(0xaf).writeUtf8("\"}")
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody(malformedUtf8))
        expectFailure(AppFailure.CorruptContent)
        assertReleased(5)
    }

    @Test fun detailStreamsSizableRawWithoutRetainingItInResult() = runBlocking {
        enqueueThroughList()
        server.enqueue(gzip("{\"raw\":{\"type\":\"Buffer\",\"data\":[" + "0,".repeat(5 * 1024 * 1024) + "0]},\"id\":\"mail-1\"}"))
        server.enqueue(json(SEARCH))
        val result = verifier.verify(draft)
        assertEquals(Capability.AVAILABLE, result.capabilities.archive)
        // Result exposes only identity/capabilities/baseline, never the parsed email or credentials.
        assertFalse(result.toString().contains(TOKEN))
        assertFalse(draft.toString().contains(TOKEN))
        assertReleased(5)
    }

    @Test fun detailDecompressedBudgetIs32MiBAndDegradesArchiveWithoutBlockingSetup() = runBlocking {
        enqueueThroughList()
        server.enqueue(gzip(DETAIL + " ".repeat(32 * 1024 * 1024)))
        server.enqueue(json(SEARCH))
        val result = verifier.verify(draft)
        assertEquals(Capability.AVAILABLE, result.capabilities.sources)
        assertEquals(Capability.UNVERIFIED, result.capabilities.archive)
        assertEquals(AppFailure.Limit, result.archiveFailure)
        assertEquals(Capability.AVAILABLE, result.capabilities.search)
        assertReleased(5)
    }

    @Test fun detailAllowsNormalHtmlBodyAndDegradesAbove4MiBStringCap() = runBlocking {
        enqueueThroughList()
        server.enqueue(gzip(DETAIL.dropLast(1) + ",\"htmlBody\":\"" + "a".repeat(128 * 1024) + "\"}"))
        server.enqueue(json(SEARCH))
        val newsletter = verifier.verify(draft)
        assertEquals(Capability.AVAILABLE, newsletter.capabilities.archive)
        assertNull(newsletter.archiveFailure)

        enqueueThroughList()
        server.enqueue(gzip(DETAIL.dropLast(1) + ",\"htmlBody\":\"" + "x".repeat(4 * 1024 * 1024 + 1) + "\"}"))
        server.enqueue(json(SEARCH))
        val oversized = verifier.verify(draft)
        assertEquals(Capability.UNVERIFIED, oversized.capabilities.archive)
        assertEquals(AppFailure.Limit, oversized.archiveFailure)
        assertEquals(Capability.AVAILABLE, oversized.capabilities.search)
        assertReleased(10)
    }

    @Test fun deeplyNestedUnknownJsonIsBoundedAndSanitized() = runBlocking {
        server.enqueue(json("{\"id\":\"u1\",\"unknown\":" + "[".repeat(300) + "0" + "]".repeat(300) + "}"))
        expectFailure(AppFailure.Limit)
        assertReleased(1)
    }

    @Test fun cancellationWhileWaitingForHeadersCancelsRealCall() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val running = async { verifier.verify(draft) }
        withContext(Dispatchers.IO) { assertNotNull(server.takeRequest(5, TimeUnit.SECONDS)) }
        withTimeout(750) { running.cancelAndJoin() }
        assertTrue(running.isCancelled)
        assertTrue(calls.single().isCanceled())
        assertReleased(0)
    }

    @Test fun cancellationAfterHeadersInterruptsBlockedBodyRead() = runBlocking {
        bodyRead = CountDownLatch(1)
        server.enqueue(json(PROFILE).setBodyDelay(2, TimeUnit.SECONDS))
        val running = async { verifier.verify(draft) }
        withContext(Dispatchers.IO) { assertTrue(bodyRead!!.await(5, TimeUnit.SECONDS)) }
        withTimeout(750) { running.cancelAndJoin() }
        assertTrue(running.isCancelled)
        assertTrue(calls.single().isCanceled())
        assertReleased(1)
    }

    @Test fun cancellationDuringSearchBodyIsNotConvertedToUnverifiedSuccess() = runBlocking {
        enqueueBefore(4)
        server.enqueue(json(SEARCH + " ".repeat(8192)).throttleBody(1024, 2, TimeUnit.SECONDS))
        bodyRead = CountDownLatch(1)
        bodyReadPath = "/search"
        bodyReadAfterBytes = 1024 // Past httpFailure's 512-byte sniff; now blocked inside JSON parsing.
        val running = async { verifier.verify(draft) }
        withContext(Dispatchers.IO) { assertTrue(bodyRead!!.await(5, TimeUnit.SECONDS)) }
        withTimeout(750) { running.cancelAndJoin() }
        assertTrue(running.isCancelled)
        assertTrue(calls.last().isCanceled())
        assertReleased(5)
    }

    private suspend fun expectFailure(expected: AppFailure) {
        try {
            verifier.verify(draft)
            fail("Expected sanitized failure $expected")
        } catch (error: AppFailureException) {
            assertEquals(expected, error.failure)
            assertSanitized(error)
        }
    }

    private fun assertSanitized(error: Throwable) {
        assertNull(error.cause)
        assertTrue(error.suppressed.isEmpty())
        for (secret in listOf(TOKEN, "fixture-secret", "fixture-private", "localhost", "https://", "<html>")) {
            assertFalse("Sensitive diagnostics", error.stackTraceToString().contains(secret))
        }
    }

    private fun assertReleased(expectedBodies: Int) {
        assertEquals(expectedBodies, bodies.size)
        assertTrue("All actual response sources closed", bodies.all { it.get() })
        clients.forEach {
            assertEquals(0, it.connectionPool.connectionCount())
            assertTrue(it.dispatcher.executorService.isShutdown)
            assertEquals(0, it.dispatcher.queuedCallsCount())
        }
    }

    private fun paths(): List<String> = List(server.requestCount) {
        val request = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("GET", request.method)
        assertEquals(listOf(TOKEN), request.headers.values("X-API-Key"))
        assertNull(request.getHeader("Authorization"))
        assertNull(request.getHeader("Cookie"))
        assertTrue(request.path!!.startsWith("/proxy/oa/api/v1/"))
        request.path!!.removePrefix("/proxy/oa/api/v1/")
    }

    private fun enqueueBefore(stage: Int) {
        listOf(PROFILE, SOURCES, ONE_LIST, DETAIL).take(stage).forEach { server.enqueue(json(it)) }
    }
    private fun enqueueThroughSources() = enqueueBefore(2)
    private fun enqueueThroughList() = enqueueBefore(3)
    private fun enqueueEmptyArchive(date: String? = null) {
        server.enqueue(json(PROFILE).also { if (date != null) it.setHeader("Date", date) })
        server.enqueue(json(SOURCES).setHeader("Date", "Mon, 7 Dec 2026 01:00:00 GMT"))
        server.enqueue(json(EMPTY_LIST))
        server.enqueue(json(SEARCH).setHeader("Date", "Mon, 7 Dec 2026 02:00:00 GMT"))
    }
    private fun json(body: String, status: Int = 200) = MockResponse().setResponseCode(status)
        .setHeader("Content-Type", "application/json").setBody(body)
    private fun gzip(body: String): MockResponse {
        val compressed = Buffer()
        GzipSink(compressed).buffer().use { it.writeUtf8(body) }
        return MockResponse().setHeader("Content-Type", "application/json")
            .setHeader("Content-Encoding", "gzip").setBody(compressed)
    }

    companion object {
        private const val TOKEN = "verifier-fixture-token"
        private const val PROFILE = """{"id":"u1"}"""
        private const val SOURCES = """[{"id":"source-1","name":"Inbox"}]"""
        private const val EMPTY_LIST = """{"items":[],"total":0,"page":1,"limit":1}"""
        private const val ONE_LIST = """{"items":[{"id":"mail-1"}],"total":1,"page":1,"limit":1}"""
        private const val DETAIL = """{"id":"mail-1","raw":{"type":"Buffer","data":[0,1,255]}}"""
        private const val SEARCH = """{"hits":[],"total":0,"page":1,"limit":1,"totalPages":0,"processingTimeMs":0}"""
        private val NOW = Instant.parse("2026-12-08T23:45:00Z")
        private val clock = Clock.fixed(NOW, ZoneOffset.ofHours(8)) // Verifier must explicitly use UTC.
        private val ca = HeldCertificate.Builder().commonName("verifier-fixture-ca").certificateAuthority(1).build()
        private val leaf = HeldCertificate.Builder().commonName("localhost").addSubjectAlternativeName("localhost")
            .signedBy(ca).build()
    }
}
