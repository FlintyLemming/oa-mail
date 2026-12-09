package moe.flinty.oamail.mail

import java.io.IOException
import java.net.InetAddress
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import moe.flinty.oamail.cache.KIB
import moe.flinty.oamail.cache.MIB
import moe.flinty.oamail.connection.ApiClientFactory
import moe.flinty.oamail.connection.StaleSessionException
import moe.flinty.oamail.connection.normalizeApiBase
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.SessionStamp
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.ResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.Buffer
import okio.ForwardingSource
import okio.GzipSink
import okio.Sink
import okio.Timeout
import okio.buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class DownloadLimitTest {
    private lateinit var server: MockWebServer
    private lateinit var source: RemoteContentSource
    private lateinit var stamp: SessionStamp
    private val clients = CopyOnWriteArrayList<OkHttpClient>()
    private val calls = CopyOnWriteArrayList<Call>()
    private val closedBodies = CopyOnWriteArrayList<AtomicBoolean>()
    private val canceledBeforeClose = CopyOnWriteArrayList<AtomicBoolean>()
    private var bodyReadLatch: CountDownLatch? = null
    private var bodyReadAfterBytes: Long = 0L

    @Before
    fun setup() {
        server = MockWebServer().apply {
            protocols = listOf(Protocol.HTTP_1_1)
            val certs = HandshakeCertificates.Builder()
                .heldCertificate(leaf, ca.certificate)
                .addTrustedCertificate(ca.certificate)
                .build()
            useHttps(certs.sslSocketFactory(), false)
            start(InetAddress.getByAddress("localhost", byteArrayOf(127, 0, 0, 1)), 0)
        }
        val apiBase = normalizeApiBase(
            server.url("/proxy/oa").newBuilder().host("localhost").build().toString(),
        )
        stamp = SessionStamp(IdentityKey(apiBase.toString(), "u1"), 1L)
        val trust = HandshakeCertificates.Builder().addTrustedCertificate(ca.certificate).build()
        val client = ApiClientFactory.create(apiBase, { TOKEN }, null, callTimeoutSeconds = null)
            .newBuilder()
            .protocols(listOf(Protocol.HTTP_1_1))
            .dns(object : okhttp3.Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    listOf(InetAddress.getByAddress(hostname, byteArrayOf(127, 0, 0, 1)))
            })
            .sslSocketFactory(trust.sslSocketFactory(), trust.trustManager)
            .eventListener(object : EventListener() {
                override fun callStart(call: Call) {
                    calls += call
                }
            })
            .addInterceptor { chain ->
                val call = chain.call()
                val response = chain.proceed(chain.request())
                val original = response.body!!
                val closed = AtomicBoolean(false)
                val wasCanceledBeforeClose = AtomicBoolean(false)
                closedBodies += closed
                canceledBeforeClose += wasCanceledBeforeClose
                val trackedSource = object : ForwardingSource(original.source()) {
                    private var bytes = 0L
                    override fun read(sink: Buffer, byteCount: Long): Long {
                        val n = super.read(sink, byteCount)
                        if (n > 0L) {
                            bytes += n
                            if (bytes >= bodyReadAfterBytes) {
                                bodyReadLatch?.countDown()
                            }
                        }
                        return n
                    }

                    override fun close() {
                        if (closed.compareAndSet(false, true)) {
                            wasCanceledBeforeClose.set(call.isCanceled())
                        }
                        super.close()
                    }
                }.buffer()
                response.newBuilder().body(object : ResponseBody() {
                    override fun contentType() = original.contentType()
                    override fun contentLength() = original.contentLength()
                    override fun source() = trackedSource
                }).build()
            }
            .build()
            .also { clients += it }
        source = RemoteContentSource(
            clientFor = { client },
            clock = Clock.fixed(Instant.parse("2026-12-08T12:00:00Z"), ZoneOffset.UTC),
        )
    }

    @After
    fun teardown() {
        clients.forEach { client ->
            client.dispatcher.cancelAll()
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdownNow()
        }
        clients.clear()
        calls.clear()
        closedBodies.clear()
        canceledBeforeClose.clear()
        server.shutdown()
    }

    @Test
    fun detailChunkedWithoutContentLengthEnforcesExactLimitsAndCancelsOnOverflow() = runBlocking {
        val mailId = "mail/a ?%雪"
        val exactJson = """{"id":"$mailId","ingestionSourceId":"s1","sizeBytes":1,"raw":{"type":"Buffer","data":[65,66,67,68]}}"""
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "application/json")
                .setChunkedBody(exactJson, 16),
        )
        val okSink = TrackingSink()
        val decoded = source.detail(
            stamp = stamp,
            id = mailId,
            limits = ContentLimits(mimeBytes = 4L, responseBytes = exactJson.toByteArray().size.toLong()),
            mimeSink = okSink,
        )
        assertEquals(4L, decoded.mimeBytes)
        assertEquals("ABCD", okSink.buffer.readUtf8())
        assertTrue(okSink.flushed)
        val req = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("/proxy/oa/api/v1/archived-emails/mail%2Fa%20%3F%25%E9%9B%AA", req.path)
        assertEquals(TOKEN, req.getHeader("X-API-Key"))

        // Chunked MIME limit + 1 (with lying sizeBytes = 1) fails with Limit, cancels call, closes sink.
        val overMimeJson = """{"id":"$mailId","ingestionSourceId":"s1","sizeBytes":1,"raw":{"type":"Buffer","data":[65,66,67,68,69]}}"""
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "application/json")
                .setChunkedBody(overMimeJson, 16),
        )
        val overMimeSink = TrackingSink()
        try {
            source.detail(stamp, mailId, ContentLimits(mimeBytes = 4L, responseBytes = 4096L), overMimeSink)
            fail("Expected Limit on MIME overflow")
        } catch (error: AppFailureException) {
            assertEquals(AppFailure.Limit, error.failure)
            assertNull(error.cause)
        }
        assertTrue(overMimeSink.closed)
        assertTrue(calls.last().isCanceled())
        assertTrue("Call must be canceled before response.close() on MIME overflow", canceledBeforeClose.last().get())

        // Chunked response limit + 1 fails with Limit, cancels call, closes sink.
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "application/json")
                .setChunkedBody("$exactJson ", 16),
        )
        val overRespSink = TrackingSink()
        try {
            source.detail(
                stamp = stamp,
                id = mailId,
                limits = ContentLimits(mimeBytes = 4L, responseBytes = exactJson.toByteArray().size.toLong()),
                mimeSink = overRespSink,
            )
            fail("Expected Limit on response overflow")
        } catch (error: AppFailureException) {
            assertEquals(AppFailure.Limit, error.failure)
        }
        assertTrue(overRespSink.closed)
        assertTrue(calls.last().isCanceled())
        assertTrue("Call must be canceled before response.close() on response overflow", canceledBeforeClose.last().get())

        // Dot segment mail IDs rejected before network call.
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { source.detail(stamp, "..", ContentLimits(4, 1024), Buffer()) }
        }
        assertAllBodiesClosed()
    }

    @Test
    fun detailStopsGzipDecompressionBombAtResponseBudget() = runBlocking {
        // Compress a 32 MiB + padding JSON response down to a tiny gzip body (~40 KiB on wire).
        val compressed = Buffer()
        GzipSink(compressed).buffer().use { out ->
            out.writeUtf8("""{"id":"m1","ingestionSourceId":"s1","raw":{"type":"Buffer","data":[""")
            val block = "0,".repeat(4096)
            // ~33 MiB of decompressed JSON bytes.
            repeat(4200) { out.writeUtf8(block) }
            out.writeUtf8("""0]}}""")
        }
        assertTrue("Fixture must be small compressed on wire", compressed.size < 256 * KIB)
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "application/json")
                .setHeader("Content-Encoding", "gzip")
                .setBody(compressed),
        )
        val sink = TrackingSink()
        val limits = ContentLimits(mimeBytes = 5L * MIB, responseBytes = detailResponseLimit(5L * MIB))
        try {
            source.detail(stamp, "m1", limits, sink)
            fail("Expected gzip bomb to hit Limit")
        } catch (error: AppFailureException) {
            assertEquals(AppFailure.Limit, error.failure)
            assertNull(error.cause)
            assertFalse(error.stackTraceToString().contains(TOKEN))
        }
        assertTrue(sink.closed)
        assertTrue(calls.last().isCanceled())
        assertTrue("Call must be canceled before response.close() on gzip bomb", canceledBeforeClose.last().get())
        assertAllBodiesClosed()
    }

    @Test
    fun detailRejectsMismatchedIdPreserves403And404AndHandlesDisconnectAndCancel() = runBlocking {
        // Invalid buffer payload on wire maps to CorruptContent, cancels call, and closes sink.
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""{"id":"m1","ingestionSourceId":"s1","raw":{"type":"Buffer","data":[256]}}"""),
        )
        val badBufferSink = TrackingSink()
        try {
            source.detail(stamp, "m1", ContentLimits(1024, 4096), badBufferSink)
            fail("Expected CorruptContent on invalid wire buffer")
        } catch (error: AppFailureException) {
            assertEquals(AppFailure.CorruptContent, error.failure)
            assertNull(error.cause)
        }
        assertTrue(badBufferSink.closed)
        assertTrue("Call must be canceled before response.close() on invalid buffer", canceledBeforeClose.last().get())

        // Detail sink IOException maps to Storage, cancels call before response.close(), and closes sink.
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""{"id":"m1","ingestionSourceId":"s1","raw":{"type":"Buffer","data":[65,66,67]}}"""),
        )
        val detailFailingSink = FailingSink()
        try {
            source.detail(stamp, "m1", ContentLimits(1024, 4096), detailFailingSink)
            fail("Expected Storage failure on detail sink error")
        } catch (error: AppFailureException) {
            assertEquals(AppFailure.Storage, error.failure)
        }
        assertTrue(detailFailingSink.closed)
        assertTrue("Call must be canceled before response.close() on detail sink error", canceledBeforeClose.last().get())

        // Mismatched ID in JSON body.
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""{"id":"wrong-id","ingestionSourceId":"s1","raw":{"type":"Buffer","data":[65]}}"""),
        )
        val mismatchSink = TrackingSink()
        try {
            source.detail(stamp, "m1", ContentLimits(1024, 4096), mismatchSink)
            fail("Expected CorruptContent on mismatched ID")
        } catch (error: AppFailureException) {
            assertEquals(AppFailure.CorruptContent, error.failure)
        }
        assertTrue(mismatchSink.closed)
        assertTrue("Call must be canceled before response.close() on ID mismatch", canceledBeforeClose.last().get())

        // 403 and 404 map cleanly and close sink.
        server.enqueue(MockResponse().setResponseCode(403).setHeader("Content-Type", "application/json").setBody("""{"message":"Forbidden"}"""))
        val sink403 = TrackingSink()
        assertEquals(
            AppFailure.CapabilityDenied,
            assertThrows(AppFailureException::class.java) {
                runBlocking { source.detail(stamp, "m1", ContentLimits(1024, 4096), sink403) }
            }.failure,
        )
        assertTrue(sink403.closed)

        server.enqueue(MockResponse().setResponseCode(404).setHeader("Content-Type", "application/json").setBody("""{"message":"Not found"}"""))
        val sink404 = TrackingSink()
        assertEquals(
            AppFailure.ResourceUnconfirmed,
            assertThrows(AppFailureException::class.java) {
                runBlocking { source.detail(stamp, "m1", ContentLimits(1024, 4096), sink404) }
            }.failure,
        )
        assertTrue(sink404.closed)

        // Mid-stream disconnect must report Network (not CorruptContent) and close sink.
        val largeValid = """{"id":"m1","ingestionSourceId":"s1","raw":{"type":"Buffer","data":[""" +
            "65,".repeat(16_384) + "65]}"
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody(largeValid)
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
        )
        val disconnectSink = TrackingSink()
        try {
            source.detail(stamp, "m1", ContentLimits(64 * KIB, 512 * KIB), disconnectSink)
            fail("Expected Network failure on mid-stream disconnect")
        } catch (error: AppFailureException) {
            assertEquals(AppFailure.Network, error.failure)
        }
        assertTrue(disconnectSink.closed)

        // Coroutine cancellation during throttled body cancels Call and closes sink.
        bodyReadAfterBytes = 1024L
        bodyReadLatch = CountDownLatch(1)
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody(largeValid)
                .throttleBody(1024, 2, TimeUnit.SECONDS),
        )
        val cancelSink = TrackingSink()
        val job = async {
            source.detail(stamp, "m1", ContentLimits(64 * KIB, 512 * KIB), cancelSink)
        }
        withContext(Dispatchers.IO) { assertTrue(bodyReadLatch!!.await(5, TimeUnit.SECONDS)) }
        withTimeout(1_000) { job.cancelAndJoin() }
        assertTrue(job.isCancelled)
        assertTrue(calls.last().isCanceled())
        assertTrue(cancelSink.closed)
        assertAllBodiesClosed()
    }

    @Test
    fun storageEncodesOpaquePathEnforcesLimitsGzipChunkedNullBudgetAndStatusMapping() = runBlocking {
        val opaquePath = "2026/12/a+b ?#%雪/file.bin"
        val payload = ByteArray(128) { it.toByte() }

        // Exact maxBytes on chunked transfer without Content-Length succeeds.
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "application/octet-stream")
                .setChunkedBody(Buffer().write(payload), 17),
        )
        val exactSink = TrackingSink()
        val written = source.storage(stamp, opaquePath, exactSink, maxBytes = 128L)
        assertEquals(128L, written)
        assertArrayEquals(payload, exactSink.buffer.readByteArray())
        assertTrue(exactSink.flushed)

        val req = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("/proxy/oa/api/v1/storage/download", req.requestUrl!!.encodedPath)
        assertEquals(opaquePath, req.requestUrl!!.queryParameter("path"))
        assertEquals(TOKEN, req.getHeader("X-API-Key"))

        // Chunked maxBytes + 1 fails with Limit, cancels call, closes sink, never writes past limit.
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "application/octet-stream")
                .setChunkedBody(Buffer().write(ByteArray(129) { 7 }), 17),
        )
        val overChunkSink = TrackingSink()
        try {
            source.storage(stamp, opaquePath, overChunkSink, maxBytes = 128L)
            fail("Expected Limit on storage chunked overflow")
        } catch (error: AppFailureException) {
            assertEquals(AppFailure.Limit, error.failure)
        }
        assertTrue(overChunkSink.closed)
        assertTrue(overChunkSink.buffer.size <= 128L)
        assertTrue(calls.last().isCanceled())
        assertTrue("Call must be canceled before response.close() on storage overflow", canceledBeforeClose.last().get())

        // Gzip bomb with tiny compressed Content-Length still hits decompressed maxBytes.
        val gzipBomb = Buffer()
        GzipSink(gzipBomb).buffer().use { out ->
            val zeros = ByteArray(64 * KIB.toInt())
            repeat(32) { out.write(zeros) } // 2 MiB decompressed
        }
        assertTrue(gzipBomb.size < 16 * KIB)
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "application/octet-stream")
                .setHeader("Content-Encoding", "gzip")
                .setBody(gzipBomb),
        )
        val gzipSink = TrackingSink()
        try {
            source.storage(stamp, opaquePath, gzipSink, maxBytes = 64 * KIB)
            fail("Expected Limit on storage gzip bomb")
        } catch (error: AppFailureException) {
            assertEquals(AppFailure.Limit, error.failure)
        }
        assertTrue(gzipSink.closed)
        assertTrue(calls.last().isCanceled())
        assertTrue("Call must be canceled before response.close() on storage gzip bomb", canceledBeforeClose.last().get())

        // maxBytes == null (SAF direct save only) allows unbounded streaming.
        val bigSafPayload = ByteArray(256 * KIB.toInt()) { (it % 251).toByte() }
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/html") // HTML attachments on 200 must succeed!
                .setChunkedBody(Buffer().write(bigSafPayload), 4096),
        )
        val safSink = TrackingSink()
        val safBytes = source.storage(stamp, opaquePath, safSink, maxBytes = null)
        assertEquals(bigSafPayload.size.toLong(), safBytes)
        assertArrayEquals(bigSafPayload, safSink.buffer.readByteArray())

        // OpenArchiver storage 404 plain string (even with Express text/html content-type) -> ResourceUnconfirmed;
        // HTML gateway 404 -> Gateway.
        server.enqueue(
            MockResponse()
                .setResponseCode(404)
                .setHeader("Content-Type", "text/html; charset=utf-8")
                .setBody("File not found"),
        )
        val sinkPlain404 = TrackingSink()
        assertEquals(
            AppFailure.ResourceUnconfirmed,
            assertThrows(AppFailureException::class.java) {
                runBlocking { source.storage(stamp, opaquePath, sinkPlain404, maxBytes = 1024) }
            }.failure,
        )
        assertTrue(sinkPlain404.closed)

        server.enqueue(
            MockResponse()
                .setResponseCode(404)
                .setHeader("Content-Type", "text/html")
                .setBody("<html><body>404 Gateway</body></html>"),
        )
        val sinkHtml404 = TrackingSink()
        assertEquals(
            AppFailure.Gateway,
            assertThrows(AppFailureException::class.java) {
                runBlocking { source.storage(stamp, opaquePath, sinkHtml404, maxBytes = 1024) }
            }.failure,
        )
        assertTrue(sinkHtml404.closed)

        // Sink IOException maps to Storage (not Network) and cancels call.
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "application/octet-stream")
                .setBody(Buffer().write(ByteArray(32 * KIB.toInt()))),
        )
        val failingSink = FailingSink()
        assertEquals(
            AppFailure.Storage,
            assertThrows(AppFailureException::class.java) {
                runBlocking { source.storage(stamp, opaquePath, failingSink, maxBytes = 64 * KIB) }
            }.failure,
        )
        assertTrue(failingSink.closed)
        assertTrue(calls.last().isCanceled())
        assertTrue("Call must be canceled before response.close() on storage sink error", canceledBeforeClose.last().get())

        // Mid-stream disconnect maps to Network and closes sink.
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "application/octet-stream")
                .setBody(Buffer().write(ByteArray(64 * KIB.toInt())))
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
        )
        val disconnectSink = TrackingSink()
        assertEquals(
            AppFailure.Network,
            assertThrows(AppFailureException::class.java) {
                runBlocking { source.storage(stamp, opaquePath, disconnectSink, maxBytes = 128 * KIB) }
            }.failure,
        )
        assertTrue(disconnectSink.closed)
        assertEquals(8, server.requestCount)

        // Coroutine cancellation during throttled storage download cancels Call and closes sink.
        bodyReadAfterBytes = 1024L
        bodyReadLatch = CountDownLatch(1)
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "application/octet-stream")
                .setBody(Buffer().write(ByteArray(16 * KIB.toInt())))
                .throttleBody(1024, 2, TimeUnit.SECONDS),
        )
        val cancelSink = TrackingSink()
        val running = async { source.storage(stamp, opaquePath, cancelSink, maxBytes = 64 * KIB) }
        withContext(Dispatchers.IO) { assertTrue(bodyReadLatch!!.await(5, TimeUnit.SECONDS)) }
        withTimeout(1_000) { running.cancelAndJoin() }
        assertTrue(running.isCancelled)
        assertTrue(calls.last().isCanceled())
        assertTrue(cancelSink.closed)

        assertAllBodiesClosed()
    }

    @Test
    fun detailAndStorageCloseSinkOnPreCallStaleSessionAndPreCancelledCoroutine() = runBlocking {
        val staleSource = RemoteContentSource(clientFor = { throw StaleSessionException() })

        val detailStaleSink = TrackingSink()
        try {
            staleSource.detail(stamp, "m1", ContentLimits(1024, 4096), detailStaleSink)
            fail("Expected StaleSessionException")
        } catch (_: StaleSessionException) {
            // expected
        }
        assertTrue("detail must close sink on StaleSessionException", detailStaleSink.closed)

        val storageStaleSink = TrackingSink()
        try {
            staleSource.storage(stamp, "2026/a.bin", storageStaleSink, maxBytes = 1024)
            fail("Expected StaleSessionException")
        } catch (_: StaleSessionException) {
            // expected
        }
        assertTrue("storage must close sink on StaleSessionException", storageStaleSink.closed)

        val authFailSource = RemoteContentSource(clientFor = { throw AppFailureException(AppFailure.Authentication) })
        val authFailSink = TrackingSink()
        try {
            authFailSource.detail(stamp, "m1", ContentLimits(1024, 4096), authFailSink)
            fail("Expected Authentication failure")
        } catch (error: AppFailureException) {
            assertEquals(AppFailure.Authentication, error.failure)
        }
        assertTrue("detail must close sink on clientFor AppFailureException", authFailSink.closed)

        // Pre-cancelled coroutine closes sink on entry without invoking clientFor.
        var clientFactoryInvoked = false
        val neverCalledSource = RemoteContentSource(clientFor = {
            clientFactoryInvoked = true
            error("Should not invoke clientFor when already cancelled")
        })

        val preCancelledDetailSink = TrackingSink()
        val detailJob = launch(start = CoroutineStart.UNDISPATCHED) {
            currentCoroutineContext().cancel()
            neverCalledSource.detail(stamp, "m1", ContentLimits(1024, 4096), preCancelledDetailSink)
        }
        detailJob.join()
        assertTrue(detailJob.isCancelled)
        assertTrue("detail must close sink when entered already cancelled", preCancelledDetailSink.closed)

        val preCancelledStorageSink = TrackingSink()
        val storageJob = launch(start = CoroutineStart.UNDISPATCHED) {
            currentCoroutineContext().cancel()
            neverCalledSource.storage(stamp, "2026/a.bin", preCancelledStorageSink, maxBytes = 1024)
        }
        storageJob.join()
        assertTrue(storageJob.isCancelled)
        assertTrue("storage must close sink when entered already cancelled", preCancelledStorageSink.closed)
        assertFalse(clientFactoryInvoked)
    }

    private fun assertAllBodiesClosed() {
        assertTrue("Every opened network response body must be closed", closedBodies.all { it.get() })
    }

    private class TrackingSink : Sink {
        val buffer = Buffer()
        var flushed = false
        var closed = false

        override fun write(source: Buffer, byteCount: Long) {
            check(!closed) { "Write after close" }
            buffer.write(source, byteCount)
        }

        override fun flush() {
            flushed = true
        }

        override fun timeout(): Timeout = Timeout.NONE

        override fun close() {
            closed = true
        }
    }

    private class FailingSink : Sink {
        var closed = false
        override fun write(source: Buffer, byteCount: Long) {
            source.skip(byteCount)
            throw IOException("Disk full")
        }
        override fun flush() = Unit
        override fun timeout(): Timeout = Timeout.NONE
        override fun close() {
            closed = true
        }
    }

    private companion object {
        const val TOKEN = "download-limit-fixture-token"
        val ca = HeldCertificate.Builder()
            .commonName("download-limit-ca")
            .certificateAuthority(1)
            .build()
        val leaf = HeldCertificate.Builder()
            .commonName("localhost")
            .addSubjectAlternativeName("localhost")
            .signedBy(ca)
            .build()
    }
}
