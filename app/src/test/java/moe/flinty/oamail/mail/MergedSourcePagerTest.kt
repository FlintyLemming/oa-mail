package moe.flinty.oamail.mail

import java.io.IOException
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import moe.flinty.oamail.cache.BudgetedDatabaseWriter
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.AttachmentPresence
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
}
