package moe.flinty.oamail.cache

import java.io.File
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.FetchPriority
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CacheBudgetTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun prefetchUsesExactlyEightyPercent() {
        assertEquals(429_496_729L, prefetchCeiling(512L * MIB))
        assertEquals(0L, prefetchCeiling(0L))
        assertEquals(0L, prefetchCeiling(1L))
        assertEquals(3L, prefetchCeiling(4L))
        assertEquals(4L, prefetchCeiling(5L))
        assertEquals(800L, prefetchCeiling(1000L))
        assertEquals(7_378_697_629_483_820_645L, prefetchCeiling(Long.MAX_VALUE))
    }

    @Test
    fun checkedArithmeticPreventsOverflowAndNegativeInputs() {
        assertEquals(536_870_912L, mibToBytes(512L))
        assertThrows(ArithmeticException::class.java) { mibToBytes(Long.MAX_VALUE) }
        assertThrows(IllegalArgumentException::class.java) { mibToBytes(-1L) }
        assertThrows(IllegalArgumentException::class.java) { prefetchCeiling(-1L) }
        assertThrows(ArithmeticException::class.java) { roundUpToBlock(Long.MAX_VALUE, 4096L) }
        assertThrows(IllegalArgumentException::class.java) { roundUpToBlock(-1L, 4096L) }
        assertThrows(IllegalArgumentException::class.java) { roundUpToBlock(10L, 0L) }

        val budget = CacheBudget(1000L, initialActualBytes = 10L)
        assertFalse(budget.tryReserve(Long.MAX_VALUE, FetchPriority.FOREGROUND))
        assertEquals(0L, budget.reservedBytes)
        assertEquals(10L, budget.actualBytes)
    }

    @Test
    fun twoReservationsCannotSpendTheSameFreeSpace() {
        val budget = CacheBudget(100L)
        assertTrue(budget.tryReserve(60L, FetchPriority.FOREGROUND))
        assertFalse(budget.tryReserve(60L, FetchPriority.FOREGROUND))
        assertEquals(60L, budget.reservedBytes)
        assertEquals(40L, budget.availableFor(FetchPriority.FOREGROUND))
        budget.release(60L)
        assertEquals(0L, budget.reservedBytes)
        assertTrue(budget.tryReserve(60L, FetchPriority.FOREGROUND))
        assertEquals(60L, budget.reservedBytes)
    }

    @Test
    fun prefetchCeilingAppliesToTotalActualPlusReservedAcrossWholeCache() {
        val budget = CacheBudget(1000L)
        // User foreground content already occupies 750 bytes on disk.
        budget.reconcile(750L)
        assertEquals(50L, budget.availableFor(FetchPriority.PREFETCH))
        assertEquals(250L, budget.availableFor(FetchPriority.FOREGROUND))

        // Prefetch can take up to 800 total, but not 801.
        assertTrue(budget.tryReserve(50L, FetchPriority.PREFETCH))
        assertFalse(budget.tryReserve(1L, FetchPriority.PREFETCH))

        // Foreground can still use the remaining 20% headroom.
        assertTrue(budget.tryReserve(200L, FetchPriority.FOREGROUND))
        assertFalse(budget.tryReserve(1L, FetchPriority.FOREGROUND))

        budget.release(50L)
        budget.release(200L)

        // When user foreground content alone exceeds 80%, any new prefetch is refused.
        budget.reconcile(850L)
        assertEquals(0L, budget.availableFor(FetchPriority.PREFETCH))
        assertFalse(budget.tryReserve(1L, FetchPriority.PREFETCH))
        assertFalse(budget.tryReserve(0L, FetchPriority.PREFETCH))
        assertTrue(budget.tryReserve(150L, FetchPriority.FOREGROUND))
    }

    @Test
    fun streamingReserveAndConsumeAvoidsDoubleCountingFlushedBytes() {
        val step = STREAM_RESERVATION_STEP_BYTES
        val limit = step * 4L // 256 KiB
        val budget = CacheBudget(limit)
        var fakeDiskBytes = 0L

        repeat(4) {
            assertTrue("Step $it should fit without double counting", budget.tryReserve(step, FetchPriority.FOREGROUND))
            assertTrue(budget.totalCommittedBytes <= limit)
            // Simulate flushing chunk to disk and converting reserved -> actual.
            fakeDiskBytes += step
            budget.consume(reservedConsumed = step, actualGrowth = step)
            assertEquals(fakeDiskBytes, budget.actualBytes)
            assertEquals(0L, budget.reservedBytes)
            assertEquals(fakeDiskBytes, budget.totalCommittedBytes)
        }

        // Cache is now exactly full; one more byte must be rejected.
        assertFalse(budget.tryReserve(1L, FetchPriority.FOREGROUND))

        // Simulate deleting 2 blocks and reconciling with actual disk.
        fakeDiskBytes -= step * 2L
        budget.reconcile(fakeDiskBytes)
        assertEquals(step * 2L, budget.actualBytes)
        assertTrue(budget.tryReserve(step * 2L, FetchPriority.FOREGROUND))
    }

    @Test
    fun consumeFreesUnusedReservationWhenActualGrowthIsSmaller() {
        val budget = CacheBudget(100L)
        assertTrue(budget.tryReserve(60L, FetchPriority.FOREGROUND))
        // Wrote only 40 physical bytes out of 60 reserved for this step.
        budget.consume(reservedConsumed = 60L, actualGrowth = 40L)
        assertEquals(40L, budget.actualBytes)
        assertEquals(0L, budget.reservedBytes)
        assertEquals(60L, budget.availableFor(FetchPriority.FOREGROUND))
        assertTrue(budget.tryReserve(60L, FetchPriority.FOREGROUND))
    }

    @Test
    fun cacheUsageReportsUiBytesSeparatelyFromReserved() {
        val usage = CacheUsage(
            database = 120L,
            content = 340L,
            temporary = 40L,
            reserved = 250L,
            limit = 1000L,
        )
        assertEquals(500L, usage.usedBytes)
        assertEquals(250L, usage.reserved)
        assertEquals(1000L, usage.limit)
    }

    @Test
    fun cacheFilesAccountsForAllCategoriesDirectoriesAndAllocationRounding() {
        val root = tempFolder.newFolder("mail-cache-unit")
        val blockSize = 4096L
        val meter = FakePhysicalDiskMeter(blockSize = blockSize)
        val cacheFiles = CacheFiles(root, meter)

        File(root, "mail_cache.db").writeBytes(ByteArray(10_000))
        File(root, "mail_cache.db-wal").writeBytes(ByteArray(5_000))
        File(root, "mail_cache.db-shm").writeBytes(ByteArray(32_768))
        cacheFiles.objectsDir.mkdirs()
        File(cacheFiles.objectsDir, "obj-1").writeBytes(ByteArray(1)) // rounds to 4096
        cacheFiles.stagingDir.mkdirs()
        File(cacheFiles.stagingDir, "stage-1").writeBytes(ByteArray(4097)) // rounds to 8192
        cacheFiles.shareDir.mkdirs()
        File(cacheFiles.shareDir, "share-1").writeBytes(ByteArray(200)) // rounds to 4096
        File(root, "unexpected-stray").writeBytes(ByteArray(50)) // rounds to 4096

        val scan = cacheFiles.scan()
        // root dir (4096) + db (12288) + wal (8192) + shm (32768) = 57344
        assertEquals(4096L + 12_288L + 8_192L + 32_768L, scan.databaseBytes)
        // objects dir (4096) + obj-1 (4096) = 8192
        assertEquals(4096L + 4096L, scan.contentBytes)
        // staging dir (4096) + stage-1 (8192) + share dir (4096) + share-1 (4096) + stray (4096) = 24576
        assertEquals(4096L + 8_192L + 4096L + 4096L + 4096L, scan.temporaryBytes)
        assertEquals(scan.databaseBytes + scan.contentBytes + scan.temporaryBytes, scan.totalBytes)

        assertEquals(0L, cacheFiles.roundUpReservation(0L))
        assertEquals(4096L, cacheFiles.roundUpReservation(1L))
        assertEquals(4096L, cacheFiles.roundUpReservation(4096L))
        assertEquals(8192L, cacheFiles.roundUpReservation(4097L))
    }

    @Test
    fun cacheFilesFailsClosedOnStatListOrSymlinkError() {
        val root = tempFolder.newFolder("mail-cache-fail-closed")
        val target = File(root, "mail_cache.db").apply { writeBytes(ByteArray(64)) }

        val statFailureMeter = FakePhysicalDiskMeter(blockSize = 4096L, failingPaths = setOf(target))
        val statFailure = assertThrows(AppFailureException::class.java) {
            CacheFiles(root, statFailureMeter).scan()
        }
        assertEquals(AppFailure.Storage, statFailure.failure)

        val listFailureMeter = FakePhysicalDiskMeter(blockSize = 4096L, failListingDirs = setOf(root))
        val listFailure = assertThrows(AppFailureException::class.java) {
            CacheFiles(root, listFailureMeter).scan()
        }
        assertEquals(AppFailure.Storage, listFailure.failure)

        val symlinkMeter = FakePhysicalDiskMeter(blockSize = 4096L, symlinkPaths = setOf(target))
        val symlinkFailure = assertThrows(AppFailureException::class.java) {
            CacheFiles(root, symlinkMeter).scan()
        }
        assertEquals(AppFailure.Storage, symlinkFailure.failure)
    }

    @Test
    fun databaseTransactionReservationFormulaCoversMainWalShmAndZeroGrowth() {
        val pageSize = 4096L
        val blockSize = 4096L
        val estimate = BudgetedDatabaseWriter.calculateTransactionReservation(
            currentPageCount = 20L,
            pageSize = pageSize,
            growthPages = 10,
            blockSize = blockSize,
            currentMainPhysicalBytes = 20L * pageSize,
            currentWalPhysicalBytes = 0L,
            currentShmPhysicalBytes = 32_768L,
        )
        assertEquals(30L, estimate.maxPages)
        assertEquals(10L * pageSize, estimate.mainGrowthBytes)
        assertEquals(roundUpToBlock(32L + 30L * (pageSize + 24L), blockSize), estimate.walGrowthBytes)
        assertEquals(0L, estimate.shmGrowthBytes)
        assertEquals(
            estimate.mainGrowthBytes + estimate.walGrowthBytes + estimate.shmGrowthBytes + estimate.slackBytes,
            estimate.totalBytes,
        )

        // Even with growthPages == 0, modifying existing pages still reserves worst-case WAL and missing SHM.
        val zeroGrowth = BudgetedDatabaseWriter.calculateTransactionReservation(
            currentPageCount = 20L,
            pageSize = pageSize,
            growthPages = 0,
            blockSize = blockSize,
            currentMainPhysicalBytes = 20L * pageSize,
            currentWalPhysicalBytes = 0L,
            currentShmPhysicalBytes = 0L,
        )
        assertEquals(20L, zeroGrowth.maxPages)
        assertEquals(0L, zeroGrowth.mainGrowthBytes)
        assertEquals(roundUpToBlock(32L + 20L * (pageSize + 24L), blockSize), zeroGrowth.walGrowthBytes)
        assertEquals(32_768L, zeroGrowth.shmGrowthBytes)

        // Large page count (> 4062 frames) requires a second 32 KiB SHM region.
        val largeWal = BudgetedDatabaseWriter.calculateTransactionReservation(
            currentPageCount = 4050L,
            pageSize = pageSize,
            growthPages = 50,
            blockSize = blockSize,
            currentMainPhysicalBytes = 4050L * pageSize,
            currentWalPhysicalBytes = 0L,
            currentShmPhysicalBytes = 32_768L,
        )
        assertEquals(32_768L, largeWal.shmGrowthBytes)
    }

    @Test
    fun reopenReservationAccountsForExistingUncheckpointedWalAndRemainingPagesRespectsZeroBudget() {
        val blockSize = 4096L
        val reopenNoWal = BudgetedDatabaseWriter.estimateOpenReservationBytes(
            existsBeforeOpen = true,
            currentShmPhysicalBytes = 32_768L,
            blockSize = blockSize,
            currentWalPhysicalBytes = 0L,
        )
        val existingWal = 200L * KIB
        val reopenWithWal = BudgetedDatabaseWriter.estimateOpenReservationBytes(
            existsBeforeOpen = true,
            currentShmPhysicalBytes = 32_768L,
            blockSize = blockSize,
            currentWalPhysicalBytes = existingWal,
        )
        assertEquals(reopenNoWal + roundUpToBlock(existingWal, blockSize), reopenWithWal)

        // When used + reserved consumes all limit (remaining == 0), max_page_count stays at currentPageCount.
        assertEquals(
            25L,
            BudgetedDatabaseWriter.maxPagesForRemainingBudget(
                currentPageCount = 25L,
                pageSize = 4096L,
                remainingBudgetBytes = 0L,
                blockSize = blockSize,
            ),
        )
    }

    private class FakePhysicalDiskMeter(
        private val blockSize: Long,
        private val failingPaths: Set<File> = emptySet(),
        private val failListingDirs: Set<File> = emptySet(),
        private val symlinkPaths: Set<File> = emptySet(),
    ) : PhysicalDiskMeter {
        override fun allocatedBytes(path: File): Long {
            if (path in failingPaths) throw AppFailureException(AppFailure.Storage)
            if (!path.exists()) throw AppFailureException(AppFailure.Storage)
            if (path.isDirectory) return blockSize
            val length = path.length()
            return if (length == 0L) 0L else roundUpToBlock(length, blockSize)
        }

        override fun allocationBlockSize(path: File): Long {
            if (path in failingPaths) throw AppFailureException(AppFailure.Storage)
            return blockSize
        }

        override fun listChildren(directory: File): List<File> {
            if (directory in failListingDirs) throw AppFailureException(AppFailure.Storage)
            return directory.listFiles()?.toList() ?: throw AppFailureException(AppFailure.Storage)
        }

        override fun isDirectory(path: File): Boolean {
            if (path in failingPaths) throw AppFailureException(AppFailure.Storage)
            return path.isDirectory
        }

        override fun isSymlink(path: File): Boolean {
            if (path in failingPaths) throw AppFailureException(AppFailure.Storage)
            return path in symlinkPaths
        }

        override fun exists(path: File): Boolean {
            if (path in failingPaths) throw AppFailureException(AppFailure.Storage)
            return path.exists()
        }
    }
}
