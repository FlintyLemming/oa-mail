package moe.flinty.oamail.integration

import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.util.Base64
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import moe.flinty.oamail.attachment.AttachmentExceedsCacheLimitException
import moe.flinty.oamail.attachment.AttachmentProvider
import moe.flinty.oamail.attachment.DEFAULT_ATTACHMENT_FILENAME
import moe.flinty.oamail.attachment.DefaultAttachmentExporter
import moe.flinty.oamail.attachment.DefaultAttachmentRepository
import moe.flinty.oamail.attachment.DefaultShareLeaseStore
import moe.flinty.oamail.attachment.ExportTarget
import moe.flinty.oamail.attachment.MAX_SAFE_DISPLAY_FILENAME_LENGTH
import moe.flinty.oamail.attachment.RealAttachmentStorageBackend
import moe.flinty.oamail.attachment.SaveResult
import moe.flinty.oamail.attachment.TestExportDocumentsProvider
import moe.flinty.oamail.attachment.safeDisplayFilename
import moe.flinty.oamail.attachment.validateAttachmentOpenMode
import moe.flinty.oamail.cache.AttachmentEntity
import moe.flinty.oamail.cache.CacheBodyState
import moe.flinty.oamail.cache.CacheFiles
import moe.flinty.oamail.cache.CacheObjectEntity
import moe.flinty.oamail.cache.CacheObjectKind
import moe.flinty.oamail.cache.DatabaseFactory
import moe.flinty.oamail.cache.IdentityStorageRuntime
import moe.flinty.oamail.cache.KIB
import moe.flinty.oamail.cache.MailEntity
import moe.flinty.oamail.connection.CredentialVault
import moe.flinty.oamail.connection.SessionRuntime
import moe.flinty.oamail.connection.StaleSessionException
import moe.flinty.oamail.core.AttachmentPresence
import moe.flinty.oamail.core.FetchPriority
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.mail.DownloadCoordinator
import moe.flinty.oamail.mail.RemoteAttachment
import moe.flinty.oamail.mail.RemoteContentSource
import moe.flinty.oamail.reader.AttachmentRef
import moe.flinty.oamail.reader.MimeParser
import moe.flinty.oamail.state.CachePolicyEntity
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
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AttachmentSecurityIntegrationTest {
    private lateinit var baseContext: Context
    private lateinit var isolatedContext: Context
    private lateinit var tempRoot: File
    private lateinit var vault: CredentialVault
    private lateinit var databaseFactory: DatabaseFactory
    private lateinit var sessionRuntime: SessionRuntime
    private lateinit var storageRuntime: IdentityStorageRuntime
    private val keyAliases = mutableListOf<String>()
    private val servers = mutableListOf<MockWebServer>()

    private class MutableClock(var current: Instant) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = this
        override fun instant(): Instant = current
        fun advance(duration: Duration) {
            current = current.plus(duration)
        }
    }

    @Before
    fun setUp() {
        TestExportDocumentsProvider.reset()
        baseContext = ApplicationProvider.getApplicationContext()
        val id = "attsec-${UUID.randomUUID()}"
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
        AttachmentProvider.setTestStoreOverride(null)
        TestExportDocumentsProvider.reset()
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
    fun hostileFilenamesSanitizeSuggestedNameAndKeepRandomPrivateObjectIds(): Unit = runBlocking {
        // 1. Direct filename sanitization matrix: path traversal, BiDi overrides/isolates, controls, dots, surrogate truncation.
        val cases = listOf(
            "../../etc/passwd" to "passwd",
            "..\\..\\Windows\\System32\\cmd.exe" to "cmd.exe",
            "/absolute/path/secret.pdf" to "secret.pdf",
            "invoice\u202Efdp.exe" to "invoicefdp.exe",
            "report\u2066hidden\u2069\u200E\u200F\uFEFF.pdf" to "reporthidden.pdf",
            "bad\u0000null\r\nname.txt" to "badnullname.txt",
            ".." to DEFAULT_ATTACHMENT_FILENAME,
            "." to DEFAULT_ATTACHMENT_FILENAME,
            "   \u202E\u200F  " to DEFAULT_ATTACHMENT_FILENAME,
        )
        for ((raw, expected) in cases) {
            val sanitized = safeDisplayFilename(raw)
            assertEquals("Mismatch sanitizing '$raw'", expected, sanitized)
            assertFilenameIsSafe(sanitized)
        }
        val longEmojiName = "a".repeat(MAX_SAFE_DISPLAY_FILENAME_LENGTH - 1) + "\uD83D\uDCC4.pdf"
        val truncated = safeDisplayFilename(longEmojiName)
        assertTrue(truncated.length <= MAX_SAFE_DISPLAY_FILENAME_LENGTH)
        assertFalse("Truncation must not leave dangling high surrogate", Character.isHighSurrogate(truncated.last()))
        assertFilenameIsSafe(truncated)

        // RED-proof: our filename safety verifier MUST reject unsanitized hostile raw filenames!
        val hostileRaw = "../../../evil\u202Efdp.pdf"
        assertTrue(
            "RED-proof: safety verifier must catch unsanitized traversal + BiDi filename",
            runCatching { assertFilenameIsSafe(hostileRaw) }.isFailure,
        )

        // 2. End-to-end remote attachment download + MIME embedded attachment -> random ObjectId path on disk, sanitized name exposed.
        val host = "att-names.example.test"
        val (serverCerts, clientCerts) = createTlsPair(host)
        val payload = "%PDF-1.4\n%hostile-filename-payload".toByteArray(StandardCharsets.UTF_8)
        val server = newServer().apply {
            protocols = listOf(Protocol.HTTP_1_1)
            useHttps(serverCerts.sslSocketFactory(), false)
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/pdf")
                    .setBody(Buffer().write(payload))
            }
            start(InetAddress.getByName("127.0.0.1"), 0)
        }

        val identity = IdentityKey("https://$host:${server.port}/api/v1/", "names-user")
        val stamp = sessionRuntime.activate(identity)
        val handle = storageRuntime.getOrOpen(identity)
        val mailKey = MailKey(identity, "m-hostile-name")

        val seedTicket = handle.cacheManager.ticket(stamp, FetchPriority.FOREGROUND)
        handle.cacheManager.writeMetadata(seedTicket, growthPages = 6) { db ->
            db.mailDao().upsert(sampleMailEntity(mailKey.id))
        }

        val client = createTestOkHttpClient(clientCerts)
        try {
            val remoteSource = RemoteContentSource({ client })
            val repo = DefaultAttachmentRepository(
                remoteContentSource = remoteSource,
                downloadCoordinator = DownloadCoordinator(maxDownloads = 2),
                currentStamp = { stamp },
                storageHandleFor = storageRuntime::getOrOpen,
            )

            val remoteRef = AttachmentRef.Remote(
                RemoteAttachment(
                    id = "att-hostile-1",
                    filename = hostileRaw,
                    mimeType = "application/pdf",
                    sizeBytes = payload.size.toLong(),
                    storagePath = "bucket/2026/att-hostile-1",
                ),
            )
            val cached = repo.obtain(mailKey, remoteRef)
            try {
                assertEquals("evilfdp.pdf", cached.filename)
                assertFilenameIsSafe(cached.filename)

                // Private storage path MUST be random 32-hex ObjectId inside objectsDir — never server filename!
                val objFile = handle.objectStore.objectFile(cached.objectId)
                assertTrue("Encrypted object file must exist", objFile.isFile)
                assertTrue(
                    "Private object filename must be random hex ObjectId, got '${objFile.name}'",
                    Regex("^[0-9a-f]{32,64}$").matches(objFile.name),
                )
                assertTrue(
                    "Object path must stay strictly inside objectsDir",
                    objFile.canonicalPath.startsWith(handle.cacheManager.cacheFiles.objectsDir.canonicalPath + File.separator),
                )
                assertFalse(objFile.absolutePath.contains("evil"))
                assertFalse(objFile.absolutePath.contains(".."))
                assertFalse(objFile.absolutePath.contains("\u202E"))

                // Grant lease -> AttachmentProvider query & Intent ClipData expose ONLY sanitized filename!
                val leaseStore = DefaultShareLeaseStore(
                    context = baseContext,
                    currentStamp = { sessionRuntime.current.value ?: throw StaleSessionException() },
                    storageHandleFor = storageRuntime::getOrOpen,
                )
                AttachmentProvider.setTestStoreOverride(leaseStore)
                val leaseUri = leaseStore.grant(mailKey, cached)
                baseContext.contentResolver.query(leaseUri, null, null, null, null)!!.use { cursor ->
                    assertTrue(cursor.moveToFirst())
                    assertEquals("evilfdp.pdf", cursor.getString(0))
                }
                val viewIntent = AttachmentProvider.createViewIntent(leaseUri, hostileRaw, "application/pdf")
                assertEquals("evilfdp.pdf", viewIntent.clipData!!.description.label.toString())
            } finally {
                cached.close()
            }

            // 3. MIME-embedded attachment with RFC 2047 encoded hostile Content-Disposition filename (traversal + BiDi RLO).
            val encodedHostileFilename = "=?UTF-8?B?" +
                Base64.encodeToString("../../\u202Eexe.pdf".toByteArray(StandardCharsets.UTF_8), Base64.NO_WRAP) +
                "?="
            val embeddedMime = (
                "From: sender@example.test\r\n" +
                    "To: reader@example.test\r\n" +
                    "Subject: Embedded Hostile Name\r\n" +
                    "MIME-Version: 1.0\r\n" +
                    "Content-Type: multipart/mixed; boundary=\"emb1\"\r\n\r\n" +
                    "--emb1\r\nContent-Type: text/plain\r\n\r\nBody\r\n" +
                    "--emb1\r\nContent-Type: application/pdf\r\n" +
                    "Content-Disposition: attachment; filename=\"$encodedHostileFilename\"\r\n\r\n" +
                    "%PDF-1.4\r\n" +
                    "--emb1--\r\n"
                ).toByteArray(StandardCharsets.UTF_8)
            val ticket = handle.cacheManager.ticket(stamp, FetchPriority.FOREGROUND)
            val parsed = MimeParser(handle.objectStore).parse(ByteArrayInputStream(embeddedMime), ticket, emptyList())
            val embedded = parsed.attachments.single() as AttachmentRef.Embedded
            val embFile = handle.objectStore.objectFile(embedded.objectId)
            assertTrue(Regex("^[0-9a-f]{32,64}$").matches(embFile.name))
            assertEquals("exe.pdf", safeDisplayFilename(embedded.filename))
            handle.objectStore.deleteIfExists(embedded.objectId)
            parsed.text?.let { handle.objectStore.deleteIfExists(it) }
            Unit
        } finally {
            shutdownClient(client)
        }
    }

    @Test
    fun attachmentProviderDeniesWriteUnauthorizedExpiredCrossIdentityAndRevokesActiveLease(): Unit = runBlocking {
        val authority = "${baseContext.packageName}${DefaultShareLeaseStore.AUTHORITY_SUFFIX}"

        // 1. Manifest isolation: non-exported + per-URI read permission grant only.
        val providerInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            baseContext.packageManager.resolveContentProvider(
                authority,
                android.content.pm.PackageManager.ComponentInfoFlags.of(0L),
            )
        } else {
            @Suppress("DEPRECATION")
            baseContext.packageManager.resolveContentProvider(authority, 0)
        }
        assertNotNull("AttachmentProvider must be registered", providerInfo)
        assertFalse("AttachmentProvider must not be exported (blocks unauthorized external callers)", providerInfo!!.exported)
        assertTrue("AttachmentProvider must require explicit grantUriPermissions", providerInfo.grantUriPermissions)

        val identityA = IdentityKey("https://archive-a.example.test/api/v1/", "prov-sec-a")
        val identityB = IdentityKey("https://archive-b.example.test/api/v1/", "prov-sec-b")
        val stampA = sessionRuntime.activate(identityA)
        val handleA = storageRuntime.getOrOpen(identityA)
        val mailKey = MailKey(identityA, "m-prov-sec")

        val secretMarker = "OAMAIL_ATT_SEC_PLAINTEXT_MARKER_445566"
        val markerBytes = secretMarker.toByteArray(StandardCharsets.UTF_8)
        val payload = ByteArray(256 * 1024) { idx ->
            if (idx < markerBytes.size) markerBytes[idx] else ((idx * 31) and 0xFF).toByte()
        }

        val ticket = handleA.cacheManager.ticket(stampA, FetchPriority.FOREGROUND)
        val objId = handleA.objectStore.write(ticket, CacheObjectKind.ATTACHMENT, ByteArrayInputStream(payload))
        val verifiedObj = handleA.objectStore.verify(objId, CacheObjectKind.ATTACHMENT)
        handleA.cacheManager.writeMetadata(ticket, growthPages = 6) { db ->
            db.mailDao().upsert(sampleMailEntity(mailKey.id))
            db.cacheObjectDao().upsert(
                CacheObjectEntity(
                    objectId = objId.value,
                    mailId = mailKey.id,
                    kind = CacheObjectKind.ATTACHMENT,
                    relativeId = "${CacheFiles.OBJECTS_DIR_NAME}/${objId.value}",
                    plaintextLength = verifiedObj.plaintextLength,
                    physicalBytes = verifiedObj.physicalBytes,
                    committed = true,
                    generation = ticket.generation,
                ),
            )
            db.attachmentDao().upsertAll(
                listOf(
                    AttachmentEntity(
                        id = "rem:${mailKey.id}:att-sec",
                        mailId = mailKey.id,
                        remoteAttachmentId = "att-sec",
                        partId = null,
                        filename = "../secret\u202Etxt.pdf",
                        mimeType = "application/pdf",
                        sizeBytes = verifiedObj.plaintextLength,
                        storagePath = "bucket/att-sec",
                        objectId = objId.value,
                        embedded = false,
                        sha256 = null,
                    ),
                ),
            )
        }

        val clock = MutableClock(Instant.parse("2026-12-08T12:00:00Z"))
        val leaseStore = DefaultShareLeaseStore(
            context = baseContext,
            currentStamp = { sessionRuntime.current.value ?: throw StaleSessionException() },
            storageHandleFor = storageRuntime::getOrOpen,
            clock = clock,
        )
        AttachmentProvider.setTestStoreOverride(leaseStore)
        val resolver = baseContext.contentResolver

        val leaseUri = leaseStore.grant(mailKey, objId)
        val token = leaseUri.toString().substringAfterLast('/')
        assertFalse("Lease URI must not leak ObjectId", leaseUri.toString().contains(objId.value))
        assertFalse("Lease URI must not leak mailId", leaseUri.toString().contains(mailKey.id))

        // 2. Write modes & ContentProvider mutations MUST be denied!
        assertWriteModesDenied { mode -> resolver.openFileDescriptor(leaseUri, mode) }
        assertWriteModesDenied { mode -> resolver.openAssetFileDescriptor(leaseUri, mode) }
        assertWriteModesDenied { mode -> validateAttachmentOpenMode(mode) }

        // RED-proof: verifying our write-mode checker FAILS against a permissive fake that allows "rw"!
        val permissiveCaught = runCatching {
            assertWriteModesDenied { mode ->
                if (mode != "r" && mode != "rw") throw SecurityException("denied")
            }
        }.isFailure
        assertTrue("RED-proof: write-mode checker must fail if 'rw' is permitted", permissiveCaught)

        for (mutation in listOf(
            { resolver.insert(leaseUri, ContentValues()) },
            { resolver.update(leaseUri, ContentValues(), null, null) },
            { resolver.delete(leaseUri, null, null) },
        )) {
            val threwUnsupported = runCatching { mutation() }.exceptionOrNull() is UnsupportedOperationException
            assertTrue("AttachmentProvider mutation must throw UnsupportedOperationException", threwUnsupported)
        }

        // View & chooser intents grant ONLY FLAG_GRANT_READ_URI_PERMISSION (zero write/prefix/persistable flags).
        for (intent in listOf(
            AttachmentProvider.createViewIntent(leaseUri, "../secret.pdf", "application/pdf"),
            AttachmentProvider.createChooserIntent(leaseUri, "../secret.pdf", "application/pdf", "Open"),
        )) {
            assertTrue((intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0)
            assertEquals(0, intent.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            assertEquals(0, intent.flags and Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)
            assertEquals(0, intent.flags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }

        // 3. Unauthorized / forged / malformed caller URIs MUST all be denied!
        val unauthorizedUris = listOf(
            "content://$authority/lease/${"f".repeat(64)}".toUri(),
            "content://$authority/lease/$token/".toUri(),
            "content://$authority/%6cease/$token".toUri(),
            "content://$authority/lease/../lease/$token".toUri(),
            "content://$authority/lease/$token?raw=1".toUri(),
            "content://$authority/lease/$token#frag".toUri(),
        )
        for (badUri in unauthorizedUris) {
            assertLeaseDenied(resolver, badUri)
            assertNull(resolver.getType(badUri))
        }
        val directProvider = AttachmentProvider()
        val doubleSlashUri = "content://$authority//lease//$token".toUri()
        assertNull(leaseStore.parseToken(doubleSlashUri))
        assertTrue(runCatching { directProvider.openFile(doubleSlashUri, "r") }.exceptionOrNull() is FileNotFoundException)
        assertTrue(runCatching { directProvider.query(doubleSlashUri, null, null, null, null) }.exceptionOrNull() is SecurityException)

        // 4. Valid lease is read-only, streams exact bytes, exposes ONLY DISPLAY_NAME + SIZE, and leaves ZERO plaintext on disk!
        resolver.query(leaseUri, null, null, null, null)!!.use { cursor ->
            assertEquals(listOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), cursor.columnNames.toList())
            assertTrue(cursor.moveToFirst())
            assertEquals("secrettxt.pdf", cursor.getString(0))
            assertEquals(payload.size.toLong(), cursor.getLong(1))
        }
        val decrypted = resolver.openFileDescriptor(leaseUri, "r")!!.use { pfd ->
            ParcelFileDescriptor.AutoCloseInputStream(pfd).use { it.readBytes() }
        }
        assertArrayEquals(payload, decrypted)
        for (file in tempRoot.walkTopDown().filter { it.isFile }) {
            assertFalse("Plaintext must never appear on disk", containsBytes(file.readBytes(), markerBytes))
        }

        // 5. Expired lease (after 10-minute TTL): new opens/queries denied, already-open pipe still completes cleanly!
        val openBeforeExpiry = resolver.openFileDescriptor(leaseUri, "r")!!
        clock.advance(Duration.ofMinutes(10))
        assertLeaseDenied(resolver, leaseUri)
        val drainedBeforeExpiry = openBeforeExpiry.use { pfd ->
            ParcelFileDescriptor.AutoCloseInputStream(pfd).use { it.readBytes() }
        }
        assertArrayEquals(payload, drainedBeforeExpiry)

        // 6. Cross-identity access -> DENIED immediately!
        val leaseCrossId = leaseStore.grant(mailKey, objId)
        sessionRuntime.activate(identityB)
        assertLeaseDenied(resolver, leaseCrossId)

        // 7. Same-identity epoch rotation -> old-epoch lease DENIED immediately!
        sessionRuntime.activate(identityA)
        val leaseOldEpoch = leaseStore.grant(mailKey, objId)
        sessionRuntime.activate(identityA) // bumps epoch
        assertLeaseDenied(resolver, leaseOldEpoch)

        // 8. Explicit revoke(uri) denies new opens AND cancels an active stalled reliable pipe!
        val leaseToRevoke = leaseStore.grant(mailKey, objId)
        val stalledPfd = resolver.openFileDescriptor(leaseToRevoke, "r")!!
        val stalledInput = ParcelFileDescriptor.AutoCloseInputStream(stalledPfd)
        val firstChunk = ByteArray(1024)
        val firstRead = stalledInput.read(firstChunk)
        assertTrue(firstRead > 0)

        leaseStore.revoke(leaseToRevoke)
        assertLeaseDenied(resolver, leaseToRevoke)

        var pipeAborted = false
        var totalDrained = firstRead
        try {
            totalDrained += stalledInput.readBytes().size
            stalledPfd.checkError()
        } catch (_: IOException) {
            pipeAborted = true
        } finally {
            runCatching { stalledInput.close() }
        }
        assertTrue(
            "Revoked active pipe must abort or report error before full payload (drained=$totalDrained)",
            pipeAborted || totalDrained < payload.size,
        )

        // 9. Cache generation bump (clearMailCache) invalidates prior lease immediately!
        val leaseBeforeClear = leaseStore.grant(mailKey, objId)
        handleA.maintenance.clearMailCache()
        assertLeaseDenied(resolver, leaseBeforeClear)
    }

    @Test
    fun directSaveExceedingCacheBudgetExportsExactBytesWithZeroPrivateCopyAndRejectsCancelOrCloseFailure(): Unit = runBlocking {
        val host = "att-export.example.test"
        val (serverCerts, clientCerts) = createTlsPair(host)
        val oversizedPayload = ByteArray(512 * 1024) { ((it * 19 + 7) and 0xFF).toByte() } // 512 KiB > 256 KiB cache budget
        val expectedSha256 = sha256Hex(oversizedPayload)

        val server = newServer().apply {
            protocols = listOf(Protocol.HTTP_1_1)
            useHttps(serverCerts.sslSocketFactory(), false)
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    return when {
                        path.contains("path=oversized") -> MockResponse()
                            .setResponseCode(200)
                            .setHeader("Content-Type", "application/octet-stream")
                            .setChunkedBody(Buffer().write(oversizedPayload), 16 * 1024)
                        path.contains("path=slow-cancel") -> MockResponse()
                            .setResponseCode(200)
                            .setHeader("Content-Type", "application/octet-stream")
                            .setBody(Buffer().write(oversizedPayload))
                            .throttleBody(16L * 1024L, 500, TimeUnit.MILLISECONDS)
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            start(InetAddress.getByName("127.0.0.1"), 0)
        }

        val identity = IdentityKey("https://$host:${server.port}/api/v1/", "export-sec-user")
        val stamp = sessionRuntime.activate(identity)
        val handle = storageRuntime.getOrOpen(identity)
        handle.userStateDatabase.cachePolicyDao().upsert(CachePolicyEntity(limitBytes = 256L * KIB))

        val client = createTestOkHttpClient(clientCerts)
        try {
            val remoteSource = RemoteContentSource({ client })
            val coordinator = DownloadCoordinator(maxDownloads = 2)
            val mailKey = MailKey(identity, "m-oversize-export")
            val oversizedRef = AttachmentRef.Remote(
                RemoteAttachment(
                    id = "att-over-budget",
                    filename = "huge-archive.bin",
                    mimeType = "application/octet-stream",
                    sizeBytes = oversizedPayload.size.toLong(),
                    storagePath = "oversized",
                ),
            )
            val slowRef = AttachmentRef.Remote(
                RemoteAttachment(
                    id = "att-slow-cancel",
                    filename = "slow-archive.bin",
                    mimeType = "application/octet-stream",
                    sizeBytes = oversizedPayload.size.toLong(),
                    storagePath = "slow-cancel",
                ),
            )

            // Confirm private cache rejects the 512 KiB attachment under 256 KiB budget!
            val repo = DefaultAttachmentRepository(
                remoteContentSource = remoteSource,
                downloadCoordinator = coordinator,
                currentStamp = { stamp },
                storageHandleFor = storageRuntime::getOrOpen,
            )
            val limitEx = try {
                repo.obtain(mailKey, oversizedRef)
                throw AssertionError("Expected AttachmentExceedsCacheLimitException")
            } catch (ex: AttachmentExceedsCacheLimitException) {
                ex
            }
            assertFalse(limitEx.unknownSizeExceeded)
            assertEquals(256L * KIB, limitEx.cacheLimitBytes)

            val usageBefore = handle.cacheManager.usage()
            val objectsBefore = handle.cacheManager.cacheFiles.objectsDir.listFiles()?.size ?: 0

            // Part A: API 29+ real SAF ContentResolver.wrap(TestExportDocumentsProvider) end-to-end check.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val wrappedResolver = TestExportDocumentsProvider.createWrappedResolver(baseContext)
                val safExporter = DefaultAttachmentExporter(
                    contentResolver = wrappedResolver,
                    remoteContentSource = remoteSource,
                    downloadCoordinator = coordinator,
                    currentStamp = { stamp },
                    storageHandleFor = storageRuntime::getOrOpen,
                )

                val (okUri, okDoc) = TestExportDocumentsProvider.createDocument(baseContext, "sec-doc-ok")
                assertEquals(SaveResult.SAVED, safExporter.save(mailKey, oversizedRef, okUri))
                assertTrue(okDoc.closedLatch.await(5, TimeUnit.SECONDS))
                assertEquals(oversizedPayload.size.toLong(), okDoc.bytesReceived.get())
                assertEquals(expectedSha256, okDoc.sha256Hex.get())
                assertFalse(TestExportDocumentsProvider.deletedDocIds.contains("sec-doc-ok"))

                val usageAfterSaf = handle.cacheManager.usage()
                assertEquals(usageBefore.content, usageAfterSaf.content)
                assertEquals(0L, usageAfterSaf.temporary)
                assertEquals(objectsBefore, handle.cacheManager.cacheFiles.objectsDir.listFiles()?.size ?: 0)

                val (failUri, failDoc) = TestExportDocumentsProvider.createDocument(
                    context = baseContext,
                    id = "sec-doc-fail",
                    failAfterBytes = 32L * KIB,
                )
                assertEquals(SaveResult.FAILED, safExporter.save(mailKey, oversizedRef, failUri))
                assertTrue(failDoc.closedLatch.await(5, TimeUnit.SECONDS))
                assertTrue(failDoc.deletedLatch.await(5, TimeUnit.SECONDS))
            }

            // Part B: Deterministic direct-export checks across ALL API levels (24+) including close(), flush(), and cancel failures!
            val target = ControlledExportTarget()
            val controlledExporter = DefaultAttachmentExporter(
                remoteContentSource = remoteSource,
                downloadCoordinator = coordinator,
                currentStamp = { stamp },
                backendFor = { id -> RealAttachmentStorageBackend(storageRuntime.getOrOpen(id)) },
                exportTarget = target,
            )

            // 1. Direct save exceeding cache budget -> exact bytes, zero private cache copy!
            val okOutcome = controlledExporter.saveToTarget(mailKey, oversizedRef, "target://ok")
            assertEquals(SaveResult.SAVED, okOutcome.result)
            assertFalse(okOutcome.residualCleanupFailed)
            assertEquals(oversizedPayload.size.toLong(), target.bytesWritten("target://ok"))
            assertEquals(expectedSha256, target.sha256("target://ok"))
            assertTrue("Target stream must be closed", target.wasClosed("target://ok"))
            assertFalse("Successful target must not be deleted", target.wasDeleted("target://ok"))
            val usageAfterOk = handle.cacheManager.usage()
            assertEquals("Direct export must never grow private cache content", usageBefore.content, usageAfterOk.content)
            assertEquals("Direct export must leave zero temporary bytes", 0L, usageAfterOk.temporary)
            assertEquals("Direct export must create zero cache objects", objectsBefore, handle.cacheManager.cacheFiles.objectsDir.listFiles()?.size ?: 0)
            assertTrue("staging/ must remain empty", handle.cacheManager.cacheFiles.stagingDir.listFiles().isNullOrEmpty())

            // 2. close() failure AFTER all 512 KiB written & flushed -> MUST NOT report SAVED!
            target.armCloseFailure("target://close-fail")
            val closeFailOutcome = controlledExporter.saveToTarget(mailKey, oversizedRef, "target://close-fail")
            assertSaveRejectedOnCloseFailure(closeFailOutcome.result)
            assertEquals(oversizedPayload.size.toLong(), target.bytesWritten("target://close-fail"))
            assertTrue("deleteDocument must be invoked after close() failure", target.wasDeleted("target://close-fail"))
            assertFalse(closeFailOutcome.residualCleanupFailed)

            // RED-proof: verify our close-failure assertion CATCHES a broken implementation that reports SAVED!
            val brokenCloseDetected = runCatching {
                assertSaveRejectedOnCloseFailure(SaveResult.SAVED)
            }.isFailure
            assertTrue("RED-proof: close-failure verifier must fail if SAVED is reported", brokenCloseDetected)

            // 3. close() failure when deleteDocument returns false -> reports residualCleanupFailed!
            target.armCloseFailure("target://close-fail-undeletable", deleteSucceeds = false)
            val undeletableOutcome = controlledExporter.saveToTarget(mailKey, oversizedRef, "target://close-fail-undeletable")
            assertEquals(SaveResult.FAILED, undeletableOutcome.result)
            assertTrue(undeletableOutcome.residualCleanupFailed)
            assertEquals("target://close-fail-undeletable", undeletableOutcome.residualTargetKey)

            // 4. flush() failure -> MUST return FAILED and attempt deleteDocument!
            target.armFlushFailure("target://flush-fail")
            val flushFailOutcome = controlledExporter.saveToTarget(mailKey, oversizedRef, "target://flush-fail")
            assertEquals(SaveResult.FAILED, flushFailOutcome.result)
            assertTrue(target.wasClosed("target://flush-fail"))
            assertTrue(target.wasDeleted("target://flush-fail"))

            // 5. Mid-stream cancel -> MUST return CANCELLED (never SAVED), close handle, delete partial target, zero cache growth!
            val firstWriteLatch = target.armFirstWriteLatch("target://cancel")
            var cancelResult: SaveResult? = null
            val cancelJob = launch(Dispatchers.IO) {
                cancelResult = controlledExporter.saveToTarget(mailKey, slowRef, "target://cancel").result
            }
            assertTrue("Throttled export did not deliver first chunk", firstWriteLatch.await(10, TimeUnit.SECONDS))
            cancelJob.cancel()
            cancelJob.join()
            assertEquals(SaveResult.CANCELLED, cancelResult)
            assertTrue("Cancelled export must close output stream", target.wasClosed("target://cancel"))
            assertTrue("Cancelled export must delete partial output", target.wasDeleted("target://cancel"))
            assertEquals(usageBefore.content, handle.cacheManager.usage().content)
            assertEquals(objectsBefore, handle.cacheManager.cacheFiles.objectsDir.listFiles()?.size ?: 0)
        } finally {
            shutdownClient(client)
        }
    }

    private fun assertFilenameIsSafe(name: String) {
        assertTrue("Filename must not be blank", name.isNotBlank())
        assertFalse("Filename must not contain '/'", name.contains('/'))
        assertFalse("Filename must not contain '\\'", name.contains('\\'))
        assertFalse("Filename must not be '.' or '..'", name == "." || name == "..")
        assertFalse("Filename must not contain '..'", name.contains(".."))
        for (ch in name) {
            assertFalse(
                "Filename must not contain ASCII control char U+${ch.code.toString(16)}",
                ch.code < 0x20 || ch.code == 0x7F || ch.code in 0x80..0x9F,
            )
            assertFalse(
                "Filename must not contain Unicode BiDi/format control U+${ch.code.toString(16)}",
                Character.getType(ch) == Character.FORMAT.toInt() ||
                    ch.code in 0x202A..0x202E ||
                    ch.code in 0x2066..0x2069 ||
                    ch.code == 0x200E ||
                    ch.code == 0x200F ||
                    ch.code == 0xFEFF,
            )
        }
    }

    private fun assertWriteModesDenied(opener: (String) -> Any?) {
        for (mode in listOf("w", "rw", "rwt", "wa", "wt", "a", "", "r ")) {
            val thrown = runCatching { opener(mode) }.exceptionOrNull()
            assertTrue(
                "Write/invalid mode '$mode' must throw SecurityException, got $thrown",
                thrown is SecurityException,
            )
        }
    }

    private fun assertLeaseDenied(resolver: android.content.ContentResolver, uri: android.net.Uri) {
        val openErr = runCatching { resolver.openFileDescriptor(uri, "r")?.close() }.exceptionOrNull()
        assertTrue(
            "Lease '$uri' must deny openFileDescriptor with FileNotFoundException or SecurityException, got $openErr",
            openErr is FileNotFoundException || openErr is SecurityException,
        )
        val assetErr = runCatching { resolver.openAssetFileDescriptor(uri, "r")?.close() }.exceptionOrNull()
        assertTrue(
            "Lease '$uri' must deny openAssetFileDescriptor, got $assetErr",
            assetErr is FileNotFoundException || assetErr is SecurityException,
        )
        val queryErr = runCatching { resolver.query(uri, null, null, null, null)?.close() }.exceptionOrNull()
        assertTrue(
            "Lease '$uri' must deny query with SecurityException, got $queryErr",
            queryErr is SecurityException,
        )
    }

    private fun assertSaveRejectedOnCloseFailure(result: SaveResult) {
        assertEquals("Export with failing close() must report FAILED and never SAVED", SaveResult.FAILED, result)
    }

    private class ControlledExportTarget : ExportTarget {
        private class Entry(
            var failOnClose: Boolean = false,
            var failOnFlush: Boolean = false,
            var deleteSucceeds: Boolean = true,
            var firstWriteLatch: CountDownLatch? = null,
        ) {
            val out = ByteArrayOutputStream()
            val written = AtomicLong(0L)
            val closed = AtomicBoolean(false)
            val deleted = AtomicBoolean(false)
        }

        private val entries = HashMap<String, Entry>()
        private val lock = Any()

        private fun getOrCreate(key: String): Entry = synchronized(lock) {
            entries.getOrPut(key) { Entry() }
        }

        fun armCloseFailure(key: String, deleteSucceeds: Boolean = true) {
            synchronized(lock) {
                getOrCreate(key).apply {
                    failOnClose = true
                    this.deleteSucceeds = deleteSucceeds
                }
            }
        }

        fun armFlushFailure(key: String) {
            synchronized(lock) {
                getOrCreate(key).failOnFlush = true
            }
        }

        fun armFirstWriteLatch(key: String): CountDownLatch {
            val latch = CountDownLatch(1)
            synchronized(lock) {
                getOrCreate(key).firstWriteLatch = latch
            }
            return latch
        }

        override fun openOutputStream(targetKey: String): OutputStream {
            val entry = getOrCreate(targetKey)
            return object : OutputStream() {
                override fun write(b: Int) {
                    entry.out.write(b)
                    entry.written.incrementAndGet()
                    entry.firstWriteLatch?.countDown()
                }

                override fun write(b: ByteArray, off: Int, len: Int) {
                    entry.out.write(b, off, len)
                    entry.written.addAndGet(len.toLong())
                    entry.firstWriteLatch?.countDown()
                }

                override fun flush() {
                    if (entry.failOnFlush) throw IOException("Injected flush failure")
                    entry.out.flush()
                }

                override fun close() {
                    val firstClose = entry.closed.compareAndSet(false, true)
                    entry.out.close()
                    if (firstClose && entry.failOnClose) {
                        throw IOException("Injected ENOSPC close failure")
                    }
                }
            }
        }

        override fun deleteDocument(targetKey: String): Boolean {
            val entry = getOrCreate(targetKey)
            entry.deleted.set(true)
            return entry.deleteSucceeds
        }

        fun bytesWritten(key: String): Long = getOrCreate(key).written.get()
        fun sha256(key: String): String = sha256Hex(getOrCreate(key).out.toByteArray())
        fun wasClosed(key: String): Boolean = getOrCreate(key).closed.get()
        fun wasDeleted(key: String): Boolean = getOrCreate(key).deleted.get()
    }

    private fun sampleMailEntity(mailId: String): MailEntity = MailEntity(
        id = mailId,
        sourceId = "src-1",
        sentAtMillis = 1_765_000_000_000L,
        archivedAtMillis = 1_765_000_000_100L,
        subject = "Attachment Security Mail",
        senderAddress = "alice@example.test",
        senderName = "Alice",
        recipientsJson = "[]",
        attachmentPresence = AttachmentPresence.YES,
        sizeBytes = 1024L,
        storagePath = null,
        completeness = "DETAIL",
        bodyState = CacheBodyState.READY,
        searchText = "Attachment Security Mail",
        searchFolded = "attachment security mail",
        lastAccessMillis = 1_765_000_000_100L,
        openedByUser = true,
        prefetchedAtMillis = null,
    )

    private fun newServer(): MockWebServer = MockWebServer().also { servers += it }

    private fun createTlsPair(host: String): Pair<HandshakeCertificates, HandshakeCertificates> {
        val rootCa = HeldCertificate.Builder()
            .certificateAuthority(0)
            .commonName("OA Mail AttachmentSecurity Test CA")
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

    private fun createTestOkHttpClient(clientCerts: HandshakeCertificates): OkHttpClient =
        OkHttpClient.Builder()
            .dns(
                object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> =
                        listOf(InetAddress.getByName("127.0.0.1"))
                },
            )
            .sslSocketFactory(clientCerts.sslSocketFactory(), clientCerts.trustManager)
            .build()

    private fun shutdownClient(client: OkHttpClient) {
        client.dispatcher.cancelAll()
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdownNow()
    }

    private fun containsBytes(haystack: ByteArray, needle: ByteArray): Boolean {
        if (needle.isEmpty() || haystack.size < needle.size) return false
        outer@ for (i in 0..(haystack.size - needle.size)) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return true
        }
        return false
    }

    companion object {
        private fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256")
                .digest(bytes)
                .joinToString("") { "%02x".format(it) }
    }
}
