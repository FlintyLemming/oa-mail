package moe.flinty.oamail.mail

import java.io.IOException
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import moe.flinty.oamail.cache.BudgetedDatabaseWriter
import moe.flinty.oamail.cache.CacheManager
import moe.flinty.oamail.cache.CachePin
import moe.flinty.oamail.cache.CacheTicket
import moe.flinty.oamail.cache.CacheUsage
import moe.flinty.oamail.cache.MailCacheDatabase
import moe.flinty.oamail.cache.Reservation
import moe.flinty.oamail.connection.StaleSessionException
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.AttachmentPresence
import moe.flinty.oamail.core.FetchPriority
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.core.SessionStamp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class MergedSourcePagerTest {
    private val identity = IdentityKey("https://archive.example/api/v1/", "u1")
    private val stamp = SessionStamp(identity, 1L)

    private fun mail(
        id: String,
        sentSeconds: Long?,
        sourceId: String = "s1",
        subject: String? = null,
    ): MailSummary = MailSummary(
        key = MailKey(identity, id),
        sourceId = sourceId,
        subject = subject,
        senderAddress = null,
        senderName = null,
        recipients = emptyList(),
        sentAt = sentSeconds?.let(Instant::ofEpochSecond),
        archivedAt = null,
        sizeBytes = null,
        storagePath = null,
        attachments = AttachmentPresence.UNKNOWN,
        completeness = MetadataCompleteness.LIST,
    )

    private fun archive(
        items: List<MailSummary>,
        page: Int,
        limit: Int = 2,
        total: Long = 4L,
    ): ArchivePage = ArchivePage(items = items, total = total, page = page, limit = limit)

    @Test
    fun mergedRecordsUseServerIdNotMessageId() = runTest {
        val a = listOf(mail("same", 30, "a"), mail("a", 10, "a"))
        val b = listOf(mail("other-copy", 25, "b"), mail("same", 30, "b"))
            .sortedByDescending { it.sentAt }
        val pages = mapOf("a" to a, "b" to b)
        val pager = MergedSourcePager(listOf("a", "b")) { source, page, limit ->
            ArchivePage(if (page == 1) pages.getValue(source) else emptyList(), 2, page, limit)
        }
        assertEquals(listOf("same", "other-copy", "a"), pager.next(3).items.map { it.key.id })
    }

    @Test
    fun threeSourceMergeFetchesOnlyNeededHeadPagesAndNeverScansToEnd() = runTest {
        val data = mapOf(
            "a" to listOf(
                listOf(mail("a1", 100, "a"), mail("a2", 90, "a")),
                listOf(mail("a3", 85, "a"), mail("a4", 10, "a")),
                listOf(mail("a5", 2, "a"), mail("a6", 1, "a")),
            ),
            "b" to listOf(
                listOf(mail("b1", 80, "b"), mail("b2", 70, "b")),
                listOf(mail("b3", 60, "b"), mail("b4", 50, "b")),
            ),
            "c" to listOf(
                listOf(mail("c1", 40, "c"), mail("c2", 30, "c")),
                listOf(mail("c3", 20, "c"), mail("c4", 5, "c")),
            ),
        )
        val calls = mutableListOf<Pair<String, Int>>()
        val pager = MergedSourcePager(listOf("a", "b", "c"), pageSize = 2) { source, page, limit ->
            calls += source to page
            val sourcePages = data.getValue(source)
            val total = sourcePages.sumOf { it.size }.toLong()
            val pageItems = sourcePages.getOrElse(page - 1) { emptyList() }
            archive(pageItems, page, limit, total)
        }

        // Requesting 2 items should load ONLY page 1 of each source (never page 2).
        val first = pager.next(2)
        assertEquals(listOf("a1", "a2"), first.items.map { it.key.id })
        assertTrue(first.orderingComplete)
        assertFalse(first.endReached)
        assertTrue(first.failedSources.isEmpty())
        assertEquals(listOf("a" to 1, "b" to 1, "c" to 1), calls)

        // Requesting 2 more refills ONLY source 'a' page 2 (because a3=85 > b1=80), never b:2 or c:2!
        val second = pager.next(2)
        assertEquals(listOf("a1", "a2", "a3", "b1"), second.items.map { it.key.id })
        assertEquals(listOf("a" to 1, "b" to 1, "c" to 1, "a" to 2), calls)
        assertFalse(second.endReached)
        assertTrue(second.orderingComplete)
    }

    @Test
    fun nextTwentyOnLargeHistoryOnlyFetchesRequiredHeadWindow() = runTest {
        val pageCounts = mutableMapOf<String, Int>()
        val pager = MergedSourcePager(listOf("s1", "s2", "s3"), pageSize = 10) { source, page, limit ->
            pageCounts[source] = (pageCounts[source] ?: 0) + 1
            // Each source has 100 pages (1000 items).
            val base = when (source) {
                "s1" -> 10_000L
                "s2" -> 9_995L
                else -> 5_000L
            }
            val start = (page - 1) * limit
            val items = (0 until limit).map { i ->
                val idx = start + i
                mail("$source-$idx", base - idx * 2L, source)
            }
            ArchivePage(items, total = 1_000L, page = page, limit = limit)
        }

        val window = pager.next(20)
        assertEquals(20, window.items.size)
        assertTrue(window.orderingComplete)
        assertFalse(window.endReached)
        // s1 and s2 each need at most 2 pages; s3 only needs page 1 (never scanned to page 100).
        assertTrue((pageCounts["s1"] ?: 0) <= 2)
        assertTrue((pageCounts["s2"] ?: 0) <= 2)
        assertEquals(1, pageCounts["s3"])
    }

    @Test
    fun handlesEmptySourcesAndManySourcesWithStableTimestampTieBreak() = runTest {
        val emptyPager = MergedSourcePager(emptyList()) { _, _, _ ->
            fail("Must not load pages for empty sources")
            ArchivePage(emptyList(), 0, 1, 50)
        }
        val emptyWindow = emptyPager.next(20)
        assertTrue(emptyWindow.items.isEmpty())
        assertTrue(emptyWindow.endReached)
        assertTrue(emptyWindow.orderingComplete)
        assertTrue(emptyWindow.failedSources.isEmpty())

        // 12 sources with same-timestamp ties break deterministically by id ascending.
        val sourceIds = (1..12).map { "src-$it" }
        val manyPager = MergedSourcePager(sourceIds, pageSize = 5) { source, page, limit ->
            if (page > 1) {
                ArchivePage(emptyList(), 1, page, limit)
            } else {
                val id = if (source == "src-1" || source == "src-2") "tie-$source" else "mail-$source"
                val ts = if (source == "src-1" || source == "src-2") 500L else 100L + source.removePrefix("src-").toLong()
                ArchivePage(listOf(mail(id, ts, source)), 1, 1, limit)
            }
        }
        val merged = manyPager.next(20)
        assertEquals(12, merged.items.size)
        assertEquals(listOf("tie-src-1", "tie-src-2"), merged.items.take(2).map { it.key.id })
        assertTrue(merged.endReached)
        assertTrue(merged.orderingComplete)
    }

    @Test
    fun partialSourceFailureEmitsSuccessfulDataAndRetryReloadsOnlyFailedSource() = runTest {
        val failB = AtomicBoolean(true)
        val calls = mutableMapOf<String, Int>()
        val pager = MergedSourcePager(listOf("a", "b", "c"), pageSize = 2) { source, page, limit ->
            calls[source] = (calls[source] ?: 0) + 1
            when (source) {
                "a" -> if (page == 1) archive(listOf(mail("a1", 100, "a"), mail("a2", 70, "a")), 1, limit, 2)
                else archive(emptyList(), page, limit, 2)
                "b" -> {
                    if (failB.get()) throw IOException("transient b failure")
                    if (page == 1) archive(listOf(mail("b1", 95, "b"), mail("b2", 75, "b")), 1, limit, 3)
                    else if (page == 2) archive(listOf(mail("b3", 50, "b")), 2, limit, 3)
                    else archive(emptyList(), page, limit, 3)
                }
                else -> if (page == 1) archive(listOf(mail("c1", 80, "c"), mail("c2", 60, "c")), 1, limit, 2)
                else archive(emptyList(), page, limit, 2)
            }
        }

        val partial = pager.next(3)
        assertEquals(listOf("a1", "c1", "a2"), partial.items.map { it.key.id })
        assertEquals(setOf("b"), partial.failedSources)
        assertFalse(partial.orderingComplete)
        assertFalse(partial.endReached)
        assertEquals(mapOf("a" to 1, "b" to 1, "c" to 1), calls)

        // Retry reloads ONLY 'b' (page 1 ok + page 2 check to confirm no more items > tail 70),
        // never reloading 'a' or 'c', and merges newer items (b1=95, b2=75) in order!
        failB.set(false)
        val recovered = pager.retryFailed()
        assertEquals(mapOf("a" to 1, "b" to 3, "c" to 1), calls)
        assertTrue(recovered.failedSources.isEmpty())
        assertTrue(recovered.orderingComplete)
        assertFalse(recovered.endReached)
        assertEquals(listOf("a1", "b1", "c1", "b2", "a2"), recovered.items.map { it.key.id })

        // Finishing the remaining items reaches endReached=true.
        val rest = pager.next(10)
        assertEquals(listOf("a1", "b1", "c1", "b2", "a2", "c2", "b3"), rest.items.map { it.key.id })
        assertTrue(rest.endReached)
        assertTrue(rest.orderingComplete)
    }

    @Test
    fun pageTwoOffsetShiftDuplicateIsDeduplicatedWithoutShortDelivery() = runTest {
        val pager = MergedSourcePager(listOf("a"), pageSize = 2) { _, page, limit ->
            when (page) {
                1 -> archive(listOf(mail("m1", 30), mail("m2", 20)), page = 1, limit = limit, total = 4)
                2 -> archive(listOf(mail("m2", 20), mail("m3", 10)), page = 2, limit = limit, total = 4)
                else -> archive(emptyList(), page = page, limit = limit, total = 4)
            }
        }
        val first = pager.next(2)
        assertEquals(listOf("m1", "m2"), first.items.map { it.key.id })

        val second = pager.next(1)
        assertEquals(listOf("m1", "m2", "m3"), second.items.map { it.key.id })
        assertTrue(second.endReached)
    }

    @Test
    fun retainedWindowCapsAt500RowsAndEvictsOldestBeyondCap() = runTest {
        var pagesLoaded = 0
        val pager = MergedSourcePager(listOf("a"), pageSize = 50) { _, page, limit ->
            pagesLoaded++
            val start = (page - 1) * limit
            val items = (0 until limit).map { i ->
                val idx = start + i
                mail("m-${idx.toString().padStart(4, '0')}", 10_000L - idx, "a")
            }
            ArchivePage(items, total = 2_000L, page = page, limit = limit)
        }

        val w500 = pager.next(500)
        assertEquals(500, w500.items.size)
        assertEquals(10, pagesLoaded)
        assertEquals("m-0000", w500.items.first().key.id)
        assertEquals("m-0499", w500.items.last().key.id)
        assertFalse(w500.endReached)

        // Requesting beyond 500 when no newer items exist must stay capped at 500 without scanning history.
        val wAfter = pager.next(50)
        assertEquals(500, wAfter.items.size)
        assertEquals(10, pagesLoaded)
        assertFalse(wAfter.endReached)

        // When a failed source recovers with a NEWER item, window stays capped at 500 and evicts oldest tail.
        val failNew = AtomicBoolean(true)
        val cappedRetryPager = MergedSourcePager(listOf("old", "fresh"), pageSize = 50) { source, page, limit ->
            if (source == "fresh") {
                if (failNew.get()) throw IOException("down")
                if (page == 1) ArchivePage(listOf(mail("brand-new", 20_000L, "fresh")), 1, 1, limit)
                else ArchivePage(emptyList(), 1, page, limit)
            } else {
                val start = (page - 1) * limit
                val items = (0 until limit).map { i ->
                    val idx = start + i
                    mail("o-${idx.toString().padStart(4, '0')}", 10_000L - idx, "old")
                }
                ArchivePage(items, total = 600L, page = page, limit = limit)
            }
        }
        val initial500 = cappedRetryPager.next(500)
        assertEquals(500, initial500.items.size)
        assertEquals("o-0499", initial500.items.last().key.id)

        failNew.set(false)
        val afterRetry = cappedRetryPager.retryFailed()
        assertEquals(500, afterRetry.items.size)
        assertEquals("brand-new", afterRetry.items.first().key.id)
        assertEquals("o-0498", afterRetry.items.last().key.id)
        assertTrue(afterRetry.orderingComplete)
    }

    @Test
    fun refreshAtomicallyReplacesOnSuccessAndPreservesOldWindowOnFailureOrCancel() = runTest {
        var generation = 1
        var failAll = false
        var blockGate: CompletableDeferred<Unit>? = null
        val pager = MergedSourcePager(listOf("a"), pageSize = 2) { _, page, limit ->
            blockGate?.await()
            if (failAll) throw IOException("offline")
            when (generation) {
                1 -> if (page == 1) archive(listOf(mail("old-1", 20), mail("old-2", 10)), 1, limit, 2)
                else archive(emptyList(), page, limit, 2)
                else -> if (page == 1) archive(listOf(mail("new-1", 40), mail("new-2", 30)), 1, limit, 2)
                else archive(emptyList(), page, limit, 2)
            }
        }

        val initial = pager.next(2)
        assertEquals(listOf("old-1", "old-2"), initial.items.map { it.key.id })

        // Failed refresh preserves old window completely.
        failAll = true
        try {
            pager.refresh()
            fail("Expected refresh failure")
        } catch (_: IOException) {
            // expected
        }
        assertEquals(listOf("old-1", "old-2"), pager.currentWindow().items.map { it.key.id })

        // Cancelled refresh preserves old window completely.
        failAll = false
        generation = 2
        val gate = CompletableDeferred<Unit>()
        blockGate = gate
        val refreshing = async { pager.refresh() }
        testScheduler.runCurrent()
        refreshing.cancelAndJoin()
        assertTrue(refreshing.isCancelled)
        assertEquals(listOf("old-1", "old-2"), pager.currentWindow().items.map { it.key.id })

        // Successful refresh atomically replaces with generation 2 without redundant page-1 fetch.
        blockGate = null
        pager.refresh()
        val refreshed = pager.next(2)
        assertEquals(listOf("new-1", "new-2"), refreshed.items.map { it.key.id })
    }

    @Test
    fun mailRepositoryHandlesSourceFilterMailboxPermissionErrorRefreshRetentionAndCachedOnly() = runTest {
        var failSources = false
        var denySearch = false
        val persistedBatches = mutableListOf<List<MailSummary>>()
        val fakeApi = object : OpenArchiverApi {
            override suspend fun sources(stamp: SessionStamp): List<SourceSummary> {
                if (failSources) throw AppFailureException(AppFailure.Network)
                return listOf(SourceSummary("11111111-1111-4111-8111-111111111111", "Inbox"))
            }

            override suspend fun page(
                stamp: SessionStamp,
                sourceId: String,
                page: Int,
                limit: Int,
            ): ArchivePage = if (page == 1) {
                ArchivePage(
                    items = listOf(mail("m1", 200, sourceId, "From Source")),
                    total = 1,
                    page = 1,
                    limit = limit,
                )
            } else {
                ArchivePage(emptyList(), 1, page, limit)
            }

            override suspend fun search(stamp: SessionStamp, query: SearchQuery): SearchPage {
                if (denySearch) throw AppFailureException(AppFailure.CapabilityDenied)
                assertEquals(setOf("reader@example.test"), query.mailboxes)
                return SearchPage(
                    items = listOf(
                        mail("m-mbx", 300, "11111111-1111-4111-8111-111111111111", "Mailbox Hit")
                            .copy(completeness = MetadataCompleteness.SEARCH),
                    ),
                    estimatedTotal = 1,
                    page = query.page,
                    limit = query.limit,
                )
            }

            override suspend fun facets(stamp: SessionStamp, field: String, query: String): List<String> = emptyList()
        }

        val cachedOnlyItems = listOf(mail("m-cached", 150, "11111111-1111-4111-8111-111111111111", "Cached Ready"))
        val repo = DefaultMailRepository(
            api = fakeApi,
            currentStamp = { stamp },
            persistSources = { _, _ -> },
            persistMetadata = { _, _, items -> persistedBatches += items },
            readCachedWindow = { _, query, _, _ ->
                assertTrue(query.cachedOnly)
                cachedOnlyItems
            },
        )

        // Default all-sources load + refresh failure retains old window.
        val flow = repo.list(ListQuery())
        repo.loadNext()
        assertEquals(listOf("m1"), flow.first().items.map { it.key.id })
        assertEquals(1, persistedBatches.size)

        failSources = true
        try {
            repo.refresh()
            fail("Expected refresh network failure")
        } catch (error: AppFailureException) {
            assertEquals(AppFailure.Network, error.failure)
        }
        assertEquals(listOf("m1"), flow.first().items.map { it.key.id })

        // Mailbox filter routes through search mailboxes API; 403 CapabilityDenied surfaces explicitly.
        val mailboxFlow = repo.list(ListQuery(mailbox = "reader@Example.TEST"))
        repo.loadNext()
        assertEquals(listOf("m-mbx"), mailboxFlow.first().items.map { it.key.id })

        denySearch = true
        try {
            repo.refresh()
            fail("Expected CapabilityDenied when search permission is missing")
        } catch (error: AppFailureException) {
            assertEquals(AppFailure.CapabilityDenied, error.failure)
        }
        assertEquals(listOf("m-mbx"), mailboxFlow.first().items.map { it.key.id })

        // cachedOnly reads ONLY local READY cache without hitting API.
        val cachedFlow = repo.list(ListQuery(cachedOnly = true))
        repo.loadNext()
        assertEquals(listOf("m-cached"), cachedFlow.first().items.map { it.key.id })
    }

    @Test
    fun mailRepositoryUsesFreshEpochOnSameIdentityRotationAndIgnoresUnderestimatedSearchTotal() = runTest {
        var activeStamp = SessionStamp(identity, epoch = 1L)
        val observedPageEpochs = mutableListOf<Long>()
        val observedPersistEpochs = mutableListOf<Long>()
        val searchPagesRequested = mutableListOf<Int>()

        val fakeApi = object : OpenArchiverApi {
            override suspend fun sources(stamp: SessionStamp): List<SourceSummary> =
                listOf(SourceSummary("11111111-1111-4111-8111-111111111111", "Inbox"))

            override suspend fun page(stamp: SessionStamp, sourceId: String, page: Int, limit: Int): ArchivePage {
                observedPageEpochs += stamp.epoch
                return when (page) {
                    1 -> ArchivePage(listOf(mail("p1-a", 40, sourceId), mail("p1-b", 30, sourceId)), 4, 1, limit)
                    2 -> ArchivePage(listOf(mail("p2-a", 20, sourceId), mail("p2-b", 10, sourceId)), 4, 2, limit)
                    else -> ArchivePage(emptyList(), 4, page, limit)
                }
            }

            override suspend fun search(stamp: SessionStamp, query: SearchQuery): SearchPage {
                searchPagesRequested += query.page
                return when (query.page) {
                    // Full page (2 == pageSize) with underestimated estimatedTotal = 1 must NOT end pagination!
                    1 -> SearchPage(
                        items = listOf(
                            mail("mbx-1", 40, "11111111-1111-4111-8111-111111111111").copy(completeness = MetadataCompleteness.SEARCH),
                            mail("mbx-2", 30, "11111111-1111-4111-8111-111111111111").copy(completeness = MetadataCompleteness.SEARCH),
                        ),
                        estimatedTotal = 1L,
                        page = 1,
                        limit = query.limit,
                    )
                    2 -> SearchPage(
                        items = listOf(
                            mail("mbx-3", 20, "11111111-1111-4111-8111-111111111111").copy(completeness = MetadataCompleteness.SEARCH),
                        ),
                        estimatedTotal = 3L,
                        page = 2,
                        limit = query.limit,
                    )
                    else -> SearchPage(emptyList(), 3L, query.page, query.limit)
                }
            }

            override suspend fun facets(stamp: SessionStamp, field: String, query: String): List<String> = emptyList()
        }

        val repo = DefaultMailRepository(
            api = fakeApi,
            currentStamp = { activeStamp },
            persistSources = { _, _ -> },
            persistMetadata = { s, _, _ -> observedPersistEpochs += s.epoch },
            readCachedWindow = { _, _, _, _ -> emptyList() },
            pageSize = 2,
        )

        // Page 1 uses epoch 1; same-identity rotation advances epoch to 2; page 2 uses epoch 2 cleanly!
        val listFlow = repo.list(ListQuery())
        repo.loadNext()
        assertEquals(listOf("p1-a", "p1-b"), listFlow.first().items.map { it.key.id })
        assertEquals(listOf(1L), observedPageEpochs)
        assertEquals(listOf(1L), observedPersistEpochs)

        activeStamp = SessionStamp(identity, epoch = 2L)
        repo.loadNext()
        assertEquals(listOf("p1-a", "p1-b", "p2-a", "p2-b"), listFlow.first().items.map { it.key.id })
        assertEquals(listOf(1L, 2L), observedPageEpochs)
        assertEquals(listOf(1L, 2L), observedPersistEpochs)

        // Mailbox filter must NOT stop early when estimatedTotal <= limit on a full page.
        val mailboxFlow = repo.list(ListQuery(mailbox = "reader@example.test"))
        repo.loadNext()
        assertFalse("Full page with underestimated total must not mark endReached", mailboxFlow.first().endReached)
        assertEquals(listOf("mbx-1", "mbx-2"), mailboxFlow.first().items.map { it.key.id })

        repo.loadNext()
        assertEquals(listOf(1, 2), searchPagesRequested)
        assertEquals(listOf("mbx-1", "mbx-2", "mbx-3"), mailboxFlow.first().items.map { it.key.id })
        assertTrue("Short page 2 marks endReached", mailboxFlow.first().endReached)

        // Oversize opaque server keys/paths must NOT be silently truncated in toMailEntity.
        val hugeId = "k".repeat(BudgetedDatabaseWriter.MAX_FIELD_CHARS + 1)
        val oversizeIdEntity = mail(hugeId, 10).toMailEntity(existing = null, preservedBodyText = null, nowMillis = 1L)
        assertEquals(hugeId, oversizeIdEntity.id)
        val idError = assertThrows(AppFailureException::class.java) {
            BudgetedDatabaseWriter.validateMailEntityBounds(oversizeIdEntity)
        }
        assertEquals(AppFailure.Limit, idError.failure)

        val hugePath = "p".repeat(BudgetedDatabaseWriter.MAX_FIELD_CHARS + 1)
        val oversizePathEntity = mail("m-ok", 10).copy(storagePath = hugePath)
            .toMailEntity(existing = null, preservedBodyText = null, nowMillis = 1L)
        assertEquals(hugePath, oversizePathEntity.storagePath)
        val pathError = assertThrows(AppFailureException::class.java) {
            BudgetedDatabaseWriter.validateMailEntityBounds(oversizePathEntity)
        }
        assertEquals(AppFailure.Limit, pathError.failure)
    }

    @Test
    fun refreshFetchesMultipleSourcesConcurrentlyUpToBoundAndBatchesMetadataPersistence() = runTest {
        assertEquals(4, MergedSourcePager.DEFAULT_REFRESH_CONCURRENCY)
        val sourceIds = (1..6).map { "s$it" }
        val inFlight = AtomicInteger(0)
        val peakInFlight = AtomicInteger(0)
        val reachedBound = CompletableDeferred<Unit>()
        val releaseFirstWave = CompletableDeferred<Unit>()
        var failAll = false
        var throwStaleOnS2 = false
        val s6Failed = CompletableDeferred<Unit>()
        val allowS1Fail = CompletableDeferred<Unit>()

        val pager = MergedSourcePager(
            sources = sourceIds,
            pageSize = 2,
            maxConcurrentRefresh = MergedSourcePager.DEFAULT_REFRESH_CONCURRENCY,
        ) { source, page, limit ->
            if (failAll) {
                if (source == "s1") {
                    allowS1Fail.await()
                    throw IOException("first-source-failure")
                }
                if (source == "s6") {
                    s6Failed.complete(Unit)
                }
                throw IOException("later-failure-$source")
            }
            if (throwStaleOnS2 && source == "s2") {
                throw StaleSessionException()
            }
            val current = inFlight.incrementAndGet()
            peakInFlight.accumulateAndGet(current, ::maxOf)
            if (current == 4) {
                reachedBound.complete(Unit)
            }
            try {
                releaseFirstWave.await()
            } finally {
                inFlight.decrementAndGet()
            }
            if (page == 1) {
                val idx = source.removePrefix("s").toLong()
                ArchivePage(
                    items = listOf(mail("m-$source", 100L + idx, source)),
                    total = 1L,
                    page = 1,
                    limit = limit,
                )
            } else {
                ArchivePage(emptyList(), 1L, page, limit)
            }
        }

        val refreshJob = async { pager.refresh() }
        reachedBound.await()
        assertEquals(4, inFlight.get())
        assertEquals(4, peakInFlight.get())
        releaseFirstWave.complete(Unit)
        refreshJob.await()

        assertEquals(4, peakInFlight.get())
        val merged = pager.next(10)
        assertEquals(
            listOf("m-s6", "m-s5", "m-s4", "m-s3", "m-s2", "m-s1"),
            merged.items.map { it.key.id },
        )
        assertTrue(merged.orderingComplete)
        assertTrue(merged.endReached)
        assertTrue(merged.failedSources.isEmpty())

        // When all sources fail, refresh throws deterministic first failure in sourceOrder and preserves previous window.
        failAll = true
        val failingRefresh = async {
            try {
                pager.refresh()
                null
            } catch (error: IOException) {
                error
            }
        }
        s6Failed.await()
        allowS1Fail.complete(Unit)
        val thrown = failingRefresh.await()
        assertEquals("first-source-failure", thrown?.message)
        assertEquals(
            listOf("m-s6", "m-s5", "m-s4", "m-s3", "m-s2", "m-s1"),
            pager.currentWindow().items.map { it.key.id },
        )

        // StaleSessionException propagates and preserves previous window.
        failAll = false
        throwStaleOnS2 = true
        try {
            pager.refresh()
            fail("Expected StaleSessionException")
        } catch (_: StaleSessionException) {
            // expected
        }
        assertEquals(
            listOf("m-s6", "m-s5", "m-s4", "m-s3", "m-s2", "m-s1"),
            pager.currentWindow().items.map { it.key.id },
        )

        // Multi-source mid-flight cancellation propagates CancellationException and preserves previous window.
        throwStaleOnS2 = false
        val cancelGate = CompletableDeferred<Unit>()
        val cancelEntered = CompletableDeferred<Unit>()
        val cancelPager = MergedSourcePager(
            sources = sourceIds,
            pageSize = 2,
            maxConcurrentRefresh = 4,
        ) { source, page, limit ->
            if (page == 1 && cancelEntered.isCompleted) {
                cancelGate.await()
            }
            if (page == 1 && !cancelEntered.isCompleted) {
                val idx = source.removePrefix("s").toLong()
                ArchivePage(listOf(mail("orig-$source", 100L + idx, source)), 1L, 1, limit)
            } else {
                ArchivePage(emptyList(), 1L, page, limit)
            }
        }
        cancelPager.refresh()
        val origIds = cancelPager.next(10).items.map { it.key.id }
        assertEquals(6, origIds.size)
        cancelEntered.complete(Unit)
        val cancelledRefresh = async { cancelPager.refresh() }
        testScheduler.runCurrent()
        cancelledRefresh.cancelAndJoin()
        assertTrue(cancelledRefresh.isCancelled)
        assertEquals(origIds, cancelPager.currentWindow().items.map { it.key.id })

        // persistMultiSourceSummariesBestEffort deduplicates cross-source mail IDs and chunks strictly at <= 50 rows.
        val recordedGrowthPages = mutableListOf<Int>()
        val fakeCacheManager = object : CacheManager {
            override suspend fun ticket(stamp: SessionStamp, priority: FetchPriority): CacheTicket =
                CacheTicket(stamp, generation = 1L, priority = priority)

            override suspend fun reserve(ticket: CacheTicket, bytes: Long): Reservation =
                error("unused")

            override suspend fun <T> writeMetadata(
                ticket: CacheTicket,
                growthPages: Int,
                block: suspend (MailCacheDatabase) -> T,
            ): T {
                recordedGrowthPages += growthPages
                @Suppress("UNCHECKED_CAST")
                return Unit as T
            }

            override suspend fun pin(key: MailKey): CachePin = error("unused")
            override suspend fun usage(): CacheUsage = CacheUsage(0, 0, 0, 0, 1024)
        }
        val batchA = (1..50).map { i -> mail("id-$i", 1000L - i, "s1") }
        val batchB = (41..90).map { i -> mail("id-$i", 1000L - i, "s2") } // 10 duplicates with s1
        val batchC = (91..120).map { i -> mail("id-$i", 1000L - i, "s3") }
        persistMultiSourceSummariesBestEffort(
            cacheManager = fakeCacheManager,
            stamp = stamp,
            sourceBatches = listOf("s1" to batchA, "s2" to batchB, "s3" to batchC),
            nowMillis = 1_700_000_005_000L,
        )
        // 120 unique IDs => 3 chunks of sizes [50, 50, 20] => growthPages [100, 100, 40].
        assertEquals(listOf(100, 100, 40), recordedGrowthPages)
    }

    @Test
    fun mailRepositoryReadAllCachedPageAndLastSyncedAtMillisWorkIndependentlyOfCachedOnly() = runTest {
        val sources = listOf(
            SourceSummary("s1", "Source 1"),
            SourceSummary("s2", "Source 2"),
            SourceSummary("s3", "Source 3"),
        )
        val refreshGate = CompletableDeferred<Unit>()
        val refreshEntered = CompletableDeferred<Unit>()
        var blockRefresh = false

        val fakeApi = object : OpenArchiverApi {
            override suspend fun sources(stamp: SessionStamp): List<SourceSummary> {
                if (blockRefresh) {
                    refreshEntered.complete(Unit)
                    refreshGate.await()
                }
                return sources
            }

            override suspend fun page(
                stamp: SessionStamp,
                sourceId: String,
                page: Int,
                limit: Int,
            ): ArchivePage = when (page) {
                1 -> ArchivePage(
                    items = listOf(
                        mail("p1-$sourceId-a", 300L + sourceId.last().digitToInt(), sourceId),
                        mail("p1-$sourceId-b", 200L + sourceId.last().digitToInt(), sourceId),
                    ),
                    total = 3L,
                    page = 1,
                    limit = limit,
                )
                2 -> ArchivePage(
                    items = listOf(
                        mail("p2-$sourceId", 100L + sourceId.last().digitToInt(), sourceId),
                    ),
                    total = 3L,
                    page = 2,
                    limit = limit,
                )
                else -> ArchivePage(emptyList(), 3L, page, limit)
            }

            override suspend fun search(stamp: SessionStamp, query: SearchQuery): SearchPage =
                SearchPage(emptyList(), 0L, query.page, query.limit)

            override suspend fun facets(stamp: SessionStamp, field: String, query: String): List<String> = emptyList()
        }

        val allCachedRows = listOf(
            mail("c1", 500L, "s1", "Newest Ready"),
            mail("c2", 400L, "s2", "Metadata Only"),
            mail("c3", 300L, "s3", "Oldest Ready"),
        )
        val readyOnlyRows = listOf(allCachedRows[0], allCachedRows[2])
        val singlePersistCalls = mutableListOf<Pair<String?, List<MailSummary>>>()
        val batchedPersistCalls = mutableListOf<List<Pair<String?, List<MailSummary>>>>()
        var readCachedWindowCalls = 0
        var readAllCachedWindowCalls = 0

        val repo = DefaultMailRepository(
            api = fakeApi,
            currentStamp = { stamp },
            persistSources = { _, _ -> },
            persistMetadata = { _, sourceId, items -> singlePersistCalls += sourceId to items },
            readCachedWindow = { _, query, limit, offset ->
                readCachedWindowCalls++
                assertTrue(query.cachedOnly)
                readyOnlyRows.drop(offset).take(limit)
            },
            pageSize = 2,
            readAllCachedWindow = { _, _, limit, offset ->
                readAllCachedWindowCalls++
                allCachedRows.drop(offset).take(limit)
            },
            readLastSyncedAtMillis = { 1_700_000_005_000L },
            persistBatchedMetadata = { _, batches -> batchedPersistCalls += batches },
        )

        // readAllCachedPage paginates using limit+1 without touching cachedOnly readCachedWindow.
        val page1 = repo.readAllCachedPage(ListQuery(), limit = 2, offset = 0)
        assertEquals(listOf("c1", "c2"), page1.items.map { it.key.id })
        assertFalse(page1.endReached)
        assertTrue(page1.orderingComplete)
        assertTrue(page1.failedSources.isEmpty())

        val page2 = repo.readAllCachedPage(ListQuery(), limit = 2, offset = 2)
        assertEquals(listOf("c3"), page2.items.map { it.key.id })
        assertTrue(page2.endReached)
        assertTrue(page2.orderingComplete)

        assertEquals(1_700_000_005_000L, repo.lastSyncedAtMillis())
        assertEquals(0, readCachedWindowCalls)
        assertEquals(2, readAllCachedWindowCalls)

        // refreshMergedSources across 3 sources invokes batched persistence ONCE (not 3 separate calls),
        // and readAllCachedPage does not stall behind an in-flight network refresh.
        val onlineFlow = repo.list(ListQuery())
        blockRefresh = true
        val blockedRefresh = async { repo.refresh() }
        refreshEntered.await()
        val concurrentCacheRead = repo.readAllCachedPage(ListQuery(), limit = 2, offset = 0)
        assertEquals(listOf("c1", "c2"), concurrentCacheRead.items.map { it.key.id })
        refreshGate.complete(Unit)
        blockedRefresh.await()

        assertEquals(1, batchedPersistCalls.size)
        assertEquals(listOf("s1", "s2", "s3"), batchedPersistCalls.single().map { it.first })
        assertEquals(6, batchedPersistCalls.single().sumOf { it.second.size })
        assertEquals(0, singlePersistCalls.size)
        assertEquals(listOf("p1-s3-a", "p1-s2-a"), onlineFlow.first().items.map { it.key.id })

        // Subsequent next() pages beyond page 1 persist normally via persistMetadata.
        repo.loadNext()
        repo.loadNext()
        repo.loadNext()
        assertTrue("Expected subsequent page-2 fetches to use single persistMetadata", singlePersistCalls.isNotEmpty())
        assertEquals(1, batchedPersistCalls.size)

        // ListQuery(cachedOnly = true) continues using readCachedWindow (READY-only).
        val cachedOnlyFlow = repo.list(ListQuery(cachedOnly = true))
        repo.loadNext()
        assertEquals(listOf("c1", "c3"), cachedOnlyFlow.first().items.map { it.key.id })
        assertEquals(1, readCachedWindowCalls)
    }
}
