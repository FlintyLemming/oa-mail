package moe.flinty.oamail.cache

import android.content.Context
import android.content.ContextWrapper
import android.system.Os
import android.system.OsConstants
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.KeyStore
import java.util.UUID
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.runBlocking
import moe.flinty.oamail.connection.CredentialVault
import moe.flinty.oamail.connection.SessionRuntime
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.FetchPriority
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.state.CachePolicyEntity
import moe.flinty.oamail.state.UserStateDatabase
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class EncryptedObjectStoreTest {
    private lateinit var baseContext: Context
    private lateinit var context: Context
    private lateinit var vault: CredentialVault
    private lateinit var factory: DatabaseFactory
    private lateinit var sessionRuntime: SessionRuntime
    private val keyAliases = mutableListOf<String>()
    private val tempRoots = mutableListOf<File>()
    private val openUserDbs = mutableListOf<UserStateDatabase>()
    private val openManagers = mutableListOf<DefaultCacheManager>()

    private val identity = IdentityKey("https://archive.example/api/v1/", "crypto-user")

    @Before
    fun setUp() {
        baseContext = ApplicationProvider.getApplicationContext()
        val isolated = createIsolatedContext("encobj")
        context = isolated.first
        vault = CredentialVault(context)
        factory = DatabaseFactory(context, vault)
        sessionRuntime = SessionRuntime()
    }

    @After
    fun tearDown() {
        runBlocking {
            openManagers.forEach { runCatching { it.close() } }
            openManagers.clear()
        }
        openUserDbs.forEach { runCatching { it.close() } }
        openUserDbs.clear()
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        keyAliases.forEach { alias ->
            runCatching {
                if (store.containsAlias(alias)) store.deleteEntry(alias)
            }
        }
        tempRoots.forEach { dir -> dir.deleteRecursively() }
    }

    @Test
    fun truncatedAuthenticatedRecordIsNotReadable() {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val nonce = cipher.iv
        val sealed = cipher.doFinal("mail body".toByteArray())
        val reader = Cipher.getInstance("AES/GCM/NoPadding")
        reader.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, nonce))
        assertThrows(AEADBadTagException::class.java) {
            reader.doFinal(sealed.dropLast(1).toByteArray())
        }
    }

    @Test
    fun roundTripEmptySmallAndMultiRecordObjectsWithZeroPlaintextOnDisk() = runBlocking {
        val stamp = sessionRuntime.activate(identity)
        val userDb = openUserState(identity, limitBytes = 4L * MIB)
        val manager = createManager(identity, userDb)
        val store = EncryptedObjectStore(identity, vault, manager)
        val ticket = manager.ticket(stamp, FetchPriority.FOREGROUND)

        // 1. Empty 0-byte payload
        val emptyId = store.write(ticket, CacheObjectKind.TEXT, ByteArrayInputStream(ByteArray(0)))
        assertArrayEquals(ByteArray(0), store.open(emptyId).use { it.readBytes() })

        // 2. Small single-record payload
        val markerSmall = "TOP-SECRET-SMALL-BODY-918273"
        val smallBytes = markerSmall.toByteArray(Charsets.UTF_8)
        val smallId = store.write(ticket, CacheObjectKind.HTML, ByteArrayInputStream(smallBytes))
        assertArrayEquals(smallBytes, store.open(smallId).use { it.readBytes() })

        // 3. Multi-record payload (180 KiB -> 3 records: 64K + 64K + 52K)
        val markerMulti = "CONFIDENTIAL-MULTICHUNK-PAYLOAD-445566"
        val multiBytes = ByteArray(180 * 1024) { i -> ((i * 31) and 0xFF).toByte() }
        markerMulti.toByteArray(Charsets.UTF_8).copyInto(multiBytes, destinationOffset = 70_000)
        val multiId = store.write(ticket, CacheObjectKind.MIME, ByteArrayInputStream(multiBytes))
        assertArrayEquals(multiBytes, store.open(multiId).use { it.readBytes() })

        // Verify zero plaintext leaked anywhere under mail-cache directory and staging is clean.
        assertNoPlaintextInDirectory(factory.mailCacheDir(identity), listOf(markerSmall, markerMulti))
        assertTrue(manager.cacheFiles.stagingDir.listFiles().orEmpty().isEmpty())
        val usage = manager.usage()
        assertTrue(usage.content > multiBytes.size.toLong())
        assertEquals(0L, usage.reserved)
    }

    @Test
    fun tamperedSecondRecordDeliversZeroPlaintextBytesOfSecondRecord() = runBlocking {
        val stamp = sessionRuntime.activate(identity)
        val userDb = openUserState(identity, limitBytes = 4L * MIB)
        val manager = createManager(identity, userDb)
        val store = EncryptedObjectStore(identity, vault, manager)
        val ticket = manager.ticket(stamp, FetchPriority.FOREGROUND)

        val recordOneSize = EncryptedObjectStore.MAX_RECORD_PLAINTEXT_BYTES
        val recordTwoSize = 16_384
        val payload = ByteArray(recordOneSize + recordTwoSize)
        java.util.Arrays.fill(payload, 0, recordOneSize, 0x41.toByte())
        java.util.Arrays.fill(payload, recordOneSize, payload.size, 0x5A.toByte())

        val id = store.write(ticket, CacheObjectKind.MIME, ByteArrayInputStream(payload))
        val file = store.objectFile(id)

        // Flip 1 byte inside Record #1 (second data record) ciphertext on disk.
        val recordOneFrameLen = EncryptedObjectStore.RECORD_FRAME_HEADER_BYTES +
            recordOneSize + EncryptedObjectStore.GCM_TAG_BYTES
        val recordTwoOffset = EncryptedObjectStore.HEADER_BYTES + recordOneFrameLen +
            EncryptedObjectStore.RECORD_FRAME_HEADER_BYTES + 128
        RandomAccessFile(file, "rw").use { raf ->
            raf.seek(recordTwoOffset.toLong())
            val b = raf.read()
            raf.seek(recordTwoOffset.toLong())
            raf.write(b xor 0xFF)
            raf.fd.sync()
        }

        // Read Record #0 completely (valid), then attempt to read Record #1:
        // must fail authentication and deliver ZERO bytes of Record #1.
        store.open(id).use { input ->
            val firstRecord = ByteArrayOutputStream()
            val chunk = ByteArray(4_096)
            while (firstRecord.size() < recordOneSize) {
                val n = input.read(chunk)
                assertTrue("Expected positive read for record 0", n > 0)
                firstRecord.write(chunk, 0, n)
            }
            assertEquals(recordOneSize, firstRecord.size())
            assertTrue(firstRecord.toByteArray().all { it == 0x41.toByte() })

            // Sentinel buffer: must remain untouched when record #1 fails authentication.
            val probe = ByteArray(4_096) { 0x00 }
            val failure = assertThrows(AppFailureException::class.java) {
                input.read(probe)
            }
            assertEquals(AppFailure.CorruptContent, failure.failure)
            assertTrue("Tampered record #2 must not leak any byte into caller buffer", probe.all { it == 0x00.toByte() })
        }
    }

    @Test
    fun missingTrailerTruncatedTrailerAndTrailingBytesAreRejected() = runBlocking {
        val stamp = sessionRuntime.activate(identity)
        val userDb = openUserState(identity, limitBytes = 4L * MIB)
        val manager = createManager(identity, userDb)
        val store = EncryptedObjectStore(identity, vault, manager)
        val ticket = manager.ticket(stamp, FetchPriority.FOREGROUND)

        val payload = ByteArray(EncryptedObjectStore.MAX_RECORD_PLAINTEXT_BYTES + 1_024) { 0x33 }
        val id = store.write(ticket, CacheObjectKind.MIME, ByteArrayInputStream(payload))
        val file = store.objectFile(id)
        val originalBytes = file.readBytes()

        // 1. Strip the entire trailer record.
        val trailerFrameLen = EncryptedObjectStore.RECORD_FRAME_HEADER_BYTES +
            EncryptedObjectStore.TRAILER_PLAINTEXT_BYTES + EncryptedObjectStore.GCM_TAG_BYTES
        file.writeBytes(originalBytes.copyOf(originalBytes.size - trailerFrameLen))
        val missingTrailer = assertThrows(AppFailureException::class.java) {
            store.open(id).use { it.readBytes() }
        }
        assertEquals(AppFailure.CorruptContent, missingTrailer.failure)

        // 2. Truncate last byte of trailer tag.
        file.writeBytes(originalBytes.copyOf(originalBytes.size - 1))
        val truncatedTrailer = assertThrows(AppFailureException::class.java) {
            store.open(id).use { it.readBytes() }
        }
        assertEquals(AppFailure.CorruptContent, truncatedTrailer.failure)

        // 3. Append unexpected trailing byte after valid trailer.
        file.writeBytes(originalBytes + byteArrayOf(0x01))
        val trailingGarbage = assertThrows(AppFailureException::class.java) {
            store.open(id).use { it.readBytes() }
        }
        assertEquals(AppFailure.CorruptContent, trailingGarbage.failure)
    }

    @Test
    fun swappedRecordOrderIsRejected() = runBlocking {
        val stamp = sessionRuntime.activate(identity)
        val userDb = openUserState(identity, limitBytes = 4L * MIB)
        val manager = createManager(identity, userDb)
        val store = EncryptedObjectStore(identity, vault, manager)
        val ticket = manager.ticket(stamp, FetchPriority.FOREGROUND)

        val recSize = EncryptedObjectStore.MAX_RECORD_PLAINTEXT_BYTES
        val payload = ByteArray(recSize * 2)
        java.util.Arrays.fill(payload, 0, recSize, 0x11.toByte())
        java.util.Arrays.fill(payload, recSize, recSize * 2, 0x22.toByte())

        val id = store.write(ticket, CacheObjectKind.MIME, ByteArrayInputStream(payload))
        val file = store.objectFile(id)
        val raw = file.readBytes()

        val frameLen = EncryptedObjectStore.RECORD_FRAME_HEADER_BYTES + recSize + EncryptedObjectStore.GCM_TAG_BYTES
        val rec0Start = EncryptedObjectStore.HEADER_BYTES
        val rec1Start = rec0Start + frameLen
        val swapped = raw.copyOf()
        System.arraycopy(raw, rec1Start, swapped, rec0Start, frameLen)
        System.arraycopy(raw, rec0Start, swapped, rec1Start, frameLen)
        file.writeBytes(swapped)

        val failure = assertThrows(AppFailureException::class.java) {
            store.open(id).use { it.readBytes() }
        }
        assertEquals(AppFailure.CorruptContent, failure.failure)
    }

    @Test
    fun renamedOrSwappedObjectIdIsRejected() = runBlocking {
        val stamp = sessionRuntime.activate(identity)
        val userDb = openUserState(identity, limitBytes = 4L * MIB)
        val manager = createManager(identity, userDb)
        val store = EncryptedObjectStore(identity, vault, manager)
        val ticket = manager.ticket(stamp, FetchPriority.FOREGROUND)

        val idA = store.write(ticket, CacheObjectKind.HTML, ByteArrayInputStream("object-A".toByteArray()))
        val idB = store.write(ticket, CacheObjectKind.HTML, ByteArrayInputStream("object-B".toByteArray()))

        // Copy object A's ciphertext over object B's path -> ObjectId AAD & DEK wrap binding must reject.
        store.objectFile(idB).writeBytes(store.objectFile(idA).readBytes())
        val failure = assertThrows(AppFailureException::class.java) {
            store.open(idB).use { it.readBytes() }
        }
        assertEquals(AppFailure.CorruptContent, failure.failure)
    }

    @Test
    fun nonceCounterOverflowAbortsWithoutReusingNonceOrLeavingStagingFiles() = runBlocking {
        val stamp = sessionRuntime.activate(identity)
        val userDb = openUserState(identity, limitBytes = 4L * MIB)
        val manager = createManager(identity, userDb)
        // Limit maxRecordIndex to 1 (allows at most 2 records total, so 2 data records + 1 trailer overflows!).
        val store = EncryptedObjectStore(identity, vault, manager, maxRecordIndex = 1L)
        val ticket = manager.ticket(stamp, FetchPriority.FOREGROUND)

        // 1 data record (index 0) + 1 trailer (index 1) fits maxRecordIndex = 1.
        val fits = store.write(ticket, CacheObjectKind.TEXT, ByteArrayInputStream(ByteArray(1_024) { 0x07 }))
        assertEquals(1_024, store.open(fits).use { it.readBytes().size })

        // 2 data records (index 0, 1) + 1 trailer (index 2 > 1) MUST abort cleanly.
        val overflowPayload = ByteArray(EncryptedObjectStore.MAX_RECORD_PLAINTEXT_BYTES + 1_024) { 0x09 }
        val failure = expectAppFailure {
            store.write(ticket, CacheObjectKind.MIME, ByteArrayInputStream(overflowPayload))
        }
        assertEquals(AppFailure.Limit, failure.failure)
        assertTrue(manager.cacheFiles.stagingDir.listFiles().orEmpty().isEmpty())
        assertEquals(1, manager.cacheFiles.objectsDir.listFiles().orEmpty().size)
        assertEquals(0L, manager.usage().reserved)
    }

    @Test
    fun writeEnforcesPhysicalBudgetAndCleansUpOnStreamFailure() = runBlocking {
        val limit = 256L * KIB
        val stamp = sessionRuntime.activate(identity)
        val userDb = openUserState(identity, limitBytes = limit)
        val manager = createManager(identity, userDb)
        val store = EncryptedObjectStore(identity, vault, manager)
        val ticket = manager.ticket(stamp, FetchPriority.FOREGROUND)

        // First 128 KiB object fits under 256 KiB.
        val first = store.write(ticket, CacheObjectKind.MIME, ByteArrayInputStream(ByteArray(128 * 1024) { 0x55 }))
        assertTrue(store.objectFile(first).isFile)
        assertTrue(measureRealPhysicalTreeBytes(factory.mailCacheDir(identity)) <= limit)

        // Second 160 KiB object must fail with AppFailure.Limit and clean up staging file.
        val overBudget = expectAppFailure {
            store.write(ticket, CacheObjectKind.MIME, ByteArrayInputStream(ByteArray(160 * 1024) { 0x66 }))
        }
        assertEquals(AppFailure.Limit, overBudget.failure)
        assertTrue(manager.cacheFiles.stagingDir.listFiles().orEmpty().isEmpty())
        assertEquals(1, manager.cacheFiles.objectsDir.listFiles().orEmpty().size)
        assertEquals(0L, manager.usage().reserved)
        assertTrue(measureRealPhysicalTreeBytes(factory.mailCacheDir(identity)) <= limit)

        // Mid-stream IOException must clean up staging file and release reservation.
        val failingStream = object : InputStream() {
            private var remaining = 70 * 1024
            override fun read(): Int = throw UnsupportedOperationException()
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (remaining <= 0) throw IOException("Network dropped")
                val n = minOf(len, remaining, 32 * 1024)
                java.util.Arrays.fill(b, off, off + n, 0x12.toByte())
                remaining -= n
                return n
            }
        }
        var caughtIo = false
        try {
            store.write(ticket, CacheObjectKind.MIME, failingStream)
        } catch (_: IOException) {
            caughtIo = true
        }
        assertTrue(caughtIo)
        assertTrue(manager.cacheFiles.stagingDir.listFiles().orEmpty().isEmpty())
        assertEquals(1, manager.cacheFiles.objectsDir.listFiles().orEmpty().size)
        assertEquals(0L, manager.usage().reserved)
    }

    @Test
    fun objectIdRejectsTraversalAndInvalidTokens() {
        listOf("", "../escape", "abc/def", "0123456789abcdef", "ZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZ").forEach { bad ->
            assertThrows(IllegalArgumentException::class.java) { ObjectId(bad) }
        }
        val valid = ObjectId.generate()
        assertEquals(32, valid.value.length)
    }

    @Test
    fun missingObjectKekFailsWithKeyUnavailableInsteadOfCreatingNewKey() = runBlocking {
        val stamp = sessionRuntime.activate(identity)
        val userDb = openUserState(identity, limitBytes = 4L * MIB)
        val manager = createManager(identity, userDb)
        val store = EncryptedObjectStore(identity, vault, manager)
        val ticket = manager.ticket(stamp, FetchPriority.FOREGROUND)

        val id = store.write(ticket, CacheObjectKind.TEXT, ByteArrayInputStream("protected-body".toByteArray()))
        vault.remove(EncryptedObjectStore.objectKekSecretName(identity))

        val failure = assertThrows(AppFailureException::class.java) {
            store.open(id)
        }
        assertEquals(AppFailure.KeyUnavailable, failure.failure)
    }

    private suspend fun openUserState(identity: IdentityKey, limitBytes: Long): UserStateDatabase {
        val db = factory.openUserState(identity)
        openUserDbs += db
        db.cachePolicyDao().upsert(CachePolicyEntity(id = 1, limitBytes = limitBytes, cacheGeneration = 1L))
        return db
    }

    private fun createManager(identity: IdentityKey, userDb: UserStateDatabase): DefaultCacheManager =
        DefaultCacheManager(
            identity = identity,
            sessionRuntime = sessionRuntime,
            userStateDatabase = userDb,
            databaseFactory = factory,
        ).also { openManagers += it }

    private suspend fun expectAppFailure(block: suspend () -> Unit): AppFailureException {
        try {
            block()
        } catch (failure: AppFailureException) {
            return failure
        }
        throw AssertionError("Expected AppFailureException to be thrown")
    }

    private fun createIsolatedContext(prefix: String): Pair<Context, File> {
        val id = "$prefix-${UUID.randomUUID()}"
        val dir = File(baseContext.noBackupFilesDir, id)
        tempRoots += dir
        val wrapped = object : ContextWrapper(baseContext) {
            override fun getNoBackupFilesDir(): File = dir
            override fun getPackageName(): String = "${baseContext.packageName}.$id"
        }
        keyAliases += "${wrapped.packageName}.credentials.v1"
        return wrapped to dir
    }

    private fun assertNoPlaintextInDirectory(directory: File, markers: List<String>) {
        val files = directory.walkTopDown().filter { it.isFile }.toList()
        assertTrue("Expected encrypted files under $directory", files.isNotEmpty())
        files.forEach { file ->
            val raw = file.readBytes()
            val utf8 = raw.toString(Charsets.UTF_8)
            val latin1 = raw.toString(Charsets.ISO_8859_1)
            markers.forEach { marker ->
                assertFalse("Plaintext '$marker' leaked into ${file.name}", utf8.contains(marker))
                assertFalse("Plaintext '$marker' leaked into ${file.name}", latin1.contains(marker))
            }
        }
    }

    private fun measureRealPhysicalTreeBytes(rootDir: File): Long {
        if (!rootDir.exists()) return 0L
        var total = 0L
        fun visit(path: File) {
            val stat = try {
                Os.lstat(path.absolutePath)
            } catch (_: Exception) {
                return
            }
            total += stat.st_blocks * 512L
            if (OsConstants.S_ISDIR(stat.st_mode)) {
                path.listFiles()?.forEach { child -> visit(child) }
            }
        }
        visit(rootDir)
        return total
    }
}
