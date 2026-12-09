package moe.flinty.oamail.integration

import android.content.Context
import android.system.ErrnoException
import android.system.OsConstants
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.security.KeyStore
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import moe.flinty.oamail.cache.BudgetedDatabaseWriter
import moe.flinty.oamail.cache.CacheBodyState
import moe.flinty.oamail.cache.CacheCommitter
import moe.flinty.oamail.cache.CacheFiles
import moe.flinty.oamail.cache.CacheObjectKind
import moe.flinty.oamail.cache.CachePin
import moe.flinty.oamail.cache.DatabaseFactory
import moe.flinty.oamail.cache.DefaultCacheMaintenance
import moe.flinty.oamail.cache.DefaultCacheManager
import moe.flinty.oamail.cache.EncryptedObjectStore
import moe.flinty.oamail.cache.EvictionEntry
import moe.flinty.oamail.cache.IdentityStorageHandle
import moe.flinty.oamail.cache.KIB
import moe.flinty.oamail.cache.LimitChangeResult
import moe.flinty.oamail.cache.MIB
import moe.flinty.oamail.cache.ObjectId
import moe.flinty.oamail.cache.SourceEntity
import moe.flinty.oamail.cache.StagedBody
import moe.flinty.oamail.cache.mibToBytes
import moe.flinty.oamail.cache.prefetchCeiling
import moe.flinty.oamail.connection.CredentialVault
import moe.flinty.oamail.connection.SessionRuntime
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.AttachmentPresence
import moe.flinty.oamail.core.FetchPriority
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.LimitCause
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.core.SessionStamp
import moe.flinty.oamail.mail.ArchivePage
import moe.flinty.oamail.mail.FetchedMime
import moe.flinty.oamail.mail.ListQuery
import moe.flinty.oamail.mail.MailRepository
import moe.flinty.oamail.mail.MailSummary
import moe.flinty.oamail.mail.MailWindow
import moe.flinty.oamail.mail.MetadataCompleteness
import moe.flinty.oamail.mail.OpenArchiverApi
import moe.flinty.oamail.mail.SearchPage
import moe.flinty.oamail.mail.SearchQuery
import moe.flinty.oamail.mail.SourceSummary
import moe.flinty.oamail.prefetch.DefaultPrefetchResultStore
import moe.flinty.oamail.prefetch.DeviceConditions
import moe.flinty.oamail.prefetch.DeviceConditionsProvider
import moe.flinty.oamail.prefetch.NetworkEligibilityProvider
import moe.flinty.oamail.prefetch.NetworkSnapshot
import moe.flinty.oamail.prefetch.PauseReason
import moe.flinty.oamail.prefetch.PrefetchRunner
import moe.flinty.oamail.reader.BodyHandle
import moe.flinty.oamail.reader.DefaultBodyRepository
import moe.flinty.oamail.reader.ReadingSession
import moe.flinty.oamail.state.CachePolicyEntity
import moe.flinty.oamail.state.DEFAULT_CACHE_LIMIT_BYTES
import moe.flinty.oamail.state.DefaultReadStateStore
import moe.flinty.oamail.state.DefaultSettingsRepository
import moe.flinty.oamail.state.PreferencesEntity
import moe.flinty.oamail.state.UserStateDatabase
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
class CacheStressTest {
    private lateinit var baseContext: Context
    private lateinit var isolated: IsolatedTestContext
    private lateinit var vault: CredentialVault
    private lateinit var factory: DatabaseFactory
    private lateinit var sessionRuntime: SessionRuntime

    private val openPins = mutableListOf<CachePin>()
    private val openSessions = mutableListOf<ReadingSession>()
    private val openHandles = mutableListOf<BodyHandle>()
    private val openManagers = mutableListOf<DefaultCacheManager>()
    private val openUserDbs = mutableListOf<UserStateDatabase>()
    private val keyAliases = mutableListOf<String>()
    private val tempRoots = mutableListOf<File>()

    private val identity = IdentityKey("https://archive.example/oa/api/v1/", "stress-user")
    private val fixedNow = Instant.parse("2026-12-08T12:00:00Z")

    @Before
    fun setUp() {
        baseContext = ApplicationProvider.getApplicationContext()
        isolated = createIsolatedTestContext(baseContext, "cachestress")
        keyAliases += isolated.keyAlias
        tempRoots += isolated.rootDir
        vault = CredentialVault(isolated.context)
        factory = DatabaseFactory(isolated.context, vault)
        sessionRuntime = SessionRuntime()
    }

    @After
    fun tearDown() {
        openSessions.forEach { runCatching { it.close() } }
        openSessions.clear()
        openHandles.forEach { runCatching { it.close() } }
        openHandles.clear()
        openPins.forEach { runCatching { it.close() } }
        openPins.clear()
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
    fun cacheDefaultIsMeasuredInBinaryMegabytes() {
        assertEquals(536_870_912L, 512L * MIB)
        assertEquals(429_496_729L, prefetchCeiling(512L * MIB))
        assertEquals(536_870_912L, DEFAULT_CACHE_LIMIT_BYTES)
        assertEquals(1_048_576L, MIB)
        assertEquals(1_024L, KIB)
        assertEquals(16_777_216L, mibToBytes(16L))
        assertEquals(13_421_772L, prefetchCeiling(16L * MIB))
    }

    @Test
    fun concurrentUnknownSizeStreamsAndMetadataTransactionsRespectOsStatHighWaterMark() = runBlocking<Unit> {
        val limit = 2L * MIB
        val stamp = sessionRuntime.activate(identity)
        val userDb = openUserState(limitBytes = limit, maxMimeMb = 1)
        val manager = createManager(userDb)
        val store = EncryptedObjectStore(identity, vault, manager)
        val ticket = manager.ticket(stamp, FetchPriority.FOREGROUND)

        val cacheDirBefore = isolated.context.cacheDir.listFiles()?.map { it.name }?.toSet().orEmpty()
        val mailCacheRoot = factory.mailCacheDir(identity)

        // Seed mail_cache.db so concurrent streams and metadata transactions contend directly.
        manager.writeMetadata(ticket, growthPages = 4) { db ->
            db.sourceDao().upsertAll(listOf(SourceEntity("src-1", "Archive", fixedNow.toEpochMilli())))
            db.mailDao().upsert(syntheticMailEntity("seed-0"))
        }

        // Phase A: 2 unknown-size encrypted streams (1.1 MiB each -> 2.2 MiB combined > 2 MiB limit)
        // racing against 6 concurrent metadata transactions.
        val inlineHighWater = AtomicLong(measurePhysicalTreeOsStat(mailCacheRoot))
        val metadataCommitted = AtomicInteger(0)

        val contentionReport = samplePhysicalPeakWhile(mailCacheRoot) {
            val streamJobs = listOf("stream-a", "stream-b").mapIndexed { idx, _ ->
                async(Dispatchers.IO) {
                    runCatching {
                        store.write(
                            ticket = ticket,
                            kind = CacheObjectKind.MIME,
                            source = unknownSizePatternStream(
                                totalBytes = 1_120 * 1_024,
                                fillByte = (0x30 + idx).toByte(),
                            ),
                        ).also {
                            val sampled = measurePhysicalTreeOsStat(mailCacheRoot)
                            inlineHighWater.accumulateAndGet(sampled, ::maxOf)
                            assertTrue("Inline Os.stat sample $sampled exceeded limit $limit", sampled <= limit)
                        }
                    }
                }
            }
            val metadataJobs = (1..6).map { batchIdx ->
                async(Dispatchers.IO) {
                    runCatching {
                        manager.writeMetadata(ticket, growthPages = 6) { db ->
                            val batch = (1..8).map { rowIdx ->
                                syntheticMailEntity(
                                    id = "meta-b$batchIdx-r$rowIdx",
                                    subject = "Concurrent metadata batch $batchIdx row $rowIdx",
                                    searchText = "Concurrent batch $batchIdx row $rowIdx " + "M".repeat(256),
                                )
                            }
                            db.mailDao().upsertAll(batch)
                            val sampled = measurePhysicalTreeOsStat(mailCacheRoot)
                            inlineHighWater.accumulateAndGet(sampled, ::maxOf)
                            assertTrue("Mid-tx Os.stat sample $sampled exceeded limit $limit", sampled <= limit)
                        }
                        metadataCommitted.incrementAndGet()
                    }
                }
            }

            val streamResults = streamJobs.awaitAll()
            val metadataResults = metadataJobs.awaitAll()

            val streamSuccesses = streamResults.count { it.isSuccess }
            val streamFailures = streamResults.mapNotNull { it.exceptionOrNull() }
            assertTrue("At most one 1.1 MiB stream may succeed in 2 MiB budget (got $streamSuccesses)", streamSuccesses <= 1)
            assertTrue("Expected at least one stream budget rejection", streamFailures.isNotEmpty())
            streamFailures.forEach { failure ->
                assertTrue(
                    "Expected AppFailureException(Limit), got $failure",
                    failure is AppFailureException && failure.failure == AppFailure.Limit,
                )
            }
            metadataResults.mapNotNull { it.exceptionOrNull() }.forEach { failure ->
                assertTrue(
                    "Metadata tx failure under contention must be Limit, got $failure",
                    failure is AppFailureException && failure.failure == AppFailure.Limit,
                )
            }
            assertTrue("Expected at least one metadata transaction to commit", metadataCommitted.get() >= 1)
        }

        val overallPeakA = maxOf(contentionReport.peakBytes, inlineHighWater.get())
        assertTrue("Before Os.stat ${contentionReport.beforeBytes} must be <= $limit", contentionReport.beforeBytes <= limit)
        assertTrue("Peak Os.stat $overallPeakA must be <= $limit", overallPeakA <= limit)
        assertTrue("After Os.stat ${contentionReport.afterBytes} must be <= $limit", contentionReport.afterBytes <= limit)
        assertTrue("Staging dir must be empty after stream contention", manager.cacheFiles.stagingDir.listFiles().orEmpty().isEmpty())
        val usageAfterA = manager.usage()
        assertEquals(0L, usageAfterA.reserved)
        assertTrue("Reported usage ${usageAfterA.usedBytes} must be <= $limit", usageAfterA.usedBytes <= limit)
        assertTrue(
            "Reported usage ${usageAfterA.usedBytes} must never undercount Os.stat ${contentionReport.afterBytes}",
            usageAfterA.usedBytes >= contentionReport.afterBytes,
        )

        // Phase B: Clear uncommitted objects and run 2 unknown-size streams (512 KiB each) + 4 metadata
        // transactions that together FIT in 2 MiB; all must succeed concurrently without double-counting.
        manager.cacheFiles.objectsDir.listFiles()?.forEach { it.delete() }
        manager.reconcile()

        val fitReport = samplePhysicalPeakWhile(mailCacheRoot) {
            val streamJobs = listOf(0x41.toByte(), 0x42.toByte()).map { fill ->
                async(Dispatchers.IO) {
                    store.write(
                        ticket = ticket,
                        kind = CacheObjectKind.MIME,
                        source = unknownSizePatternStream(totalBytes = 512 * 1_024, fillByte = fill),
                    )
                }
            }
            val metaJobs = (1..4).map { idx ->
                async(Dispatchers.IO) {
                    manager.writeMetadata(ticket, growthPages = 4) { db ->
                        db.mailDao().upsert(syntheticMailEntity("fit-meta-$idx", subject = "Fit $idx"))
                    }
                }
            }
            val writtenIds = streamJobs.awaitAll()
            metaJobs.awaitAll()
            assertEquals(2, writtenIds.size)
            writtenIds.forEach { id ->
                assertEquals(512L * KIB, store.verify(id, CacheObjectKind.MIME).plaintextLength)
            }
        }
        assertTrue("Fit phase peak ${fitReport.peakBytes} must be <= $limit", fitReport.peakBytes <= limit)
        assertTrue("Fit phase after ${fitReport.afterBytes} must be <= $limit", fitReport.afterBytes <= limit)
        assertEquals(0L, manager.usage().reserved)

        val cacheDirAfter = isolated.context.cacheDir.listFiles()?.map { it.name }?.toSet().orEmpty()
        assertEquals("Managed cache writes must never spill into context.cacheDir", cacheDirBefore, cacheDirAfter)
    }

    @Test
    fun sixteenMiBBudgetEnforcesDistinctForegroundAndBackgroundEvictionSetsAcrossPhases() = runBlocking<Unit> {
        val limit = 16L * MIB
        val bgCeiling = prefetchCeiling(limit) // 13,421,772 bytes (~12.80 MiB)
        val stamp = sessionRuntime.activate(identity)
        val userDb = openUserState(limitBytes = limit, maxMimeMb = 5)
        val manager = createManager(userDb)
        val store = EncryptedObjectStore(identity, vault, manager)
        val committer = CacheCommitter(identity, manager, store)
        val mailCacheRoot = factory.mailCacheDir(identity)

        val fgTicket = manager.ticket(stamp, FetchPriority.FOREGROUND)
        val pfTicket = manager.ticket(stamp, FetchPriority.PREFETCH)

        // Seed 3 distinct eviction categories: pinned (3 MiB), opened (2 x 3 MiB), unopened-prefetch (2 x 1.5 MiB).
        // Combined ~12.2 MiB < 12.80 MiB prefetch ceiling.
        manager.writeMetadata(fgTicket, growthPages = 8) { db ->
            db.mailDao().upsertAll(
                listOf(
                    syntheticMailEntity(
                        id = "m-pinned",
                        openedByUser = true,
                        prefetchedAtMillis = null,
                        sentAt = Instant.ofEpochMilli(1_000L),
                        lastAccessMillis = 500L,
                    ),
                    syntheticMailEntity(
                        id = "m-opened-old",
                        openedByUser = true,
                        prefetchedAtMillis = null,
                        sentAt = Instant.ofEpochMilli(1_000L),
                        lastAccessMillis = 1_000L,
                    ),
                    syntheticMailEntity(
                        id = "m-opened-new",
                        openedByUser = true,
                        prefetchedAtMillis = null,
                        sentAt = Instant.ofEpochMilli(5_000L),
                        lastAccessMillis = 5_000L,
                    ),
                    syntheticMailEntity(
                        id = "m-pf-old",
                        openedByUser = false,
                        prefetchedAtMillis = 2_000L,
                        sentAt = Instant.ofEpochMilli(2_000L),
                        lastAccessMillis = 2_000L,
                    ),
                    syntheticMailEntity(
                        id = "m-pf-new",
                        openedByUser = false,
                        prefetchedAtMillis = 4_000L,
                        sentAt = Instant.ofEpochMilli(4_000L),
                        lastAccessMillis = 4_000L,
                    ),
                ),
            )
        }

        val pinnedMime = commitSyntheticObject(committer, store, fgTicket, "m-pinned", 3 * 1_024 * 1_024, 0x11)
        val openedOldMime = commitSyntheticObject(committer, store, fgTicket, "m-opened-old", 3 * 1_024 * 1_024, 0x22)
        val openedNewMime = commitSyntheticObject(committer, store, fgTicket, "m-opened-new", 3 * 1_024 * 1_024, 0x33)
        val pfOldMime = commitSyntheticObject(committer, store, pfTicket, "m-pf-old", 1_536 * 1_024, 0x44)
        val pfNewMime = commitSyntheticObject(committer, store, pfTicket, "m-pf-new", 1_536 * 1_024, 0x55)

        val initialOsStat = measurePhysicalTreeOsStat(mailCacheRoot)
        assertTrue("Initial physical usage $initialOsStat must be <= bgCeiling $bgCeiling", initialOsStat <= bgCeiling)
        assertTrue("Initial usage ${manager.usage().usedBytes} must be <= bgCeiling $bgCeiling", manager.usage().usedBytes <= bgCeiling)

        val pin = manager.pin(MailKey(identity, "m-pinned")).also { openPins += it }
        try {
            // Phase 1 (Background eviction set): 1.5 MiB PREFETCH write pushes over 80% ceiling.
            // Must evict ONLY oldest unopened-prefetch (m-pf-old); m-pf-new, opened, and pinned stay intact.
            val phase1Report = samplePhysicalPeakWhile(mailCacheRoot) {
                manager.writeMetadata(pfTicket, growthPages = 4) { db ->
                    db.mailDao().upsert(
                        syntheticMailEntity(
                            id = "m-pf-incoming",
                            openedByUser = false,
                            prefetchedAtMillis = 6_000L,
                            sentAt = Instant.ofEpochMilli(6_000L),
                            lastAccessMillis = 6_000L,
                        ),
                    )
                }
                val incomingPfMime = commitSyntheticObject(
                    committer,
                    store,
                    pfTicket,
                    "m-pf-incoming",
                    1_536 * 1_024,
                    0x66,
                )
                assertTrue(store.objectFile(incomingPfMime).exists())
            }
            assertTrue("Phase 1 peak ${phase1Report.peakBytes} must be <= limit $limit", phase1Report.peakBytes <= limit)
            assertTrue("Phase 1 post usage ${manager.usage().usedBytes} must be <= bgCeiling $bgCeiling", manager.usage().usedBytes <= bgCeiling)
            assertFalse("Background prefetch must evict oldest unopened-prefetch (m-pf-old)", store.objectFile(pfOldMime).exists())
            assertTrue("Newer unopened-prefetch (m-pf-new) must survive", store.objectFile(pfNewMime).exists())
            assertTrue("Opened old mail must NOT be evicted by prefetch", store.objectFile(openedOldMime).exists())
            assertTrue("Opened new mail must NOT be evicted by prefetch", store.objectFile(openedNewMime).exists())
            assertTrue("Pinned mail must NOT be evicted by prefetch", store.objectFile(pinnedMime).exists())

            // Phase 2 (Background boundary): 4.0 MiB PREFETCH write cannot fit under 80% ceiling even
            // after evicting all remaining unopened-prefetch (9.2 MiB opened+pinned + 4 MiB > 12.8 MiB).
            // Must be rejected with Limit and MUST NOT evict opened or pinned entries.
            val phase2Report = samplePhysicalPeakWhile(mailCacheRoot) {
                val denied = expectThrowable(AppFailureException::class.java) {
                    store.write(
                        ticket = pfTicket,
                        kind = CacheObjectKind.MIME,
                        source = unknownSizePatternStream(totalBytes = 4 * 1_024 * 1_024, fillByte = 0x77),
                    )
                }
                assertEquals(AppFailure.Limit, denied.failure)
                assertEquals(LimitCause.CACHE_BUDGET, denied.limitCause)
            }
            assertTrue("Phase 2 peak ${phase2Report.peakBytes} must be <= limit $limit", phase2Report.peakBytes <= limit)
            assertTrue("Opened old mail must remain protected from prefetch", store.objectFile(openedOldMime).exists())
            assertTrue("Opened new mail must remain protected from prefetch", store.objectFile(openedNewMime).exists())
            assertTrue("Pinned mail must remain protected from prefetch", store.objectFile(pinnedMime).exists())
            assertEquals(0L, manager.usage().reserved)

            // Phase 3 (Foreground eviction set): 8.0 MiB FOREGROUND write uses full 16 MiB budget AND
            // may evict unpinned opened entries in LRU order (m-opened-old before m-opened-new),
            // while NEVER evicting m-pinned.
            val phase3Report = samplePhysicalPeakWhile(mailCacheRoot) {
                val fgLargeMime = store.write(
                    ticket = fgTicket,
                    kind = CacheObjectKind.MIME,
                    source = unknownSizePatternStream(totalBytes = 8 * 1_024 * 1_024, fillByte = 0x7A),
                )
                assertTrue(store.objectFile(fgLargeMime).exists())
                assertEquals(8L * MIB, store.verify(fgLargeMime, CacheObjectKind.MIME).plaintextLength)
            }
            assertTrue("Phase 3 peak ${phase3Report.peakBytes} must be <= limit $limit", phase3Report.peakBytes <= limit)
            assertTrue("Phase 3 after ${phase3Report.afterBytes} must be <= limit $limit", phase3Report.afterBytes <= limit)
            assertFalse("Foreground must evict oldest opened LRU mail (m-opened-old)", store.objectFile(openedOldMime).exists())
            assertTrue("More recently accessed opened mail (m-opened-new) must survive", store.objectFile(openedNewMime).exists())
            assertTrue("Pinned mail must remain protected from foreground eviction", store.objectFile(pinnedMime).exists())
            assertEquals(3L * MIB, store.verify(pinnedMime, CacheObjectKind.MIME).plaintextLength)
        } finally {
            pin.close()
        }
        assertEquals(0L, manager.usage().reserved)
        assertTrue(manager.usage().usedBytes <= limit)
    }

    @Test
    fun budgetReductionBlockedByActiveReaderPinRetainsOldLimitAndSucceedsAfterClose() = runBlocking<Unit> {
        val initialLimit = 8L * MIB
        val reducedLimit = 3L * MIB
        val stamp = sessionRuntime.activate(identity)
        val userDb = openUserState(limitBytes = initialLimit, maxMimeMb = 1)
        val manager = createManager(userDb)
        val store = EncryptedObjectStore(identity, vault, manager)
        val committer = CacheCommitter(identity, manager, store)
        val maintenance = DefaultCacheMaintenance(identity, userDb, manager, store)
        val readStore = DefaultReadStateStore(identity, fixedNow.minusSeconds(3600), userDb)
        val handle = createStorageHandle(userDb, manager, store, committer, maintenance)

        // Commit a ~3.7 MiB body (2.1 MiB MIME + 1.6 MiB embedded attachment, tiny searchText)
        // through real DefaultBodyRepository so we hold a genuine ReadingSession CachePin.
        val readingMimeBytes = syntheticMultipartMimeWithAttachment(
            subject = "Pinned Reading Mail",
            plainBody = "Pinned body readable while limit reduction is blocked",
            htmlBody = "<p>Pinned reading HTML</p>",
            attachmentSizeBytes = 1_600 * 1_024,
        )
        val bodyRepo = DefaultBodyRepository(
            mailRepository = syntheticMimeMailRepository(handle, mapOf("m-reading" to readingMimeBytes)),
            currentStamp = { sessionRuntime.current.value!! },
            storageHandleFor = { handle },
        )

        val fgTicket = manager.ticket(stamp, FetchPriority.FOREGROUND)
        manager.writeMetadata(fgTicket, growthPages = 6) { db ->
            db.mailDao().upsertAll(
                listOf(
                    syntheticMailEntity("m-reading", openedByUser = true, lastAccessMillis = 2_000L),
                    syntheticMailEntity("m-evictable", openedByUser = false, prefetchedAtMillis = 1_000L, lastAccessMillis = 1_000L),
                ),
            )
        }
        val evictableMime = commitSyntheticObject(committer, store, fgTicket, "m-evictable", 2_000 * 1_024, 0x29)

        // Open real foreground ReadingSession (which acquires CachePin for m-reading).
        val readingSession = ReadingSession.openForeground(
            key = MailKey(identity, "m-reading"),
            bodyRepository = bodyRepo,
            readStateStore = readStore,
            storageHandleFor = { handle },
            currentStamp = { sessionRuntime.current.value!! },
        ).also { openSessions += it }

        assertTrue("Active reading session must hold CachePin", manager.isPinned(MailKey(identity, "m-reading")))

        val previewBlocked = maintenance.previewLimit(reducedLimit)
        assertTrue("Expected positive reclaimBytes, got ${previewBlocked.reclaimBytes}", previewBlocked.reclaimBytes > 0L)
        assertFalse(previewBlocked.belowMinimumFootprint)
        assertFalse(previewBlocked.prefetchLimitConflict)

        val blockedResult = maintenance.applyLimit(previewBlocked, confirmed = true)
        assertEquals(LimitChangeResult.NEEDS_CLOSE_READERS, blockedResult)
        assertEquals("Old limit must be retained when blocked by active reader pin", initialLimit, userDb.cachePolicyDao().get()!!.limitBytes)
        assertTrue(
            "Currently open reading content must stay readable while pinned",
            readingSession.bodyHandle.readPlainText()!!.contains("Pinned body readable"),
        )
        assertFalse("Unpinned evictable entry should have been reclaimed during attempt", store.objectFile(evictableMime).exists())

        // Close the reader session -> pin released -> fresh preview + reduction succeeds cleanly.
        readingSession.close()
        assertFalse(manager.isPinned(MailKey(identity, "m-reading")))

        val previewAfterClose = maintenance.previewLimit(reducedLimit)
        val appliedResult = maintenance.applyLimit(previewAfterClose, confirmed = true)
        assertEquals(LimitChangeResult.APPLIED, appliedResult)
        assertEquals(reducedLimit, userDb.cachePolicyDao().get()!!.limitBytes)
        assertTrue("Usage after reduction must be <= $reducedLimit", manager.usage().usedBytes <= reducedLimit)
        assertTrue("Os.stat after reduction must be <= $reducedLimit", measurePhysicalTreeOsStat(factory.mailCacheDir(identity)) <= reducedLimit)
    }

    @Test
    fun dbWalIndexGcmTagsAndStagingAreFullyAccountedWithPreTransactionReservation() = runBlocking<Unit> {
        val limit = 2L * MIB
        val stamp = sessionRuntime.activate(identity)
        val userDb = openUserState(limitBytes = limit, maxMimeMb = 1)
        val manager = createManager(userDb)
        val store = EncryptedObjectStore(identity, vault, manager)
        val faults = FaultInjector()
        val faultManager = FaultInjectingCacheManager(manager, faults)
        val ticket = faultManager.ticket(stamp, FetchPriority.FOREGROUND)
        val mailCacheRoot = factory.mailCacheDir(identity)

        // 1. Multi-record encrypted object: physical content must include GCM headers, 16-byte tags, trailer, and block rounding.
        val plaintextBytes = 192 * 1_024 // 3 x 64 KiB records
        val encId = store.write(
            ticket = ticket,
            kind = CacheObjectKind.MIME,
            source = unknownSizePatternStream(plaintextBytes, 0x55),
        )
        val verifiedEnc = store.verify(encId, CacheObjectKind.MIME)
        assertEquals(plaintextBytes.toLong(), verifiedEnc.plaintextLength)
        assertTrue(
            "Encrypted physical bytes (${verifiedEnc.physicalBytes}) must exceed raw plaintext ($plaintextBytes) due to header/GCM tags/trailer/blocks",
            verifiedEnc.physicalBytes > plaintextBytes.toLong(),
        )
        val usageAfterObj = manager.usage()
        assertTrue(usageAfterObj.content >= verifiedEnc.physicalBytes)
        assertEquals(0L, usageAfterObj.reserved)

        // 2. WriteFaultPoint.AFTER_RESERVE: fault immediately after reserving releases reservation cleanly with zero leak.
        faults.armThrow(WriteFaultPoint.AFTER_RESERVE) { IOException("Fault after reserve") }
        expectThrowable(IOException::class.java) {
            faultManager.reserve(ticket, 256L * KIB).close()
        }
        assertEquals(1, faults.hitCount(WriteFaultPoint.AFTER_RESERVE))
        assertEquals("Reservation must be released to 0 after AFTER_RESERVE fault", 0L, manager.usage().reserved)

        // 3. Indexed metadata batch writes + WAL / SHM / cache_spill accounting under pre-transaction reservation.
        val rows = (1..80).map { i ->
            syntheticMailEntity(
                id = "acct-mail-%03d".format(i),
                subject = "Accounting Subject #$i " + "S".repeat(300),
                sentAt = fixedNow.minusSeconds(i * 60L),
                lastAccessMillis = fixedNow.toEpochMilli() + i,
                searchText = "Indexed text $i " + "T".repeat(400),
            )
        }
        var observedCacheSpill = -1L
        var observedMaxPages = -1L
        val batchReport = samplePhysicalPeakWhile(mailCacheRoot) {
            manager.writeBoundedBatches(
                ticket = ticket,
                items = rows,
                growthPagesPerBatch = 32,
                validateItem = BudgetedDatabaseWriter::validateMailEntityBounds,
            ) { db, chunk ->
                val sqlDb = db.openHelper.writableDatabase
                observedCacheSpill = queryLongPragma(sqlDb, "PRAGMA cache_spill")
                observedMaxPages = queryLongPragma(sqlDb, "PRAGMA max_page_count")
                db.mailDao().upsertAll(chunk)
            }
        }
        assertEquals(0L, observedCacheSpill)
        assertTrue("max_page_count must be bounded below SQLite default", observedMaxPages in 1L until BudgetedDatabaseWriter.SQLITE_MAX_PAGE_COUNT)
        assertTrue("Batch peak ${batchReport.peakBytes} must be <= limit $limit", batchReport.peakBytes <= limit)

        // Verify WAL is truncated after commit and database + content + temporary are all accounted.
        val walFile = manager.cacheFiles.walFile
        assertTrue("WAL must be truncated after commit", !walFile.exists() || walFile.length() == 0L)
        val usageAfterDb = manager.usage()
        assertTrue("Database bytes must be > 0", usageAfterDb.database > 0L)
        assertTrue("Content bytes must be > 0", usageAfterDb.content > 0L)
        assertEquals(0L, usageAfterDb.reserved)
        assertTrue(usageAfterDb.usedBytes <= limit)

        // 4. WriteFaultPoint.BEFORE_DB_COMMIT: fault inside DB transaction rolls back cleanly, truncates WAL, releases reservation.
        faults.armThrow(WriteFaultPoint.BEFORE_DB_COMMIT) { IOException("Fault before DB commit") }
        expectThrowable(IOException::class.java) {
            faultManager.writeMetadata(ticket, growthPages = 6) { db ->
                db.mailDao().upsert(syntheticMailEntity("should-rollback"))
            }
        }
        assertEquals(1, faults.hitCount(WriteFaultPoint.BEFORE_DB_COMMIT))
        assertEquals(0L, manager.usage().reserved)
        assertTrue(!walFile.exists() || walFile.length() == 0L)
        manager.readExistingCache(stamp) { db ->
            assertNull("Rolled-back row must not persist", db.mailDao().findById("should-rollback"))
        }

        // 5. Staging reservation + DB transaction pre-reservation prevents peak overflow.
        val stagingHoldBytes = (limit - usageAfterDb.usedBytes - 64L * KIB).coerceAtLeast(64L * KIB)
        val liveStagingRes = manager.reserve(ticket, stagingHoldBytes)
        try {
            assertTrue("Staging reservation must be reflected in usage().reserved", manager.usage().reserved >= stagingHoldBytes)
            val txReport = samplePhysicalPeakWhile(mailCacheRoot) {
                val rejected = expectThrowable(AppFailureException::class.java) {
                    manager.writeMetadata(ticket, growthPages = 40) { db ->
                        db.mailDao().upsert(syntheticMailEntity("over-budget-tx"))
                    }
                }
                assertEquals(AppFailure.Limit, rejected.failure)
            }
            assertTrue("Over-budget DB tx peak ${txReport.peakBytes} must be <= limit $limit", txReport.peakBytes <= limit)
        } finally {
            liveStagingRes.close()
        }
        assertEquals(0L, manager.usage().reserved)
    }

    @Test
    fun userContentAtEightyPercentPausesBackgroundPrefetchWhileForegroundReadsWithinBudget() = runBlocking<Unit> {
        val limit = 4L * MIB
        val bgCeiling = prefetchCeiling(limit) // 3,355,443 bytes (~3.20 MiB)
        val stamp = sessionRuntime.activate(identity)
        val userDb = openUserState(limitBytes = limit, maxMimeMb = 1)
        val manager = createManager(userDb)
        val store = EncryptedObjectStore(identity, vault, manager)
        val committer = CacheCommitter(identity, manager, store)
        val maintenance = DefaultCacheMaintenance(identity, userDb, manager, store)
        val handle = createStorageHandle(userDb, manager, store, committer, maintenance)
        val mailCacheRoot = factory.mailCacheDir(identity)

        val fgTicket = manager.ticket(stamp, FetchPriority.FOREGROUND)
        manager.writeMetadata(fgTicket, growthPages = 6) { db ->
            db.mailDao().upsertAll(
                listOf(
                    syntheticMailEntity("m-user-1", openedByUser = true, lastAccessMillis = 1_000L),
                    syntheticMailEntity("m-user-2", openedByUser = true, lastAccessMillis = 2_000L),
                ),
            )
        }
        // Fill ~3.35 MiB of user-opened content (> 80% prefetch ceiling ~3.20 MiB, leaving ~650 KiB < 4 MiB).
        val userMime1 = commitSyntheticObject(committer, store, fgTicket, "m-user-1", 1_720 * 1_024, 0x1A)
        val userMime2 = commitSyntheticObject(committer, store, fgTicket, "m-user-2", 1_720 * 1_024, 0x2B)
        assertTrue(
            "Expected user content (${manager.usage().usedBytes}) > 80% prefetch ceiling ($bgCeiling)",
            manager.usage().usedBytes > bgCeiling,
        )
        assertTrue(manager.usage().usedBytes < limit)

        // Set up real PrefetchRunner + real DefaultBodyRepository against a fake API offering m-bg-1.
        val bgCandidateMime = syntheticMultipartMimeWithAttachment(
            subject = "Background Candidate",
            plainBody = "Background payload that must pause at 80%",
            htmlBody = "<p>Background payload</p>",
            attachmentSizeBytes = 64 * 1_024,
        )
        val fgCandidateMime = syntheticMultipartMimeWithAttachment(
            subject = "Foreground Candidate",
            plainBody = "Foreground payload readable inside final 20%",
            htmlBody = "<p>Foreground payload</p>",
            attachmentSizeBytes = 64 * 1_024,
        )
        val bodyRepo = DefaultBodyRepository(
            mailRepository = syntheticMimeMailRepository(
                handle = handle,
                mimes = mapOf(
                    "m-bg-1" to bgCandidateMime,
                    "m-fg-1" to fgCandidateMime,
                ),
            ),
            currentStamp = { sessionRuntime.current.value!! },
            storageHandleFor = { handle },
        )
        val fakeApi = object : OpenArchiverApi {
            override suspend fun sources(stamp: SessionStamp): List<SourceSummary> =
                listOf(SourceSummary("src-1", "Inbox"))

            override suspend fun page(
                stamp: SessionStamp,
                sourceId: String,
                page: Int,
                limit: Int,
            ): ArchivePage {
                val items = if (page == 1) {
                    listOf(
                        MailSummary(
                            key = MailKey(identity, "m-bg-1"),
                            sourceId = sourceId,
                            subject = "Background Candidate",
                            senderAddress = "bg@example.test",
                            senderName = "BG",
                            recipients = listOf("reader@example.test"),
                            sentAt = fixedNow.minusSeconds(120),
                            archivedAt = fixedNow.minusSeconds(60),
                            sizeBytes = bgCandidateMime.size.toLong(),
                            storagePath = "storage/m-bg-1",
                            attachments = AttachmentPresence.NO,
                            completeness = MetadataCompleteness.LIST,
                        ),
                    )
                } else {
                    emptyList()
                }
                return ArchivePage(items = items, total = 1L, page = page, limit = limit)
            }

            override suspend fun search(stamp: SessionStamp, query: SearchQuery): SearchPage =
                SearchPage(emptyList(), 0L, query.page, query.limit)

            override suspend fun facets(stamp: SessionStamp, field: String, query: String): List<String> =
                emptyList()
        }

        val wifiNetwork = object : NetworkEligibilityProvider {
            private val snap = NetworkSnapshot(connected = true, validated = true, wifi = true, metered = false)
            override fun currentSnapshot(): NetworkSnapshot = snap
            override fun observe(): Flow<NetworkSnapshot> = MutableStateFlow(snap).asStateFlow()
        }
        val healthyDevice = object : DeviceConditionsProvider {
            override fun currentConditions(): DeviceConditions = DeviceConditions(batteryNotLow = true, storageNotLow = true)
        }
        val runner = PrefetchRunner(
            api = fakeApi,
            bodyRepository = bodyRepo,
            storageHandleFor = { handle },
            currentStamp = { sessionRuntime.current.value },
            networkProvider = wifiNetwork,
            deviceConditionsProvider = healthyDevice,
            clock = fixedClock(fixedNow),
        )

        val settingsRev = handle.settingsRepository.observe().first().revision
        val prefetchResult = runner.run(stamp, settingsRev)
        assertEquals("Background prefetch must pause with BUDGET when user content fills 80%", PauseReason.BUDGET, prefetchResult.pauseReason)
        assertEquals(0, prefetchResult.completed)
        assertTrue("User opened mail 1 must not be evicted by paused prefetch", store.objectFile(userMime1).exists())
        assertTrue("User opened mail 2 must not be evicted by paused prefetch", store.objectFile(userMime2).exists())
        manager.readExistingCache(stamp) { db ->
            assertTrue(db.mailDao().findById("m-bg-1")?.bodyState != CacheBodyState.READY)
        }

        // Foreground reading MUST still succeed within the remaining 20% headroom of total 4 MiB budget!
        val fgReport = samplePhysicalPeakWhile(mailCacheRoot) {
            bodyRepo.ensureBody(MailKey(identity, "m-fg-1"), FetchPriority.FOREGROUND).use { fgHandle ->
                assertTrue(fgHandle.readPlainText()!!.contains("Foreground payload readable inside final 20%"))
            }
        }
        assertTrue("Foreground read peak ${fgReport.peakBytes} must be <= limit $limit", fgReport.peakBytes <= limit)
        assertTrue("User opened mail 1 remains intact inside 4 MiB total budget", store.objectFile(userMime1).exists())
        assertTrue("User opened mail 2 remains intact inside 4 MiB total budget", store.objectFile(userMime2).exists())
        assertEquals(0L, manager.usage().reserved)
    }

    @Test
    fun simulatedEnospcRejectsNewWriteWithoutCorruptingExistingCachedEntries() = runBlocking<Unit> {
        val limit = 8L * MIB
        val stamp = sessionRuntime.activate(identity)
        val userDb = openUserState(limitBytes = limit, maxMimeMb = 2)
        val mailCacheRoot = factory.mailCacheDir(identity)
        val enospcMeter = EnospcSimulatingDiskMeter(
            stagingDir = File(mailCacheRoot, CacheFiles.STAGING_DIR_NAME),
            tempDir = File(mailCacheRoot, CacheFiles.TEMP_DIR_NAME),
        )
        val manager = DefaultCacheManager(
            identity = identity,
            sessionRuntime = sessionRuntime,
            userStateDatabase = userDb,
            cacheFiles = CacheFiles(mailCacheRoot, enospcMeter),
            openMailCacheDatabase = { admission -> factory.openMailCache(identity, admission) },
        ).also { openManagers += it }
        val store = EncryptedObjectStore(identity, vault, manager)
        val committer = CacheCommitter(identity, manager, store)
        val maintenance = DefaultCacheMaintenance(identity, userDb, manager, store)
        val handle = createStorageHandle(userDb, manager, store, committer, maintenance)

        // 1. Commit a full READY mail BEFORE simulated disk-full condition.
        val ticket = manager.ticket(stamp, FetchPriority.FOREGROUND)
        manager.writeMetadata(ticket, growthPages = 6) { db ->
            db.mailDao().upsertAll(
                listOf(
                    syntheticMailEntity("m-existing", openedByUser = true),
                    syntheticMailEntity("m-enospc-target", openedByUser = false),
                ),
            )
        }
        val existingMimeBytes = "Existing-MIME-Content-Protected-From-ENOSPC".toByteArray()
        val existingHtmlBytes = "<p>Existing HTML survives ENOSPC</p>".toByteArray()
        val existingCidBytes = syntheticPngBytes()

        val existingMime = store.write(ticket, CacheObjectKind.MIME, ByteArrayInputStream(existingMimeBytes))
        val existingHtml = store.write(ticket, CacheObjectKind.HTML, ByteArrayInputStream(existingHtmlBytes))
        val existingCid = store.write(ticket, CacheObjectKind.CID, ByteArrayInputStream(existingCidBytes))
        committer.commit(
            ticket,
            StagedBody(
                key = MailKey(identity, "m-existing"),
                mime = existingMime,
                html = existingHtml,
                text = null,
                cid = mapOf("cid:ok" to existingCid),
                attachmentObjects = emptyList(),
            ),
        )

        // 2. Arm simulated ENOSPC (ErrnoException(ENOSPC)) via test PhysicalDiskMeter wrapper — never fill real disk!
        enospcMeter.armEnospc(afterStagingBytes = 64L * KIB, asStorageFailure = false)

        val objWriteError = expectThrowable(IOException::class.java) {
            store.write(
                ticket = ticket,
                kind = CacheObjectKind.MIME,
                source = unknownSizePatternStream(totalBytes = 192 * 1_024, fillByte = 0x6E),
            )
        }
        val errnoCause = objWriteError.cause as? ErrnoException
        assertNotNull("Expected ErrnoException cause for simulated ENOSPC", errnoCause)
        assertEquals(OsConstants.ENOSPC, errnoCause!!.errno)
        assertTrue("ENOSPC fault must have fired", enospcMeter.hitCount() >= 1)
        assertTrue("Staging directory must be completely cleaned up after ENOSPC", manager.cacheFiles.stagingDir.listFiles().orEmpty().isEmpty())
        assertEquals(0L, manager.usage().reserved)

        // Also verify DefaultCacheManager.writeStream into tempDir rejects with ENOSPC and cleans partial temp file.
        val tempTarget = File(manager.cacheFiles.tempDir, "enospc-temp.bin")
        val streamError = expectThrowable(IOException::class.java) {
            manager.writeStream(
                ticket = ticket,
                targetFile = tempTarget,
                source = unknownSizePatternStream(totalBytes = 192 * 1_024, fillByte = 0x6F),
            )
        }
        assertEquals(OsConstants.ENOSPC, (streamError.cause as? ErrnoException)?.errno)
        assertFalse("Partial temp file must be removed after ENOSPC", tempTarget.exists())
        assertEquals(0L, manager.usage().reserved)

        // 3. Arm fail-closed Storage failure mode and verify DefaultBodyRepository rejects new body cleanly.
        enospcMeter.armEnospc(afterStagingBytes = 64L * KIB, asStorageFailure = true)
        val largeNewMime = syntheticMultipartMimeWithAttachment(
            subject = "Blocked By ENOSPC",
            plainBody = "Should fail due to ENOSPC",
            htmlBody = "<p>Should fail</p>",
            attachmentSizeBytes = 128 * 1_024,
        )
        val bodyRepo = DefaultBodyRepository(
            mailRepository = syntheticMimeMailRepository(handle, mapOf("m-enospc-target" to largeNewMime)),
            currentStamp = { sessionRuntime.current.value!! },
            storageHandleFor = { handle },
        )
        val bodyFailure = expectThrowable(AppFailureException::class.java) {
            bodyRepo.ensureBody(MailKey(identity, "m-enospc-target"), FetchPriority.FOREGROUND)
        }
        assertEquals(AppFailure.Storage, bodyFailure.failure)
        assertTrue(manager.cacheFiles.stagingDir.listFiles().orEmpty().isEmpty())
        assertEquals(0L, manager.usage().reserved)

        // 4. Verify existing cached entries remain readable & bit-for-bit intact BOTH while ENOSPC is active and after disarm.
        assertArrayEquals(existingMimeBytes, store.open(existingMime).use { it.readBytes() })
        assertArrayEquals(existingHtmlBytes, store.open(existingHtml).use { it.readBytes() })
        assertArrayEquals(existingCidBytes, store.open(existingCid).use { it.readBytes() })

        enospcMeter.disarm()
        assertEquals(existingMimeBytes.size.toLong(), store.verify(existingMime, CacheObjectKind.MIME).plaintextLength)
        assertEquals(existingHtmlBytes.size.toLong(), store.verify(existingHtml, CacheObjectKind.HTML).plaintextLength)
        assertEquals(existingCidBytes.size.toLong(), store.verify(existingCid, CacheObjectKind.CID).plaintextLength)
        manager.readExistingCache(stamp) { db ->
            assertEquals(CacheBodyState.READY, db.mailDao().findById("m-existing")?.bodyState)
            assertEquals(CacheBodyState.METADATA_ONLY, db.mailDao().findById("m-enospc-target")?.bodyState)
        }
        Unit
    }

    @Test
    fun redProofBudgetAndEvictionAssertionsCatchBrokenImplementations() = runBlocking<Unit> {
        // RED-proof 1: A broken CacheManager fake that ignores concurrent reservations lets two
        // 600 KiB writers exceed a 1 MiB budget; our budget invariant check MUST catch it.
        val limit = 1L * MIB
        val stamp = sessionRuntime.activate(identity)
        var brokenAllocated = 0L
        val brokenManager = object : moe.flinty.oamail.cache.CacheManager {
            override suspend fun ticket(stamp: SessionStamp, priority: FetchPriority) =
                moe.flinty.oamail.cache.CacheTicket(stamp, 1L, priority)

            override suspend fun reserve(ticket: moe.flinty.oamail.cache.CacheTicket, bytes: Long) =
                object : moe.flinty.oamail.cache.Reservation {
                    override val ticket = ticket
                    override val reservedBytes = bytes
                    override val remainingBytes = bytes
                    override fun close() = Unit
                }

            override suspend fun <T> writeMetadata(
                ticket: moe.flinty.oamail.cache.CacheTicket,
                growthPages: Int,
                block: suspend (moe.flinty.oamail.cache.MailCacheDatabase) -> T,
            ): T = throw UnsupportedOperationException()

            override suspend fun pin(key: MailKey) = object : CachePin {
                override val key = key
                override fun close() = Unit
            }

            override suspend fun usage() = moe.flinty.oamail.cache.CacheUsage(
                database = 0L,
                content = brokenAllocated,
                temporary = 0L,
                reserved = 0L, // Bug: never tracks active concurrent reservations!
                limit = limit,
            )
        }
        val fakeTicket = brokenManager.ticket(stamp, FetchPriority.FOREGROUND)
        val res1 = brokenManager.reserve(fakeTicket, 600L * KIB)
        val res2 = brokenManager.reserve(fakeTicket, 600L * KIB)
        // Both concurrent writers observe usage().reserved == 0 before either flushes, so both commit
        // 600 KiB -> 1,200 KiB > 1 MiB.
        val observedUsed1 = brokenManager.usage().usedBytes
        val observedUsed2 = brokenManager.usage().usedBytes
        if (observedUsed1 + 600L * KIB <= limit) brokenAllocated += 600L * KIB
        if (observedUsed2 + 600L * KIB <= limit) brokenAllocated += 600L * KIB
        res1.close()
        res2.close()
        expectThrowable(AssertionError::class.java) {
            val u = brokenManager.usage()
            assertTrue("Expected usage ${u.usedBytes} <= $limit", u.usedBytes <= limit)
        }

        // RED-proof 2: Real evictionOrder() protects opened & pinned entries on PREFETCH, while a
        // broken comparator that ignores opened/pinned flags is caught by our assertion.
        val entries = listOf(
            EvictionEntry("m-pinned", 100L, opened = true, prefetched = false, age = 1L, pinned = true),
            EvictionEntry("m-opened", 100L, opened = true, prefetched = false, age = 2L, pinned = false),
            EvictionEntry("m-pf", 100L, opened = false, prefetched = true, age = 3L, pinned = false),
        )
        val realPrefetchEvictions = moe.flinty.oamail.cache.evictionOrder(entries, FetchPriority.PREFETCH)
        assertTrue(realPrefetchEvictions.none { it.pinned || it.opened })
        assertEquals(listOf("m-pf"), realPrefetchEvictions.map { it.id })

        val brokenPrefetchEvictions = entries.sortedBy { it.age }
        expectThrowable(AssertionError::class.java) {
            assertTrue(
                "PREFETCH eviction must exclude pinned and opened entries",
                brokenPrefetchEvictions.none { it.pinned || it.opened },
            )
        }

        // RED-proof 3: A broken CacheMaintenance fake that applies a limit drop while a reader pin
        // is active is caught by our NEEDS_CLOSE_READERS + retained-limit assertions.
        var brokenLimit = 8L * MIB
        val brokenMaintenance = object : moe.flinty.oamail.cache.CacheMaintenance {
            override suspend fun previewLimit(bytes: Long) =
                moe.flinty.oamail.cache.LimitChangePreview(bytes, reclaimBytes = 4L * MIB, generation = 1L)

            override suspend fun applyLimit(
                preview: moe.flinty.oamail.cache.LimitChangePreview,
                confirmed: Boolean,
            ): LimitChangeResult {
                // Bug: ignores active pins and overwrites limitBytes!
                brokenLimit = preview.requestedBytes
                return LimitChangeResult.APPLIED
            }

            override suspend fun clearAttachments() =
                moe.flinty.oamail.cache.ClearAttachmentsResult(0L, 0L)

            override suspend fun clearMailCache() = Unit
        }
        val preview = brokenMaintenance.previewLimit(3L * MIB)
        val brokenApply = brokenMaintenance.applyLimit(preview, confirmed = true)
        expectThrowable(AssertionError::class.java) {
            assertEquals(LimitChangeResult.NEEDS_CLOSE_READERS, brokenApply)
            assertEquals(8L * MIB, brokenLimit)
        }
        Unit
    }

    private suspend fun openUserState(
        limitBytes: Long,
        maxMimeMb: Int = 5,
    ): UserStateDatabase {
        val db = factory.openUserState(identity)
        openUserDbs += db
        db.cachePolicyDao().upsert(CachePolicyEntity(id = 1, limitBytes = limitBytes, cacheGeneration = 1L))
        db.preferencesDao().upsert(PreferencesEntity(id = 1, prefetchMaxMimeMb = maxMimeMb))
        return db
    }

    private fun createManager(userDb: UserStateDatabase): DefaultCacheManager =
        DefaultCacheManager(
            identity = identity,
            sessionRuntime = sessionRuntime,
            userStateDatabase = userDb,
            databaseFactory = factory,
        ).also { openManagers += it }

    private fun createStorageHandle(
        userDb: UserStateDatabase,
        manager: DefaultCacheManager,
        store: EncryptedObjectStore,
        committer: CacheCommitter,
        maintenance: DefaultCacheMaintenance,
    ): IdentityStorageHandle = IdentityStorageHandle(
        identity = identity,
        userStateDatabase = userDb,
        cacheManager = manager,
        objectStore = store,
        committer = committer,
        recovery = moe.flinty.oamail.cache.CacheRecovery(identity, userDb, manager, store),
        maintenance = maintenance,
        settingsRepository = DefaultSettingsRepository(identity, userDb),
        prefetchResultStore = DefaultPrefetchResultStore(identity, userDb),
    )

    private suspend fun commitSyntheticObject(
        committer: CacheCommitter,
        store: EncryptedObjectStore,
        ticket: moe.flinty.oamail.cache.CacheTicket,
        mailId: String,
        sizeBytes: Int,
        fillByte: Byte,
    ): ObjectId {
        val objId = store.write(
            ticket = ticket,
            kind = CacheObjectKind.MIME,
            source = unknownSizePatternStream(totalBytes = sizeBytes, fillByte = fillByte),
        )
        committer.commit(
            ticket,
            StagedBody(
                key = MailKey(identity, mailId),
                mime = objId,
                html = null,
                text = null,
                cid = emptyMap(),
                attachmentObjects = emptyList(),
            ),
        )
        return objId
    }

    private fun syntheticMimeMailRepository(
        handle: IdentityStorageHandle,
        mimes: Map<String, ByteArray>,
    ): MailRepository = object : MailRepository {
        override fun list(query: ListQuery): Flow<MailWindow> = emptyFlow()
        override suspend fun loadNext() = Unit
        override suspend fun refresh() = Unit
        override suspend fun retryFailed() = Unit
        override suspend fun fetchMime(key: MailKey, priority: FetchPriority): FetchedMime {
            val stamp = sessionRuntime.current.value!!
            val ticket = handle.cacheManager.ticket(stamp, priority)
            val raw = mimes[key.id] ?: throw AppFailureException(AppFailure.ResourceUnconfirmed)
            val mimeObjId = handle.objectStore.write(
                ticket = ticket,
                kind = CacheObjectKind.MIME,
                source = ByteArrayInputStream(raw),
            )
            val summary = MailSummary(
                key = key,
                sourceId = "src-1",
                subject = "Synthetic ${key.id}",
                senderAddress = "sender@example.test",
                senderName = "Sender",
                recipients = listOf("reader@example.test"),
                sentAt = fixedNow.minusSeconds(60),
                archivedAt = fixedNow.minusSeconds(30),
                sizeBytes = raw.size.toLong(),
                storagePath = "storage/${key.id}",
                attachments = AttachmentPresence.NO,
                completeness = MetadataCompleteness.DETAIL,
            )
            handle.cacheManager.writeMetadata(ticket, growthPages = 6) { db ->
                if (db.mailDao().findById(key.id) == null) {
                    db.mailDao().upsert(syntheticMailEntity(key.id, subject = summary.subject ?: key.id))
                }
            }
            return FetchedMime(
                ticket = ticket,
                metadata = summary,
                attachments = emptyList(),
                objectId = mimeObjId,
            )
        }
    }

    private fun queryLongPragma(db: androidx.sqlite.db.SupportSQLiteDatabase, sql: String): Long =
        db.query(sql).use { cursor ->
            assertTrue(cursor.moveToFirst())
            cursor.getLong(0)
        }

    private fun fixedClock(instant: Instant): Clock = object : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = this
        override fun instant(): Instant = instant
    }
}
