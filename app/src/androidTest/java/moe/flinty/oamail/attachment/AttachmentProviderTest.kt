package moe.flinty.oamail.attachment

import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.security.KeyStore
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.coroutines.runBlocking
import moe.flinty.oamail.cache.AttachmentEntity
import moe.flinty.oamail.cache.CacheBodyState
import moe.flinty.oamail.cache.CacheFiles
import moe.flinty.oamail.cache.CacheObjectEntity
import moe.flinty.oamail.cache.CacheObjectKind
import moe.flinty.oamail.cache.DatabaseFactory
import moe.flinty.oamail.cache.EncryptedObjectStore
import moe.flinty.oamail.cache.IdentityStorageRuntime
import moe.flinty.oamail.cache.MailEntity
import moe.flinty.oamail.cache.ObjectId
import moe.flinty.oamail.connection.CredentialVault
import moe.flinty.oamail.connection.SessionRuntime
import moe.flinty.oamail.connection.StaleSessionException
import moe.flinty.oamail.core.AttachmentPresence
import moe.flinty.oamail.core.FetchPriority
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.MailKey
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AttachmentProviderTest {
    private lateinit var appContext: Context
    private lateinit var isolatedContext: Context
    private lateinit var tempRoot: File
    private lateinit var vault: CredentialVault
    private lateinit var databaseFactory: DatabaseFactory
    private lateinit var sessionRuntime: SessionRuntime
    private lateinit var storageRuntime: IdentityStorageRuntime
    private val keyAliases = mutableListOf<String>()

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
        appContext = ApplicationProvider.getApplicationContext()
        tempRoot = File(appContext.cacheDir, "att-provider-test-${UUID.randomUUID()}").apply { mkdirs() }
        val noBackupDir = File(tempRoot, "no_backup").apply { mkdirs() }
        isolatedContext = object : ContextWrapper(appContext) {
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
    }

    @After
    fun tearDown() {
        AttachmentProvider.setTestStoreOverride(null)
        runBlocking { runCatching { storageRuntime.stopAll() } }
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        keyAliases.forEach { alias ->
            runCatching { if (store.containsAlias(alias)) store.deleteEntry(alias) }
        }
        tempRoot.deleteRecursively()
    }

    @Test
    fun providerManifestAndReadOnlyPipeSecurityAndLifecycleRevocation() = runBlocking {
        val authority = "${appContext.packageName}${DefaultShareLeaseStore.AUTHORITY_SUFFIX}"

        // 1. Verify manifest registration: non-exported + grantUriPermissions=true.
        val providerInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            appContext.packageManager.resolveContentProvider(
                authority,
                android.content.pm.PackageManager.ComponentInfoFlags.of(0L),
            )
        } else {
            @Suppress("DEPRECATION")
            appContext.packageManager.resolveContentProvider(authority, 0)
        }
        assertNotNull("AttachmentProvider must be registered at $authority", providerInfo)
        assertFalse("AttachmentProvider must have exported=false", providerInfo!!.exported)
        assertTrue("AttachmentProvider must have grantUriPermissions=true", providerInfo.grantUriPermissions)

        val identityA = IdentityKey("https://archive-a.example/api/v1/", "provider-user-a")
        val identityB = IdentityKey("https://archive-b.example/api/v1/", "provider-user-b")
        keyAliases += DatabaseFactory.userStateSecretName(identityA)
        keyAliases += DatabaseFactory.mailCacheSecretName(identityA)
        keyAliases += EncryptedObjectStore.objectKekSecretName(identityA)

        val stampA = sessionRuntime.activate(identityA)
        val handleA = storageRuntime.getOrOpen(identityA)
        val mailKey = MailKey(identityA, "mail-provider-1")

        val secretMarker = "OAMAIL_UNIQUE_PLAINTEXT_MARKER_987654321"
        val markerBytes = secretMarker.toByteArray(Charsets.UTF_8)
        val payload = ByteArray(256 * 1024) { idx ->
            if (idx < markerBytes.size) markerBytes[idx] else ((idx * 29) and 0xFF).toByte()
        }

        // Write & commit encrypted attachment into real EncryptedObjectStore + MailCacheDatabase.
        val ticket = handleA.cacheManager.ticket(stampA, FetchPriority.FOREGROUND)
        val objId = handleA.objectStore.write(ticket, CacheObjectKind.ATTACHMENT, ByteArrayInputStream(payload))
        val verifiedObj = handleA.objectStore.verify(objId, CacheObjectKind.ATTACHMENT)
        handleA.cacheManager.writeMetadata(ticket, growthPages = 6) { db ->
            db.mailDao().upsert(
                MailEntity(
                    id = mailKey.id,
                    sourceId = "src-1",
                    sentAtMillis = 1_765_000_000_000L,
                    archivedAtMillis = 1_765_000_000_100L,
                    subject = "Attachment Subject",
                    senderAddress = "alice@example.test",
                    senderName = "Alice",
                    recipientsJson = "[]",
                    attachmentPresence = AttachmentPresence.YES,
                    sizeBytes = payload.size.toLong(),
                    storagePath = null,
                    completeness = "DETAIL",
                    bodyState = CacheBodyState.READY,
                    searchText = "Attachment Subject",
                    searchFolded = "attachment subject",
                    lastAccessMillis = 1_765_000_000_100L,
                    openedByUser = true,
                    prefetchedAtMillis = null,
                ),
            )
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
                        id = "rem:${mailKey.id}:att-1",
                        mailId = mailKey.id,
                        remoteAttachmentId = "att-1",
                        partId = null,
                        filename = "../../report\u202Efdp.pdf",
                        mimeType = "application/pdf",
                        sizeBytes = verifiedObj.plaintextLength,
                        storagePath = "bucket/att-1",
                        objectId = objId.value,
                        embedded = false,
                        sha256 = null,
                    ),
                ),
            )
        }

        val clock = MutableClock(Instant.parse("2026-12-08T12:00:00Z"))
        val leaseStore = DefaultShareLeaseStore(
            context = appContext,
            currentStamp = { sessionRuntime.current.value ?: throw StaleSessionException() },
            storageHandleFor = storageRuntime::getOrOpen,
            clock = clock,
        )
        AttachmentProvider.setTestStoreOverride(leaseStore)

        val resolver = appContext.contentResolver

        // 2. Forged / ungranted / malformed URIs MUST fail!
        val forgedUri = "content://$authority/lease/${"a".repeat(64)}".toUri()
        try {
            resolver.openFileDescriptor(forgedUri, "r")
            fail("Forged lease URI must fail openFileDescriptor")
        } catch (_: FileNotFoundException) {
            // expected
        }
        try {
            resolver.query(forgedUri, null, null, null, null)
            fail("Forged lease URI must fail query")
        } catch (_: SecurityException) {
            // expected
        }
        assertNull(resolver.getType(forgedUri))

        // 3. Grant lease -> verify opaque URI, safe query columns, Intent flags, read-only modes, and exact decrypted pipe!
        val leaseUri = leaseStore.grant(mailKey, objId)
        val uriText = leaseUri.toString()
        val token = uriText.substringAfterLast('/')
        assertTrue(uriText.startsWith("content://$authority/lease/"))
        assertFalse("URI must not expose ObjectId", uriText.contains(objId.value))
        assertFalse("URI must not expose mailId", uriText.contains(mailKey.id))
        assertFalse("URI must not expose identity", uriText.contains("provider-user-a"))

        // Malformed encoded variants of a valid token (trailing slash, percent-encoded segment/slash,
        // dot-dot traversal, empty query/fragment) and forged double-slash URIs MUST fail via ContentResolver!
        for (badUri in listOf(
            "content://$authority/lease/$token/".toUri(),
            "content://$authority/%6cease/$token".toUri(),
            "content://$authority/lease%2F$token".toUri(),
            "content://$authority/lease/../lease/$token".toUri(),
            "content://$authority/lease/$token?".toUri(),
            "content://$authority/lease/$token#".toUri(),
            "content://$authority//lease//${"b".repeat(64)}".toUri(),
        )) {
            try {
                resolver.openFileDescriptor(badUri, "r")
                fail("Malformed lease URI '$badUri' must fail openFileDescriptor")
            } catch (_: FileNotFoundException) {
                // expected
            }
            try {
                resolver.query(badUri, null, null, null, null)
                fail("Malformed lease URI '$badUri' must fail query")
            } catch (_: SecurityException) {
                // expected
            }
        }

        // Android's ContentProvider.Transport.validateIncomingUri() collapses "//+" to "/" before
        // dispatching to any ContentProvider method, so double-slash variants of a valid token
        // reach the provider as canonical "/lease/<token>" when sent through ContentResolver.
        // Verify directly that both DefaultShareLeaseStore and AttachmentProvider still reject
        // raw double-slash paths (e.g. on pre-normalization API levels or direct calls).
        val directProvider = AttachmentProvider()
        for (doubleSlashUri in listOf(
            "content://$authority//lease//$token".toUri(),
            "content://$authority/lease//$token".toUri(),
        )) {
            assertNull("Double-slash URI '$doubleSlashUri' must be rejected by parseToken", leaseStore.parseToken(doubleSlashUri))
            assertNull("Double-slash URI '$doubleSlashUri' must return null getType", directProvider.getType(doubleSlashUri))
            try {
                directProvider.openFile(doubleSlashUri, "r")
                fail("Double-slash URI '$doubleSlashUri' must fail AttachmentProvider.openFile")
            } catch (_: FileNotFoundException) {
                // expected
            }
            try {
                directProvider.openAssetFile(doubleSlashUri, "r")
                fail("Double-slash URI '$doubleSlashUri' must fail AttachmentProvider.openAssetFile")
            } catch (_: FileNotFoundException) {
                // expected
            }
            try {
                directProvider.query(doubleSlashUri, null, null, null, null)
                fail("Double-slash URI '$doubleSlashUri' must fail AttachmentProvider.query")
            } catch (_: SecurityException) {
                // expected
            }
        }

        // Query exposes ONLY safe DISPLAY_NAME & SIZE!
        resolver.query(leaseUri, null, null, null, null)!!.use { cursor ->
            assertEquals(listOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), cursor.columnNames.toList())
            assertTrue(cursor.moveToFirst())
            assertEquals("reportfdp.pdf", cursor.getString(0))
            assertEquals(payload.size.toLong(), cursor.getLong(1))
        }
        assertEquals("application/pdf", resolver.getType(leaseUri))

        // View intent grants ONLY FLAG_GRANT_READ_URI_PERMISSION + ClipData (no write/prefix/persistable!).
        val viewIntent = AttachmentProvider.createViewIntent(leaseUri, "../../report.pdf", "application/pdf")
        assertEquals(Intent.ACTION_VIEW, viewIntent.action)
        assertNotNull(viewIntent.clipData)
        assertTrue((viewIntent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0)
        assertEquals(0, viewIntent.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        assertEquals(0, viewIntent.flags and Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)
        assertEquals(0, viewIntent.flags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)

        // Write/append/truncate modes and insert/update/delete MUST be rejected!
        for (badMode in listOf("w", "rw", "rwt", "wa", "wt")) {
            try {
                resolver.openFileDescriptor(leaseUri, badMode)
                fail("Write mode '$badMode' must throw SecurityException")
            } catch (_: SecurityException) {
                // expected
            }
        }
        try {
            resolver.insert(leaseUri, ContentValues())
            fail("insert must fail")
        } catch (_: UnsupportedOperationException) {
            // expected
        }
        try {
            resolver.update(leaseUri, ContentValues(), null, null)
            fail("update must fail")
        } catch (_: UnsupportedOperationException) {
            // expected
        }
        try {
            resolver.delete(leaseUri, null, null)
            fail("delete must fail")
        } catch (_: UnsupportedOperationException) {
            // expected
        }

        // Valid "r" pipe streams exact decrypted bytes with ZERO plaintext files left on disk!
        val streamed = resolver.openFileDescriptor(leaseUri, "r")!!.use { pfd ->
            ParcelFileDescriptor.AutoCloseInputStream(pfd).use { it.readBytes() }
        }
        assertArrayEquals(payload, streamed)

        // Verify ZERO plaintext copy exists anywhere under tempRoot (cache / staging / temp / share / objects)!
        val filesOnDisk = tempRoot.walkTopDown().filter { it.isFile }.toList()
        for (file in filesOnDisk) {
            val content = file.readBytes()
            assertFalse(
                "Plaintext marker must NEVER appear on disk (${file.name})",
                containsSubarray(content, markerBytes),
            )
        }
        assertTrue(
            "share/ directory must contain zero plaintext files",
            handleA.cacheManager.cacheFiles.shareDir.listFiles().isNullOrEmpty(),
        )

        // 4. TTL expiry (10 min): already-open pipe keeps pin & completes cleanly, while NEW opens fail!
        val pfdBeforeExpiry = resolver.openFileDescriptor(leaseUri, "r")!!
        clock.advance(Duration.ofMinutes(10))
        try {
            resolver.openFileDescriptor(leaseUri, "r")
            fail("Expired lease must reject new openFileDescriptor")
        } catch (_: FileNotFoundException) {
            // expected
        }
        val drainedAfterExpiry = pfdBeforeExpiry.use { pfd ->
            ParcelFileDescriptor.AutoCloseInputStream(pfd).use { it.readBytes() }
        }
        assertArrayEquals(payload, drainedAfterExpiry)

        // 5. Cross-identity switch rejects active lease immediately!
        val leaseUri2 = leaseStore.grant(mailKey, objId)
        sessionRuntime.activate(identityB)
        try {
            resolver.openFileDescriptor(leaseUri2, "r")
            fail("Cross-identity open must fail")
        } catch (_: FileNotFoundException) {
            // expected
        }
        try {
            resolver.query(leaseUri2, null, null, null, null)
            fail("Cross-identity query must fail")
        } catch (_: SecurityException) {
            // expected
        }

        // 6. Explicit revoke / revokeIdentity stops new opens AND cancels an active stalled pipe!
        val stampA2 = sessionRuntime.activate(identityA)
        assertEquals(identityA, stampA2.identity)
        val leaseUri3 = leaseStore.grant(mailKey, objId)
        val stalledPfd = resolver.openFileDescriptor(leaseUri3, "r")!!
        val partialBuf = ByteArray(1024)
        val inputStream = ParcelFileDescriptor.AutoCloseInputStream(stalledPfd)
        val initialRead = inputStream.read(partialBuf)
        assertTrue(initialRead > 0)

        // Revoke identity while pipe is still open & writer is stalled on full pipe buffer!
        leaseStore.revokeIdentity(identityA)
        try {
            resolver.openFileDescriptor(leaseUri3, "r")
            fail("Revoked lease must reject new opens")
        } catch (_: FileNotFoundException) {
            // expected
        }

        // Draining the revoked reliable pipe must either throw IOException or report checkError()!
        var pipeErrored = false
        var totalDrained = initialRead
        try {
            val rest = inputStream.readBytes()
            totalDrained += rest.size
            stalledPfd.checkError()
        } catch (_: IOException) {
            pipeErrored = true
        } finally {
            runCatching { inputStream.close() }
        }
        assertTrue(
            "Revoked active pipe must error or abort before completing full payload (drained=$totalDrained)",
            pipeErrored || totalDrained < payload.size,
        )
    }

    private fun containsSubarray(haystack: ByteArray, needle: ByteArray): Boolean {
        if (needle.isEmpty() || haystack.size < needle.size) return false
        outer@ for (i in 0..(haystack.size - needle.size)) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return true
        }
        return false
    }
}
