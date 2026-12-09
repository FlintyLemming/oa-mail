package moe.flinty.oamail.cache

import androidx.room.withTransaction
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import moe.flinty.oamail.connection.SessionRuntime
import moe.flinty.oamail.connection.StaleSessionException
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.FetchPriority
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.LimitCause
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.core.SessionStamp
import moe.flinty.oamail.state.CachePolicyEntity
import moe.flinty.oamail.state.DEFAULT_CACHE_LIMIT_BYTES
import moe.flinty.oamail.state.UserStateDatabase

class StaleCacheGenerationException : IOException("Cache generation is no longer current")

data class CacheTicket(
    val stamp: SessionStamp,
    val generation: Long,
    val priority: FetchPriority,
)

data class CacheUsage(
    val database: Long,
    val content: Long,
    val temporary: Long,
    val reserved: Long,
    val limit: Long,
) {
    val usedBytes: Long
        get() = Math.addExact(Math.addExact(database, content), temporary)
}

interface Reservation : Closeable {
    val ticket: CacheTicket
    val reservedBytes: Long
    val remainingBytes: Long
    override fun close()
}

interface CachePin : Closeable {
    val key: MailKey
    override fun close()
}

interface CacheManager {
    suspend fun ticket(stamp: SessionStamp, priority: FetchPriority): CacheTicket
    suspend fun reserve(ticket: CacheTicket, bytes: Long): Reservation
    suspend fun <T> writeMetadata(
        ticket: CacheTicket,
        growthPages: Int,
        block: suspend (MailCacheDatabase) -> T,
    ): T
    suspend fun pin(key: MailKey): CachePin
    suspend fun usage(): CacheUsage
}

class DefaultCacheManager(
    val identity: IdentityKey,
    private val sessionRuntime: SessionRuntime,
    private val userStateDatabase: UserStateDatabase,
    val cacheFiles: CacheFiles,
    private val openMailCacheDatabase: suspend (CacheDatabaseOpenAdmission) -> MailCacheDatabase,
    private val onCancelWork: suspend () -> Unit = {},
) : CacheManager {

    constructor(
        identity: IdentityKey,
        sessionRuntime: SessionRuntime,
        userStateDatabase: UserStateDatabase,
        databaseFactory: DatabaseFactory,
        onCancelWork: suspend () -> Unit = {},
    ) : this(
        identity = identity,
        sessionRuntime = sessionRuntime,
        userStateDatabase = userStateDatabase,
        cacheFiles = CacheFiles(databaseFactory.mailCacheDir(identity)),
        openMailCacheDatabase = { admission -> databaseFactory.openMailCache(identity, admission) },
        onCancelWork = onCancelWork,
    )

    // Strict lock ordering: maintenanceMutex (-1) -> dbInitMutex (0) -> databaseWriter.writeMutex (1) -> budgetMutex (2) -> stateLock (3).
    private val maintenanceMutex = Mutex()
    private val dbInitMutex = Mutex()
    private val budgetMutex = Mutex()
    private val stateLock = Any()

    private var budget = CacheBudget(DEFAULT_CACHE_LIMIT_BYTES)
    private var budgetInitialized = false
    private var needsRescan = true
    private var mutationEpoch = 0L
    private var scanEpoch = 0L
    private var mailCacheDatabase: MailCacheDatabase? = null
    private val activePins = mutableMapOf<MailKey, Int>()
    private val activeManagedFiles = mutableSetOf<String>()

    private var maintenanceBlocked = false
    private var barrierGate: CompletableDeferred<Unit>? = null
    private var activeWriters = 0
    private var writersDrained: CompletableDeferred<Unit>? = null

    private val databaseWriter = BudgetedDatabaseWriter(
        identity = identity,
        cacheFiles = cacheFiles,
        validateTicket = ::validateTicket,
        reserveForTicket = { ticket, bytes ->
            reserveOnceOrThrow(ticket, bytes, roundToBlock = false)
        },
        reserveForOpen = { bytes -> reserveOpenInternal(bytes) },
        reconcileAfterDbOp = ::reconcile,
    )

    val databaseOpenAdmission: CacheDatabaseOpenAdmission
        get() = databaseWriter.openAdmission

    fun openAdmissionFor(ticket: CacheTicket): CacheDatabaseOpenAdmission =
        databaseWriter.createOpenAdmission(
            validateBeforeOpen = { validateTicket(ticket) },
            reserveOpen = { bytes ->
                reserveInternal(
                    ticket = ticket,
                    bytes = bytes,
                    roundToBlock = false,
                    allowEviction = true,
                    alreadyHoldingDbWriteLock = true,
                    activeDb = null,
                )
            },
        )

    override suspend fun ticket(stamp: SessionStamp, priority: FetchPriority): CacheTicket {
        awaitMaintenanceGate()
        requireMatchingSession(stamp)
        val policy = loadPolicy()
        awaitMaintenanceGate()
        requireMatchingSession(stamp)
        return CacheTicket(
            stamp = stamp,
            generation = policy.cacheGeneration,
            priority = priority,
        )
    }

    override suspend fun reserve(ticket: CacheTicket, bytes: Long): Reservation {
        require(bytes >= 0L) { "Reservation bytes must be non-negative" }
        return withActiveWriter {
            reserveInternal(
                ticket = ticket,
                bytes = bytes,
                roundToBlock = true,
                allowEviction = true,
                alreadyHoldingDbWriteLock = false,
                activeDb = null,
            )
        }
    }

    override suspend fun <T> writeMetadata(
        ticket: CacheTicket,
        growthPages: Int,
        block: suspend (MailCacheDatabase) -> T,
    ): T {
        validateTicket(ticket)
        return withActiveWriter {
            validateTicket(ticket)
            val db = ensureDatabaseOpen(ticket)
            databaseWriter.write(
                database = db,
                ticket = ticket,
                growthPages = growthPages,
                onQuotaInsufficient = { activeDb, priority, neededBytes ->
                    evictForQuota(
                        priority = priority,
                        targetFreeBytes = neededBytes,
                        alreadyHoldingDbWriteLock = true,
                        activeDb = activeDb,
                    )
                },
                block = block,
            )
        }
    }

    suspend fun <R> writeBoundedBatches(
        ticket: CacheTicket,
        items: List<R>,
        growthPagesPerBatch: Int,
        maxRowsPerBatch: Int = BudgetedDatabaseWriter.MAX_METADATA_BATCH_ROWS,
        validateItem: (R) -> Unit = {},
        writeBatch: suspend (MailCacheDatabase, List<R>) -> Unit,
    ) {
        validateTicket(ticket)
        withActiveWriter {
            validateTicket(ticket)
            val db = ensureDatabaseOpen(ticket)
            require(maxRowsPerBatch in 1..BudgetedDatabaseWriter.MAX_METADATA_BATCH_ROWS) {
                "maxRowsPerBatch must be in 1..${BudgetedDatabaseWriter.MAX_METADATA_BATCH_ROWS}"
            }
            require(growthPagesPerBatch >= 0) { "growthPagesPerBatch must be non-negative" }
            items.forEach(validateItem)
            if (items.isEmpty()) return@withActiveWriter
            for (chunk in items.chunked(maxRowsPerBatch)) {
                databaseWriter.write(
                    database = db,
                    ticket = ticket,
                    growthPages = growthPagesPerBatch,
                    onQuotaInsufficient = { activeDb, priority, neededBytes ->
                        evictForQuota(
                            priority = priority,
                            targetFreeBytes = neededBytes,
                            alreadyHoldingDbWriteLock = true,
                            activeDb = activeDb,
                        )
                    },
                    block = { batchDb -> writeBatch(batchDb, chunk) },
                )
            }
        }
    }

    override suspend fun pin(key: MailKey): CachePin {
        require(key.identity == identity) { "MailKey belongs to a different identity" }
        require(key.id.isNotEmpty()) { "MailKey id must not be empty" }
        synchronized(stateLock) {
            val current = activePins[key] ?: 0
            activePins[key] = Math.incrementExact(current)
        }
        return ManagedCachePin(key)
    }

    fun isPinned(key: MailKey): Boolean = synchronized(stateLock) {
        (activePins[key] ?: 0) > 0
    }

    fun pinnedKeys(): Set<MailKey> = synchronized(stateLock) {
        activePins.keys.toSet()
    }

    override suspend fun usage(): CacheUsage = reconcile()

    suspend fun <T> readExistingCache(
        stamp: SessionStamp,
        block: suspend (MailCacheDatabase) -> T,
    ): T? {
        awaitMaintenanceGate()
        requireMatchingSession(stamp)
        return withActiveWriter {
            requireMatchingSession(stamp)
            val db = openExistingDatabaseForRecovery() ?: return@withActiveWriter null
            block(db)
        }
    }

    suspend fun reconcile(): CacheUsage = budgetMutex.withLock {
        val policy = loadPolicy()
        reconcileLocked(policy.limitBytes)
    }

    suspend fun validateTicket(ticket: CacheTicket) {
        requireMatchingSession(ticket.stamp)
        val blocked = synchronized(stateLock) { maintenanceBlocked }
        if (blocked) {
            throw StaleCacheGenerationException()
        }
        val policy = loadPolicy()
        requireMatchingSession(ticket.stamp)
        if (ticket.generation != policy.cacheGeneration) {
            throw StaleCacheGenerationException()
        }
        synchronized(stateLock) {
            budget.updateLimit(policy.limitBytes)
        }
    }

    /**
     * Streams [source] into [targetFile] (strictly under [CacheFiles.rootDir]) in bounded 64 KiB
     * reservation steps without buffering the entire stream in memory. Converts each flushed step
     * from reserved -> on-disk and reconciles at operation end or on abort/error.
     */
    suspend fun writeStream(
        ticket: CacheTicket,
        targetFile: File,
        source: InputStream,
        headerOverheadBytes: Long = 0L,
        perChunkOverheadBytes: Long = 0L,
        onChunkFlushed: (suspend (Long) -> Unit)? = null,
    ): Long {
        require(cacheFiles.isInsideRoot(targetFile)) {
            "Stream target must stay inside managed cache root"
        }
        require(headerOverheadBytes >= 0L) { "headerOverheadBytes must be non-negative" }
        require(perChunkOverheadBytes >= 0L) { "perChunkOverheadBytes must be non-negative" }
        validateTicket(ticket)

        val writer = openFileWriter(
            ticket = ticket,
            targetFile = targetFile,
            initialAccountedBytes = headerOverheadBytes,
        )
        return try {
            val buffer = ByteArray(STREAM_RESERVATION_STEP_BYTES.toInt())
            var totalRead = 0L
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = withContext(Dispatchers.IO) { readUpTo(source, buffer) }
                if (read <= 0) break
                writer.writeChunk(
                    data = buffer,
                    offset = 0,
                    length = read,
                    extraOverheadBytes = perChunkOverheadBytes,
                )
                totalRead = Math.addExact(totalRead, read.toLong())
                onChunkFlushed?.invoke(totalRead)
            }
            writer.finishAndSync()
            totalRead
        } catch (error: Throwable) {
            withContext(NonCancellable) {
                writer.abort()
            }
            throw error
        }
    }

    internal suspend fun openedDatabaseOrNull(): MailCacheDatabase? = dbInitMutex.withLock {
        mailCacheDatabase
    }

    internal suspend fun openExistingDatabaseForRecovery(): MailCacheDatabase? = dbInitMutex.withLock {
        mailCacheDatabase?.let { return it }
        val exists = withContext(Dispatchers.IO) { cacheFiles.exists(cacheFiles.databaseFile) }
        if (!exists) return null
        openMailCacheDatabase(databaseOpenAdmission).also { opened ->
            mailCacheDatabase = opened
        }
    }

    internal suspend fun closeDatabaseForMaintenance() {
        dbInitMutex.withLock {
            databaseWriter.withWriteLock {
                val db = mailCacheDatabase
                mailCacheDatabase = null
                if (db != null) {
                    withContext(Dispatchers.IO) { db.close() }
                }
            }
        }
    }

    internal suspend fun updatePostCommitMaxPageCountIfOpen(usage: CacheUsage) {
        val db = openedDatabaseOrNull() ?: return
        databaseWriter.updateMaxPageCountForUsage(db, usage)
    }

    internal suspend fun <T> writeRecoveryMetadata(
        growthPages: Int,
        block: suspend (MailCacheDatabase) -> T,
    ): T {
        val db = openExistingDatabaseForRecovery()
            ?: throw AppFailureException(AppFailure.Storage)
        val policy = loadPolicy()
        val stamp = sessionRuntime.current.value?.takeIf { it.identity == identity }
            ?: SessionStamp(identity, 0L)
        val recoveryTicket = CacheTicket(
            stamp = stamp,
            generation = policy.cacheGeneration,
            priority = FetchPriority.FOREGROUND,
        )
        return databaseWriter.write(
            database = db,
            ticket = recoveryTicket,
            growthPages = growthPages,
            validateTicketOverride = { ticket ->
                val latest = loadPolicy()
                if (ticket.generation != latest.cacheGeneration) {
                    throw StaleCacheGenerationException()
                }
            },
            reserveForTicketOverride = { ticket, bytes -> reserveRecoveryInternal(ticket, bytes) },
            block = block,
        )
    }

    internal suspend fun <T> withMaintenanceBarrier(
        expectedGeneration: Long? = null,
        bumpGeneration: Boolean = true,
        onStaleGeneration: () -> T = { throw StaleCacheGenerationException() },
        preconditionFailure: (suspend () -> T?)? = null,
        onCancelOverride: (suspend () -> Unit)? = null,
        block: suspend (Long) -> T,
    ): T = maintenanceMutex.withLock {
        val gate = CompletableDeferred<Unit>()
        synchronized(stateLock) {
            maintenanceBlocked = true
            barrierGate = gate
        }
        try {
            val currentPolicy = loadPolicy()
            if (expectedGeneration != null && currentPolicy.cacheGeneration != expectedGeneration) {
                return@withLock onStaleGeneration()
            }
            val failedPrecondition = preconditionFailure?.invoke()
            if (failedPrecondition != null) {
                return@withLock failedPrecondition
            }
            val effectiveGeneration = if (bumpGeneration) {
                bumpPersistentGeneration()
            } else {
                currentPolicy.cacheGeneration
            }
            (onCancelOverride ?: onCancelWork).invoke()
            awaitWritersDrained()
            block(effectiveGeneration)
        } finally {
            withContext(NonCancellable) {
                synchronized(stateLock) {
                    maintenanceBlocked = false
                    barrierGate = null
                }
                gate.complete(Unit)
            }
        }
    }

    internal suspend fun stopForLifecycle(onCancel: suspend () -> Unit = onCancelWork) {
        withMaintenanceBarrier(
            expectedGeneration = null,
            bumpGeneration = false,
            onCancelOverride = onCancel,
        ) {
            closeDatabaseForMaintenance()
        }
    }

    /**
     * Reclaims unpinned cache entries to target [targetMaxUsedBytes] while holding the maintenance
     * barrier (no active writers). Returns true if any deletion failed.
     */
    internal suspend fun evictForMaintenanceLimit(targetMaxUsedBytes: Long): Boolean {
        var deletionFailed = false
        // 1. Reclaim staging, temp, and share directories first.
        if (!deleteUnpinnedTemporaryDirs()) {
            deletionFailed = true
        }
        val usageAfterTemp = reconcile()
        if (usageAfterTemp.usedBytes <= targetMaxUsedBytes) {
            return deletionFailed
        }

        val db = runCatching { openExistingDatabaseForRecovery() }.getOrNull()
        if (db == null) {
            // No mail_cache.db exists on disk; if no pins exist, clear unreferenced objects/ files.
            if (pinnedKeys().isEmpty()) {
                if (!deleteFilesInDirectory(cacheFiles.objectsDir, keepNames = emptySet())) {
                    deletionFailed = true
                }
                reconcile()
            }
            return deletionFailed
        }

        val evictedResult = databaseWriter.withWriteLock {
            evictEntriesUnderWriteLock(
                db = db,
                priority = FetchPriority.FOREGROUND,
                shouldContinue = {
                    val current = reconcile()
                    current.usedBytes > targetMaxUsedBytes
                },
                deleteUnreferencedObjects = true,
                tryReserveDeleteTx = { neededBytes ->
                    tryReserveForEvictionDelete(
                        bytes = neededBytes,
                        priority = FetchPriority.FOREGROUND,
                        ceilingOverride = maxOf(loadPolicy().limitBytes, targetMaxUsedBytes),
                    )
                },
            )
        }
        if (evictedResult.deletionFailed) {
            deletionFailed = true
        }

        val usageAfterEvict = reconcile()
        if (usageAfterEvict.usedBytes <= targetMaxUsedBytes) {
            return deletionFailed
        }

        // If DB now has 0 remaining mails and no pins, close and delete mail_cache.db to reclaim all freelist pages.
        val remainingMails = withContext(Dispatchers.IO) { db.mailDao().count() }
        if (remainingMails == 0 && pinnedKeys().isEmpty()) {
            closeDatabaseForMaintenance()
            val cleared = withContext(Dispatchers.IO) {
                deleteManagedRootContents()
            }
            if (!cleared) {
                deletionFailed = true
            }
            reconcile()
        }
        return deletionFailed
    }

    internal suspend fun openFileWriter(
        ticket: CacheTicket,
        targetFile: File,
        initialAccountedBytes: Long = 0L,
        extraDirectories: List<File> = emptyList(),
    ): BudgetedFileWriter {
        require(cacheFiles.isInsideRoot(targetFile)) {
            "File writer target must stay inside managed cache root"
        }
        require(initialAccountedBytes >= 0L) { "initialAccountedBytes must be non-negative" }
        validateTicket(ticket)

        val blockSize = withContext(Dispatchers.IO) { cacheFiles.allocationBlockSize() }
        val missingDirs = withContext(Dispatchers.IO) {
            var missing = cacheFiles.countMissingDirectoriesFor(targetFile)
            extraDirectories.forEach { dir ->
                require(cacheFiles.isInsideRoot(dir)) { "Extra directory must stay inside managed cache root" }
                if (!cacheFiles.exists(dir)) {
                    missing++
                }
            }
            missing
        }
        val dirReserve = try {
            Math.multiplyExact(missingDirs.toLong(), blockSize)
        } catch (_: ArithmeticException) {
            throw AppFailureException(AppFailure.Limit, LimitCause.CACHE_BUDGET)
        }
        // Hold 1 block of active metadata/extent slack for the lifetime of the open stream.
        // Header/tag bytes in initialAccountedBytes are accounted for in writeChunk before writing.
        val slackReserve = blockSize
        val initialReserve = try {
            Math.addExact(dirReserve, slackReserve)
        } catch (_: ArithmeticException) {
            throw AppFailureException(AppFailure.Limit, LimitCause.CACHE_BUDGET)
        }

        val normalizedTarget = normalizeFileKey(targetFile)
        registerActiveWriter()
        registerActiveFile(normalizedTarget)
        var baseReservation: ManagedReservation? = null
        return try {
            val reserved = reserveInternal(
                ticket = ticket,
                bytes = initialReserve,
                roundToBlock = false,
                allowEviction = true,
                alreadyHoldingDbWriteLock = false,
                activeDb = null,
            )
            baseReservation = reserved
            val stream = withContext(Dispatchers.IO) {
                extraDirectories.forEach { dir ->
                    if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) {
                        throw AppFailureException(AppFailure.Storage)
                    }
                }
                val parent = targetFile.parentFile ?: throw AppFailureException(AppFailure.Storage)
                if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
                    throw AppFailureException(AppFailure.Storage)
                }
                if (targetFile.isDirectory) {
                    throw AppFailureException(AppFailure.Storage)
                }
                FileOutputStream(targetFile)
            }
            val initialPhysical = withContext(Dispatchers.IO) {
                cacheFiles.measureFileOrZeroIfMissing(targetFile)
            }
            BudgetedFileWriter(
                ticket = ticket,
                targetFile = targetFile,
                normalizedTargetKey = normalizedTarget,
                outputStream = stream,
                blockSize = blockSize,
                baseReservation = reserved,
                initialAccountedBytes = initialAccountedBytes,
                initialPhysicalBytes = initialPhysical,
            )
        } catch (error: Throwable) {
            unregisterActiveFile(normalizedTarget)
            unregisterActiveWriter()
            baseReservation?.close()
            withContext(NonCancellable) {
                withContext(Dispatchers.IO) {
                    runCatching { if (targetFile.exists()) targetFile.delete() }
                }
                runCatching { reconcile() }
            }
            throw error
        }
    }

    suspend fun close() {
        closeDatabaseForMaintenance()
    }

    private suspend fun ensureDatabaseOpen(ticket: CacheTicket): MailCacheDatabase = dbInitMutex.withLock {
        validateTicket(ticket)
        mailCacheDatabase ?: openMailCacheDatabase(openAdmissionFor(ticket)).also { opened ->
            mailCacheDatabase = opened
        }
    }

    private suspend fun reserveInternal(
        ticket: CacheTicket,
        bytes: Long,
        roundToBlock: Boolean,
        allowEviction: Boolean,
        alreadyHoldingDbWriteLock: Boolean,
        activeDb: MailCacheDatabase?,
    ): ManagedReservation {
        val first = tryReserveOnce(ticket, bytes, roundToBlock)
        if (first != null) return first
        if (!allowEviction) {
            throw AppFailureException(AppFailure.Limit, LimitCause.CACHE_BUDGET)
        }

        val chargeBytes = withContext(Dispatchers.IO) {
            if (roundToBlock) cacheFiles.roundUpReservation(bytes) else bytes
        }
        val reclaimed = evictForQuota(
            priority = ticket.priority,
            targetFreeBytes = chargeBytes,
            alreadyHoldingDbWriteLock = alreadyHoldingDbWriteLock,
            activeDb = activeDb,
        )
        if (!reclaimed) {
            throw AppFailureException(AppFailure.Limit, LimitCause.CACHE_BUDGET)
        }
        return tryReserveOnce(ticket, bytes, roundToBlock)
            ?: throw AppFailureException(AppFailure.Limit, LimitCause.CACHE_BUDGET)
    }

    private suspend fun reserveOnceOrThrow(
        ticket: CacheTicket,
        bytes: Long,
        roundToBlock: Boolean,
    ): ManagedReservation = tryReserveOnce(ticket, bytes, roundToBlock)
        ?: throw AppFailureException(AppFailure.Limit, LimitCause.CACHE_BUDGET)

    private suspend fun tryReserveOnce(
        ticket: CacheTicket,
        bytes: Long,
        roundToBlock: Boolean,
    ): ManagedReservation? {
        validateTicket(ticket)
        return budgetMutex.withLock {
            val blocked = synchronized(stateLock) { maintenanceBlocked }
            if (blocked) {
                throw StaleCacheGenerationException()
            }
            val policy = loadPolicy()
            requireMatchingSession(ticket.stamp)
            if (ticket.generation != policy.cacheGeneration) {
                throw StaleCacheGenerationException()
            }
            ensureBudgetSyncedLocked(policy.limitBytes)
            val chargeBytes = withContext(Dispatchers.IO) {
                if (roundToBlock) {
                    cacheFiles.roundUpReservation(bytes)
                } else {
                    cacheFiles.allocationBlockSize()
                    bytes
                }
            }
            synchronized(stateLock) {
                budget.updateLimit(policy.limitBytes)
                if (!budget.tryReserve(chargeBytes, ticket.priority)) {
                    return@synchronized null
                }
                ManagedReservation(ticket = ticket, initialReservedBytes = chargeBytes, trackWriter = true)
            }
        }
    }

    private suspend fun evictForQuota(
        priority: FetchPriority,
        targetFreeBytes: Long,
        alreadyHoldingDbWriteLock: Boolean,
        activeDb: MailCacheDatabase?,
    ): Boolean {
        val initialAvailable = synchronized(stateLock) { budget.availableFor(priority) }
        if (initialAvailable >= targetFreeBytes) return true

        var freedAny = false
        // 1. Reclaim abandoned staging/temp/share files (skipping active open writers' files).
        if (reclaimAbandonedTempFiles()) {
            freedAny = true
            reconcile()
            if (synchronized(stateLock) { budget.availableFor(priority) } >= targetFreeBytes) {
                return true
            }
        }

        // 2. Evict committed cache entries from MailCacheDatabase according to evictionOrder().
        // When alreadyHoldingDbWriteLock is true and activeDb is null (initial DB open admission),
        // dbInitMutex is already held by the caller, so do not re-enter dbInitMutex.
        val db = if (alreadyHoldingDbWriteLock) {
            activeDb ?: return freedAny
        } else {
            openedDatabaseOrNull()
                ?: runCatching { openExistingDatabaseForRecovery() }.getOrNull()
                ?: return freedAny
        }

        val result = if (alreadyHoldingDbWriteLock) {
            evictEntriesUnderWriteLock(
                db = db,
                priority = priority,
                shouldContinue = { synchronized(stateLock) { budget.availableFor(priority) } < targetFreeBytes },
                deleteUnreferencedObjects = false,
                tryReserveDeleteTx = { neededBytes ->
                    tryReserveForEvictionDelete(
                        bytes = neededBytes,
                        priority = priority,
                        ceilingOverride = null,
                    )
                },
            )
        } else {
            databaseWriter.withWriteLock {
                evictEntriesUnderWriteLock(
                    db = db,
                    priority = priority,
                    shouldContinue = { synchronized(stateLock) { budget.availableFor(priority) } < targetFreeBytes },
                    deleteUnreferencedObjects = false,
                    tryReserveDeleteTx = { neededBytes ->
                        tryReserveForEvictionDelete(
                            bytes = neededBytes,
                            priority = priority,
                            ceilingOverride = null,
                        )
                    },
                )
            }
        }
        return freedAny || result.evictedAny
    }

    private suspend fun tryReserveForEvictionDelete(
        bytes: Long,
        priority: FetchPriority,
        ceilingOverride: Long?,
    ): ManagedReservation? = budgetMutex.withLock {
        val policy = loadPolicy()
        ensureBudgetSyncedLocked(policy.limitBytes)
        withContext(Dispatchers.IO) { cacheFiles.allocationBlockSize() }
        val syntheticStamp = sessionRuntime.current.value?.takeIf { it.identity == identity }
            ?: SessionStamp(identity, 0L)
        val deleteTicket = CacheTicket(
            stamp = syntheticStamp,
            generation = policy.cacheGeneration,
            priority = priority,
        )
        synchronized(stateLock) {
            budget.updateLimit(policy.limitBytes)
            val effectiveCeiling = ceilingOverride ?: budget.ceilingFor(priority)
            val projected = try {
                Math.addExact(budget.totalCommittedBytes, bytes)
            } catch (_: ArithmeticException) {
                return@synchronized null
            }
            if (projected > effectiveCeiling) return@synchronized null
            // Reserve in CacheBudget so concurrent file writers cannot spend the same WAL headroom.
            if (!budget.tryReserve(bytes, FetchPriority.FOREGROUND)) {
                return@synchronized null
            }
            ManagedReservation(ticket = deleteTicket, initialReservedBytes = bytes, trackWriter = false)
        }
    }

    private data class EvictionRunResult(
        val evictedAny: Boolean,
        val deletionFailed: Boolean,
    )

    private suspend fun evictEntriesUnderWriteLock(
        db: MailCacheDatabase,
        priority: FetchPriority,
        shouldContinue: suspend () -> Boolean,
        deleteUnreferencedObjects: Boolean,
        tryReserveDeleteTx: suspend (Long) -> Reservation?,
    ): EvictionRunResult {
        var evictedAny = false
        var deletionFailed = false

        val (allMails, allObjects) = withContext(Dispatchers.IO) {
            val mails = ArrayList<MailEntity>()
            var offset = 0
            while (true) {
                val page = db.mailDao().listNewestFirst(limit = 500, offset = offset)
                if (page.isEmpty()) break
                mails.addAll(page)
                offset += page.size
            }
            mails to db.cacheObjectDao().findAll()
        }

        val objectsByMail = allObjects.groupBy { it.mailId }
        val referencedObjectIds = allObjects.map { it.objectId }.toSet()

        // Reclaim uncommitted cache_object rows (excluding active files) first.
        val uncommitted = allObjects.filter { !it.committed }
        if (uncommitted.isNotEmpty()) {
            val reclaimableUncommitted = uncommitted.mapNotNull { obj ->
                val file = runCatching { cacheFiles.resolveSafeRelative(obj.relativeId) }.getOrNull() ?: return@mapNotNull null
                if (isActiveFile(file)) null else (obj.objectId to file)
            }
            if (reclaimableUncommitted.isNotEmpty()) {
                val filesDeleted = ArrayList<String>()
                withContext(Dispatchers.IO) {
                    for ((objId, file) in reclaimableUncommitted) {
                        if (deleteFileSafely(file)) {
                            filesDeleted += objId
                            evictedAny = true
                        } else {
                            deletionFailed = true
                        }
                    }
                }
                reconcile()
                if (filesDeleted.isNotEmpty()) {
                    for (chunk in filesDeleted.chunked(BudgetedDatabaseWriter.MAX_METADATA_BATCH_ROWS)) {
                        val dbOk = databaseWriter.executeAlreadyLockedDeleteTransaction(
                            database = db,
                            tryReserveForDelete = tryReserveDeleteTx,
                        ) { txDb ->
                            chunk.forEach { txDb.cacheObjectDao().deleteById(it) }
                        }
                        if (!dbOk) {
                            deletionFailed = true
                        }
                    }
                }
            }
            if (!shouldContinue()) {
                return EvictionRunResult(evictedAny = evictedAny, deletionFailed = deletionFailed)
            }
        }

        // During full maintenance barrier (no active writers), also delete unreferenced files in objects/.
        if (deleteUnreferencedObjects) {
            val deleted = deleteFilesInDirectory(cacheFiles.objectsDir, keepNames = referencedObjectIds)
            if (!deleted) {
                deletionFailed = true
            } else {
                evictedAny = true
            }
            reconcile()
            if (!shouldContinue()) {
                return EvictionRunResult(evictedAny = evictedAny, deletionFailed = deletionFailed)
            }
        }

        // Build EvictionEntry list for all mails and sort via evictionOrder().
        val entries = allMails.map { mail ->
            val mailObjects = objectsByMail[mail.id].orEmpty()
            val objectBytes = mailObjects.fold(0L) { acc, item ->
                try {
                    Math.addExact(acc, item.physicalBytes.coerceAtLeast(0L))
                } catch (_: ArithmeticException) {
                    Long.MAX_VALUE
                }
            }
            val prefetchedAt = mail.prefetchedAtMillis
            val prefetched = prefetchedAt != null
            val age = if (prefetchedAt != null && !mail.openedByUser) {
                mail.sentAtMillis ?: prefetchedAt
            } else {
                mail.lastAccessMillis
            }
            EvictionEntry(
                id = mail.id,
                bytes = try {
                    Math.addExact(objectBytes, METADATA_ROW_ESTIMATE_BYTES)
                } catch (_: ArithmeticException) {
                    Long.MAX_VALUE
                },
                opened = mail.openedByUser,
                prefetched = prefetched,
                age = age,
                pinned = isPinned(MailKey(identity, mail.id)),
            )
        }

        val ordered = evictionOrder(entries, priority)
        for (candidate in ordered) {
            if (!shouldContinue()) break
            val key = MailKey(identity, candidate.id)
            if (isPinned(key)) continue

            val candidateObjects = objectsByMail[candidate.id].orEmpty()
            val objectFiles = candidateObjects.mapNotNull { obj ->
                runCatching { cacheFiles.resolveSafeRelative(obj.relativeId) }.getOrNull()
            }
            if (objectFiles.any { isActiveFile(it) }) continue

            val deleteCandidateRows: suspend (MailCacheDatabase) -> Unit = { txDb ->
                txDb.cacheObjectDao().deleteByMailId(candidate.id)
                txDb.bodyManifestDao().deleteByMailId(candidate.id)
                txDb.attachmentDao().deleteByMailId(candidate.id)
                txDb.mailSourceDao().deleteForMail(candidate.id)
                txDb.mailDao().deleteById(candidate.id)
            }

            // Prefer deleting DB rows FIRST under a reserved WAL transaction so we never leave
            // dangling READY rows pointing to deleted files. Only delete object files first when
            // needed to reclaim space so the DB delete transaction can fit under ceiling.
            var dbDeleted = databaseWriter.executeAlreadyLockedDeleteTransaction(
                database = db,
                tryReserveForDelete = tryReserveDeleteTx,
                block = deleteCandidateRows,
            )

            if (dbDeleted) {
                evictedAny = true
                var candidateFileFailed = false
                withContext(Dispatchers.IO) {
                    for (file in objectFiles) {
                        if (!deleteFileSafely(file)) {
                            candidateFileFailed = true
                        }
                    }
                }
                if (candidateFileFailed) {
                    deletionFailed = true
                }
                reconcile()
            } else if (objectFiles.isNotEmpty()) {
                var deletedAnyFile = false
                var candidateFileFailed = false
                withContext(Dispatchers.IO) {
                    for (file in objectFiles) {
                        if (!deleteFileSafely(file)) {
                            candidateFileFailed = true
                        } else {
                            deletedAnyFile = true
                        }
                    }
                }
                if (candidateFileFailed) {
                    deletionFailed = true
                }
                if (deletedAnyFile) {
                    evictedAny = true
                    reconcile()
                    dbDeleted = databaseWriter.executeAlreadyLockedDeleteTransaction(
                        database = db,
                        tryReserveForDelete = tryReserveDeleteTx,
                        block = deleteCandidateRows,
                    )
                    if (!dbDeleted) {
                        // File deletion succeeded but DB row removal still failed; surface failure clearly.
                        deletionFailed = true
                    }
                    reconcile()
                }
            }
        }

        return EvictionRunResult(evictedAny = evictedAny, deletionFailed = deletionFailed)
    }

    private suspend fun reclaimAbandonedTempFiles(): Boolean = withContext(Dispatchers.IO) {
        var deletedAny = false
        for (dir in listOf(cacheFiles.stagingDir, cacheFiles.tempDir, cacheFiles.shareDir)) {
            if (!cacheFiles.exists(dir)) continue
            if (cacheFiles.isSymlink(dir)) {
                if (dir.delete()) deletedAny = true
                continue
            }
            if (!dir.isDirectory) continue
            val children = dir.listFiles() ?: continue
            for (child in children) {
                if (isActiveFile(child)) continue
                if (deleteRecursivelySafely(child)) {
                    deletedAny = true
                }
            }
        }
        deletedAny
    }

    private suspend fun deleteUnpinnedTemporaryDirs(): Boolean = withContext(Dispatchers.IO) {
        var allOk = true
        for (dir in listOf(cacheFiles.stagingDir, cacheFiles.tempDir, cacheFiles.shareDir)) {
            if (!cacheFiles.exists(dir)) continue
            if (cacheFiles.isSymlink(dir)) {
                if (!dir.delete() && cacheFiles.exists(dir)) allOk = false
                continue
            }
            if (!dir.isDirectory) {
                if (!deleteRecursivelySafely(dir)) allOk = false
                continue
            }
            val children = dir.listFiles()
            if (children == null) {
                allOk = false
                continue
            }
            for (child in children) {
                if (!deleteRecursivelySafely(child)) {
                    allOk = false
                }
            }
        }
        allOk
    }

    private suspend fun deleteFilesInDirectory(directory: File, keepNames: Set<String>): Boolean =
        withContext(Dispatchers.IO) {
            if (!cacheFiles.exists(directory)) return@withContext true
            if (cacheFiles.isSymlink(directory)) {
                return@withContext directory.delete() || !cacheFiles.exists(directory)
            }
            if (!directory.isDirectory) return@withContext false
            val entries = directory.listFiles() ?: return@withContext false
            var allOk = true
            for (entry in entries) {
                if (entry.name in keepNames && !cacheFiles.isSymlink(entry) && !entry.isDirectory) {
                    continue
                }
                if (!deleteRecursivelySafely(entry)) {
                    allOk = false
                }
            }
            allOk
        }

    internal fun deleteManagedRootContents(): Boolean {
        val root = cacheFiles.rootDir
        if (!cacheFiles.exists(root)) return true
        if (cacheFiles.isSymlink(root) || !root.isDirectory) {
            throw AppFailureException(AppFailure.Storage)
        }
        val children = root.listFiles() ?: throw AppFailureException(AppFailure.Storage)
        var allOk = true
        for (child in children) {
            if (!deleteRecursivelySafely(child)) {
                allOk = false
            }
        }
        return allOk
    }

    private fun deleteFileSafely(file: File): Boolean {
        if (!cacheFiles.exists(file)) return true
        if (cacheFiles.isSymlink(file)) {
            return file.delete() || !cacheFiles.exists(file)
        }
        return file.delete() || !cacheFiles.exists(file)
    }

    private fun deleteRecursivelySafely(target: File): Boolean {
        if (!cacheFiles.exists(target)) return true
        if (cacheFiles.isSymlink(target)) {
            return target.delete() || !cacheFiles.exists(target)
        }
        var ok = true
        if (target.isDirectory) {
            val children = target.listFiles() ?: return false
            for (child in children) {
                if (!deleteRecursivelySafely(child)) {
                    ok = false
                }
            }
        }
        if (!target.delete() && cacheFiles.exists(target)) {
            ok = false
        }
        return ok
    }

    private suspend fun reserveRecoveryInternal(ticket: CacheTicket, bytes: Long): ManagedReservation {
        return budgetMutex.withLock {
            val policy = loadPolicy()
            if (ticket.generation != policy.cacheGeneration) {
                throw StaleCacheGenerationException()
            }
            ensureBudgetSyncedLocked(policy.limitBytes)
            withContext(Dispatchers.IO) { cacheFiles.allocationBlockSize() }
            synchronized(stateLock) {
                budget.updateLimit(policy.limitBytes)
                if (!budget.tryReserve(bytes, FetchPriority.FOREGROUND)) {
                    throw AppFailureException(AppFailure.Limit)
                }
                ManagedReservation(ticket = ticket, initialReservedBytes = bytes, trackWriter = false)
            }
        }
    }

    private suspend fun reserveOpenInternal(bytes: Long): ManagedReservation {
        return budgetMutex.withLock {
            val policy = loadPolicy()
            ensureBudgetSyncedLocked(policy.limitBytes)
            withContext(Dispatchers.IO) {
                cacheFiles.allocationBlockSize()
            }
            val syntheticStamp = sessionRuntime.current.value?.takeIf { it.identity == identity }
                ?: SessionStamp(identity, 0L)
            val openTicket = CacheTicket(
                stamp = syntheticStamp,
                generation = policy.cacheGeneration,
                priority = FetchPriority.FOREGROUND,
            )
            synchronized(stateLock) {
                budget.updateLimit(policy.limitBytes)
                if (!budget.tryReserve(bytes, FetchPriority.FOREGROUND)) {
                    throw AppFailureException(AppFailure.Limit)
                }
                ManagedReservation(ticket = openTicket, initialReservedBytes = bytes, trackWriter = false)
            }
        }
    }

    private suspend fun ensureBudgetSyncedLocked(limitBytes: Long) {
        val shouldScan = synchronized(stateLock) { !budgetInitialized || needsRescan }
        if (shouldScan) {
            reconcileLocked(limitBytes)
        }
    }

    /**
     * Scans physical disk usage under [budgetMutex] and retries if any in-flight reservation
     * converted or released while the scan was running, eliminating stale-scan under-counting.
     * Terminates in bounded steps because [budgetMutex] prevents new reservations during the scan.
     */
    private suspend fun reconcileLocked(limitBytes: Long): CacheUsage {
        while (true) {
            val epochBeforeScan = synchronized(stateLock) { mutationEpoch }
            val scan = scanDiskOrFailClosed()
            val committed = synchronized(stateLock) {
                if (mutationEpoch != epochBeforeScan) {
                    null
                } else {
                    budget.updateLimit(limitBytes)
                    budget.reconcile(scan.totalBytes)
                    scanEpoch = Math.incrementExact(scanEpoch)
                    budgetInitialized = true
                    needsRescan = false
                    CacheUsage(
                        database = scan.databaseBytes,
                        content = scan.contentBytes,
                        temporary = scan.temporaryBytes,
                        reserved = budget.reservedBytes,
                        limit = limitBytes,
                    )
                }
            }
            if (committed != null) return committed
        }
    }

    private suspend fun scanDiskOrFailClosed(): CacheDiskScan = try {
        withContext(Dispatchers.IO) { cacheFiles.scan() }
    } catch (failure: AppFailureException) {
        synchronized(stateLock) { needsRescan = true }
        throw failure
    } catch (_: Exception) {
        synchronized(stateLock) { needsRescan = true }
        throw AppFailureException(AppFailure.Storage)
    }

    private suspend fun bumpPersistentGeneration(): Long = withContext(Dispatchers.IO) {
        userStateDatabase.withTransaction {
            val dao = userStateDatabase.cachePolicyDao()
            val existing = dao.get() ?: CachePolicyEntity().also { dao.insertIfAbsent(it) }
            val next = Math.incrementExact(existing.cacheGeneration)
            dao.upsert(existing.copy(cacheGeneration = next))
            next
        }
    }

    private suspend fun loadPolicy(): CachePolicyEntity = withContext(Dispatchers.IO) {
        val dao = userStateDatabase.cachePolicyDao()
        dao.get() ?: run {
            dao.insertIfAbsent(CachePolicyEntity())
            dao.get() ?: throw AppFailureException(AppFailure.Storage)
        }
    }

    private fun requireMatchingSession(stamp: SessionStamp) {
        if (stamp.identity != identity) {
            throw StaleSessionException()
        }
        sessionRuntime.requireCurrent(stamp)
    }

    private suspend fun awaitMaintenanceGate() {
        while (true) {
            val gate = synchronized(stateLock) { barrierGate } ?: return
            gate.await()
        }
    }

    private suspend fun awaitWritersDrained() {
        val drained = synchronized(stateLock) {
            if (activeWriters == 0) {
                null
            } else {
                writersDrained ?: CompletableDeferred<Unit>().also { writersDrained = it }
            }
        }
        drained?.await()
    }

    private suspend fun <T> withActiveWriter(block: suspend () -> T): T {
        registerActiveWriter()
        return try {
            block()
        } finally {
            unregisterActiveWriter()
        }
    }

    private fun registerActiveWriter() {
        synchronized(stateLock) {
            if (maintenanceBlocked) {
                throw StaleCacheGenerationException()
            }
            activeWriters = Math.incrementExact(activeWriters)
        }
    }

    private fun unregisterActiveWriter() {
        val toComplete = synchronized(stateLock) {
            if (activeWriters > 0) {
                activeWriters--
            }
            if (activeWriters == 0) {
                val waiter = writersDrained
                writersDrained = null
                waiter
            } else {
                null
            }
        }
        toComplete?.complete(Unit)
    }

    private fun registerActiveFile(normalizedKey: String) {
        synchronized(stateLock) {
            activeManagedFiles += normalizedKey
        }
    }

    private fun unregisterActiveFile(normalizedKey: String) {
        synchronized(stateLock) {
            activeManagedFiles -= normalizedKey
        }
    }

    private fun isActiveFile(file: File): Boolean = synchronized(stateLock) {
        normalizeFileKey(file) in activeManagedFiles
    }

    private fun normalizeFileKey(file: File): String = try {
        file.canonicalFile.path
    } catch (_: Exception) {
        file.absoluteFile.normalize().path
    }

    private fun readUpTo(source: InputStream, buffer: ByteArray): Int {
        var offset = 0
        while (offset < buffer.size) {
            val count = source.read(buffer, offset, buffer.size - offset)
            if (count == -1) break
            offset += count
        }
        return offset
    }

    override fun toString(): String = "DefaultCacheManager(redacted)"

    private inner class ManagedReservation(
        override val ticket: CacheTicket,
        initialReservedBytes: Long,
        private val trackWriter: Boolean,
    ) : Reservation {
        override val reservedBytes: Long = initialReservedBytes
        private var remaining: Long = initialReservedBytes
        private var closed: Boolean = false

        init {
            if (trackWriter) {
                // Caller already holds stateLock when constructing ManagedReservation.
                activeWriters = Math.incrementExact(activeWriters)
            }
        }

        override val remainingBytes: Long
            get() = synchronized(stateLock) { remaining }

        fun consumeAllLocked(actualGrowth: Long): CompletableDeferred<Unit>? {
            if (closed) return null
            closed = true
            val toConsume = remaining
            remaining = 0L
            budget.consume(reservedConsumed = toConsume, actualGrowth = actualGrowth)
            if (toConsume > 0L || actualGrowth > 0L) {
                mutationEpoch = Math.incrementExact(mutationEpoch)
            }
            return releaseWriterLocked()
        }

        override fun close() {
            val toComplete = synchronized(stateLock) {
                if (closed) return
                closed = true
                val toRelease = remaining
                remaining = 0L
                if (toRelease > 0L) {
                    budget.release(toRelease)
                    mutationEpoch = Math.incrementExact(mutationEpoch)
                }
                releaseWriterLocked()
            }
            toComplete?.complete(Unit)
        }

        private fun releaseWriterLocked(): CompletableDeferred<Unit>? {
            if (!trackWriter) return null
            if (activeWriters > 0) {
                activeWriters--
            }
            return if (activeWriters == 0) {
                val waiter = writersDrained
                writersDrained = null
                waiter
            } else {
                null
            }
        }
    }

    private inner class ManagedCachePin(
        override val key: MailKey,
    ) : CachePin {
        private var closed = false

        override fun close() {
            synchronized(stateLock) {
                if (closed) return
                closed = true
                val count = activePins[key] ?: return
                if (count <= 1) {
                    activePins.remove(key)
                } else {
                    activePins[key] = count - 1
                }
            }
        }
    }

    internal inner class BudgetedFileWriter internal constructor(
        private val ticket: CacheTicket,
        val targetFile: File,
        private val normalizedTargetKey: String,
        private val outputStream: FileOutputStream,
        private val blockSize: Long,
        private val baseReservation: Reservation,
        initialAccountedBytes: Long,
        initialPhysicalBytes: Long,
    ) : Closeable {
        private var accountedLogicalBytes: Long = initialAccountedBytes
        private var currentPhysicalBytes: Long = initialPhysicalBytes
        private var finished = false
        private var closed = false
        private var writerReleased = false

        suspend fun writeChunk(
            data: ByteArray,
            offset: Int = 0,
            length: Int = data.size,
            extraOverheadBytes: Long = 0L,
        ) {
            require(length >= 0) { "Chunk length must be non-negative" }
            require(extraOverheadBytes >= 0L) { "extraOverheadBytes must be non-negative" }
            check(!closed && !finished) { "File writer is already closed" }
            validateTicket(ticket)
            if (length == 0 && extraOverheadBytes == 0L) return

            val chunkLogical = try {
                Math.addExact(length.toLong(), extraOverheadBytes)
            } catch (_: ArithmeticException) {
                throw AppFailureException(AppFailure.Limit)
            }
            val projectedLogicalEnd = try {
                Math.addExact(accountedLogicalBytes, chunkLogical)
            } catch (_: ArithmeticException) {
                throw AppFailureException(AppFailure.Limit)
            }
            val projectedPhysicalEnd = try {
                roundUpToBlock(projectedLogicalEnd, blockSize)
            } catch (_: ArithmeticException) {
                throw AppFailureException(AppFailure.Limit)
            }
            val neededGrowth = maxOf(0L, projectedPhysicalEnd - currentPhysicalBytes)
            val stepReservation = if (neededGrowth > 0L) {
                reserveInternal(
                    ticket = ticket,
                    bytes = neededGrowth,
                    roundToBlock = false,
                    allowEviction = true,
                    alreadyHoldingDbWriteLock = false,
                    activeDb = null,
                )
            } else {
                null
            }

            val scanEpochBeforeWrite = synchronized(stateLock) { scanEpoch }
            try {
                val newPhysical = withContext(Dispatchers.IO) {
                    if (length > 0) {
                        outputStream.write(data, offset, length)
                        outputStream.flush()
                    }
                    cacheFiles.measureFileOrZeroIfMissing(targetFile)
                }
                val actualDelta = maxOf(0L, newPhysical - currentPhysicalBytes)
                currentPhysicalBytes = newPhysical
                accountedLogicalBytes = projectedLogicalEnd
                var drainedToComplete: CompletableDeferred<Unit>? = null
                val scanInterleaved = synchronized(stateLock) {
                    val interleaved = scanEpoch != scanEpochBeforeWrite
                    if (stepReservation != null) {
                        drainedToComplete = stepReservation.consumeAllLocked(actualDelta)
                    } else if (actualDelta > 0L) {
                        budget.consume(reservedConsumed = 0L, actualGrowth = actualDelta)
                        mutationEpoch = Math.incrementExact(mutationEpoch)
                    }
                    if (interleaved) {
                        needsRescan = true
                    }
                    interleaved
                }
                drainedToComplete?.complete(Unit)
                if (scanInterleaved) {
                    reconcile()
                }
            } catch (error: Throwable) {
                stepReservation?.close()
                throw error
            }
        }

        suspend fun finishAndSync(releaseBaseReservation: Boolean = true): Long {
            check(!closed) { "File writer is already closed" }
            if (finished) return currentPhysicalBytes
            validateTicket(ticket)
            withContext(Dispatchers.IO) {
                outputStream.flush()
                outputStream.fd.sync()
                outputStream.close()
                currentPhysicalBytes = cacheFiles.measureFileOrZeroIfMissing(targetFile)
            }
            finished = true
            closed = true
            if (releaseBaseReservation) {
                releaseBaseReservation()
                reconcile()
            }
            return currentPhysicalBytes
        }

        fun releaseBaseReservation() {
            baseReservation.close()
            releaseWriterTracking()
        }

        suspend fun abort() {
            if (closed && finished) {
                releaseBaseReservation()
                return
            }
            closed = true
            withContext(Dispatchers.IO) {
                runCatching { outputStream.close() }
                if (!finished) {
                    runCatching { if (targetFile.exists()) targetFile.delete() }
                }
            }
            releaseBaseReservation()
            runCatching { reconcile() }
        }

        override fun close() {
            if (closed) {
                releaseBaseReservation()
                return
            }
            closed = true
            runCatching { outputStream.close() }
            if (!finished) {
                runCatching { if (targetFile.exists()) targetFile.delete() }
            }
            releaseBaseReservation()
        }

        private fun releaseWriterTracking() {
            val shouldRelease = synchronized(stateLock) {
                if (writerReleased) {
                    false
                } else {
                    writerReleased = true
                    true
                }
            }
            if (shouldRelease) {
                unregisterActiveFile(normalizedTargetKey)
                unregisterActiveWriter()
            }
        }
    }

    private companion object {
        const val METADATA_ROW_ESTIMATE_BYTES = 1_024L
    }
}
