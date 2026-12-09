package moe.flinty.oamail.attachment

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import moe.flinty.oamail.cache.AttachmentEntity
import moe.flinty.oamail.cache.CacheObjectKind
import moe.flinty.oamail.cache.CachePin
import moe.flinty.oamail.cache.CacheTicket
import moe.flinty.oamail.cache.CacheUsage
import moe.flinty.oamail.cache.KIB
import moe.flinty.oamail.cache.ObjectId
import moe.flinty.oamail.cache.VerifiedObjectInfo
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.FetchPriority
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.core.SessionStamp
import moe.flinty.oamail.mail.DownloadCoordinator
import moe.flinty.oamail.mail.RemoteAttachment
import moe.flinty.oamail.mail.RemoteContentSource
import moe.flinty.oamail.reader.AttachmentRef
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AttachmentExporterUnitTest {
    private class FakeAttachmentStorageBackend(
        var cacheLimitBytes: Long = 128L * KIB,
        var failWriteWithStorageError: Boolean = false,
    ) : AttachmentStorageBackend {
        data class StoredObj(
            val kind: CacheObjectKind,
            val mailId: String?,
            val bytes: ByteArray,
            var committed: Boolean,
        )

        val objects = ConcurrentHashMap<ObjectId, StoredObj>()
        val attachmentsByMail = ConcurrentHashMap<String, MutableList<AttachmentEntity>>()
        val mimeByMail = ConcurrentHashMap<String, ObjectId>()
        val storagePathByMail = ConcurrentHashMap<String, String>()
        val activePins = ConcurrentHashMap<MailKey, AtomicInteger>()
        val writesCount = AtomicInteger(0)
        val totalWrittenBytes = AtomicLong(0L)
        private val generation = AtomicLong(1L)

        fun putCommittedObject(
            mailId: String,
            kind: CacheObjectKind,
            bytes: ByteArray,
        ): ObjectId {
            val id = ObjectId.generate()
            objects[id] = StoredObj(kind = kind, mailId = mailId, bytes = bytes.copyOf(), committed = true)
            if (kind == CacheObjectKind.MIME) {
                mimeByMail[mailId] = id
            }
            return id
        }

        fun putAttachmentRow(row: AttachmentEntity) {
            val list = attachmentsByMail.computeIfAbsent(row.mailId) { mutableListOf() }
            synchronized(list) {
                list.removeAll { it.id == row.id }
                list.add(row)
            }
        }

        override suspend fun ticket(stamp: SessionStamp, priority: FetchPriority): CacheTicket =
            CacheTicket(stamp = stamp, generation = generation.get(), priority = priority)

        override suspend fun usage(): CacheUsage {
            val content = objects.values.sumOf { it.bytes.size.toLong() }
            return CacheUsage(
                database = 0L,
                content = content,
                temporary = 0L,
                reserved = 0L,
                limit = cacheLimitBytes,
            )
        }

        override suspend fun pin(key: MailKey): CachePin {
            activePins.computeIfAbsent(key) { AtomicInteger(0) }.incrementAndGet()
            val closed = AtomicBoolean(false)
            return object : CachePin {
                override val key: MailKey = key
                override fun close() {
                    if (closed.compareAndSet(false, true)) {
                        activePins[key]?.decrementAndGet()
                    }
                }
            }
        }

        override suspend fun findAttachments(stamp: SessionStamp, mailId: String): List<AttachmentEntity> {
            val list = attachmentsByMail[mailId] ?: return emptyList()
            return synchronized(list) { list.toList() }
        }

        override suspend fun findMailStoragePath(stamp: SessionStamp, mailId: String): String? =
            storagePathByMail[mailId]

        override suspend fun findVerifiedMimeObject(stamp: SessionStamp, mailId: String): ObjectId? {
            val id = mimeByMail[mailId] ?: return null
            val obj = objects[id] ?: return null
            return if (obj.committed && obj.kind == CacheObjectKind.MIME) id else null
        }

        override suspend fun verifyObject(
            stamp: SessionStamp,
            mailId: String,
            id: ObjectId,
            expectedKind: CacheObjectKind,
            requireCommitted: Boolean,
        ): VerifiedObjectInfo? {
            val obj = objects[id] ?: return null
            if (obj.kind != expectedKind) return null
            if (requireCommitted && (!obj.committed || obj.mailId != mailId)) return null
            return VerifiedObjectInfo(
                id = id,
                kind = obj.kind,
                plaintextLength = obj.bytes.size.toLong(),
                physicalBytes = obj.bytes.size.toLong(),
            )
        }

        override suspend fun writeObject(
            ticket: CacheTicket,
            kind: CacheObjectKind,
            source: InputStream,
        ): ObjectId {
            if (failWriteWithStorageError) {
                throw AppFailureException(AppFailure.Storage)
            }
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0L
            while (true) {
                val read = source.read(buf)
                if (read == -1) break
                total += read
                if (total > cacheLimitBytes) {
                    throw AppFailureException(AppFailure.Limit)
                }
                out.write(buf, 0, read)
            }
            val bytes = out.toByteArray()
            val id = ObjectId.generate()
            objects[id] = StoredObj(kind = kind, mailId = null, bytes = bytes, committed = false)
            writesCount.incrementAndGet()
            totalWrittenBytes.addAndGet(bytes.size.toLong())
            return id
        }

        override fun openObject(id: ObjectId): InputStream {
            val obj = objects[id] ?: throw AppFailureException(AppFailure.CorruptContent)
            return ByteArrayInputStream(obj.bytes)
        }

        override suspend fun commitRemoteAttachment(
            ticket: CacheTicket,
            mailId: String,
            remoteRow: AttachmentEntity,
            newObjectInfo: VerifiedObjectInfo?,
            updatedEmbeddedRow: AttachmentEntity?,
        ) {
            val existingRows = attachmentsByMail[mailId]?.let { synchronized(it) { it.toList() } }.orEmpty()
            val replacedRows = existingRows.filter {
                it.id == remoteRow.id ||
                    (!it.embedded && !remoteRow.remoteAttachmentId.isNullOrBlank() && it.remoteAttachmentId == remoteRow.remoteAttachmentId)
            }
            val replacedIds = replacedRows.map { it.id }.toSet()
            val stillReferenced = existingRows
                .filter { it.id !in replacedIds }
                .mapNotNull { it.objectId }
                .toSet() + setOfNotNull(remoteRow.objectId)
            val toRetire = replacedRows.mapNotNull { it.objectId }.filter { it !in stillReferenced }

            if (newObjectInfo != null) {
                val existing = objects[newObjectInfo.id] ?: throw AppFailureException(AppFailure.Storage)
                objects[newObjectInfo.id] = existing.copy(mailId = mailId, committed = true)
            }
            if (updatedEmbeddedRow != null) {
                putAttachmentRow(updatedEmbeddedRow)
            }
            putAttachmentRow(remoteRow)
            toRetire.forEach { oldId -> objects.remove(ObjectId(oldId)) }
        }

        override suspend fun deleteObjectIfExists(id: ObjectId) {
            objects.remove(id)
        }

        override suspend fun reconcile() = Unit
    }

    private class FakeExportTarget(
        private val failOnWriteAfterBytes: Long? = null,
        private val failOnFlush: Boolean = false,
        private val failOnClose: Boolean = false,
        private val deleteSucceeds: Boolean = true,
        private val onFirstWrite: (() -> Unit)? = null,
    ) : ExportTarget {
        val output = ByteArrayOutputStream()
        val streamOpened = AtomicBoolean(false)
        val streamClosed = AtomicBoolean(false)
        val streamFlushed = AtomicBoolean(false)
        val deleteCalledCount = AtomicInteger(0)
        val deletedKeys = mutableListOf<String>()
        private val writtenBytes = AtomicLong(0L)

        override fun openOutputStream(targetKey: String): OutputStream {
            streamOpened.set(true)
            return object : OutputStream() {
                override fun write(b: Int) {
                    write(byteArrayOf(b.toByte()), 0, 1)
                }

                override fun write(b: ByteArray, off: Int, len: Int) {
                    if (writtenBytes.get() == 0L) {
                        onFirstWrite?.invoke()
                    }
                    val next = writtenBytes.addAndGet(len.toLong())
                    if (failOnWriteAfterBytes != null && next > failOnWriteAfterBytes) {
                        throw IOException("Simulated SAF write failure")
                    }
                    output.write(b, off, len)
                }

                override fun flush() {
                    if (failOnFlush) throw IOException("Simulated SAF flush failure")
                    streamFlushed.set(true)
                    output.flush()
                }

                override fun close() {
                    streamClosed.set(true)
                    if (failOnClose) throw IOException("Simulated SAF close failure")
                    output.close()
                }
            }
        }

        override fun deleteDocument(targetKey: String): Boolean {
            deleteCalledCount.incrementAndGet()
            deletedKeys += targetKey
            return deleteSucceeds
        }
    }

    private data class TestApiServer(
        val server: MockWebServer,
        val identity: IdentityKey,
        val client: OkHttpClient,
    ) : AutoCloseable {
        override fun close() = server.shutdown()
    }

    private fun startApiServer(dispatcher: Dispatcher): TestApiServer {
        val host = "archive.example.test"
        val cert = HeldCertificate.Builder()
            .commonName(host)
            .addSubjectAlternativeName(host)
            .build()
        val serverCerts = HandshakeCertificates.Builder()
            .heldCertificate(cert)
            .build()
        val clientCerts = HandshakeCertificates.Builder()
            .addTrustedCertificate(cert.certificate)
            .build()

        val server = MockWebServer()
        server.protocols = listOf(Protocol.HTTP_1_1)
        server.useHttps(serverCerts.sslSocketFactory(), false)
        server.dispatcher = dispatcher
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        val baseUrl = "https://$host:${server.port}/api/v1/"
        val identity = IdentityKey(baseUrl, "att-user")
        val client = OkHttpClient.Builder()
            .dns(
                object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> =
                        listOf(InetAddress.getByName("127.0.0.1"))
                },
            )
            .sslSocketFactory(clientCerts.sslSocketFactory(), clientCerts.trustManager)
            .build()
        return TestApiServer(server, identity, client)
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun obtainRejectsAlternativesServesEmbeddedOfflineAndReusesCachedRemote() = runTest {
        val serverRequests = AtomicInteger(0)
        val (server, identity, apiClient) = startApiServer(
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    serverRequests.incrementAndGet()
                    return MockResponse().setResponseCode(500)
                }
            },
        )
        try {
            val stamp = SessionStamp(identity, 1L)
            val key = MailKey(identity, "m-1")
            val backend = FakeAttachmentStorageBackend()
            val embBytes = "embedded-pdf-bytes".toByteArray()
            val embId = backend.putCommittedObject(key.id, CacheObjectKind.ATTACHMENT, embBytes)
            val embRef = AttachmentRef.Embedded(
                partId = "1.2",
                objectId = embId,
                filename = "../../secret\\invoice\u202Efdp.pdf",
                mimeType = "APPLICATION/PDF; name=\"x\"",
                sizeBytes = embBytes.size.toLong(),
            )
            val remRef = AttachmentRef.Remote(
                RemoteAttachment(
                    id = "r-1",
                    filename = "invoice.pdf",
                    mimeType = "application/pdf",
                    sizeBytes = embBytes.size.toLong(),
                    storagePath = "bucket/att/r-1",
                ),
            )
            val repo = DefaultAttachmentRepository(
                remoteContentSource = RemoteContentSource({ apiClient }),
                downloadCoordinator = DownloadCoordinator(2),
                currentStamp = { stamp },
                backendProvider = AttachmentBackendProvider { backend },
            )

            // 1. Alternatives MUST be rejected cleanly!
            try {
                repo.obtain(key, AttachmentRef.Alternatives("invoice.pdf", listOf(remRef, embRef)))
                fail("Expected Alternatives to throw IllegalArgumentException")
            } catch (_: IllegalArgumentException) {
                // expected
            }
            assertEquals(0, serverRequests.get())

            // 2. Embedded works offline with 0 server calls, safe display filename, normalized MIME, and pin lifecycle.
            repo.obtain(key, embRef).use { cached ->
                assertEquals(embId, cached.objectId)
                assertEquals("invoicefdp.pdf", cached.filename)
                assertEquals("application/pdf", cached.mimeType)
                assertEquals(embBytes.size.toLong(), cached.plaintextBytes)
                assertEquals(1, backend.activePins[key]?.get())
                assertArrayEquals(embBytes, cached.openStream().use { it.readBytes() })
            }
            assertEquals(0, backend.activePins[key]?.get())
            assertEquals(0, serverRequests.get())

            // 3. Cached Remote reuses verified object with 0 server calls.
            val remBytes = "already-cached-remote".toByteArray()
            val remObjId = backend.putCommittedObject(key.id, CacheObjectKind.ATTACHMENT, remBytes)
            backend.putAttachmentRow(
                AttachmentEntity(
                    id = "rem:${key.id}:r-1",
                    mailId = key.id,
                    remoteAttachmentId = "r-1",
                    partId = null,
                    filename = "invoice.pdf",
                    mimeType = "application/pdf",
                    sizeBytes = remBytes.size.toLong(),
                    storagePath = "bucket/att/r-1",
                    objectId = remObjId.value,
                    embedded = false,
                    sha256 = sha256Hex(remBytes),
                ),
            )
            repo.obtain(key, remRef).use { cached ->
                assertEquals(remObjId, cached.objectId)
                assertArrayEquals(remBytes, cached.openStream().use { it.readBytes() })
            }
            assertEquals(0, serverRequests.get())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun obtainRejectsDeclaredOversizeAndUnknownLyingSizeAndHandlesStorageFailureCleanly() = runTest {
        val serverRequests = AtomicInteger(0)
        val lyingPayload = ByteArray(100 * 1024) { (it % 251).toByte() } // 100 KiB > 32 KiB limit
        val (server, identity, apiClient) = startApiServer(
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    serverRequests.incrementAndGet()
                    return when {
                        request.path?.contains("lying") == true -> MockResponse()
                            .setResponseCode(200)
                            .setHeader("Content-Type", "application/octet-stream")
                            .setChunkedBody(Buffer().write(lyingPayload), 4096) // No Content-Length!
                        else -> MockResponse().setResponseCode(200).setBody(Buffer().write(ByteArray(1024)))
                    }
                }
            },
        )
        try {
            val stamp = SessionStamp(identity, 1L)
            val key = MailKey(identity, "m-size")
            val backend = FakeAttachmentStorageBackend(cacheLimitBytes = 32L * KIB)
            val repo = DefaultAttachmentRepository(
                remoteContentSource = RemoteContentSource({ apiClient }),
                downloadCoordinator = DownloadCoordinator(2),
                currentStamp = { stamp },
                backendProvider = AttachmentBackendProvider { backend },
            )

            // 1. Declared size > cache limit rejected BEFORE any network call!
            val declaredHuge = AttachmentRef.Remote(
                RemoteAttachment("r-huge", "huge.zip", "application/zip", 64L * KIB, "bucket/huge"),
            )
            try {
                repo.obtain(key, declaredHuge)
                fail("Expected AttachmentExceedsCacheLimitException")
            } catch (ex: AttachmentExceedsCacheLimitException) {
                assertEquals(64L * KIB, ex.declaredSizeBytes)
                assertEquals(32L * KIB, ex.cacheLimitBytes)
                assertFalse(ex.unknownSizeExceeded)
            }
            assertEquals("Declared oversize must make ZERO server requests", 0, serverRequests.get())
            assertEquals(0, backend.objects.size)

            // 2. Lying declared size (claims 4 KiB) or unknown size (null) whose actual stream > 32 KiB aborts cleanly!
            val lyingRef = AttachmentRef.Remote(
                RemoteAttachment("r-lying", "lying.bin", null, 4L * KIB, "bucket/lying"),
            )
            try {
                repo.obtain(key, lyingRef)
                fail("Expected AttachmentExceedsCacheLimitException for lying stream")
            } catch (ex: AttachmentExceedsCacheLimitException) {
                assertTrue(ex.unknownSizeExceeded)
                assertEquals(32L * KIB, ex.cacheLimitBytes)
            }
            assertEquals(1, serverRequests.get())
            assertEquals("Failed oversize stream must leave 0 leaked objects", 0, backend.objects.size)
            assertEquals(0, backend.activePins[key]?.get() ?: 0)

            // 3. Storage / disk-full failure cleans up cleanly and throws AppFailure.Storage!
            backend.failWriteWithStorageError = true
            val normalRef = AttachmentRef.Remote(
                RemoteAttachment("r-disk", "small.txt", "text/plain", 1024L, "bucket/small"),
            )
            try {
                repo.obtain(key, normalRef)
                fail("Expected AppFailureException(Storage)")
            } catch (ex: AppFailureException) {
                assertEquals(AppFailure.Storage, ex.failure)
            }
            assertEquals(0, backend.objects.size)
            assertEquals(0, backend.activePins[key]?.get() ?: 0)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun obtainRemotePerformsPostDownloadSha256MergeOnlyWhenBytesActuallyMatch() = runTest {
        val sharedBytes = "identical-attachment-content-12345".toByteArray()
        val differentBytes = "DIFFERENT-attachment-content-12345".toByteArray()
        assertEquals(sharedBytes.size, differentBytes.size)

        val (server, identity, apiClient) = startApiServer(
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when {
                    request.path?.contains("same") == true -> MockResponse().setResponseCode(200).setBody(Buffer().write(sharedBytes))
                    request.path?.contains("diff") == true -> MockResponse().setResponseCode(200).setBody(Buffer().write(differentBytes))
                    else -> MockResponse().setResponseCode(404)
                }
            },
        )
        try {
            val stamp = SessionStamp(identity, 1L)
            val key = MailKey(identity, "m-sha")
            val backend = FakeAttachmentStorageBackend(cacheLimitBytes = 256L * KIB)

            // Seed embedded object + DB row WITHOUT sha256 precomputed.
            val embObjId = backend.putCommittedObject(key.id, CacheObjectKind.ATTACHMENT, sharedBytes)
            backend.putAttachmentRow(
                AttachmentEntity(
                    id = "emb:${key.id}:1.2",
                    mailId = key.id,
                    remoteAttachmentId = null,
                    partId = "1.2",
                    filename = "doc.pdf",
                    mimeType = "application/pdf",
                    sizeBytes = sharedBytes.size.toLong(),
                    storagePath = null,
                    objectId = embObjId.value,
                    embedded = true,
                    sha256 = null,
                ),
            )

            val repo = DefaultAttachmentRepository(
                remoteContentSource = RemoteContentSource({ apiClient }),
                downloadCoordinator = DownloadCoordinator(2),
                currentStamp = { stamp },
                backendProvider = AttachmentBackendProvider { backend },
            )

            // Case A: Remote has exact same SHA-256 -> deduplicates to embedded objectId & deletes temp remote object!
            val sameRef = AttachmentRef.Remote(
                RemoteAttachment("r-same", "doc.pdf", "application/pdf", sharedBytes.size.toLong(), "att/same"),
            )
            repo.obtain(key, sameRef).use { cached ->
                assertEquals("Matching SHA-256 must reuse embedded ObjectId", embObjId, cached.objectId)
                assertEquals(sha256Hex(sharedBytes), cached.sha256)
                assertArrayEquals(sharedBytes, cached.openStream().use { it.readBytes() })
            }
            assertEquals("Duplicate staged object must be removed after SHA-256 merge", 1, backend.objects.size)

            // Case B: Remote has same name/MIME/size but DIFFERENT SHA-256 -> kept as distinct object!
            val diffRef = AttachmentRef.Remote(
                RemoteAttachment("r-diff", "doc.pdf", "application/pdf", differentBytes.size.toLong(), "att/diff"),
            )
            repo.obtain(key, diffRef).use { cached ->
                assertNotEquals("Different SHA-256 must NOT merge with embedded object", embObjId, cached.objectId)
                assertEquals(sha256Hex(differentBytes), cached.sha256)
                assertArrayEquals(differentBytes, cached.openStream().use { it.readBytes() })
            }
            assertEquals("Distinct bytes must preserve both objects", 2, backend.objects.size)

            // Case C: Superseded remote object (e.g., corrupted & re-downloaded) is retired cleanly without orphan leak!
            val oldDiffObjId = ObjectId(
                backend.findAttachments(stamp, key.id).first { it.remoteAttachmentId == "r-diff" }.objectId!!,
            )
            // Corrupt oldDiffObjId by marking it uncommitted so fast-path skips it and forces re-download.
            backend.objects[oldDiffObjId] = backend.objects[oldDiffObjId]!!.copy(committed = false)
            repo.obtain(key, diffRef).use { refreshed ->
                assertNotEquals(oldDiffObjId, refreshed.objectId)
                assertArrayEquals(differentBytes, refreshed.openStream().use { it.readBytes() })
            }
            assertFalse("Superseded remote ObjectId must be retired", backend.objects.containsKey(oldDiffObjId))
            assertEquals("Only embedded + refreshed remote object should remain", 2, backend.objects.size)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun directExportStreamsOversizedRemoteWithoutCacheGrowthAndHandlesErrorsAndCancel() = runTest {
        val oversizedPayload = ByteArray(300 * 1024) { ((it * 31) and 0xFF).toByte() } // 300 KiB > 32 KiB cache limit!
        val cancelGate = CompletableDeferred<Unit>()
        val cancelStreamStarted = CompletableDeferred<Unit>()

        val (server, identity, apiClient) = startApiServer(
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when {
                    request.path?.contains("oversize-chunked") == true -> MockResponse()
                        .setResponseCode(200)
                        .setChunkedBody(Buffer().write(oversizedPayload), 16_384) // Unknown Content-Length
                    request.path?.contains("slow-cancel") == true -> {
                        cancelStreamStarted.complete(Unit)
                        kotlinx.coroutines.runBlocking { cancelGate.await() }
                        MockResponse().setResponseCode(200).setBody(Buffer().write(oversizedPayload))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            },
        )

        try {
            val stamp = SessionStamp(identity, 1L)
            val key = MailKey(identity, "m-exp")
            val backend = FakeAttachmentStorageBackend(cacheLimitBytes = 32L * KIB)
            val coordinator = DownloadCoordinator(maxDownloads = 2)
            val remoteRef = AttachmentRef.Remote(
                RemoteAttachment("r-big", "video.bin", null, null, "bucket/oversize-chunked"),
            )

            // 1. Oversized stream (> cache limit, no Content-Length) saves cleanly with ZERO cache writes!
            val okTarget = FakeExportTarget()
            val exporter = DefaultAttachmentExporter(
                remoteContentSource = RemoteContentSource({ apiClient }),
                downloadCoordinator = coordinator,
                currentStamp = { stamp },
                backendFor = { backend },
                exportTarget = okTarget,
            )
            val saved = exporter.saveToTarget(key, remoteRef, "content://doc/ok")
            assertEquals(SaveResult.SAVED, saved.result)
            assertFalse(saved.residualCleanupFailed)
            assertTrue(okTarget.streamFlushed.get())
            assertTrue(okTarget.streamClosed.get())
            assertEquals(0, okTarget.deleteCalledCount.get())
            assertArrayEquals(oversizedPayload, okTarget.output.toByteArray())
            assertEquals("Direct export must NEVER write to private cache", 0, backend.writesCount.get())
            assertEquals(0L, backend.totalWrittenBytes.get())

            // 1b. Embedded attachment exports offline with 0 cache writes!
            val embBytes = "embedded-direct-export-bytes".toByteArray()
            val embId = backend.putCommittedObject(key.id, CacheObjectKind.ATTACHMENT, embBytes)
            val embRef = AttachmentRef.Embedded("1.1", embId, "emb.txt", "text/plain", embBytes.size.toLong())
            val embTarget = FakeExportTarget()
            val embExporter = DefaultAttachmentExporter(
                remoteContentSource = RemoteContentSource({ apiClient }),
                downloadCoordinator = coordinator,
                currentStamp = { stamp },
                backendFor = { backend },
                exportTarget = embTarget,
            )
            val embSaved = embExporter.saveToTarget(key, embRef, "content://doc/emb")
            assertEquals(SaveResult.SAVED, embSaved.result)
            assertArrayEquals(embBytes, embTarget.output.toByteArray())
            assertEquals(0, backend.writesCount.get())

            // 2. Alternatives MUST be rejected before opening target.
            val altTarget = FakeExportTarget()
            val altExporter = DefaultAttachmentExporter(
                remoteContentSource = RemoteContentSource({ apiClient }),
                downloadCoordinator = coordinator,
                currentStamp = { stamp },
                backendFor = { backend },
                exportTarget = altTarget,
            )
            try {
                altExporter.saveToTarget(key, AttachmentRef.Alternatives("x", listOf(remoteRef)), "content://doc/alt")
                fail("Expected Alternatives rejection")
            } catch (_: IllegalArgumentException) {
                // expected
            }
            assertFalse(altTarget.streamOpened.get())

            // 3. Write error -> handle closed, deleteDocument called, returns FAILED!
            val writeFailTarget = FakeExportTarget(failOnWriteAfterBytes = 16_384L)
            val writeFailExporter = DefaultAttachmentExporter(
                remoteContentSource = RemoteContentSource({ apiClient }),
                downloadCoordinator = coordinator,
                currentStamp = { stamp },
                backendFor = { backend },
                exportTarget = writeFailTarget,
            )
            val writeRes = writeFailExporter.saveToTarget(key, remoteRef, "content://doc/write-fail")
            assertEquals(SaveResult.FAILED, writeRes.result)
            assertTrue(writeFailTarget.streamClosed.get())
            assertEquals(1, writeFailTarget.deleteCalledCount.get())

            // 3b. Flush error -> handle closed, deleteDocument called, returns FAILED!
            val flushFailTarget = FakeExportTarget(failOnFlush = true)
            val flushFailExporter = DefaultAttachmentExporter(
                remoteContentSource = RemoteContentSource({ apiClient }),
                downloadCoordinator = coordinator,
                currentStamp = { stamp },
                backendFor = { backend },
                exportTarget = flushFailTarget,
            )
            val flushRes = flushFailExporter.saveToTarget(key, remoteRef, "content://doc/flush-fail")
            assertEquals(SaveResult.FAILED, flushRes.result)
            assertTrue(flushFailTarget.streamClosed.get())
            assertEquals(1, flushFailTarget.deleteCalledCount.get())

            // 4. Close error (even after full EOF & flush!) -> NEVER SAVED; deletes incomplete doc & reports residual if delete fails!
            val closeFailTarget = FakeExportTarget(failOnClose = true, deleteSucceeds = false)
            val closeFailExporter = DefaultAttachmentExporter(
                remoteContentSource = RemoteContentSource({ apiClient }),
                downloadCoordinator = coordinator,
                currentStamp = { stamp },
                backendFor = { backend },
                exportTarget = closeFailTarget,
            )
            val closeRes = closeFailExporter.saveToTarget(key, remoteRef, "content://doc/close-fail")
            assertEquals(SaveResult.FAILED, closeRes.result)
            assertTrue(closeRes.residualCleanupFailed)
            assertEquals(1, closeFailTarget.deleteCalledCount.get())

            // 5. Cancellation mid-download -> handle closed, deleteDocument called, returns CANCELLED!
            val cancelTarget = FakeExportTarget()
            val cancelExporter = DefaultAttachmentExporter(
                remoteContentSource = RemoteContentSource({ apiClient }),
                downloadCoordinator = coordinator,
                currentStamp = { stamp },
                backendFor = { backend },
                exportTarget = cancelTarget,
            )
            val slowRef = AttachmentRef.Remote(
                RemoteAttachment("r-slow", "slow.bin", null, null, "bucket/slow-cancel"),
            )
            var cancelOutcome: ExportOutcome? = null
            val job = launch(Dispatchers.IO) {
                cancelOutcome = cancelExporter.saveToTarget(key, slowRef, "content://doc/cancel")
            }
            cancelStreamStarted.await()
            job.cancel()
            job.join()
            cancelGate.complete(Unit)
            assertNotNull(cancelOutcome)
            assertEquals(SaveResult.CANCELLED, cancelOutcome!!.result)
            assertTrue(cancelTarget.streamClosed.get())
            assertEquals(1, cancelTarget.deleteCalledCount.get())
            assertEquals(0, backend.writesCount.get())
        } finally {
            cancelGate.complete(Unit)
            server.shutdown()
        }
    }

    @Test
    fun saveEmlStreamsCachedOfflineOrDirectRemoteWithoutCacheGrowth() = runTest {
        val rawRemoteEml = "From: a@example.test\r\nSubject: Remote\r\n\r\nArchived remote body\r\n"
        val rawCachedEml = "From: b@example.test\r\nSubject: Cached\r\n\r\nCached offline body\r\n"
        val oversizedStorageEml = ("From: c@example.test\r\nSubject: Big\r\n\r\n" + "Z".repeat(96 * 1024) + "\r\n").toByteArray()
        val rawBufferInts = rawRemoteEml.toByteArray(Charsets.UTF_8).joinToString(",") { (it.toInt() and 0xFF).toString() }
        val detailJson = """
            {
              "id": "m-remote",
              "ingestionSourceId": "s-1",
              "subject": "Remote",
              "senderEmail": "a@example.test",
              "sentAt": "2026-12-08T10:00:00Z",
              "attachments": [],
              "raw": { "type": "Buffer", "data": [$rawBufferInts] }
            }
        """.trimIndent()

        val detailRequests = AtomicInteger(0)
        val storageRequests = AtomicInteger(0)
        val (server, identity, apiClient) = startApiServer(
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    return when {
                        path == "/api/v1/archived-emails/m-remote" -> {
                            detailRequests.incrementAndGet()
                            MockResponse()
                                .setResponseCode(200)
                                .setHeader("Content-Type", "application/json")
                                .setBody(detailJson)
                        }
                        path == "/api/v1/storage/download?path=eml%2Fm-storage.eml" -> {
                            storageRequests.incrementAndGet()
                            MockResponse()
                                .setResponseCode(200)
                                .setHeader("Content-Type", "message/rfc822")
                                .setBody(Buffer().write(oversizedStorageEml))
                        }
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            },
        )

        try {
            val stamp = SessionStamp(identity, 1L)
            val backend = FakeAttachmentStorageBackend(cacheLimitBytes = 32L * KIB)
            val cachedKey = MailKey(identity, "m-cached")
            backend.putCommittedObject(cachedKey.id, CacheObjectKind.MIME, rawCachedEml.toByteArray())

            // 1. Offline cached EML exports with 0 network calls & 0 cache writes!
            val cachedTarget = FakeExportTarget()
            val cachedExporter = DefaultAttachmentExporter(
                remoteContentSource = RemoteContentSource({ apiClient }),
                downloadCoordinator = DownloadCoordinator(2),
                currentStamp = { stamp },
                backendFor = { backend },
                exportTarget = cachedTarget,
            )
            val offlineRes = cachedExporter.saveEmlToTarget(cachedKey, "content://doc/cached.eml")
            assertEquals(SaveResult.SAVED, offlineRes.result)
            assertEquals(0, detailRequests.get())
            assertEquals(0, storageRequests.get())
            assertEquals(0, backend.writesCount.get())
            assertEquals(rawCachedEml, cachedTarget.output.toString(Charsets.UTF_8.name()))

            // 2. Uncached EML with known storagePath streams directly via GET /storage/download?path=...
            //    even when larger than cache limit (96 KiB > 32 KiB), with 0 /archived-emails/:id calls & 0 cache writes!
            backend.storagePathByMail["m-storage"] = "eml/m-storage.eml"
            val storageTarget = FakeExportTarget()
            val storageExporter = DefaultAttachmentExporter(
                remoteContentSource = RemoteContentSource({ apiClient }),
                downloadCoordinator = DownloadCoordinator(2),
                currentStamp = { stamp },
                backendFor = { backend },
                exportTarget = storageTarget,
            )
            val storageRes = storageExporter.saveEmlToTarget(MailKey(identity, "m-storage"), "content://doc/storage.eml")
            assertEquals(SaveResult.SAVED, storageRes.result)
            assertEquals(1, storageRequests.get())
            assertEquals(0, detailRequests.get())
            assertEquals(0, backend.writesCount.get())
            assertArrayEquals(oversizedStorageEml, storageTarget.output.toByteArray())

            // 3. Uncached EML WITHOUT storagePath falls back to /archived-emails/:id with 0 cache writes!
            val remoteTarget = FakeExportTarget()
            val remoteExporter = DefaultAttachmentExporter(
                remoteContentSource = RemoteContentSource({ apiClient }),
                downloadCoordinator = DownloadCoordinator(2),
                currentStamp = { stamp },
                backendFor = { backend },
                exportTarget = remoteTarget,
            )
            val remoteRes = remoteExporter.saveEmlToTarget(MailKey(identity, "m-remote"), "content://doc/remote.eml")
            assertEquals(SaveResult.SAVED, remoteRes.result)
            assertEquals(1, detailRequests.get())
            assertEquals(1, storageRequests.get())
            assertEquals(0, backend.writesCount.get())
            assertEquals(rawRemoteEml, remoteTarget.output.toString(Charsets.UTF_8.name()))
        } finally {
            server.shutdown()
        }
    }
}
