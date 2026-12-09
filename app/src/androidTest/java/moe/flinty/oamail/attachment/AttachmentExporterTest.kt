package moe.flinty.oamail.attachment

import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.SocketException
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import moe.flinty.oamail.cache.DatabaseFactory
import moe.flinty.oamail.cache.IdentityStorageRuntime
import moe.flinty.oamail.cache.KIB
import moe.flinty.oamail.connection.CredentialVault
import moe.flinty.oamail.connection.SessionRuntime
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.mail.DownloadCoordinator
import moe.flinty.oamail.mail.RemoteAttachment
import moe.flinty.oamail.mail.RemoteContentSource
import moe.flinty.oamail.reader.AttachmentRef
import moe.flinty.oamail.state.CachePolicyEntity
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AttachmentExporterTest {
    private lateinit var baseContext: Context
    private lateinit var exportResolver: ContentResolver
    private lateinit var isolatedContext: Context
    private lateinit var tempRoot: File
    private lateinit var vault: CredentialVault
    private lateinit var databaseFactory: DatabaseFactory
    private lateinit var sessionRuntime: SessionRuntime
    private lateinit var storageRuntime: IdentityStorageRuntime
    private val keyAliases = mutableListOf<String>()

    private class LocalTlsAttachmentServer(
        host: String,
        private val oversizedPayload: ByteArray,
        private val releaseSlowStream: CountDownLatch,
    ) : AutoCloseable {
        val clientCertificates: HandshakeCertificates
        private val serverSocket: SSLServerSocket
        val port: Int get() = serverSocket.localPort
        private val running = AtomicBoolean(true)
        private val acceptThread: Thread

        init {
            val rootCa = HeldCertificate.Builder()
                .certificateAuthority(0)
                .commonName("OA Mail Attachment Test Root CA")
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

            serverSocket = serverCerts.sslContext().serverSocketFactory.createServerSocket(
                0,
                50,
                InetAddress.getByName("127.0.0.1"),
            ) as SSLServerSocket

            acceptThread = Thread {
                while (running.get()) {
                    val socket = try {
                        serverSocket.accept() as SSLSocket
                    } catch (_: SocketException) {
                        break
                    } catch (_: Exception) {
                        if (!running.get()) break else continue
                    }
                    Thread { handleSocket(socket) }.apply {
                        isDaemon = true
                        start()
                    }
                }
            }.apply {
                isDaemon = true
                start()
            }
        }

        private fun handleSocket(socket: SSLSocket) {
            socket.use { tls ->
                runCatching {
                    tls.soTimeout = 10_000
                    tls.startHandshake()
                    val reader = BufferedReader(InputStreamReader(tls.inputStream, StandardCharsets.US_ASCII))
                    val requestLine = reader.readLine() ?: return
                    val path = requestLine.split(' ').getOrNull(1) ?: "/"
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }

                    val out = tls.outputStream
                    when {
                        path.contains("path=oversized") -> {
                            val header = buildString {
                                append("HTTP/1.1 200 OK\r\n")
                                append("Content-Type: application/octet-stream\r\n")
                                append("Content-Length: ").append(oversizedPayload.size).append("\r\n")
                                append("Connection: close\r\n\r\n")
                            }
                            out.write(header.toByteArray(StandardCharsets.US_ASCII))
                            var offset = 0
                            while (offset < oversizedPayload.size) {
                                val len = minOf(16 * 1024, oversizedPayload.size - offset)
                                out.write(oversizedPayload, offset, len)
                                out.flush()
                                offset += len
                            }
                        }
                        path.contains("path=slow-cancel") -> {
                            val header = buildString {
                                append("HTTP/1.1 200 OK\r\n")
                                append("Content-Type: application/octet-stream\r\n")
                                append("Content-Length: ").append(oversizedPayload.size).append("\r\n")
                                append("Connection: close\r\n\r\n")
                            }
                            out.write(header.toByteArray(StandardCharsets.US_ASCII))
                            // Write initial chunk so the exporter begins streaming to SAF, then pause for cancellation.
                            out.write(oversizedPayload, 0, 16 * 1024)
                            out.flush()
                            releaseSlowStream.await(10, TimeUnit.SECONDS)
                            out.write(oversizedPayload, 16 * 1024, oversizedPayload.size - 16 * 1024)
                            out.flush()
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

    @Before
    fun setUp() {
        TestExportDocumentsProvider.reset()
        baseContext = ApplicationProvider.getApplicationContext()
        tempRoot = File(baseContext.cacheDir, "att-exp-test-${UUID.randomUUID()}").apply { mkdirs() }
        val noBackupDir = File(tempRoot, "no_backup").apply { mkdirs() }
        isolatedContext = object : ContextWrapper(baseContext) {
            override fun getNoBackupFilesDir(): File = noBackupDir
        }
        vault = CredentialVault(isolatedContext)
        databaseFactory = DatabaseFactory(isolatedContext, vault)
        sessionRuntime = SessionRuntime()
        storageRuntime = IdentityStorageRuntime(
            noBackupFilesDir = noBackupDir,
            databaseFactory = databaseFactory,
            vault = vault,
            sessionRuntime = sessionRuntime,
        )
        assumeTrue(
            "In-process DocumentsProvider wrapping requires API 29+",
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q,
        )
        exportResolver = TestExportDocumentsProvider.createWrappedResolver(baseContext)
    }

    @After
    fun tearDown() {
        TestExportDocumentsProvider.reset()
        runBlocking { runCatching { storageRuntime.stopAll() } }
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        keyAliases.forEach { alias ->
            runCatching { if (store.containsAlias(alias)) store.deleteEntry(alias) }
        }
        tempRoot.deleteRecursively()
    }

    @Test
    fun directExportLargerThanCacheLimitSucceedsWithZeroCacheGrowthAndHandlesErrorsAndCancel() = runBlocking {
        val host = "archive.example.test"
        val oversizedPayload = ByteArray(512 * 1024) { ((it * 17) and 0xFF).toByte() } // 512 KiB > 256 KiB cache limit!
        val expectedSha256 = MessageDigest.getInstance("SHA-256")
            .digest(oversizedPayload)
            .joinToString("") { "%02x".format(it) }
        val slowRelease = CountDownLatch(1)

        LocalTlsAttachmentServer(host, oversizedPayload, slowRelease).use { server ->
            val identity = IdentityKey("https://$host:${server.port}/api/v1/", "export-device-user")
            keyAliases += DatabaseFactory.userStateSecretName(identity)
            keyAliases += DatabaseFactory.mailCacheSecretName(identity)
            keyAliases += moe.flinty.oamail.cache.EncryptedObjectStore.objectKekSecretName(identity)

            val stamp = sessionRuntime.activate(identity)
            val handle = storageRuntime.getOrOpen(identity)
            // Configure a strict 256 KiB cache limit so the 512 KiB attachment cannot fit in cache.
            handle.userStateDatabase.cachePolicyDao().upsert(CachePolicyEntity(limitBytes = 256L * KIB))

            val client = OkHttpClient.Builder()
                .dns(
                    object : Dns {
                        override fun lookup(hostname: String): List<InetAddress> =
                            listOf(InetAddress.getByName("127.0.0.1"))
                    },
                )
                .sslSocketFactory(
                    server.clientCertificates.sslSocketFactory(),
                    server.clientCertificates.trustManager,
                )
                .build()
            val remoteSource = RemoteContentSource({ client })
            val coordinator = DownloadCoordinator(maxDownloads = 2)
            val key = MailKey(identity, "m-device-1")

            val oversizedRef = AttachmentRef.Remote(
                RemoteAttachment(
                    id = "att-big",
                    filename = "big-report.bin",
                    mimeType = "application/octet-stream",
                    sizeBytes = oversizedPayload.size.toLong(),
                    storagePath = "oversized",
                ),
            )

            // Verify caching via AttachmentRepository rejects oversized attachment upfront!
            val repo = DefaultAttachmentRepository(
                remoteContentSource = remoteSource,
                downloadCoordinator = coordinator,
                currentStamp = { stamp },
                storageHandleFor = storageRuntime::getOrOpen,
            )
            try {
                repo.obtain(key, oversizedRef)
                fail("Expected AttachmentExceedsCacheLimitException for 512 KiB attachment under 256 KiB limit")
            } catch (ex: AttachmentExceedsCacheLimitException) {
                assertFalse(ex.unknownSizeExceeded)
                assertEquals(256L * KIB, ex.cacheLimitBytes)
            }

            val exporter = DefaultAttachmentExporter(
                contentResolver = exportResolver,
                remoteContentSource = remoteSource,
                downloadCoordinator = coordinator,
                currentStamp = { stamp },
                storageHandleFor = storageRuntime::getOrOpen,
            )

            // 1. Direct SAF export > cache limit succeeds cleanly with ZERO cache object byte growth!
            val usageBefore = handle.cacheManager.usage()
            val objectsBefore = handle.cacheManager.cacheFiles.objectsDir.listFiles()?.size ?: 0

            val (okUri, okDoc) = TestExportDocumentsProvider.createDocument(baseContext, "doc-ok")
            val saveResult = exporter.save(key, oversizedRef, okUri)
            assertEquals(SaveResult.SAVED, saveResult)
            assertTrue("Output handle must be closed on completion", okDoc.closedLatch.await(5, TimeUnit.SECONDS))
            assertEquals(oversizedPayload.size.toLong(), okDoc.bytesReceived.get())
            assertEquals(expectedSha256, okDoc.sha256Hex.get())
            assertFalse(TestExportDocumentsProvider.deletedDocIds.contains("doc-ok"))

            val usageAfter = handle.cacheManager.usage()
            val objectsAfter = handle.cacheManager.cacheFiles.objectsDir.listFiles()?.size ?: 0
            assertEquals("Direct export must not grow cache content bytes", usageBefore.content, usageAfter.content)
            assertEquals("Direct export must leave 0 temporary bytes", 0L, usageAfter.temporary)
            assertEquals("Direct export must not create cache object files", objectsBefore, objectsAfter)

            // 2. Interrupted write -> returns FAILED (never SAVED), closes handle, and invokes deleteDocument!
            val (failUri, failDoc) = TestExportDocumentsProvider.createDocument(
                context = baseContext,
                id = "doc-write-fail",
                failAfterBytes = 32L * KIB,
            )
            val failResult = exporter.save(key, oversizedRef, failUri)
            assertEquals(SaveResult.FAILED, failResult)
            assertTrue("Handle must be closed after write error", failDoc.closedLatch.await(5, TimeUnit.SECONDS))
            assertTrue("deleteDocument must be invoked after write error", failDoc.deletedLatch.await(5, TimeUnit.SECONDS))
            assertTrue(TestExportDocumentsProvider.deletedDocIds.contains("doc-write-fail"))

            // 3. Cancellation mid-stream -> returns CANCELLED (never SAVED), closes handle, invokes deleteDocument!
            val (cancelUri, cancelDoc) = TestExportDocumentsProvider.createDocument(baseContext, "doc-cancel")
            val slowRef = AttachmentRef.Remote(
                RemoteAttachment(
                    id = "att-slow",
                    filename = "slow.bin",
                    mimeType = "application/octet-stream",
                    sizeBytes = oversizedPayload.size.toLong(),
                    storagePath = "slow-cancel",
                ),
            )
            var cancelResult: SaveResult? = null
            val job = launch(Dispatchers.IO) {
                cancelResult = exporter.save(key, slowRef, cancelUri)
            }
            assertTrue("Slow stream did not deliver initial chunk", cancelDoc.firstWriteLatch.await(10, TimeUnit.SECONDS))
            job.cancel()
            job.join()
            slowRelease.countDown()

            assertEquals(SaveResult.CANCELLED, cancelResult)
            assertTrue("Handle must be closed after cancellation", cancelDoc.closedLatch.await(5, TimeUnit.SECONDS))
            assertTrue("deleteDocument must be invoked after cancellation", cancelDoc.deletedLatch.await(5, TimeUnit.SECONDS))
            assertTrue(TestExportDocumentsProvider.deletedDocIds.contains("doc-cancel"))
            assertEquals(usageBefore.content, handle.cacheManager.usage().content)
        }
    }
}
