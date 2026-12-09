package moe.flinty.oamail.cache

import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteFullException
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.FetchPriority
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.LimitCause

data class DatabaseReservationEstimate(
    val maxPages: Long,
    val mainGrowthBytes: Long,
    val walGrowthBytes: Long,
    val shmGrowthBytes: Long,
    val slackBytes: Long,
    val totalBytes: Long,
)

private data class WalCheckpointResult(
    val busy: Long,
    val logFrames: Long,
    val checkpointedFrames: Long,
)

private data class OpenPreCheck(
    val existsNow: Boolean,
    val blockSize: Long,
    val currentMainBytes: Long,
    val currentShmBytes: Long,
    val currentWalBytes: Long,
    val openReserveBytes: Long,
)

class BudgetedDatabaseWriter internal constructor(
    private val identity: IdentityKey,
    private val cacheFiles: CacheFiles,
    private val validateTicket: suspend (CacheTicket) -> Unit,
    private val reserveForTicket: suspend (CacheTicket, Long) -> Reservation,
    private val reserveForOpen: suspend (Long) -> Reservation,
    private val reconcileAfterDbOp: suspend () -> CacheUsage,
) {
    private val writeMutex = Mutex()

    val openAdmission: CacheDatabaseOpenAdmission = createOpenAdmission(
        validateBeforeOpen = {},
        reserveOpen = reserveForOpen,
    )

    fun createOpenAdmission(
        validateBeforeOpen: suspend () -> Unit,
        reserveOpen: suspend (Long) -> Reservation,
    ): CacheDatabaseOpenAdmission = object : CacheDatabaseOpenAdmission {
        override suspend fun <T> withOpenBudget(
            identity: IdentityKey,
            file: File,
            existsBeforeOpen: Boolean,
            open: () -> T,
        ): T {
            require(identity == this@BudgetedDatabaseWriter.identity) {
                "Database open admission identity mismatch"
            }
            require(cacheFiles.isInsideRoot(file)) {
                "Mail cache database file must stay inside managed cache root"
            }
            return writeMutex.withLock {
                validateBeforeOpen()
                val preCheck = withContext(Dispatchers.IO) {
                    val exists = cacheFiles.exists(file)
                    val blockSize = cacheFiles.allocationBlockSize()
                    val currentMainBytes = if (exists) {
                        cacheFiles.measureFileOrZeroIfMissing(cacheFiles.databaseFile, blockSize)
                    } else {
                        0L
                    }
                    val currentShmBytes = cacheFiles.measureFileOrZeroIfMissing(cacheFiles.shmFile, blockSize)
                    val currentWalBytes = if (exists) {
                        cacheFiles.measureFileOrZeroIfMissing(cacheFiles.walFile, blockSize)
                    } else {
                        0L
                    }
                    val reserveBytes = try {
                        estimateOpenReservationBytes(
                            existsBeforeOpen = exists,
                            currentShmPhysicalBytes = currentShmBytes,
                            blockSize = blockSize,
                            currentWalPhysicalBytes = currentWalBytes,
                        )
                    } catch (_: ArithmeticException) {
                        throw AppFailureException(AppFailure.Limit, LimitCause.CACHE_BUDGET)
                    }
                    OpenPreCheck(
                        existsNow = exists,
                        blockSize = blockSize,
                        currentMainBytes = currentMainBytes,
                        currentShmBytes = currentShmBytes,
                        currentWalBytes = currentWalBytes,
                        openReserveBytes = reserveBytes,
                    )
                }
                val reservation = reserveOpen(preCheck.openReserveBytes)
                var openedDb: MailCacheDatabase? = null
                var openFailed = false
                try {
                    val result = withContext(Dispatchers.IO) { open() }
                    if (result is MailCacheDatabase) {
                        openedDb = result
                        withContext(Dispatchers.IO) {
                            val sqlDb = result.openHelper.writableDatabase
                            enforceCacheSpillOff(sqlDb)
                            if (!preCheck.existsNow || preCheck.currentWalBytes > 0L) {
                                walCheckpointTruncate(sqlDb)
                            }
                        }
                    }
                    result
                } catch (error: Throwable) {
                    openFailed = true
                    if (!preCheck.existsNow) {
                        cleanupNewDatabaseFiles(file)
                    }
                    if (isSqliteFull(error)) {
                        throw AppFailureException(AppFailure.Limit, LimitCause.CACHE_BUDGET)
                    }
                    throw error
                } finally {
                    withContext(NonCancellable) {
                        reservation.close()
                        val dbToUpdate = openedDb
                        val cleanUnchangedReopen = !openFailed &&
                            preCheck.existsNow &&
                            preCheck.currentWalBytes == 0L &&
                            withContext(Dispatchers.IO) {
                                val afterMain = cacheFiles.measureFileOrZeroIfMissing(cacheFiles.databaseFile, preCheck.blockSize)
                                val afterWal = cacheFiles.measureFileOrZeroIfMissing(cacheFiles.walFile, preCheck.blockSize)
                                val afterShm = cacheFiles.measureFileOrZeroIfMissing(cacheFiles.shmFile, preCheck.blockSize)
                                afterMain == preCheck.currentMainBytes &&
                                    afterWal == 0L &&
                                    afterShm == preCheck.currentShmBytes
                            }
                        if (cleanUnchangedReopen) {
                            if (dbToUpdate != null) {
                                withContext(Dispatchers.IO) {
                                    val sqlDb = dbToUpdate.openHelper.writableDatabase
                                    val pageCount = queryLongPragma(sqlDb, "PRAGMA page_count")
                                    if (pageCount > 0L) {
                                        queryLongPragma(
                                            sqlDb,
                                            "PRAGMA max_page_count = ${minOf(pageCount, SQLITE_MAX_PAGE_COUNT)}",
                                        )
                                    }
                                }
                            }
                        } else {
                            val usageAfter = if (openFailed) {
                                runCatching { reconcileAfterDbOp() }.getOrNull()
                            } else {
                                reconcileAfterDbOp()
                            }
                            if (dbToUpdate != null && usageAfter != null) {
                                withContext(Dispatchers.IO) {
                                    updatePostCommitMaxPageCount(dbToUpdate.openHelper.writableDatabase, usageAfter)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    internal suspend fun <T> withWriteLock(block: suspend () -> T): T = writeMutex.withLock { block() }

    internal suspend fun updateMaxPageCountForUsage(
        database: MailCacheDatabase,
        usage: CacheUsage,
    ) {
        writeMutex.withLock {
            withContext(Dispatchers.IO) {
                updatePostCommitMaxPageCount(database.openHelper.writableDatabase, usage)
            }
        }
    }

    internal suspend fun executeAlreadyLockedDeleteTransaction(
        database: MailCacheDatabase,
        tryReserveForDelete: suspend (Long) -> Reservation?,
        block: suspend (MailCacheDatabase) -> Unit,
    ): Boolean {
        val sqlDb = database.openHelper.writableDatabase
        val estimate = withContext(Dispatchers.IO) {
            val preCheckpoint = walCheckpointTruncate(sqlDb)
            val pageCount = queryLongPragma(sqlDb, "PRAGMA page_count")
            val pageSize = queryLongPragma(sqlDb, "PRAGMA page_size")
            if (pageCount < 0L || pageSize <= 0L) {
                throw AppFailureException(AppFailure.Storage)
            }
            val blockSize = cacheFiles.allocationBlockSize()
            val mainPhysical = cacheFiles.measureFileOrZeroIfMissing(cacheFiles.databaseFile, blockSize)
            val walPhysical = cacheFiles.measureFileOrZeroIfMissing(cacheFiles.walFile, blockSize)
            val shmPhysical = cacheFiles.measureFileOrZeroIfMissing(cacheFiles.shmFile, blockSize)
            val uncheckpointedFrames = if (preCheckpoint.busy != 0L && preCheckpoint.logFrames > 0L) {
                preCheckpoint.logFrames
            } else {
                0L
            }
            calculateTransactionReservation(
                currentPageCount = pageCount,
                pageSize = pageSize,
                growthPages = 0,
                blockSize = blockSize,
                currentMainPhysicalBytes = mainPhysical,
                currentWalPhysicalBytes = walPhysical,
                currentShmPhysicalBytes = shmPhysical,
                existingWalFrames = uncheckpointedFrames,
            )
        }

        val reservation = tryReserveForDelete(estimate.totalBytes) ?: return false
        var blockError: Throwable? = null
        try {
            withContext(Dispatchers.IO) {
                enforceCacheSpillOff(sqlDb)
                enforceMaxPageCount(sqlDb, estimate.maxPages)
            }
            database.withTransaction {
                val txDb = database.openHelper.writableDatabase
                verifyTransactionPragmas(txDb, estimate.maxPages)
                try {
                    block(database)
                } catch (error: Throwable) {
                    blockError = error
                    throw error
                }
            }
            return true
        } catch (error: Throwable) {
            val primaryError = blockError
            if ((primaryError != null && isSqliteFull(primaryError)) || isSqliteFull(error)) {
                return false
            }
            if (primaryError != null) throw primaryError
            throw error
        } finally {
            withContext(NonCancellable) {
                withContext(Dispatchers.IO) {
                    runCatching { walCheckpointTruncate(sqlDb) }
                }
                reservation.close()
                val usageAfter = runCatching { reconcileAfterDbOp() }.getOrNull()
                if (usageAfter != null) {
                    withContext(Dispatchers.IO) {
                        runCatching { updatePostCommitMaxPageCount(sqlDb, usageAfter) }
                    }
                }
            }
        }
    }

    suspend fun <T> write(
        database: MailCacheDatabase,
        ticket: CacheTicket,
        growthPages: Int,
        validateTicketOverride: (suspend (CacheTicket) -> Unit)? = null,
        reserveForTicketOverride: (suspend (CacheTicket, Long) -> Reservation)? = null,
        onQuotaInsufficient: (suspend (MailCacheDatabase, FetchPriority, Long) -> Boolean)? = null,
        block: suspend (MailCacheDatabase) -> T,
    ): T {
        require(growthPages >= 0) { "growthPages must be non-negative" }
        val validator = validateTicketOverride ?: validateTicket
        val reserver = reserveForTicketOverride ?: reserveForTicket
        return writeMutex.withLock {
            validator(ticket)
            val sqlDb = database.openHelper.writableDatabase
            fun computeEstimate(): DatabaseReservationEstimate {
                val preCheckpoint = walCheckpointTruncate(sqlDb)
                val pageCount = queryLongPragma(sqlDb, "PRAGMA page_count")
                val pageSize = queryLongPragma(sqlDb, "PRAGMA page_size")
                if (pageCount < 0L || pageSize <= 0L) {
                    throw AppFailureException(AppFailure.Storage)
                }
                val blockSize = cacheFiles.allocationBlockSize()
                val mainPhysical = cacheFiles.measureFileOrZeroIfMissing(cacheFiles.databaseFile, blockSize)
                val walPhysical = cacheFiles.measureFileOrZeroIfMissing(cacheFiles.walFile, blockSize)
                val shmPhysical = cacheFiles.measureFileOrZeroIfMissing(cacheFiles.shmFile, blockSize)
                val uncheckpointedFrames = if (preCheckpoint.busy != 0L && preCheckpoint.logFrames > 0L) {
                    preCheckpoint.logFrames
                } else {
                    0L
                }
                return try {
                    calculateTransactionReservation(
                        currentPageCount = pageCount,
                        pageSize = pageSize,
                        growthPages = growthPages,
                        blockSize = blockSize,
                        currentMainPhysicalBytes = mainPhysical,
                        currentWalPhysicalBytes = walPhysical,
                        currentShmPhysicalBytes = shmPhysical,
                        existingWalFrames = uncheckpointedFrames,
                    )
                } catch (_: ArithmeticException) {
                    throw AppFailureException(AppFailure.Limit, LimitCause.CACHE_BUDGET)
                }
            }

            var estimate = withContext(Dispatchers.IO) { computeEstimate() }
            val reservation = try {
                reserver(ticket, estimate.totalBytes)
            } catch (failure: AppFailureException) {
                if (failure.failure == AppFailure.Limit && onQuotaInsufficient != null) {
                    val reclaimed = onQuotaInsufficient(database, ticket.priority, estimate.totalBytes)
                    if (!reclaimed) throw failure
                    validator(ticket)
                    estimate = withContext(Dispatchers.IO) { computeEstimate() }
                    reserver(ticket, estimate.totalBytes)
                } else {
                    throw failure
                }
            }
            var blockError: Throwable? = null
            var writeFailed = false
            try {
                withContext(Dispatchers.IO) {
                    enforceCacheSpillOff(sqlDb)
                    enforceMaxPageCount(sqlDb, estimate.maxPages)
                }
                database.withTransaction {
                    val txDb = database.openHelper.writableDatabase
                    verifyTransactionPragmas(txDb, estimate.maxPages)
                    try {
                        block(database)
                    } catch (error: Throwable) {
                        blockError = error
                        throw error
                    }
                }
            } catch (error: Throwable) {
                writeFailed = true
                val primaryError = blockError
                if (primaryError != null && isSqliteFull(primaryError)) {
                    // SQLite auto-rolls back active transactions on SQLITE_FULL, so Room's
                    // endTransaction() may throw "cannot rollback - no transaction is active"
                    // while unwinding; preserve the real budget-exhaustion rejection.
                    throw AppFailureException(AppFailure.Limit, LimitCause.CACHE_BUDGET)
                }
                if (isSqliteFull(error)) {
                    throw AppFailureException(AppFailure.Limit, LimitCause.CACHE_BUDGET)
                }
                if (primaryError != null) {
                    throw primaryError
                }
                throw error
            } finally {
                withContext(NonCancellable) {
                    withContext(Dispatchers.IO) {
                        runCatching { walCheckpointTruncate(sqlDb) }
                    }
                    reservation.close()
                    val usageAfter = if (writeFailed) {
                        runCatching { reconcileAfterDbOp() }.getOrNull()
                    } else {
                        reconcileAfterDbOp()
                    }
                    if (usageAfter != null) {
                        withContext(Dispatchers.IO) {
                            runCatching { updatePostCommitMaxPageCount(sqlDb, usageAfter) }
                        }
                    }
                }
            }
        }
    }

    suspend fun <R> writeBoundedBatches(
        database: MailCacheDatabase,
        ticket: CacheTicket,
        items: List<R>,
        growthPagesPerBatch: Int,
        maxRowsPerBatch: Int = MAX_METADATA_BATCH_ROWS,
        validateItem: (R) -> Unit = {},
        writeBatch: suspend (MailCacheDatabase, List<R>) -> Unit,
    ) {
        require(maxRowsPerBatch in 1..MAX_METADATA_BATCH_ROWS) {
            "maxRowsPerBatch must be in 1..$MAX_METADATA_BATCH_ROWS"
        }
        require(growthPagesPerBatch >= 0) { "growthPagesPerBatch must be non-negative" }
        items.forEach(validateItem)
        if (items.isEmpty()) return
        for (chunk in items.chunked(maxRowsPerBatch)) {
            write(database, ticket, growthPagesPerBatch) { db ->
                writeBatch(db, chunk)
            }
        }
    }

    private fun enforceCacheSpillOff(sqlDb: SupportSQLiteDatabase) {
        sqlDb.execSQL("PRAGMA cache_spill = OFF")
        val verified = queryLongPragma(sqlDb, "PRAGMA cache_spill")
        if (verified != 0L) {
            throw AppFailureException(AppFailure.Storage)
        }
    }

    private fun enforceMaxPageCount(sqlDb: SupportSQLiteDatabase, targetMaxPages: Long) {
        val applied = queryLongPragma(sqlDb, "PRAGMA max_page_count = $targetMaxPages")
        if (applied != targetMaxPages) {
            throw AppFailureException(AppFailure.Storage)
        }
    }

    private fun verifyTransactionPragmas(sqlDb: SupportSQLiteDatabase, targetMaxPages: Long) {
        if (queryLongPragma(sqlDb, "PRAGMA cache_spill") != 0L) {
            enforceCacheSpillOff(sqlDb)
        }
        if (queryLongPragma(sqlDb, "PRAGMA max_page_count") != targetMaxPages) {
            enforceMaxPageCount(sqlDb, targetMaxPages)
        }
    }

    private fun updatePostCommitMaxPageCount(sqlDb: SupportSQLiteDatabase, usageAfter: CacheUsage) {
        val pageCount = queryLongPragma(sqlDb, "PRAGMA page_count")
        val pageSize = queryLongPragma(sqlDb, "PRAGMA page_size")
        if (pageCount < 0L || pageSize <= 0L) return
        val blockSize = cacheFiles.allocationBlockSize()
        val committed = try {
            Math.addExact(usageAfter.usedBytes, usageAfter.reserved)
        } catch (_: ArithmeticException) {
            Long.MAX_VALUE
        }
        val remaining = if (committed >= usageAfter.limit) 0L else usageAfter.limit - committed
        val postCommitMaxPages = maxPagesForRemainingBudget(
            currentPageCount = pageCount,
            pageSize = pageSize,
            remainingBudgetBytes = remaining,
            blockSize = blockSize,
        )
        queryLongPragma(sqlDb, "PRAGMA max_page_count = $postCommitMaxPages")
    }

    private fun walCheckpointTruncate(sqlDb: SupportSQLiteDatabase): WalCheckpointResult {
        sqlDb.query("PRAGMA wal_checkpoint(TRUNCATE)").use { cursor ->
            if (!cursor.moveToFirst() || cursor.columnCount < 3) {
                throw AppFailureException(AppFailure.Storage)
            }
            return WalCheckpointResult(
                busy = cursor.getLong(0),
                logFrames = cursor.getLong(1),
                checkpointedFrames = cursor.getLong(2),
            )
        }
    }

    private fun queryLongPragma(sqlDb: SupportSQLiteDatabase, pragmaSql: String): Long {
        sqlDb.query(pragmaSql).use { cursor ->
            if (!cursor.moveToFirst()) {
                throw AppFailureException(AppFailure.Storage)
            }
            return cursor.getLong(0)
        }
    }

    private fun cleanupNewDatabaseFiles(file: File) {
        listOf(
            file,
            File(file.path + "-wal"),
            File(file.path + "-shm"),
            File(file.path + "-journal"),
        ).forEach { target ->
            runCatching { if (target.exists()) target.delete() }
        }
    }

    private fun isSqliteFull(error: Throwable): Boolean {
        var current: Throwable? = error
        while (current != null) {
            if (current is SQLiteFullException) return true
            if (current is SQLiteException) {
                val message = current.message
                if (message != null && (
                        message.contains("database or disk is full", ignoreCase = true) ||
                            message.contains("SQLITE_FULL", ignoreCase = true) ||
                            message.contains("code 13", ignoreCase = true)
                        )
                ) {
                    return true
                }
            }
            current = current.cause
        }
        return false
    }

    companion object {
        const val MAX_METADATA_BATCH_ROWS: Int = 50
        const val MAX_FIELD_CHARS: Int = 65_536
        const val MAX_ROW_TEXT_CHARS: Int = 131_072
        const val DEFAULT_SQLCIPHER_PAGE_SIZE: Long = 4_096L
        const val WAL_HEADER_BYTES: Long = 32L
        const val WAL_FRAME_HEADER_BYTES: Long = 24L
        const val SHM_REGION_BYTES: Long = 32L * KIB
        const val SHM_FIRST_REGION_FRAMES: Long = 4_062L
        const val SHM_EXTRA_REGION_FRAMES: Long = 4_096L
        const val SQLITE_MAX_PAGE_COUNT: Long = 1_073_741_823L
        private const val INITIAL_OPEN_CONSERVATIVE_PAGES: Long = 32L
        private const val REOPEN_CONSERVATIVE_WAL_FRAMES: Long = 8L

        fun calculateTransactionReservation(
            currentPageCount: Long,
            pageSize: Long,
            growthPages: Int,
            blockSize: Long,
            currentMainPhysicalBytes: Long,
            currentWalPhysicalBytes: Long,
            currentShmPhysicalBytes: Long,
            existingWalFrames: Long = 0L,
        ): DatabaseReservationEstimate {
            require(currentPageCount >= 0L) { "currentPageCount must be non-negative" }
            require(pageSize > 0L) { "pageSize must be positive" }
            require(growthPages >= 0) { "growthPages must be non-negative" }
            require(blockSize > 0L) { "blockSize must be positive" }
            require(currentMainPhysicalBytes >= 0L) { "currentMainPhysicalBytes must be non-negative" }
            require(currentWalPhysicalBytes >= 0L) { "currentWalPhysicalBytes must be non-negative" }
            require(currentShmPhysicalBytes >= 0L) { "currentShmPhysicalBytes must be non-negative" }
            require(existingWalFrames >= 0L) { "existingWalFrames must be non-negative" }

            val maxPages = Math.addExact(currentPageCount, growthPages.toLong())
            if (maxPages > SQLITE_MAX_PAGE_COUNT) {
                throw ArithmeticException("Target max_page_count exceeds SQLite page limit")
            }

            // Conservative main DB growth: (M - P) * S rounded up, plus any gap up to M * S.
            val rawMainGrowth = Math.multiplyExact(growthPages.toLong(), pageSize)
            val worstMainPhysical = roundUpToBlock(Math.multiplyExact(maxPages, pageSize), blockSize)
            val mainGrowthBytes = maxOf(
                roundUpToBlock(rawMainGrowth, blockSize),
                maxOf(0L, worstMainPhysical - currentMainPhysicalBytes),
            )

            // Conservative worst-case WAL: 32 + (existingWalFrames + M) * (S + 24), rounded up.
            val totalWorstWalFrames = Math.addExact(existingWalFrames, maxPages)
            val walFrameBytes = Math.addExact(pageSize, WAL_FRAME_HEADER_BYTES)
            val worstWalLogical = Math.addExact(
                WAL_HEADER_BYTES,
                Math.multiplyExact(totalWorstWalFrames, walFrameBytes),
            )
            val worstWalPhysical = roundUpToBlock(worstWalLogical, blockSize)
            val walGrowthBytes = maxOf(0L, worstWalPhysical - currentWalPhysicalBytes)

            // Conservative SHM growth: 32 KiB per WAL-index region covering totalWorstWalFrames.
            val shmRegions = if (totalWorstWalFrames <= SHM_FIRST_REGION_FRAMES) {
                1L
            } else {
                val extraFrames = totalWorstWalFrames - SHM_FIRST_REGION_FRAMES
                val extraRegions = Math.addExact(extraFrames, SHM_EXTRA_REGION_FRAMES - 1L) / SHM_EXTRA_REGION_FRAMES
                Math.addExact(1L, extraRegions)
            }
            val worstShmPhysical = roundUpToBlock(Math.multiplyExact(shmRegions, SHM_REGION_BYTES), blockSize)
            val shmGrowthBytes = maxOf(0L, worstShmPhysical - currentShmPhysicalBytes)

            // Filesystem directory/extent allocation slack for newly created or expanding files.
            var slackBlocks = 0L
            if (currentWalPhysicalBytes == 0L) slackBlocks++
            if (currentShmPhysicalBytes == 0L) slackBlocks++
            if (growthPages > 0) slackBlocks++
            val slackBytes = Math.multiplyExact(slackBlocks, blockSize)

            val totalBytes = Math.addExact(
                Math.addExact(mainGrowthBytes, walGrowthBytes),
                Math.addExact(shmGrowthBytes, slackBytes),
            )
            return DatabaseReservationEstimate(
                maxPages = maxPages,
                mainGrowthBytes = mainGrowthBytes,
                walGrowthBytes = walGrowthBytes,
                shmGrowthBytes = shmGrowthBytes,
                slackBytes = slackBytes,
                totalBytes = totalBytes,
            )
        }

        fun estimateOpenReservationBytes(
            existsBeforeOpen: Boolean,
            currentShmPhysicalBytes: Long,
            blockSize: Long,
            migrationPages: Int = 0,
            currentWalPhysicalBytes: Long = 0L,
        ): Long {
            require(currentShmPhysicalBytes >= 0L) { "currentShmPhysicalBytes must be non-negative" }
            require(blockSize > 0L) { "blockSize must be positive" }
            require(migrationPages >= 0) { "migrationPages must be non-negative" }
            require(currentWalPhysicalBytes >= 0L) { "currentWalPhysicalBytes must be non-negative" }

            val frameBytes = Math.addExact(DEFAULT_SQLCIPHER_PAGE_SIZE, WAL_FRAME_HEADER_BYTES)

            return if (!existsBeforeOpen) {
                val shmPhysical = roundUpToBlock(SHM_REGION_BYTES, blockSize)
                val shmGrowth = maxOf(0L, shmPhysical - currentShmPhysicalBytes)
                val pages = Math.addExact(INITIAL_OPEN_CONSERVATIVE_PAGES, migrationPages.toLong())
                val main = roundUpToBlock(Math.multiplyExact(pages, DEFAULT_SQLCIPHER_PAGE_SIZE), blockSize)
                val wal = roundUpToBlock(
                    Math.addExact(WAL_HEADER_BYTES, Math.multiplyExact(pages, frameBytes)),
                    blockSize,
                )
                val slack = Math.multiplyExact(4L, blockSize)
                Math.addExact(Math.addExact(main, wal), Math.addExact(shmGrowth, slack))
            } else {
                // Reopen runs wal_checkpoint(TRUNCATE), which copies existing uncheckpointed WAL
                // frames into main DB before truncating -wal; transiently both exist on disk.
                val existingWalCheckpointGrowth = roundUpToBlock(currentWalPhysicalBytes, blockSize)
                val existingWalFrameEstimate = if (currentWalPhysicalBytes > WAL_HEADER_BYTES) {
                    (currentWalPhysicalBytes - WAL_HEADER_BYTES + frameBytes - 1L) / frameBytes
                } else {
                    0L
                }
                val pages = Math.addExact(REOPEN_CONSERVATIVE_WAL_FRAMES, migrationPages.toLong())
                val totalShmFrames = Math.addExact(existingWalFrameEstimate, pages)
                val shmRegions = if (totalShmFrames <= SHM_FIRST_REGION_FRAMES) {
                    1L
                } else {
                    val extraFrames = totalShmFrames - SHM_FIRST_REGION_FRAMES
                    val extraRegions = Math.addExact(extraFrames, SHM_EXTRA_REGION_FRAMES - 1L) / SHM_EXTRA_REGION_FRAMES
                    Math.addExact(1L, extraRegions)
                }
                val shmPhysical = roundUpToBlock(Math.multiplyExact(shmRegions, SHM_REGION_BYTES), blockSize)
                val shmGrowth = maxOf(0L, shmPhysical - currentShmPhysicalBytes)

                val migrationMain = if (migrationPages > 0) {
                    roundUpToBlock(Math.multiplyExact(migrationPages.toLong(), DEFAULT_SQLCIPHER_PAGE_SIZE), blockSize)
                } else {
                    0L
                }
                val wal = roundUpToBlock(
                    Math.addExact(WAL_HEADER_BYTES, Math.multiplyExact(pages, frameBytes)),
                    blockSize,
                )
                val slack = Math.multiplyExact(2L, blockSize)
                val mainAndWal = Math.addExact(
                    Math.addExact(existingWalCheckpointGrowth, migrationMain),
                    wal,
                )
                Math.addExact(mainAndWal, Math.addExact(shmGrowth, slack))
            }
        }

        fun maxPagesForRemainingBudget(
            currentPageCount: Long,
            pageSize: Long,
            remainingBudgetBytes: Long,
            blockSize: Long,
        ): Long {
            require(currentPageCount >= 0L) { "currentPageCount must be non-negative" }
            require(pageSize > 0L) { "pageSize must be positive" }
            require(remainingBudgetBytes >= 0L) { "remainingBudgetBytes must be non-negative" }
            require(blockSize > 0L) { "blockSize must be positive" }

            val frameBytes = Math.addExact(pageSize, WAL_FRAME_HEADER_BYTES)
            val baseWal = try {
                roundUpToBlock(
                    Math.addExact(WAL_HEADER_BYTES, Math.multiplyExact(currentPageCount, frameBytes)),
                    blockSize,
                )
            } catch (_: ArithmeticException) {
                return minOf(currentPageCount, SQLITE_MAX_PAGE_COUNT)
            }
            if (remainingBudgetBytes <= baseWal) {
                return minOf(currentPageCount, SQLITE_MAX_PAGE_COUNT)
            }
            val perPageCost = Math.addExact(pageSize, frameBytes)
            val additionalPages = (remainingBudgetBytes - baseWal) / perPageCost
            val candidate = try {
                Math.addExact(currentPageCount, additionalPages)
            } catch (_: ArithmeticException) {
                SQLITE_MAX_PAGE_COUNT
            }
            return minOf(candidate, SQLITE_MAX_PAGE_COUNT)
        }

        fun validateMailEntityBounds(entity: MailEntity) {
            validateMailMetadataFields(entity)
            checkFieldBound(entity.searchText)
            checkFieldBound(entity.searchFolded)
            val totalChars = entity.id.length +
                entity.sourceId.length +
                (entity.subject?.length ?: 0) +
                (entity.senderAddress?.length ?: 0) +
                (entity.senderName?.length ?: 0) +
                entity.recipientsJson.length +
                (entity.storagePath?.length ?: 0) +
                entity.completeness.length +
                entity.searchText.length +
                entity.searchFolded.length
            if (totalChars > MAX_ROW_TEXT_CHARS) {
                throw AppFailureException(AppFailure.Limit)
            }
        }

        /**
         * Validates metadata field bounds for a READY mail row whose `searchText`/`searchFolded`
         * carries up to 4 MiB of extracted body search text.
         */
        fun validateReadyMailEntityBounds(entity: MailEntity) {
            validateMailMetadataFields(entity)
            val maxReadySearchBytes = (4L * MIB) + MAX_ROW_TEXT_CHARS
            if (entity.searchText.toByteArray(Charsets.UTF_8).size.toLong() > maxReadySearchBytes ||
                entity.searchFolded.toByteArray(Charsets.UTF_8).size.toLong() > maxReadySearchBytes
            ) {
                throw AppFailureException(AppFailure.Limit)
            }
        }

        private fun validateMailMetadataFields(entity: MailEntity) {
            checkFieldBound(entity.id)
            checkFieldBound(entity.sourceId)
            checkFieldBound(entity.subject)
            checkFieldBound(entity.senderAddress)
            checkFieldBound(entity.senderName)
            checkFieldBound(entity.recipientsJson)
            checkFieldBound(entity.storagePath)
            checkFieldBound(entity.completeness)
            val metadataChars = entity.id.length +
                entity.sourceId.length +
                (entity.subject?.length ?: 0) +
                (entity.senderAddress?.length ?: 0) +
                (entity.senderName?.length ?: 0) +
                entity.recipientsJson.length +
                (entity.storagePath?.length ?: 0) +
                entity.completeness.length
            if (metadataChars > MAX_ROW_TEXT_CHARS) {
                throw AppFailureException(AppFailure.Limit)
            }
        }

        fun validateSourceEntityBounds(entity: SourceEntity) {
            checkFieldBound(entity.id)
            checkFieldBound(entity.name)
        }

        private fun checkFieldBound(value: String?) {
            if (value != null && value.length > MAX_FIELD_CHARS) {
                throw AppFailureException(AppFailure.Limit)
            }
        }
    }
}
