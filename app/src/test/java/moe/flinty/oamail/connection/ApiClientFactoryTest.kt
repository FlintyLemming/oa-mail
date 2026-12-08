package moe.flinty.oamail.connection

import java.io.IOException
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertificateException
import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.Timeout
import okio.buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ApiClientFactoryTest {
    private lateinit var a: MockWebServer
    private lateinit var b: MockWebServer
    private val clients = mutableListOf<OkHttpClient>()

    @Before
    fun startOrigins() {
        a = httpsServer(serverCertificate)
        b = httpsServer(serverCertificate)
        assertEquals("localhost", a.localUrl("/").host)
    }

    @After
    fun closeResources() {
        clients.forEach {
            it.dispatcher.cancelAll()
            it.connectionPool.evictAll()
            it.dispatcher.executorService.shutdown()
        }
        a.shutdown()
        b.shutdown()
    }

    @Test
    fun crossOrigin302NeverSendsTokenOrRequestToB() {
        a.enqueue(MockResponse().setResponseCode(302).setHeader("Location", b.localUrl("/target")))
        b.enqueue(MockResponse().setBody("must not be requested"))
        val client = trustedClient()
        client.newCall(request(a.localUrl("/oa/api/v1/users/profile"))).execute().use {
            assertEquals(302, it.code)
            assertEquals(AppFailure.Redirect, it.httpFailure())
        }
        val received = a.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals(listOf(TOKEN), received.headers.values("X-API-Key"))
        assertNull(received.getHeader("Authorization"))
        assertEquals(1, a.requestCount)
        assertEquals(0, b.requestCount)
    }

    @Test
    fun sameOriginRedirectIsNotFollowed() {
        a.enqueue(MockResponse().setResponseCode(307).setHeader("Location", a.localUrl("/same-origin")))
        a.enqueue(MockResponse().setBody("must not be followed"))
        trustedClient().newCall(request(a.localUrl("/api/v1/"))).execute().use {
            assertEquals(307, it.code)
        }
        assertEquals(1, a.requestCount)
    }

    @Test
    fun redirectCannotDowngradeToHttp() {
        MockWebServer().use { plain ->
            plain.start(InetAddress.getByAddress("localhost", byteArrayOf(127, 0, 0, 1)), 0)
            plain.enqueue(MockResponse().setBody("must not be requested"))
            a.enqueue(MockResponse().setResponseCode(302).setHeader("Location", plain.localUrl("/target")))
            trustedClient().newCall(request(a.localUrl("/api/v1/"))).execute().use {
                assertEquals(302, it.code)
            }
            assertEquals(0, plain.requestCount)
        }
    }

    @Test
    fun differentPortHostAndSchemeAreRejectedBeforeDnsConnectionsOrTokenEvaluation() {
        val tokenReads = AtomicInteger()
        val dnsReads = AtomicInteger()
        val connects = AtomicInteger()
        val base = a.localUrl("/oa/api/v1/")
        val identity = identity()
        val client = track(ApiClientFactory.create(base, { tokenReads.incrementAndGet(); TOKEN }, identity)
            .newBuilder()
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    dnsReads.incrementAndGet()
                    throw AssertionError("DNS must not run")
                }
            })
            .eventListener(object : okhttp3.EventListener() {
                override fun connectStart(call: Call, inetSocketAddress: java.net.InetSocketAddress, proxy: java.net.Proxy) {
                    connects.incrementAndGet()
                }
            })
            .build())
        listOf(
            b.localUrl("/fixture-private?fixture-query"),
            base.newBuilder().host("other.example").build(),
            base.newBuilder().scheme("http").build(),
            base.newBuilder().username("fixture-user").password("fixture-secret").build(),
        ).forEach { target ->
            val error = assertThrows(AppFailureException::class.java) {
                client.newCall(request(target)).execute().close()
            }
            assertEquals(AppFailure.Redirect, error.failure)
            assertSanitized(error)
        }
        assertEquals(0, tokenReads.get())
        assertEquals(0, dnsReads.get())
        assertEquals(0, connects.get())
        assertEquals(0, a.requestCount)
        assertEquals(0, b.requestCount)
    }

    @Test
    fun unsafeFactoryBaseIsRejectedWithoutEvaluatingToken() {
        val reads = AtomicInteger()
        listOf(
            a.localUrl("/").newBuilder().scheme("http").build(),
            a.localUrl("/").newBuilder().username("fixture-user").password("fixture-secret").build(),
            a.localUrl("/?fixture-query"),
            a.localUrl("/#fixture-secret"),
        ).forEach { base ->
            val error = assertThrows(IllegalArgumentException::class.java) {
                ApiClientFactory.create(base, { reads.incrementAndGet(); TOKEN }, null)
            }
            assertSanitized(error)
        }
        assertEquals(0, reads.get())
    }

    @Test
    fun stripsCallerAuthenticationAndCookiesAndReevaluatesOnlySuppliedToken() {
        val reads = AtomicInteger()
        val client = trustedClient { "selected-${reads.incrementAndGet()}" }
        repeat(2) {
            a.enqueue(MockResponse().setHeader("Set-Cookie", "fixture-cookie=secret; Secure")
                .setHeader("Cache-Control", "max-age=3600").setBody("ok"))
            val supplied = request(a.localUrl("/oa/api/v1/users/profile")).newBuilder()
                .addHeader("Authorization", "Bearer fixture-secret")
                .addHeader("authorization", "Basic fixture-secret")
                .addHeader("Proxy-Authorization", "Basic fixture-secret")
                .addHeader("X-API-Key", "fixture-secret")
                .addHeader("x-api-key", "fixture-secret-duplicate")
                .addHeader("Cookie", "fixture-cookie=secret")
                .addHeader("Cookie2", "fixture-cookie=secret")
                .header("Host", "other.example")
                .addHeader("Accept", "application/json")
                .build()
            client.newCall(supplied).execute().close()
            val received = a.takeRequest(1, TimeUnit.SECONDS)!!
            assertEquals(listOf("selected-${it + 1}"), received.headers.values("X-API-Key"))
            listOf("Authorization", "Proxy-Authorization", "Cookie", "Cookie2")
                .forEach { name -> assertNull(received.getHeader(name)) }
            assertEquals("application/json", received.getHeader("Accept"))
            assertEquals("localhost:${a.port}", received.getHeader(":authority") ?: received.getHeader("Host"))
        }
        assertEquals(2, a.requestCount)
        assertEquals(2, reads.get())
        assertNull(client.cache)
        assertSame(CookieJar.NO_COOKIES, client.cookieJar)
        assertTrue(client.networkInterceptors.isEmpty())
        assertFalse(client.followRedirects)
        assertFalse(client.followSslRedirects)
        assertTrue(client.connectTimeoutMillis in 1..60_000)
        assertTrue(client.readTimeoutMillis in 1..60_000)
        assertTrue(client.writeTimeoutMillis in 1..60_000)
        assertTrue(client.callTimeoutMillis in 1..120_000)
    }

    @Test
    fun createAllowsOmittingCallTimeoutForStreamingSessionDownloads() {
        val streaming = track(ApiClientFactory.create(a.localUrl("/oa/api/v1/"), { TOKEN }, null, callTimeoutSeconds = null))
        assertEquals(0, streaming.callTimeoutMillis)
        assertTrue(streaming.connectTimeoutMillis in 1..60_000)
        assertTrue(streaming.readTimeoutMillis in 1..60_000)
        assertTrue(streaming.writeTimeoutMillis in 1..60_000)
    }

    @Test
    fun httpFailureAllowsHtmlAttachmentsWhenExpectJsonIsFalseAndPassesClientIdentityOnSniffFailure() {
        response(200, "text/html", "<html>attachment</html>").use { reply ->
            assertNull(reply.httpFailure(expectJson = false))
            assertEquals(AppFailure.Gateway, reply.httpFailure(expectJson = true))
        }
        response(200, "image/svg+xml", "<svg></svg>").use { reply ->
            assertNull(reply.httpFailure(expectJson = false))
        }
        response(403, "text/html", "<html>gateway block</html>").use { reply ->
            assertEquals(AppFailure.Gateway, reply.httpFailure(expectJson = false))
        }
        val tlsBody = TrackingBody("", SSLException("post-handshake mTLS alert"))
        response(200, "application/json", "").newBuilder().body(tlsBody).build().use { reply ->
            assertEquals(AppFailure.ClientTlsUncertain, reply.httpFailure(clientIdentityConfigured = true))
            assertEquals(AppFailure.ServerTls, reply.httpFailure(clientIdentityConfigured = false))
        }
    }

    @Test
    fun invalidTokensAndProviderExceptionsCannotLeakCredentials() {
        listOf("", " ", "fixture-secret\r\nInjected: secret", "fixture-secret\u0000", "fixture-secret\u00e9")
            .forEach { invalid ->
                val client = trustedClient { invalid }
                val error = assertThrows(AppFailureException::class.java) {
                    client.newCall(request(a.localUrl("/fixture-private?fixture-query"))).execute().close()
                }
                assertEquals(AppFailure.Authentication, error.failure)
                assertSanitized(error)
            }
        val client = trustedClient { throw IllegalStateException("fixture-secret at fixture-query") }
        val error = assertThrows(AppFailureException::class.java) {
            client.newCall(request(a.localUrl("/"))).execute().close()
        }
        assertEquals(AppFailure.Authentication, error.failure)
        assertSanitized(error)
        assertEquals(0, a.requestCount)
    }

    @Test
    fun providerAppFailurePreservesCategoryButNotAttachedDiagnostics() {
        val client = trustedClient {
            throw AppFailureException(AppFailure.KeyUnavailable).apply {
                addSuppressed(IOException("fixture-secret fixture-query"))
            }
        }
        val error = assertThrows(AppFailureException::class.java) {
            client.newCall(request(a.localUrl("/"))).execute().close()
        }
        assertEquals(AppFailure.KeyUnavailable, error.failure)
        assertSanitized(error)
        assertEquals(0, a.requestCount)
    }

    @Test
    fun staleSessionExceptionPropagatesWithoutAuthenticationMisclassificationOrWorkerCrash() = runBlocking {
        val uncaught = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "stale-session-okhttp-test").apply {
                uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, error -> uncaught += error }
            }
        }
        val client = track(
            ApiClientFactory.create(a.localUrl("/oa/api/v1/"), { throw StaleSessionException() }, null)
                .newBuilder()
                .dispatcher(okhttp3.Dispatcher(executor))
                .build(),
        )
        try {
            val syncError = assertThrows(StaleSessionException::class.java) {
                client.newCall(request(a.localUrl("/oa/api/v1/users/profile"))).execute().close()
            }
            assertSanitized(syncError)
            try {
                client.newCall(request(a.localUrl("/oa/api/v1/users/profile"))).awaitResponse().close()
                throw AssertionError("Expected StaleSessionException on awaitResponse")
            } catch (asyncError: StaleSessionException) {
                assertSanitized(asyncError)
            }
            assertEquals(0, a.requestCount)
            assertTrue("Async OkHttp worker must not throw uncaught exceptions: $uncaught", uncaught.isEmpty())
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun untrustedServerIsBlockedWithAndWithoutClientIdentity() {
        listOf(null, identity()).forEach { tls ->
            val client = track(ApiClientFactory.create(a.localUrl("/api/v1/"), { TOKEN }, tls))
            val error = assertThrows(AppFailureException::class.java) {
                client.newCall(request(a.localUrl("/"))).execute().close()
            }
            assertEquals(AppFailure.ServerTls, error.failure)
            assertSanitized(error)
            assertFalse(client.x509TrustManager!!.acceptedIssuers.contains(ca.certificate))
        }
        assertEquals(0, a.requestCount)
    }

    @Test
    fun hostnameVerificationRemainsEnabledEvenWithClientIdentity() {
        httpsServer(wrongHostCertificate).use { server ->
            server.enqueue(MockResponse().setBody("must not be received"))
            listOf(null, identity()).forEach { tls ->
                val client = testTrust(ApiClientFactory.create(server.localUrl("/"), { TOKEN }, tls), tls)
                val error = assertThrows(AppFailureException::class.java) {
                    client.newCall(request(server.localUrl("/"))).execute().close()
                }
                assertEquals(AppFailure.ServerTls, error.failure)
            }
            assertEquals(0, server.requestCount)
        }
    }

    @Test
    fun selfIssuedRolloverCanBeInspectedAndImportedWithOmittedPredecessor() {
        val originalCa = HeldCertificate.Builder().commonName("fixture-rollover-ca").certificateAuthority(1).build()
        val rollover = HeldCertificate.Builder().commonName("fixture-rollover-ca").certificateAuthority(0)
            .signedBy(originalCa).build()
        val leaf = HeldCertificate.Builder().commonName("fixture-client").signedBy(rollover).build()
        val chain = listOf(leaf.certificate, rollover.certificate)
        val terminal = chain.last()
        assertEquals(terminal.subjectX500Principal, terminal.issuerX500Principal)
        terminal.verify(originalCa.keyPair.public)
        val selfVerifyError = assertThrows(java.security.GeneralSecurityException::class.java) {
            terminal.verify(terminal.publicKey)
        }
        assertTrue(
            selfVerifyError is java.security.SignatureException ||
                selfVerifyError is java.security.cert.CertificateException,
        )
        leaf.certificate.verify(terminal.publicKey)
        val password = "fixture-p12-password".toCharArray()
        val store = java.security.KeyStore.getInstance("PKCS12").apply {
            load(null, password)
            setKeyEntry("client", leaf.keyPair.private, password, chain.toTypedArray())
        }
        val encodedP12 = java.io.ByteArrayOutputStream().use { output ->
            store.store(output, password)
            output.toByteArray()
        }
        try {
            val importer = Pkcs12Importer()
            assertEquals(listOf("client"), importer.inspect(encodedP12.inputStream(), password).map { it.alias })
            assertTrue(password.all { it == '\u0000' })
            val selectedPassword = "fixture-p12-password".toCharArray()
            val identity = importer.importSelected(encodedP12.inputStream(), selectedPassword, "client")
            assertTrue(selectedPassword.all { it == '\u0000' })
            assertEquals(2, identity.certificateChain.size)
            assertEquals(chain, identity.certificateChain)
            assertFalse(identity.certificateChain.contains(originalCa.certificate))
            assertTrue(identity.keyManagers().isNotEmpty())
        } finally {
            password.fill('\u0000')
            encodedP12.fill(0)
        }
    }

    @Test
    fun selectedInMemoryIdentityCanAuthenticateWithoutBecomingServerTrust() {
        val chain = mutableListOf(clientCertificate.certificate, ca.certificate)
        val password = "fixture-p12-password".toCharArray()
        val store = java.security.KeyStore.getInstance("PKCS12").apply {
            load(null, password)
            setKeyEntry("other", serverCertificate.keyPair.private, password,
                arrayOf(serverCertificate.certificate, ca.certificate))
            setKeyEntry("selected", clientCertificate.keyPair.private, password, chain.toTypedArray())
        }
        val encodedP12 = java.io.ByteArrayOutputStream().use { output ->
            store.store(output, password)
            output.toByteArray()
        }
        val imported = Pkcs12Importer().importSelected(encodedP12.inputStream(), password, "selected")
        assertTrue(password.all { it == '\u0000' })
        encodedP12.fill(0)
        val encodedIdentity = imported.encode()
        val tls = TlsIdentity.decode(encodedIdentity)
        encodedIdentity.fill(0)
        chain.clear()
        assertEquals(2, tls.certificateChain.size)
        assertFalse(tls.toString().contains("fixture-client"))
        assertFalse(tls.toString().contains("PRIVATE"))
        assertFalse(tls.toString().contains(ca.certificate.toString()))
        val certificates = HandshakeCertificates.Builder()
            .heldCertificate(serverCertificate, ca.certificate)
            .addTrustedCertificate(ca.certificate).build()
        MockWebServer().use { server ->
            server.useHttps(certificates.sslSocketFactory(), false)
            server.requireClientAuth()
            server.start(InetAddress.getByAddress("localhost", byteArrayOf(127, 0, 0, 1)), 0)
            val missingIdentity = testTrust(ApiClientFactory.create(server.localUrl("/"), { TOKEN }, null))
            assertThrows(AppFailureException::class.java) {
                missingIdentity.newCall(request(server.localUrl("/"))).execute().close()
            }
            assertEquals(0, server.requestCount)
            val platformTrust = track(ApiClientFactory.create(server.localUrl("/"), { TOKEN }, tls))
            val untrusted = assertThrows(AppFailureException::class.java) {
                platformTrust.newCall(request(server.localUrl("/"))).execute().close()
            }
            assertEquals(AppFailure.ServerTls, untrusted.failure)
            assertEquals(0, server.requestCount)
            server.enqueue(MockResponse().setBody("ok"))
            val client = testTrust(ApiClientFactory.create(server.localUrl("/"), { TOKEN }, tls), tls)
            client.newCall(request(server.localUrl("/"))).execute().close()
            val received = server.takeRequest(1, TimeUnit.SECONDS)!!
            assertEquals(clientCertificate.certificate, received.handshake!!.peerCertificates.first())
            assertEquals(TOKEN, received.getHeader("X-API-Key"))
        }
    }

    @Test
    fun classifiesHttpFailuresWithoutConflatingGatewayAndApiDenials() {
        val cases = listOf(
            Triple(200, "application/json", null),
            Triple(204, "application/json", null),
            Triple(401, "application/json", AppFailure.Authentication),
            Triple(403, "application/json", AppFailure.CapabilityDenied),
            Triple(403, "application/problem+json", AppFailure.CapabilityDenied),
            Triple(404, "application/json", AppFailure.ResourceUnconfirmed),
            Triple(410, "application/json", AppFailure.ResourceUnconfirmed),
            Triple(408, "application/json", AppFailure.Network),
            Triple(413, "application/json", AppFailure.Limit),
            Triple(500, "application/json", AppFailure.Server),
            Triple(503, "text/plain", AppFailure.Server),
            Triple(400, "application/json", AppFailure.CorruptContent),
            Triple(403, "text/html", AppFailure.Gateway),
            Triple(401, "text/html", AppFailure.Gateway),
            Triple(404, "text/html", AppFailure.Gateway),
            Triple(502, "text/html", AppFailure.Gateway),
            Triple(200, "text/html", AppFailure.Gateway),
            Triple(403, "text/plain", AppFailure.Gateway),
            Triple(302, "text/html", AppFailure.Redirect),
        )
        cases.forEach { (code, type, expected) ->
            val body = if (type == "text/html") "<html>fixture-secret fixture-query</html>" else "{}"
            response(code, type, body).use { reply ->
                val actual = reply.httpFailure()
                assertEquals("status $code / $type", expected, actual)
                if (actual != null) assertSanitized(AppFailureException(actual))
                assertEquals(body, reply.body!!.string()) // Classifier must not consume the caller's body.
            }
        }
        response(403, "application/json", " \ufeff <html>fixture-secret</html>").use {
            assertEquals(AppFailure.Gateway, it.httpFailure())
        }
        response(403, null, "<html>fixture-secret</html>").use {
            assertEquals(AppFailure.Gateway, it.httpFailure())
        }
    }

    @Test
    fun classificationPeeksOnlyBoundedBytesAndLeavesBodyOwnershipWithCaller() {
        val body = TrackingBody("{\"large\":\"" + "x".repeat(64 * 1024) + "\"}")
        response(403, "application/json", "").newBuilder().body(body).build().use {
            assertEquals(AppFailure.CapabilityDenied, it.httpFailure())
            assertTrue(body.bytesRead in 1..8192)
            assertFalse(body.closed)
        }
        assertTrue(body.closed)
    }

    @Test
    fun sniffIoFailureIsSanitizedAndCallerCanStillCloseBody() {
        val body = TrackingBody("", IOException("fixture-secret fixture-query"))
        response(403, "application/json", "").newBuilder().body(body).build().use {
            val failure = it.httpFailure()
            assertEquals(AppFailure.Network, failure)
            assertSanitized(AppFailureException(failure!!))
            assertFalse(body.closed)
        }
        assertTrue(body.closed)
    }

    @Test
    fun retryAfterSupportsDeltaAndHttpDateWithoutRetainingInvalidHeaders() {
        val now = Instant.parse("2026-12-08T00:00:00Z")
        val cases = mapOf(
            "120" to Instant.parse("2026-12-08T00:02:00Z"),
            "0" to now,
            "Tue, 8 Dec 2026 00:02:00 GMT" to Instant.parse("2026-12-08T00:02:00Z"),
            "Mon, 7 Dec 2026 00:00:00 GMT" to null,
            "-1" to null,
            "9223372036854775807" to null,
            "999999999999999999999999999" to null,
            "fixture-secret fixture-query" to null,
        )
        cases.forEach { (header, expected) ->
            response(429, "text/html", "fixture-secret").newBuilder()
                .header("Retry-After", header).build().use {
                    assertEquals(AppFailure.RateLimited(expected), it.httpFailure(now))
                }
        }
        response(429, "application/json", "{}").use {
            assertEquals(AppFailure.RateLimited(null), it.httpFailure(now))
        }
    }

    @Test
    fun tlsCategoriesUseExceptionTypesNotCredentialBearingMessages() {
        val serverCertificateFailure = SSLHandshakeException("fixture-secret").apply {
            initCause(CertificateException("https://fixture-user:fixture-secret@other.example/?fixture-query"))
        }
        listOf(false, true).forEach { mtls ->
            assertEquals(AppFailure.ServerTls, classifyTransportFailure(serverCertificateFailure, mtls))
            assertEquals(AppFailure.ServerTls, classifyTransportFailure(SSLPeerUnverifiedException("fixture-secret"), mtls))
            listOf(UnknownHostException("fixture-secret"), SocketTimeoutException("fixture-query"), IOException("fixture-secret"))
                .forEach { assertEquals(AppFailure.Network, classifyTransportFailure(it, mtls)) }
        }
        assertEquals(AppFailure.ClientTlsUncertain, classifyTransportFailure(SSLException("unknown fixture-secret alert"), true))
        assertEquals(AppFailure.ServerTls, classifyTransportFailure(SSLException("unknown fixture-secret alert"), false))
        assertEquals(AppFailure.KeyUnavailable, classifyTransportFailure(AppFailureException(AppFailure.KeyUnavailable)))
        val sanitized = AppFailureException(classifyTransportFailure(serverCertificateFailure, true))
        assertSanitized(sanitized)
    }

    @Test
    fun networkErrorsAreSanitizedOnSynchronousAndAwaitPaths() = runBlocking {
        val client = track(ApiClientFactory.create(a.localUrl("/"), { TOKEN }, null).newBuilder()
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    throw UnknownHostException("fixture-secret fixture-query")
            }).build())
        val error = assertThrows(AppFailureException::class.java) {
            client.newCall(request(a.localUrl("/fixture-private?fixture-query"))).execute().close()
        }
        assertEquals(AppFailure.Network, error.failure)
        assertSanitized(error)
        try {
            client.newCall(request(a.localUrl("/fixture-private?fixture-query"))).awaitResponse().close()
            throw AssertionError("Expected network failure")
        } catch (failure: AppFailureException) {
            assertEquals(AppFailure.Network, failure.failure)
            assertSanitized(failure)
        }
    }

    @Test
    fun awaitReturnsAnOwnedResponseOnSuccess() = runBlocking {
        a.enqueue(MockResponse().setBody("ok"))
        trustedClient().newCall(request(a.localUrl("/"))).awaitResponse().use {
            assertEquals("ok", it.body!!.string())
        }
    }

    @Test
    fun coroutineCancellationCancelsRealCall() = runBlocking {
        a.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val call = trustedClient().newCall(request(a.localUrl("/")))
        val job = launch(start = CoroutineStart.UNDISPATCHED) { call.awaitResponse().close() }
        assertNotNull(a.takeRequest(3, TimeUnit.SECONDS))
        job.cancelAndJoin()
        assertTrue(call.isCanceled())
    }

    @Test
    fun cancellationClosesResponsesDeliveredBeforeAndAfterCancellation() = runTest {
        // A controllable Call is needed to deterministically exercise both callback/dispatch races.
        listOf(false, true).forEach { cancelBeforeResponse ->
            val call = ControlledCall()
            val awaiting = async { call.awaitResponse() }
            runCurrent()
            val body = TrackingBody("fixture-secret")
            val reply = response(200, "application/json", "").newBuilder().body(body).build()
            if (cancelBeforeResponse) awaiting.cancel()
            call.callback!!.onResponse(call, reply)
            if (!cancelBeforeResponse) awaiting.cancel()
            runCurrent()
            assertTrue(call.isCanceled())
            assertTrue(body.closed)
            assertTrue(awaiting.isCancelled)
        }
    }

    @Test
    fun awaitSanitizesFailuresFromCallsOutsideFactory() = runTest {
        val call = ControlledCall()
        val awaiting = async {
            try {
                call.awaitResponse().close()
                throw AssertionError("Expected failure")
            } catch (failure: AppFailureException) {
                assertEquals(AppFailure.Network, failure.failure)
                assertSanitized(failure)
            }
        }
        runCurrent()
        call.callback!!.onFailure(call, IOException("fixture-secret fixture-query"))
        awaiting.await()
    }

    private fun trustedClient(token: () -> String = { TOKEN }): OkHttpClient =
        testTrust(ApiClientFactory.create(a.localUrl("/oa/api/v1/"), token, null))

    // Test-only CA customization. Production never accepts a custom server CA.
    private fun testTrust(client: OkHttpClient, tls: TlsIdentity? = null): OkHttpClient {
        val trust = HandshakeCertificates.Builder().addTrustedCertificate(ca.certificate).build()
        val context = SSLContext.getInstance("TLS")
        context.init(tls?.keyManagers(), arrayOf(trust.trustManager), null)
        return track(client.newBuilder().sslSocketFactory(context.socketFactory, trust.trustManager).build())
    }

    private fun track(client: OkHttpClient): OkHttpClient = client.also { clients += it }

    private fun identity() = TlsIdentity(clientCertificate.keyPair.private, listOf(clientCertificate.certificate, ca.certificate))

    private fun httpsServer(certificate: HeldCertificate): MockWebServer = MockWebServer().apply {
        val certificates = HandshakeCertificates.Builder().heldCertificate(certificate, ca.certificate).build()
        useHttps(certificates.sslSocketFactory(), false)
        start(InetAddress.getByAddress("localhost", byteArrayOf(127, 0, 0, 1)), 0)
    }

    // Force localhost because Windows reverse DNS may return a hosts-file alias.
    private fun MockWebServer.localUrl(path: String): HttpUrl =
        url(path).newBuilder().host("localhost").build()

    private fun request(url: HttpUrl): Request = Request.Builder().url(url).build()

    private fun response(code: Int, contentType: String?, content: String): Response {
        val builder = Response.Builder().request(request(a.localUrl("/fixture-private?fixture-query")))
            .protocol(Protocol.HTTP_1_1).code(code).message("fixture-secret")
            .body(content.toResponseBody())
        if (contentType != null) builder.header("Content-Type", contentType)
        return builder.build()
    }

    private fun assertSanitized(error: Throwable) {
        assertNull(error.cause)
        assertTrue(error.suppressed.isEmpty())
        listOf(TOKEN, "fixture-secret", "fixture-query", "fixture-private", "fixture-user", "<html>", "other.example")
            .forEach { assertFalse("Leaked sensitive fixture", error.stackTraceToString().contains(it)) }
    }

    private class TrackingBody(content: String, private val readFailure: IOException? = null) : ResponseBody() {
        var closed = false
        var bytesRead = 0L
        private val input = object : ForwardingSource(Buffer().writeUtf8(content)) {
            override fun read(sink: Buffer, byteCount: Long): Long {
                readFailure?.let { throw it }
                return super.read(sink, byteCount).also { if (it > 0) bytesRead += it }
            }
            override fun close() { closed = true; super.close() }
        }.buffer()
        override fun contentType(): MediaType? = null
        override fun contentLength(): Long = -1
        override fun source(): BufferedSource = input
    }

    private class ControlledCall : Call {
        var callback: Callback? = null
        private var canceled = false
        override fun request(): Request = Request.Builder().url("https://archive.example/").build()
        override fun execute(): Response = throw UnsupportedOperationException()
        override fun enqueue(responseCallback: Callback) { callback = responseCallback }
        override fun cancel() { canceled = true }
        override fun isExecuted(): Boolean = callback != null
        override fun isCanceled(): Boolean = canceled
        override fun timeout(): Timeout = Timeout.NONE
        override fun clone(): Call = ControlledCall()
    }

    companion object {
        private const val TOKEN = "selected-fixture-token"
        private val ca = HeldCertificate.Builder().commonName("fixture-ca").certificateAuthority(1).build()
        private val serverCertificate = HeldCertificate.Builder().commonName("localhost")
            .addSubjectAlternativeName("localhost").addSubjectAlternativeName("127.0.0.1")
            .signedBy(ca).build()
        private val wrongHostCertificate = HeldCertificate.Builder().commonName("wrong.example")
            .addSubjectAlternativeName("wrong.example").signedBy(ca).build()
        private val clientCertificate = HeldCertificate.Builder().commonName("fixture-client").signedBy(ca).build()
    }
}
