package moe.flinty.oamail.cache

import android.content.Context
import android.content.ContextWrapper
import android.system.Os
import android.system.OsConstants
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import moe.flinty.oamail.connection.CredentialVault
import moe.flinty.oamail.connection.SessionRuntime
import moe.flinty.oamail.connection.StaleSessionException
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.AttachmentPresence
import moe.flinty.oamail.core.FetchPriority
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.state.CachePolicyEntity
import moe.flinty.oamail.state.UserStateDatabase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PhysicalBudgetTest {
    private lateinit var baseContext: Context
    private lateinit var context: Context
    private lateinit var root: File
    private lateinit var vault: CredentialVault
    private lateinit var factory: DatabaseFactory
    private lateinit var sessionRuntime: SessionRuntime
    private val keyAliases = mutableListOf<String>()
    private val tempRoots = mutableListOf<File>()
    private val openUserDbs = mutableListOf<UserStateDatabase>()
    private val openManagers = mutableListOf<DefaultCacheManager>()

    private val identity = IdentityKey("https://archive.example/api/v1/", "budget-user")

    @Before
    fun setUp() {
        baseContext = ApplicationProvider.getApplicationContext()
        val isolated = createIsolatedContext("physbudget")
        context = isolated.first
        root = isolated.second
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
    fun initialDatabaseOpenIsGatedByBudgetAdmissionAndRejectsTinyLimit() = runBlocking {
        val stamp = sessionRuntime.activate(identity)
        val userDb = openUserState(identity, limitBytes = 64L * KIB)
        val manager = createManager(identity, userDb)
        val ticket = manager.ticket(stamp, FetchPriority.FOREGROUND)

        val denied = expectAppFailure {
            manager.writeMetadata(ticket, growthPages = 2) { db ->
                db.sourceDao().upsertAll(listOf(SourceEntity("s1", "Inbox", 1L)))
            }
        }
        assertEquals(AppFailure.Limit, denied.failure)
        assertFalse(factory.mailCacheFile(identity).exists())
        assertEquals(0L, measureRealPhysicalTreeBytes(factory.mailCacheDir(identity)))

        // Raising limit allows gated open and keeps physical usage strictly within limit.
        val validLimit = 1L * MIB
        userDb.cachePolicyDao().upsert(CachePolicyEntity(id = 1, limitBytes = validLimit, cacheGeneration = 1L))
        val peak = samplePhysicalPeakWhile(factory.mailCacheDir(identity)) {
            manager.writeMetadata(ticket, growthPages = 4) { db ->
                db.sourceDao().upsertAll(listOf(SourceEntity("s1", "Inbox", 1L)))
            }
        }
        assertTrue("Expected peak $peak <= $validLimit", peak <= validLimit)
        val usage = manager.usage()
        assertTrue(usage.database > 0L)
        assertEquals(0L, usage.reserved)
        assertTrue(usage.usedBytes <= validLimit)
    }

    @Test
    fun sqlCipherEnforcesCacheSpillOffMaxPageCountAndWalTruncation() = runBlocking {
        val limit = 2L * MIB
        val stamp = sessionRuntime.activate(identity)
        val userDb = openUserState(identity, limitBytes = limit)
        val manager = createManager(identity, userDb)
        val ticket = manager.ticket(stamp, FetchPriority.FOREGROUND)

        var observedCacheSpill = -1L
        var observedMaxPages = -1L
        var observedPageCountBefore = -1L
        lateinit var openedDb: MailCacheDatabase

        val peakCommit = samplePhysicalPeakWhile(factory.mailCacheDir(identity)) {
            manager.writeMetadata(ticket, growthPages = 4) { db ->
                openedDb = db
                val sqlDb = db.openHelper.writableDatabase
                observedCacheSpill = queryLongPragma(sqlDb, "PRAGMA cache_spill")
                observedMaxPages = queryLongPragma(sqlDb, "PRAGMA max_page_count")
                observedPageCountBefore = queryLongPragma(sqlDb, "PRAGMA page_count")
                db.mailDao().upsert(sampleMail("seed-1", "Seed Subject"))
                val duringBytes = measureRealPhysicalTreeBytes(factory.mailCacheDir(identity))
                assertTrue("Mid-transaction disk $duringBytes exceeded limit $limit", duringBytes <= limit)
            }
        }

        assertEquals(0L, observedCacheSpill)
        assertTrue(
            "Expected max_page_count ($observedMaxPages) >= page_count ($observedPageCountBefore)",
            observedMaxPages >= observedPageCountBefore,
        )
        assertTrue("Expected peak $peakCommit <= $limit", peakCommit <= limit)

        // Post-commit WAL must be truncated to 0 bytes and max_page_count updated to match remaining budget.
        val walFile = File(factory.mailCacheFile(identity).path + "-wal")
        assertTrue(
            "Expected WAL to be absent or truncated to 0, was ${walFile.length()}",
            !walFile.exists() || walFile.length() == 0L,
        )
        val sqlDb = openedDb.openHelper.writableDatabase
        val postCommitPageCount = queryLongPragma(sqlDb, "PRAGMA page_count")
        val postCommitPageSize = queryLongPragma(sqlDb, "PRAGMA page_size")
        val postCommitMaxPages = queryLongPragma(sqlDb, "PRAGMA max_page_count")
        val usageAfterCommit = manager.usage()
        val expectedPostCommitMax = BudgetedDatabaseWriter.maxPagesForRemainingBudget(
            currentPageCount = postCommitPageCount,
            pageSize = postCommitPageSize,
            remainingBudgetBytes = maxOf(0L, usageAfterCommit.limit - usageAfterCommit.usedBytes),
            blockSize = manager.cacheFiles.allocationBlockSize(),
        )
        assertEquals(expectedPostCommitMax, postCommitMaxPages)
        assertTrue(
            "Post-commit max_page_count ($postCommitMaxPages) must be bounded below SQLite default",
            postCommitMaxPages < BudgetedDatabaseWriter.SQLITE_MAX_PAGE_COUNT,
        )

        // Attempting to exceed growthPages=1 must hit SQLITE_FULL, roll back, and reject without retrying larger M.
        val largePayload = "X".repeat(3_500)
        val fullPeak = samplePhysicalPeakWhile(factory.mailCacheDir(identity)) {
            val failure = expectAppFailure {
                manager.writeMetadata(ticket, growthPages = 1) { db ->
                    repeat(25) { i ->
                        db.mailDao().upsert(sampleMail("overflow-$i", "Overflow $i", searchText = "$largePayload-$i"))
                    }
                }
            }
            assertEquals(AppFailure.Limit, failure.failure)
        }
        assertTrue("Expected failed-write peak $fullPeak <= $limit", fullPeak <= limit)
        assertTrue("Expected WAL truncated after rollback, was ${walFile.length()}",
            !walFile.exists() || walFile.length() == 0L)
        assertEquals(0L, manager.usage().reserved)

        // Verify transaction rolled back cleanly (only seed-1 exists, none of overflow-*).
        manager.writeMetadata(ticket, growthPages = 0) { db ->
            assertEquals(1, db.mailDao().count())
            assertNotNull(db.mailDao().findById("seed-1"))
            assertNull(db.mailDao().findById("overflow-0"))
        }
    }

    @Test
    fun dbIndexGrowthAndBoundedBatchesNeverExceedPhysicalLimit() = runBlocking {
        val limit = 1L * MIB
        val stamp = sessionRuntime.activate(identity)
        val userDb = openUserState(identity, limitBytes = limit)
        val manager = createManager(identity, userDb)
        val ticket = manager.ticket(stamp, FetchPriority.FOREGROUND)

        val rows = (1..120).map { i ->
            sampleMail(
                id = "idx-mail-%04d".format(i),
                subject = "Quarterly Report #$i " + "A".repeat(400),
                sentAtMillis = 1_700_000_000_000L + i * 1_000L,
                lastAccessMillis = 1_700_100_000_000L + i * 500L,
                searchText = "search-body-$i-" + "B".repeat(600),
            )
        }

        val batchSizes = mutableListOf<Int>()
        val peak = samplePhysicalPeakWhile(factory.mailCacheDir(identity)) {
            manager.writeBoundedBatches(
                ticket = ticket,
                items = rows,
                growthPagesPerBatch = 40,
                validateItem = BudgetedDatabaseWriter::validateMailEntityBounds,
            ) { db, batch ->
                batchSizes += batch.size
                db.mailDao().upsertAll(batch)
                val midBytes = measureRealPhysicalTreeBytes(factory.mailCacheDir(identity))
                assertTrue("Mid-batch physical $midBytes exceeded $limit", midBytes <= limit)
            }
        }

        assertEquals(listOf(50, 50, 20), batchSizes)
        assertTrue("Expected peak $peak <= $limit", peak <= limit)
        assertEquals(0L, manager.usage().reserved)

        // Now shrink limit tightly and verify full-budget rejection before disk exceeds limit.
        val currentUsage = manager.usage().usedBytes
        val tightLimit = currentUsage + 32L * KIB
        userDb.cachePolicyDao().upsert(CachePolicyEntity(id = 1, limitBytes = tightLimit, cacheGeneration = 1L))
        val tightPeak = samplePhysicalPeakWhile(factory.mailCacheDir(identity)) {
            val rejected = expectAppFailure {
                manager.writeMetadata(ticket, growthPages = 30) { db ->
                    db.mailDao().upsert(sampleMail("should-not-fit", "Too tight"))
                }
            }
            assertEquals(AppFailure.Limit, rejected.failure)
        }
        assertTrue("Expected tight-limit peak $tightPeak <= $tightLimit", tightPeak <= tightLimit)
        assertEquals(0L, manager.usage().reserved)
    }

    @Test
    fun twoConcurrentWritersNeverOverspendAndNeverExceedPhysicalLimitDuringExecution() = runBlocking {
        val limit = 640L * KIB
        val stamp = sessionRuntime.activate(identity)
        val userDb = openUserState(identity, limitBytes = limit)
        val manager = createManager(identity, userDb)
        val ticket = manager.ticket(stamp, FetchPriority.FOREGROUND)

        val cacheDirSnapshotBefore = context.cacheDir.listFiles()?.map { it.name }?.toSet().orEmpty()
        val payloadSize = 400 * 1024 // 400 KiB each -> 800 KiB combined > 640 KiB limit
        val maxInlineSample = AtomicLong(0L)
        var successes = 0

        val peakFromThread = samplePhysicalPeakWhile(factory.mailCacheDir(identity)) {
            val results = listOf("writer-a", "writer-b").map { name ->
                async(Dispatchers.IO) {
                    val target = File(manager.cacheFiles.objectsDir, "$name.bin")
                    runCatching {
                        manager.writeStream(
                            ticket = ticket,
                            targetFile = target,
                            source = patternedStream(payloadSize, name.hashCode().toByte()),
                            headerOverheadBytes = 64L,
                            perChunkOverheadBytes = 20L,
                            onChunkFlushed = {
                                val now = measureRealPhysicalTreeBytes(factory.mailCacheDir(identity))
                                maxInlineSample.accumulateAndGet(now, ::maxOf)
                                assertTrue("Inline sample $now exceeded $limit", now <= limit)
                            },
                        )
                    }
                }
            }.awaitAll()

            successes = results.count { it.isSuccess }
            val failures = results.mapNotNull { it.exceptionOrNull() }
            assertTrue("Both 400 KiB writers must not succeed in 640 KiB limit (successes=$successes)", successes <= 1)
            assertTrue("Expected at least one writer to hit budget limit", failures.isNotEmpty())
            assertEquals(2 - successes, failures.size)
            failures.forEach { failure ->
                assertTrue(
                    "Expected AppFailureException(Limit), got $failure",
                    failure is AppFailureException && failure.failure == AppFailure.Limit,
                )
            }
        }

        val overallPeak = maxOf(peakFromThread, maxInlineSample.get())
        assertTrue("Overall peak $overallPeak exceeded $limit", overallPeak <= limit)
        assertEquals(0L, manager.usage().reserved)
        assertTrue("Final usage ${manager.usage().usedBytes} exceeded $limit", manager.usage().usedBytes <= limit)

        // Verify every failed writer's partial file was removed.
        val remainingFiles = manager.cacheFiles.objectsDir.listFiles()?.toList().orEmpty()
        assertEquals(successes, remainingFiles.size)

        // If mutual contention rejected both writers, verify full budget was reclaimed by succeeding cleanly now.
        if (successes == 0) {
            val recoveryTarget = File(manager.cacheFiles.objectsDir, "recovery.bin")
            val recoveryPeak = samplePhysicalPeakWhile(factory.mailCacheDir(identity)) {
                manager.writeStream(
                    ticket = ticket,
                    targetFile = recoveryTarget,
                    source = patternedStream(payloadSize, 0x22),
                    headerOverheadBytes = 64L,
                    perChunkOverheadBytes = 20L,
                )
            }
            assertTrue("Recovery peak $recoveryPeak exceeded $limit", recoveryPeak <= limit)
            assertTrue(recoveryTarget.isFile)
            assertEquals(0L, manager.usage().reserved)
        }

        // Also verify two smaller concurrent writers that together fit under limit BOTH succeed concurrently
        // without double-counting already-flushed bytes.
        manager.cacheFiles.objectsDir.listFiles()?.forEach { it.delete() }
        manager.reconcile()
        val dualFitPeak = samplePhysicalPeakWhile(factory.mailCacheDir(identity)) {
            val fitResults = listOf("fit-a", "fit-b").map { name ->
                async(Dispatchers.IO) {
                    val target = File(manager.cacheFiles.objectsDir, "$name.bin")
                    manager.writeStream(
                        ticket = ticket,
                        targetFile = target,
                        source = patternedStream(256 * 1024, name.hashCode().toByte()),
                        onChunkFlushed = {
                            val now = measureRealPhysicalTreeBytes(factory.mailCacheDir(identity))
                            assertTrue("Concurrent fit sample $now exceeded $limit", now <= limit)
                        },
                    )
                }
            }.awaitAll()
            assertEquals(listOf(256L * KIB, 256L * KIB), fitResults)
        }
        assertTrue("Dual-fit peak $dualFitPeak exceeded $limit", dualFitPeak <= limit)
        assertEquals(0L, manager.usage().reserved)
        assertTrue(manager.usage().usedBytes <= limit)

        // Verify nothing bypassed into context.cacheDir.
        val cacheDirSnapshotAfter = context.cacheDir.listFiles()?.map { it.name }?.toSet().orEmpty()
        assertEquals(cacheDirSnapshotBefore, cacheDirSnapshotAfter)
    }

    @Test
    fun allocationRoundingAndPrefetchEightyPercentCeilingEnforcedOnRealFilesystem() = runBlocking {
        val limit = 1L * MIB
        val stamp = sessionRuntime.activate(identity)
        val userDb = openUserState(identity, limitBytes = limit)
        val manager = createManager(identity, userDb)
        val fgTicket = manager.ticket(stamp, FetchPriority.FOREGROUND)
        val pfTicket = manager.ticket(stamp, FetchPriority.PREFETCH)

        val blockSize = manager.cacheFiles.allocationBlockSize()
        assertTrue("Expected positive filesystem block size, got $blockSize", blockSize >= 512L)

        // Writing 1 logical byte must account for at least one full allocation block on disk.
        val tinyFile = File(manager.cacheFiles.objectsDir, "tiny.enc")
        manager.writeStream(fgTicket, tinyFile, ByteArrayInputStream(byteArrayOf(42)))
        val afterTiny = manager.usage()
        assertTrue("Expected content (${afterTiny.content}) >= blockSize ($blockSize)",
            afterTiny.content >= blockSize)

        // Fill foreground content past 80% of 1 MiB (80% = 838,860 bytes -> write 840 KiB = 860,160 bytes).
        val fgFile = File(manager.cacheFiles.objectsDir, "foreground-big.enc")
        val peak = samplePhysicalPeakWhile(factory.mailCacheDir(identity)) {
            manager.writeStream(fgTicket, fgFile, patternedStream(840 * 1024, 0x5A))
        }
        assertTrue("Peak $peak exceeded $limit", peak <= limit)
        assertTrue(manager.usage().usedBytes > prefetchCeiling(limit))

        // Prefetch must now be refused even for a tiny 1-byte write.
        val prefetchDenied = expectAppFailure {
            manager.reserve(pfTicket, 1L)
        }
        assertEquals(AppFailure.Limit, prefetchDenied.failure)

        // Foreground can still use remaining space under 100%.
        val extraFgFile = File(manager.cacheFiles.objectsDir, "foreground-tail.enc")
        manager.writeStream(fgTicket, extraFgFile, patternedStream(64 * 1024, 0x3C))
        assertTrue(manager.usage().usedBytes <= limit)
        assertTrue(measureRealPhysicalTreeBytes(factory.mailCacheDir(identity)) <= limit)
    }

    @Test
    fun abortExceptionCleansUpPartialFilesAndRollbackAndIdempotentClose() = runBlocking {
        val limit = 1L * MIB
        val stamp = sessionRuntime.activate(identity)
        val userDb = openUserState(identity, limitBytes = limit)
        val manager = createManager(identity, userDb)
        val ticket = manager.ticket(stamp, FetchPriority.FOREGROUND)

        // 1. Failing InputStream mid-stream must delete partial file and release reservation.
        val abortFile = File(manager.cacheFiles.tempDir, "aborted-stream.tmp")
        val failingStream = object : InputStream() {
            private var remaining = 192 * 1024
            override fun read(): Int = throw UnsupportedOperationException()
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (remaining <= 0) throw IOException("Simulated network drop")
                val toRead = minOf(len, remaining, 32 * 1024)
                java.util.Arrays.fill(b, off, off + toRead, 0x11.toByte())
                remaining -= toRead
                return toRead
            }
        }
        var caughtIo = false
        val abortPeak = samplePhysicalPeakWhile(factory.mailCacheDir(identity)) {
            try {
                manager.writeStream(ticket, abortFile, failingStream)
            } catch (_: IOException) {
                caughtIo = true
            }
        }
        assertTrue(caughtIo)
        assertTrue("Abort peak $abortPeak exceeded $limit", abortPeak <= limit)
        assertFalse("Partial aborted file must be deleted", abortFile.exists())
        assertEquals(0L, manager.usage().reserved)

        // 2. Failing DB transaction must roll back, truncate WAL, and release reservation.
        manager.writeMetadata(ticket, growthPages = 4) { db ->
            db.mailDao().upsert(sampleMail("committed-row", "Keep"))
        }
        var caughtDbAbort = false
        try {
            manager.writeMetadata(ticket, growthPages = 4) { db ->
                db.mailDao().upsert(sampleMail("rolled-back-row", "Discard"))
                throw IllegalStateException("Simulated abort")
            }
        } catch (_: IllegalStateException) {
            caughtDbAbort = true
        }
        assertTrue(caughtDbAbort)
        assertEquals(0L, manager.usage().reserved)
        val walFile = File(factory.mailCacheFile(identity).path + "-wal")
        assertTrue(!walFile.exists() || walFile.length() == 0L)
        manager.writeMetadata(ticket, growthPages = 0) { db ->
            assertNotNull(db.mailDao().findById("committed-row"))
            assertNull(db.mailDao().findById("rolled-back-row"))
        }

        // 3. Reservation and CachePin close() must be idempotent.
        val reservation = manager.reserve(ticket, 32L * KIB)
        assertTrue(manager.usage().reserved >= 32L * KIB)
        reservation.close()
        reservation.close()
        assertEquals(0L, manager.usage().reserved)

        val key = MailKey(identity, "committed-row")
        val pin1 = manager.pin(key)
        val pin2 = manager.pin(key)
        assertTrue(manager.isPinned(key))
        pin1.close()
        pin1.close() // idempotent: pin2 still holds the pin!
        assertTrue(manager.isPinned(key))
        pin2.close()
        pin2.close()
        assertFalse(manager.isPinned(key))
    }

    @Test
    fun ticketValidationRejectsStaleGenerationAndStaleSession() = runBlocking {
        val stamp1 = sessionRuntime.activate(identity)
        val userDb = openUserState(identity, limitBytes = 2L * MIB)
        val manager = createManager(identity, userDb)
        val ticketGen1 = manager.ticket(stamp1, FetchPriority.FOREGROUND)

        // Bump persistent cacheGeneration in user_state -> old ticket rejected.
        userDb.cachePolicyDao().upsert(CachePolicyEntity(id = 1, limitBytes = 2L * MIB, cacheGeneration = 2L))
        var staleGenReserve = false
        try {
            manager.reserve(ticketGen1, 4096L).close()
        } catch (_: StaleCacheGenerationException) {
            staleGenReserve = true
        }
        assertTrue(staleGenReserve)

        var staleGenMeta = false
        try {
            manager.writeMetadata(ticketGen1, growthPages = 2) { }
        } catch (_: StaleCacheGenerationException) {
            staleGenMeta = true
        }
        assertTrue(staleGenMeta)

        // Fresh ticket for generation 2 works.
        val ticketGen2 = manager.ticket(stamp1, FetchPriority.FOREGROUND)
        assertEquals(2L, ticketGen2.generation)
        manager.reserve(ticketGen2, 4096L).close()

        // Activate new epoch -> ticket from epoch 1 rejected.
        sessionRuntime.activate(identity)
        var staleSessionReserve = false
        try {
            manager.reserve(ticketGen2, 4096L).close()
        } catch (_: StaleSessionException) {
            staleSessionReserve = true
        }
        assertTrue(staleSessionReserve)

        var staleSessionMeta = false
        try {
            manager.writeMetadata(ticketGen2, growthPages = 2) { }
        } catch (_: StaleSessionException) {
            staleSessionMeta = true
        }
        assertTrue(staleSessionMeta)
    }

    @Test
    fun startupScanCountsPreExistingDiskFilesAndFailsClosedOnFilesystemError() = runBlocking {
        val limit = 512L * KIB
        val stamp = sessionRuntime.activate(identity)
        val userDb = openUserState(identity, limitBytes = limit)

        // Pre-populate real encrypted-sized files on disk BEFORE creating DefaultCacheManager.
        val objectsDir = File(factory.mailCacheDir(identity), "objects").apply { mkdirs() }
        val preExisting = File(objectsDir, "preexisting.bin")
        preExisting.outputStream().use { out ->
            out.write(ByteArray(400 * 1024) { 0x7E })
            out.fd.sync()
        }

        val manager = createManager(identity, userDb)
        val ticket = manager.ticket(stamp, FetchPriority.FOREGROUND)
        val initialUsage = manager.usage()
        assertTrue("Startup scan must count pre-existing files (got ${initialUsage.content})",
            initialUsage.content >= 400L * KIB)

        // Reserving 200 KiB would push 400+200 > 512 KiB and must be rejected.
        val overLimit = expectAppFailure {
            manager.reserve(ticket, 200L * KIB)
        }
        assertEquals(AppFailure.Limit, overLimit.failure)

        // Failing meter must fail closed with AppFailure.Storage and never treat usage as 0.
        val brokenMeter = object : PhysicalDiskMeter {
            override fun allocatedBytes(path: File): Long = throw AppFailureException(AppFailure.Storage)
            override fun allocationBlockSize(path: File): Long = throw AppFailureException(AppFailure.Storage)
            override fun listChildren(directory: File): List<File> = throw AppFailureException(AppFailure.Storage)
            override fun isDirectory(path: File): Boolean = throw AppFailureException(AppFailure.Storage)
            override fun isSymlink(path: File): Boolean = throw AppFailureException(AppFailure.Storage)
            override fun exists(path: File): Boolean = throw AppFailureException(AppFailure.Storage)
        }
        val brokenManager = DefaultCacheManager(
            identity = identity,
            sessionRuntime = sessionRuntime,
            userStateDatabase = userDb,
            cacheFiles = CacheFiles(factory.mailCacheDir(identity), brokenMeter),
            openMailCacheDatabase = { admission -> factory.openMailCache(identity, admission) },
        ).also { openManagers += it }

        assertEquals(AppFailure.Storage, expectAppFailure { brokenManager.usage() }.failure)
        assertEquals(AppFailure.Storage, expectAppFailure { brokenManager.reserve(ticket, 4096L) }.failure)
    }

    @Test
    fun concurrentReconcileDuringActiveWritesNeverDropsOnDiskBytesOrOverspends() = runBlocking {
        val limit = 512L * KIB
        val stamp = sessionRuntime.activate(identity)
        val userDb = openUserState(identity, limitBytes = limit)
        val manager = createManager(identity, userDb)
        val ticket = manager.ticket(stamp, FetchPriority.FOREGROUND)

        val reconcileActive = AtomicBoolean(true)
        val maxInlineSample = AtomicLong(0L)
        val peak = samplePhysicalPeakWhile(factory.mailCacheDir(identity)) {
            val reconciler = async(Dispatchers.IO) {
                while (reconcileActive.get()) {
                    val u = manager.reconcile()
                    assertTrue("Reconciled usedBytes ${u.usedBytes} exceeded $limit", u.usedBytes <= limit)
                }
            }
            val writerA = async(Dispatchers.IO) {
                val target = File(manager.cacheFiles.objectsDir, "rec-a.bin")
                runCatching {
                    manager.writeStream(
                        ticket = ticket,
                        targetFile = target,
                        source = patternedStream(320 * 1024, 0x2A),
                        onChunkFlushed = {
                            val now = measureRealPhysicalTreeBytes(factory.mailCacheDir(identity))
                            maxInlineSample.accumulateAndGet(now, ::maxOf)
                            assertTrue("Inline sample $now exceeded $limit", now <= limit)
                        },
                    )
                }
            }
            val writerB = async(Dispatchers.IO) {
                val target = File(manager.cacheFiles.objectsDir, "rec-b.bin")
                runCatching {
                    manager.writeStream(
                        ticket = ticket,
                        targetFile = target,
                        source = patternedStream(320 * 1024, 0x3B),
                        onChunkFlushed = {
                            val now = measureRealPhysicalTreeBytes(factory.mailCacheDir(identity))
                            maxInlineSample.accumulateAndGet(now, ::maxOf)
                            assertTrue("Inline sample $now exceeded $limit", now <= limit)
                        },
                    )
                }
            }
            val results = listOf(writerA, writerB).awaitAll()
            reconcileActive.set(false)
            reconciler.await()

            val successes = results.count { it.isSuccess }
            assertTrue("Both 320 KiB writers must not fit in 512 KiB limit (successes=$successes)", successes <= 1)
            results.mapNotNull { it.exceptionOrNull() }.forEach { failure ->
                assertTrue(
                    "Expected AppFailureException(Limit), got $failure",
                    failure is AppFailureException && failure.failure == AppFailure.Limit,
                )
            }
        }

        val overallPeak = maxOf(peak, maxInlineSample.get())
        assertTrue("Overall peak $overallPeak exceeded $limit", overallPeak <= limit)

        // Verify post-race accounting matches real disk and cannot overspend remaining space.
        val finalUsage = manager.usage()
        val realDisk = measureRealPhysicalTreeBytes(factory.mailCacheDir(identity))
        assertEquals(0L, finalUsage.reserved)
        assertTrue("Reported usedBytes (${finalUsage.usedBytes}) must not undercount real disk ($realDisk)",
            finalUsage.usedBytes >= realDisk)
        assertTrue(finalUsage.usedBytes <= limit)

        val remaining = limit - finalUsage.usedBytes
        val blockSize = manager.cacheFiles.allocationBlockSize()
        val overBudget = expectAppFailure {
            manager.reserve(ticket, remaining + blockSize)
        }
        assertEquals(AppFailure.Limit, overBudget.failure)
    }

    @Test
    fun prefetchWriteMetadataWhenUsageExceedsEightyPercentDoesNotCreateDatabase() = runBlocking {
        val limit = 1L * MIB
        val stamp = sessionRuntime.activate(identity)
        val userDb = openUserState(identity, limitBytes = limit)
        val manager = createManager(identity, userDb)
        val fgTicket = manager.ticket(stamp, FetchPriority.FOREGROUND)
        val pfTicket = manager.ticket(stamp, FetchPriority.PREFETCH)

        // Fill foreground content past 80% before mail_cache.db has ever been created.
        val fgFile = File(manager.cacheFiles.objectsDir, "fg-85pct.bin")
        manager.writeStream(fgTicket, fgFile, patternedStream(840 * 1024, 0x44))
        assertTrue(manager.usage().usedBytes > prefetchCeiling(limit))
        assertFalse(factory.mailCacheFile(identity).exists())

        // Prefetch writeMetadata must be rejected BEFORE opening/creating mail_cache.db.
        val denied = expectAppFailure {
            manager.writeMetadata(pfTicket, growthPages = 2) { db ->
                db.sourceDao().upsertAll(listOf(SourceEntity("s-pf", "Prefetch", 1L)))
            }
        }
        assertEquals(AppFailure.Limit, denied.failure)
        assertFalse("Prefetch over 80% must not create mail_cache.db", factory.mailCacheFile(identity).exists())
        assertEquals(0L, manager.usage().reserved)

        // Stale cacheGeneration ticket must also fail before creating mail_cache.db.
        userDb.cachePolicyDao().upsert(CachePolicyEntity(id = 1, limitBytes = 2L * MIB, cacheGeneration = 2L))
        var staleRejected = false
        try {
            manager.writeMetadata(fgTicket, growthPages = 2) { db ->
                db.sourceDao().upsertAll(listOf(SourceEntity("s-stale", "Stale", 1L)))
            }
        } catch (_: StaleCacheGenerationException) {
            staleRejected = true
        }
        assertTrue(staleRejected)
        assertFalse("Stale ticket must not create mail_cache.db", factory.mailCacheFile(identity).exists())
    }

    @Test
    fun reopenAccountsForUncheckpointedWalAndPostCommitMaxPagesRespectsReserved() = runBlocking {
        val stamp = sessionRuntime.activate(identity)
        val userDb = openUserState(identity, limitBytes = 4L * MIB)

        // Create an existing DB and leave an uncheckpointed WAL file alongside it.
        factory.openMailCacheUnchecked(identity).also { db ->
            try {
                db.sourceDao().upsertAll(listOf(SourceEntity("s-pre", "Pre", 1L)))
            } finally {
                db.close()
            }
        }
        val walFile = File(factory.mailCacheFile(identity).path + "-wal")
        // Simulate a 200 KiB uncheckpointed WAL left on disk prior to reopen.
        walFile.outputStream().use { out ->
            out.write(ByteArray(200 * 1024) { 0x00 })
            out.fd.sync()
        }

        val existingDisk = measureRealPhysicalTreeBytes(factory.mailCacheDir(identity))
        // Set limit too tight to cover existingDisk + 200 KiB checkpoint growth -> reopen must reject.
        val tightReopenLimit = existingDisk + 128L * KIB
        userDb.cachePolicyDao().upsert(CachePolicyEntity(id = 1, limitBytes = tightReopenLimit, cacheGeneration = 1L))
        val tightManager = createManager(identity, userDb)
        val tightDenied = expectAppFailure {
            factory.openMailCache(identity, tightManager.databaseOpenAdmission)
        }
        assertEquals(AppFailure.Limit, tightDenied.failure)
        assertEquals(0L, tightManager.usage().reserved)

        // Remove synthetic zero-filled WAL so real SQLCipher opens cleanly, and test post-commit max_page_count
        // with an active concurrent reservation.
        walFile.delete()
        val roomyLimit = 2L * MIB
        userDb.cachePolicyDao().upsert(CachePolicyEntity(id = 1, limitBytes = roomyLimit, cacheGeneration = 1L))
        val manager = createManager(identity, userDb)
        val ticket = manager.ticket(stamp, FetchPriority.FOREGROUND)

        lateinit var openedDb: MailCacheDatabase
        manager.writeMetadata(ticket, growthPages = 4) { db ->
            openedDb = db
            db.sourceDao().upsertAll(listOf(SourceEntity("s-live", "Live", 2L)))
        }
        val sqlDb = openedDb.openHelper.writableDatabase
        val maxPagesWithoutReservation = queryLongPragma(sqlDb, "PRAGMA max_page_count")

        // Hold a large active reservation (1 MiB) during another metadata write; post-commit max_page_count
        // must subtract both usedBytes and reserved.
        val activeReservation = manager.reserve(ticket, 1L * MIB)
        try {
            manager.writeMetadata(ticket, growthPages = 2) { db ->
                db.sourceDao().upsertAll(listOf(SourceEntity("s-live-2", "Live 2", 3L)))
            }
            val maxPagesWithReservation = queryLongPragma(sqlDb, "PRAGMA max_page_count")
            val pageCountAfter = queryLongPragma(sqlDb, "PRAGMA page_count")
            val pageSizeAfter = queryLongPragma(sqlDb, "PRAGMA page_size")
            val usageNow = manager.usage()
            assertTrue(usageNow.reserved >= 1L * MIB)
            val expectedMax = BudgetedDatabaseWriter.maxPagesForRemainingBudget(
                currentPageCount = pageCountAfter,
                pageSize = pageSizeAfter,
                remainingBudgetBytes = maxOf(0L, usageNow.limit - (usageNow.usedBytes + usageNow.reserved)),
                blockSize = manager.cacheFiles.allocationBlockSize(),
            )
            assertEquals(expectedMax, maxPagesWithReservation)
            assertTrue(
                "Expected max_page_count with 1 MiB reserved ($maxPagesWithReservation) < without ($maxPagesWithoutReservation)",
                maxPagesWithReservation < maxPagesWithoutReservation,
            )
        } finally {
            activeReservation.close()
        }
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

    private suspend fun samplePhysicalPeakWhile(rootDir: File, block: suspend () -> Unit): Long {
        val running = AtomicBoolean(true)
        val peak = AtomicLong(measureRealPhysicalTreeBytes(rootDir))
        val sampler = thread(start = true, isDaemon = true, name = "disk-sampler") {
            while (running.get()) {
                val sample = measureRealPhysicalTreeBytes(rootDir)
                peak.accumulateAndGet(sample, ::maxOf)
                Thread.yield()
            }
        }
        return try {
            block()
            val finalSample = measureRealPhysicalTreeBytes(rootDir)
            peak.accumulateAndGet(finalSample, ::maxOf)
        } finally {
            running.set(false)
            sampler.join(2_000L)
        }
    }

    private fun measureRealPhysicalTreeBytes(rootDir: File): Long {
        if (!rootDir.exists()) return 0L
        var total = 0L
        fun visit(path: File) {
            val stat = try {
                Os.lstat(path.absolutePath)
            } catch (_: Exception) {
                // File may have been deleted concurrently between listFiles() and lstat() during sampling.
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

    private fun patternedStream(totalBytes: Int, fillByte: Byte): InputStream = object : InputStream() {
        private var remaining = totalBytes
        override fun read(): Int {
            if (remaining <= 0) return -1
            remaining--
            return fillByte.toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0) return -1
            val count = minOf(len, remaining, 16 * 1024)
            java.util.Arrays.fill(b, off, off + count, fillByte)
            remaining -= count
            return count
        }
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

    private fun sampleMail(
        id: String,
        subject: String,
        sentAtMillis: Long = 1_700_000_000_000L,
        lastAccessMillis: Long = 1_700_000_002_000L,
        searchText: String = subject,
    ) = MailEntity(
        id = id,
        sourceId = "s1",
        sentAtMillis = sentAtMillis,
        archivedAtMillis = sentAtMillis + 1_000L,
        subject = subject,
        senderAddress = "sender@example.test",
        senderName = "Sender",
        recipientsJson = "[\"reader@example.test\"]",
        attachmentPresence = AttachmentPresence.UNKNOWN,
        sizeBytes = 1024L,
        storagePath = "storage/$id",
        completeness = "LIST",
        bodyState = CacheBodyState.METADATA_ONLY,
        searchText = searchText,
        searchFolded = searchText.lowercase(),
        lastAccessMillis = lastAccessMillis,
        openedByUser = false,
        prefetchedAtMillis = null,
    )

    private fun queryLongPragma(db: androidx.sqlite.db.SupportSQLiteDatabase, sql: String): Long =
        db.query(sql).use { cursor ->
            assertTrue(cursor.moveToFirst())
            cursor.getLong(0)
        }
}
