package moe.flinty.oamail.integration

import android.content.Context
import android.content.ContextWrapper
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Base64
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.flinty.oamail.cache.AndroidPhysicalDiskMeter
import moe.flinty.oamail.cache.CacheBodyState
import moe.flinty.oamail.cache.CacheFiles
import moe.flinty.oamail.cache.CacheManager
import moe.flinty.oamail.cache.CacheObjectKind
import moe.flinty.oamail.cache.CachePin
import moe.flinty.oamail.cache.CacheTicket
import moe.flinty.oamail.cache.CacheUsage
import moe.flinty.oamail.cache.IdentityStorageHandle
import moe.flinty.oamail.cache.MailCacheDatabase
import moe.flinty.oamail.cache.MailEntity
import moe.flinty.oamail.cache.ObjectId
import moe.flinty.oamail.cache.PhysicalDiskMeter
import moe.flinty.oamail.cache.Reservation
import moe.flinty.oamail.cache.StagedBody
import moe.flinty.oamail.connection.EncryptedRecords
import moe.flinty.oamail.connection.IdentityLifecycle
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.AttachmentPresence
import moe.flinty.oamail.core.FetchPriority
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.core.SessionStamp
import moe.flinty.oamail.prefetch.ScheduledOneTimeWork
import moe.flinty.oamail.prefetch.ScheduledPeriodicWork
import moe.flinty.oamail.prefetch.WorkManagerGateway
import moe.flinty.oamail.reader.BodyStorageBackend
import moe.flinty.oamail.reader.ReadyBodySnapshot

/**
 * Test-only fault injection points for Task 07.2 storage, concurrency, recovery, and identity
 * isolation tests. Injected strictly via test wrappers around existing storage/lifecycle
 * interfaces; never wired into production code.
 */
enum class WriteFaultPoint {
    AFTER_RESERVE,
    DURING_OBJECT,
    AFTER_RENAME,
    BEFORE_DB_COMMIT,
    AFTER_DB_COMMIT,
    DURING_PURGE,
}

/** Marker exception representing an injected abrupt process crash in tests. */
class SimulatedCrashException(
    val faultPoint: WriteFaultPoint,
    message: String = "Simulated crash at $faultPoint",
) : IOException(message)

/**
 * Thread-safe test fault controller supporting deterministic one-shot or N-th occurrence
 * injection plus post-action hooks (e.g., post-commit corruption or file deletion).
 */
class FaultInjector {
    private data class Rule(
        var remainingBeforeFire: Int,
        val onTrigger: () -> Unit,
    )

    private val lock = Any()
    private val rules = HashMap<WriteFaultPoint, Rule>()
    private val hits = HashMap<WriteFaultPoint, Int>()

    fun armThrow(
        point: WriteFaultPoint,
        occurrence: Int = 1,
        exceptionFactory: () -> Throwable = { IOException("Injected fault at $point") },
    ) {
        require(occurrence >= 1) { "occurrence must be >= 1" }
        synchronized(lock) {
            rules[point] = Rule(remainingBeforeFire = occurrence) {
                throw exceptionFactory()
            }
        }
    }

    fun armAction(
        point: WriteFaultPoint,
        occurrence: Int = 1,
        action: () -> Unit,
    ) {
        require(occurrence >= 1) { "occurrence must be >= 1" }
        synchronized(lock) {
            rules[point] = Rule(remainingBeforeFire = occurrence, onTrigger = action)
        }
    }

    fun disarm(point: WriteFaultPoint? = null) {
        synchronized(lock) {
            if (point == null) {
                rules.clear()
            } else {
                rules.remove(point)
            }
        }
    }

    fun check(point: WriteFaultPoint) {
        val action: (() -> Unit)? = synchronized(lock) {
            val rule = rules[point] ?: return
            rule.remainingBeforeFire--
            if (rule.remainingBeforeFire <= 0) {
                rules.remove(point)
                hits[point] = (hits[point] ?: 0) + 1
                rule.onTrigger
            } else {
                null
            }
        }
        action?.invoke()
    }

    fun hitCount(point: WriteFaultPoint): Int = synchronized(lock) { hits[point] ?: 0 }
}

/**
 * Test wrapper over [CacheManager] that injects [WriteFaultPoint.AFTER_RESERVE],
 * [WriteFaultPoint.BEFORE_DB_COMMIT], and [WriteFaultPoint.AFTER_DB_COMMIT] without altering
 * production implementations.
 */
class FaultInjectingCacheManager(
    private val delegate: CacheManager,
    private val faults: FaultInjector,
) : CacheManager {
    override suspend fun ticket(stamp: SessionStamp, priority: FetchPriority): CacheTicket =
        delegate.ticket(stamp, priority)

    override suspend fun reserve(ticket: CacheTicket, bytes: Long): Reservation {
        val reservation = delegate.reserve(ticket, bytes)
        try {
            faults.check(WriteFaultPoint.AFTER_RESERVE)
            return reservation
        } catch (error: Throwable) {
            reservation.close()
            throw error
        }
    }

    override suspend fun <T> writeMetadata(
        ticket: CacheTicket,
        growthPages: Int,
        block: suspend (MailCacheDatabase) -> T,
    ): T {
        val result = delegate.writeMetadata(ticket, growthPages) { db ->
            val value = block(db)
            faults.check(WriteFaultPoint.BEFORE_DB_COMMIT)
            value
        }
        faults.check(WriteFaultPoint.AFTER_DB_COMMIT)
        return result
    }

    override suspend fun pin(key: MailKey): CachePin = delegate.pin(key)

    override suspend fun usage(): CacheUsage = delegate.usage()
}

/**
 * Test FileOps / [PhysicalDiskMeter] wrapper that simulates `ENOSPC` ("No space left on device")
 * for staging/temp writes without ever filling device storage. Read-only `lstat` queries on
 * existing committed cache objects and databases keep succeeding, matching POSIX ENOSPC semantics.
 */
class EnospcSimulatingDiskMeter(
    private val stagingDir: File,
    private val tempDir: File,
    private val delegate: PhysicalDiskMeter = AndroidPhysicalDiskMeter,
) : PhysicalDiskMeter {
    private val enospcArmed = AtomicBoolean(false)
    private val failClosedAsStorageFailure = AtomicBoolean(false)
    private val failAfterBytes = AtomicLong(0L)
    private val enospcHits = AtomicInteger(0)

    fun armEnospc(
        afterStagingBytes: Long = 0L,
        asStorageFailure: Boolean = false,
    ) {
        failAfterBytes.set(afterStagingBytes)
        failClosedAsStorageFailure.set(asStorageFailure)
        enospcArmed.set(true)
    }

    fun disarm() {
        enospcArmed.set(false)
    }

    fun hitCount(): Int = enospcHits.get()

    override fun allocatedBytes(path: File): Long {
        val actual = delegate.allocatedBytes(path)
        if (enospcArmed.get() && isWriteStagingPath(path) && actual >= failAfterBytes.get()) {
            enospcHits.incrementAndGet()
            if (failClosedAsStorageFailure.get()) {
                throw AppFailureException(AppFailure.Storage)
            }
            throw IOException(
                "Simulated disk full (ENOSPC)",
                ErrnoException("pwrite", OsConstants.ENOSPC),
            )
        }
        return actual
    }

    override fun allocationBlockSize(path: File): Long = delegate.allocationBlockSize(path)

    override fun listChildren(directory: File): List<File> = delegate.listChildren(directory)

    override fun isDirectory(path: File): Boolean = delegate.isDirectory(path)

    override fun isSymlink(path: File): Boolean = delegate.isSymlink(path)

    override fun exists(path: File): Boolean = delegate.exists(path)

    private fun isWriteStagingPath(path: File): Boolean {
        val normalized = path.absoluteFile.normalize().path
        val stagingPrefix = stagingDir.absoluteFile.normalize().path + File.separator
        val tempPrefix = tempDir.absoluteFile.normalize().path + File.separator
        return normalized.startsWith(stagingPrefix) || normalized.startsWith(tempPrefix)
    }
}

/**
 * Wraps an [InputStream] to fire [WriteFaultPoint.DURING_OBJECT] after [failAfterBytes] have
 * been read and forwarded to the writer (ensuring staging chunks have already been flushed).
 */
class FaultInjectingInputStream(
    delegate: InputStream,
    private val faults: FaultInjector,
    private val failAfterBytes: Long,
) : FilterInputStream(delegate) {
    private var bytesDelivered = 0L

    override fun read(): Int {
        if (bytesDelivered >= failAfterBytes) {
            faults.check(WriteFaultPoint.DURING_OBJECT)
        }
        val value = super.read()
        if (value != -1) {
            bytesDelivered++
            if (bytesDelivered >= failAfterBytes) {
                faults.check(WriteFaultPoint.DURING_OBJECT)
            }
        }
        return value
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (bytesDelivered >= failAfterBytes) {
            faults.check(WriteFaultPoint.DURING_OBJECT)
        }
        val remainingBeforeFault = failAfterBytes - bytesDelivered
        val cappedLen = if (remainingBeforeFault > 0L) {
            minOf(len.toLong(), remainingBeforeFault).toInt()
        } else {
            len
        }
        val count = super.read(b, off, cappedLen)
        if (count > 0) {
            bytesDelivered += count
            if (bytesDelivered >= failAfterBytes) {
                faults.check(WriteFaultPoint.DURING_OBJECT)
            }
        }
        return count
    }
}

/**
 * Test wrapper implementing internal [BodyStorageBackend] over a real [IdentityStorageHandle],
 * allowing injection of [WriteFaultPoint.DURING_OBJECT], [WriteFaultPoint.AFTER_RENAME],
 * [WriteFaultPoint.BEFORE_DB_COMMIT], and [WriteFaultPoint.AFTER_DB_COMMIT] against real
 * [moe.flinty.oamail.cache.EncryptedObjectStore] + [moe.flinty.oamail.cache.CacheCommitter].
 *
 * When [suppressCleanupOnSimulatedCrash] is true and a [SimulatedCrashException] is thrown,
 * in-process `NonCancellable` cleanup (`deleteObjectIfUncommitted`) is skipped to faithfully model
 * abrupt OS process termination before startup [moe.flinty.oamail.cache.CacheRecovery] runs.
 */
internal class FaultInjectingBodyStorageBackend(
    private val handle: IdentityStorageHandle,
    private val faults: FaultInjector,
    private val duringObjectFailAfterBytes: Long = 64L * 1_024L,
    private val suppressCleanupOnSimulatedCrash: Boolean = true,
) : BodyStorageBackend {
    val lastWrittenObjects = CopyOnWriteArrayList<ObjectId>()
    val lastCommittedBody = java.util.concurrent.atomic.AtomicReference<StagedBody?>(null)
    private val crashed = AtomicBoolean(false)

    fun resetCrashFlag() {
        crashed.set(false)
    }

    override suspend fun pin(key: MailKey): CachePin = handle.cacheManager.pin(key)

    override suspend fun currentCacheGeneration(stamp: SessionStamp): Long =
        handle.cacheManager.ticket(stamp, FetchPriority.FOREGROUND).generation

    override suspend fun readReadySnapshot(stamp: SessionStamp, mailId: String): ReadyBodySnapshot? =
        handle.cacheManager.readExistingCache(stamp) { db ->
            withContext(Dispatchers.IO) {
                val mail = db.mailDao().findById(mailId) ?: return@withContext null
                val manifest = db.bodyManifestDao().findByMailId(mailId)
                ReadyBodySnapshot(bodyState = mail.bodyState, manifest = manifest)
            }
        }

    override suspend fun isObjectCommitted(stamp: SessionStamp, objectId: ObjectId): Boolean =
        handle.cacheManager.readExistingCache(stamp) { db ->
            withContext(Dispatchers.IO) {
                db.cacheObjectDao().findById(objectId.value)?.committed == true
            }
        } ?: false

    override suspend fun verifyObject(objectId: ObjectId, expectedKind: CacheObjectKind): Boolean =
        withContext(Dispatchers.IO) {
            try {
                handle.objectStore.verify(objectId, expectedKind)
                true
            } catch (failure: AppFailureException) {
                when (failure.failure) {
                    AppFailure.KeyUnavailable, AppFailure.Storage -> throw failure
                    else -> false
                }
            }
        }

    override suspend fun writeObject(
        ticket: CacheTicket,
        kind: CacheObjectKind,
        source: InputStream,
    ): ObjectId {
        val wrappedStream = FaultInjectingInputStream(source, faults, duringObjectFailAfterBytes)
        val writtenId = handle.objectStore.write(ticket, kind, wrappedStream)
        lastWrittenObjects += writtenId
        try {
            faults.check(WriteFaultPoint.AFTER_RENAME)
        } catch (crash: SimulatedCrashException) {
            if (suppressCleanupOnSimulatedCrash) {
                crashed.set(true)
            }
            throw crash
        }
        return writtenId
    }

    override fun openObject(objectId: ObjectId): InputStream = handle.objectStore.open(objectId)

    override suspend fun deleteObjectIfUncommitted(stamp: SessionStamp, objectId: ObjectId) {
        if (crashed.get()) return
        val isCommitted = try {
            val openedDb = handle.cacheManager.openedDatabaseOrNull()
            when {
                openedDb != null -> withContext(Dispatchers.IO) {
                    openedDb.cacheObjectDao().findById(objectId.value)?.committed == true
                }
                !withContext(Dispatchers.IO) {
                    handle.cacheManager.cacheFiles.exists(handle.cacheManager.cacheFiles.databaseFile)
                } -> false
                else -> return
            }
        } catch (_: Throwable) {
            return
        }
        if (!isCommitted) {
            withContext(Dispatchers.IO) {
                runCatching { handle.objectStore.deleteIfExists(objectId) }
            }
        }
    }

    override suspend fun commit(ticket: CacheTicket, stagedBody: StagedBody) {
        try {
            faults.check(WriteFaultPoint.BEFORE_DB_COMMIT)
        } catch (crash: SimulatedCrashException) {
            if (suppressCleanupOnSimulatedCrash) {
                crashed.set(true)
            }
            throw crash
        }
        handle.committer.commit(ticket, stagedBody)
        lastCommittedBody.set(stagedBody)
        faults.check(WriteFaultPoint.AFTER_DB_COMMIT)
    }

    override suspend fun reconcile() {
        if (crashed.get()) return
        handle.cacheManager.reconcile()
    }
}

/**
 * Test wrapper over [IdentityLifecycle.Participant] injecting [WriteFaultPoint.DURING_PURGE]
 * after partial cleanup so crash-mid-purge journal resume can be tested deterministically.
 */
class FaultInjectingLifecycleParticipant(
    private val delegate: IdentityLifecycle.Participant,
    private val faults: FaultInjector,
    private val onPartialPurgeBeforeFault: suspend (IdentityKey) -> Unit = {},
) : IdentityLifecycle.Participant {
    val stopCalls = CopyOnWriteArrayList<IdentityKey>()
    val stopAndPurgeCalls = CopyOnWriteArrayList<IdentityKey>()

    override suspend fun stop(identity: IdentityKey) {
        stopCalls += identity
        delegate.stop(identity)
    }

    override suspend fun stopAndPurge(identity: IdentityKey) {
        stopAndPurgeCalls += identity
        onPartialPurgeBeforeFault(identity)
        faults.check(WriteFaultPoint.DURING_PURGE)
        delegate.stopAndPurge(identity)
    }

    override suspend fun stopAll() {
        delegate.stopAll()
    }

    override suspend fun stopAndPurgeAll() {
        faults.check(WriteFaultPoint.DURING_PURGE)
        delegate.stopAndPurgeAll()
    }
}

/**
 * Test wrapper over internal [EncryptedRecords] allowing deterministic interruption before or
 * after sealing/removing specific vault records (such as `connection_pointer_v1` or
 * `connection_journal_v1`).
 */
internal class FaultInjectingEncryptedRecords(
    private val delegate: EncryptedRecords,
) : EncryptedRecords by delegate {
    private var armedOperation: String? = null
    private var armedName: String? = null
    private var armedOccurrence: Int = 0
    private var fireAfter: Boolean = false

    fun arm(operation: String, name: String, occurrence: Int = 1, after: Boolean) {
        armedOperation = operation
        armedName = name
        armedOccurrence = occurrence
        fireAfter = after
    }

    fun disarm() {
        armedOperation = null
        armedName = null
        armedOccurrence = 0
    }

    override fun seal(name: String, plaintext: ByteArray) =
        intercept("seal", name) { delegate.seal(name, plaintext) }

    override fun remove(name: String) =
        intercept("remove", name) { delegate.remove(name) }

    private fun intercept(operation: String, name: String, block: () -> Unit) {
        val selected = armedOperation == operation && armedName == name && --armedOccurrence == 0
        if (selected && !fireAfter) {
            throw IOException("Injected fault before $operation($name)")
        }
        block()
        if (selected && fireAfter) {
            throw IOException("Injected fault after $operation($name)")
        }
    }
}

/**
 * Deterministic in-memory [WorkManagerGateway] recording all periodic, immediate/retry, and
 * cancellation calls without touching process-global WorkManager state.
 */
internal class RecordingWorkManagerGateway : WorkManagerGateway {
    val periodicEnqueued = CopyOnWriteArrayList<ScheduledPeriodicWork>()
    val oneTimeEnqueued = CopyOnWriteArrayList<ScheduledOneTimeWork>()
    val cancelledUniqueNames = CopyOnWriteArrayList<String>()
    val cancelledTags = CopyOnWriteArrayList<String>()

    fun clearRecordings() {
        periodicEnqueued.clear()
        oneTimeEnqueued.clear()
        cancelledUniqueNames.clear()
        cancelledTags.clear()
    }

    override suspend fun enqueueUniquePeriodicWork(spec: ScheduledPeriodicWork) {
        periodicEnqueued += spec
    }

    override suspend fun enqueueUniqueWork(spec: ScheduledOneTimeWork) {
        oneTimeEnqueued += spec
    }

    override suspend fun cancelUniqueWork(uniqueWorkName: String) {
        cancelledUniqueNames += uniqueWorkName
    }

    override suspend fun cancelAllWorkByTag(tag: String) {
        cancelledTags += tag
    }
}

/**
 * Physical disk tree usage measured via POSIX [Os.stat] (`st_blocks * 512L`).
 * Ignores concurrent `ENOENT` races while active writers rename or unlink staging files.
 */
fun measurePhysicalTreeOsStat(rootDir: File): Long {
    if (!rootDir.exists()) return 0L
    var total = 0L
    fun visit(path: File) {
        val stat = try {
            Os.stat(path.absolutePath)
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

/** Records before, high-water peak during execution, and after physical bytes via [Os.stat]. */
data class PhysicalHighWaterReport(
    val beforeBytes: Long,
    val peakBytes: Long,
    val afterBytes: Long,
)

suspend fun samplePhysicalPeakWhile(
    rootDir: File,
    block: suspend () -> Unit,
): PhysicalHighWaterReport {
    val before = measurePhysicalTreeOsStat(rootDir)
    val running = AtomicBoolean(true)
    val peak = AtomicLong(before)
    val sampler = thread(start = true, isDaemon = true, name = "os-stat-sampler") {
        while (running.get()) {
            val sample = measurePhysicalTreeOsStat(rootDir)
            peak.accumulateAndGet(sample, ::maxOf)
            Thread.yield()
        }
    }
    return try {
        block()
        val after = measurePhysicalTreeOsStat(rootDir)
        val finalPeak = peak.accumulateAndGet(after, ::maxOf)
        PhysicalHighWaterReport(
            beforeBytes = before,
            peakBytes = finalPeak,
            afterBytes = after,
        )
    } finally {
        running.set(false)
        sampler.join(2_000L)
    }
}

/** Creates an isolated [Context] with its own `noBackupFilesDir` and AndroidKeyStore key alias. */
data class IsolatedTestContext(
    val context: Context,
    val rootDir: File,
    val keyAlias: String,
)

fun createIsolatedTestContext(
    baseContext: Context,
    prefix: String,
    overrideApplicationContext: Boolean = false,
): IsolatedTestContext {
    val id = "$prefix-${UUID.randomUUID()}"
    val dir = File(baseContext.noBackupFilesDir, id)
    val wrapped = object : ContextWrapper(baseContext) {
        override fun getNoBackupFilesDir(): File = dir
        override fun getPackageName(): String = "${baseContext.packageName}.$id"
        override fun getApplicationContext(): Context =
            if (overrideApplicationContext) this else super.getApplicationContext()
    }
    return IsolatedTestContext(
        context = wrapped,
        rootDir = dir,
        keyAlias = "${wrapped.packageName}.credentials.v1",
    )
}

/** Unknown-size synthetic stream (`available() == 0`) yielding patterned chunks. */
fun unknownSizePatternStream(
    totalBytes: Int,
    fillByte: Byte,
    chunkSize: Int = 16 * 1024,
): InputStream = object : InputStream() {
    private var remaining = totalBytes

    override fun available(): Int = 0

    override fun read(): Int {
        if (remaining <= 0) return -1
        remaining--
        return fillByte.toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (remaining <= 0) return -1
        val count = minOf(len, remaining, chunkSize)
        java.util.Arrays.fill(b, off, off + count, fillByte)
        remaining -= count
        return count
    }
}

/** Flips one byte near the end of an encrypted object file to break AES-GCM authentication. */
fun corruptObjectGcmBytes(file: File) {
    RandomAccessFile(file, "rw").use { raf ->
        val pos = maxOf(0L, raf.length() - 10L)
        raf.seek(pos)
        val original = raf.read()
        raf.seek(pos)
        raf.write(original xor 0x5A)
        raf.fd.sync()
    }
}

/** Builds a synthetic RFC 5322 multipart/related MIME message with HTML, plain text, and a CID PNG. */
fun syntheticMultipartMime(
    subject: String,
    plainBody: String,
    htmlBody: String,
    sender: String = "sender@example.test",
    recipient: String = "reader@example.test",
    cidContentId: String? = "logo@example.test",
    extraPaddingBytes: Int = 0,
): ByteArray {
    val onePxPngBase64 =
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aK9sAAAAASUVORK5CYII="
    val padding = if (extraPaddingBytes > 0) {
        "\r\n" + "P".repeat(extraPaddingBytes)
    } else {
        ""
    }
    val sb = StringBuilder()
    sb.append("From: Test Sender <").append(sender).append(">\r\n")
    sb.append("To: Test Reader <").append(recipient).append(">\r\n")
    sb.append("Subject: ").append(subject).append("\r\n")
    sb.append("Date: Tue, 08 Dec 2026 12:30:00 +0000\r\n")
    sb.append("MIME-Version: 1.0\r\n")
    sb.append("Content-Type: multipart/related; boundary=\"rel-bound\"\r\n")
    sb.append("\r\n")
    sb.append("--rel-bound\r\n")
    sb.append("Content-Type: multipart/alternative; boundary=\"alt-bound\"\r\n")
    sb.append("\r\n")
    sb.append("--alt-bound\r\n")
    sb.append("Content-Type: text/plain; charset=UTF-8\r\n")
    sb.append("\r\n")
    sb.append(plainBody).append(padding).append("\r\n")
    sb.append("--alt-bound\r\n")
    sb.append("Content-Type: text/html; charset=UTF-8\r\n")
    sb.append("\r\n")
    sb.append(htmlBody).append("\r\n")
    sb.append("--alt-bound--\r\n")
    if (cidContentId != null) {
        sb.append("--rel-bound\r\n")
        sb.append("Content-Type: image/png\r\n")
        sb.append("Content-Transfer-Encoding: base64\r\n")
        sb.append("Content-ID: <").append(cidContentId).append(">\r\n")
        sb.append("\r\n")
        sb.append(onePxPngBase64).append("\r\n")
    }
    sb.append("--rel-bound--\r\n")
    return sb.toString().toByteArray(StandardCharsets.UTF_8)
}

/**
 * Builds a synthetic multipart/mixed MIME message carrying an embedded binary attachment of
 * [attachmentSizeBytes] so large physical cache footprints can be tested without inflating
 * SQLite `searchText` / `searchFolded`.
 */
fun syntheticMultipartMimeWithAttachment(
    subject: String,
    plainBody: String,
    htmlBody: String,
    attachmentSizeBytes: Int,
    attachmentName: String = "payload.bin",
    sender: String = "sender@example.test",
    recipient: String = "reader@example.test",
): ByteArray {
    val binary = ByteArray(attachmentSizeBytes) { i -> ((i * 37) and 0xFF).toByte() }
    val encoded = Base64.encodeToString(binary, Base64.CRLF)
    val sb = StringBuilder(encoded.length + 1024)
    sb.append("From: Test Sender <").append(sender).append(">\r\n")
    sb.append("To: Test Reader <").append(recipient).append(">\r\n")
    sb.append("Subject: ").append(subject).append("\r\n")
    sb.append("Date: Tue, 08 Dec 2026 12:30:00 +0000\r\n")
    sb.append("MIME-Version: 1.0\r\n")
    sb.append("Content-Type: multipart/mixed; boundary=\"mix-bound\"\r\n")
    sb.append("\r\n")
    sb.append("--mix-bound\r\n")
    sb.append("Content-Type: multipart/alternative; boundary=\"alt-bound\"\r\n")
    sb.append("\r\n")
    sb.append("--alt-bound\r\n")
    sb.append("Content-Type: text/plain; charset=UTF-8\r\n")
    sb.append("\r\n")
    sb.append(plainBody).append("\r\n")
    sb.append("--alt-bound\r\n")
    sb.append("Content-Type: text/html; charset=UTF-8\r\n")
    sb.append("\r\n")
    sb.append(htmlBody).append("\r\n")
    sb.append("--alt-bound--\r\n")
    sb.append("--mix-bound\r\n")
    sb.append("Content-Type: application/octet-stream; name=\"").append(attachmentName).append("\"\r\n")
    sb.append("Content-Disposition: attachment; filename=\"").append(attachmentName).append("\"\r\n")
    sb.append("Content-Transfer-Encoding: base64\r\n")
    sb.append("\r\n")
    sb.append(encoded).append("\r\n")
    sb.append("--mix-bound--\r\n")
    return sb.toString().toByteArray(StandardCharsets.UTF_8)
}

fun syntheticPngBytes(): ByteArray = Base64.decode(
    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aK9sAAAAASUVORK5CYII=",
    Base64.DEFAULT,
)

fun syntheticMailEntity(
    id: String,
    sourceId: String = "src-1",
    sentAt: Instant? = Instant.parse("2026-12-08T12:10:00Z"),
    archivedAt: Instant? = Instant.parse("2026-12-08T12:15:00Z"),
    subject: String = "Subject $id",
    senderAddress: String = "sender@example.test",
    bodyState: CacheBodyState = CacheBodyState.METADATA_ONLY,
    openedByUser: Boolean = false,
    prefetchedAtMillis: Long? = null,
    lastAccessMillis: Long = 1_700_000_000_000L,
    searchText: String = "$subject\n$senderAddress",
): MailEntity = MailEntity(
    id = id,
    sourceId = sourceId,
    sentAtMillis = sentAt?.toEpochMilli(),
    archivedAtMillis = archivedAt?.toEpochMilli(),
    subject = subject,
    senderAddress = senderAddress,
    senderName = "Test Sender",
    recipientsJson = "[\"reader@example.test\"]",
    attachmentPresence = AttachmentPresence.UNKNOWN,
    sizeBytes = 2048L,
    storagePath = "storage/$id",
    completeness = "LIST",
    bodyState = bodyState,
    searchText = searchText,
    searchFolded = searchText.lowercase(java.util.Locale.ROOT),
    lastAccessMillis = lastAccessMillis,
    openedByUser = openedByUser,
    prefetchedAtMillis = prefetchedAtMillis,
)

suspend fun <T : Throwable> expectThrowable(
    clazz: Class<T>,
    block: suspend () -> Unit,
): T {
    try {
        block()
    } catch (error: Throwable) {
        if (clazz.isInstance(error)) {
            @Suppress("UNCHECKED_CAST")
            return error as T
        }
        throw AssertionError("Expected ${clazz.simpleName}, but got ${error::class.java.simpleName}: ${error.message}", error)
    }
    throw AssertionError("Expected ${clazz.simpleName} to be thrown, but completed normally")
}
