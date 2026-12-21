package moe.flinty.oamail.mail

import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import moe.flinty.oamail.core.AttachmentPresence
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.core.SessionStamp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BatchDeleteRepositoryTest {
    private val identity = IdentityKey("https://archive.example/api/v1/", "u1")
    private val stamp = SessionStamp(identity, 1L)

    @Test
    fun globalProbeFailureShortCircuitsWithoutSpammingServer() = runBlocking {
        val globalFailures = listOf(
            DeleteEmailOutcome.Failed(MailDeleteFailureReason.DELETION_DISABLED_OR_BLOCKED, isLikelyPerItem = false),
            DeleteEmailOutcome.Failed(MailDeleteFailureReason.PERMISSION_DENIED_OR_LEGAL_HOLD, isLikelyPerItem = false),
            DeleteEmailOutcome.Failed(MailDeleteFailureReason.AUTH_FAILED),
            DeleteEmailOutcome.Failed(MailDeleteFailureReason.NETWORK),
            DeleteEmailOutcome.Failed(MailDeleteFailureReason.RATE_LIMITED),
        )
        for (probeFailure in globalFailures) {
            val requested = CopyOnWriteArrayList<String>()
            val cleaned = CopyOnWriteArrayList<Set<String>>()
            val repo = createRepository(
                onDelete = { id ->
                    requested += id
                    probeFailure
                },
                onCleanup = { cleaned += it },
            )
            val result = repo.deleteMails(listOf("m1", "m2", "m3", "m4"))
            assertEquals("Only the first probe item should be requested for $probeFailure", listOf("m1"), requested)
            assertTrue(result.deletedIds.isEmpty())
            assertFalse(result.allSucceeded)
            assertEquals(probeFailure.reason, result.primaryFailureReason)
            assertEquals(
                mapOf(
                    "m1" to probeFailure.reason,
                    "m2" to probeFailure.reason,
                    "m3" to probeFailure.reason,
                    "m4" to probeFailure.reason,
                ),
                result.failedById,
            )
            assertTrue("Local cleanup must not run when nothing was deleted", cleaned.isEmpty())
        }
    }

    @Test
    fun perItemLegalHoldOnProbeContinuesRemainingItemsAndBoundsConcurrency() = runBlocking {
        val inFlight = AtomicInteger(0)
        val peakInFlight = AtomicInteger(0)
        val cleanedBatches = CopyOnWriteArrayList<Set<String>>()
        val repo = createRepository(
            onDelete = { id ->
                val active = inFlight.incrementAndGet()
                peakInFlight.accumulateAndGet(active, ::maxOf)
                try {
                    delay(15)
                    when (id) {
                        "m1" -> DeleteEmailOutcome.Failed(
                            MailDeleteFailureReason.PERMISSION_DENIED_OR_LEGAL_HOLD,
                            isLikelyPerItem = true,
                        )
                        "m4" -> DeleteEmailOutcome.AlreadyDeleted
                        "m6" -> DeleteEmailOutcome.Failed(
                            MailDeleteFailureReason.PERMISSION_DENIED_OR_LEGAL_HOLD,
                            isLikelyPerItem = false,
                        )
                        else -> DeleteEmailOutcome.Deleted
                    }
                } finally {
                    inFlight.decrementAndGet()
                }
            },
            onCleanup = { cleanedBatches += it },
        )

        val result = repo.deleteMails(listOf("m1", "m2", "m3", "m4", "m5", "m6", "m7", "m2", ""))
        assertEquals(setOf("m2", "m3", "m4", "m5", "m7"), result.deletedIds)
        assertEquals(
            mapOf(
                "m1" to MailDeleteFailureReason.PERMISSION_DENIED_OR_LEGAL_HOLD,
                "m6" to MailDeleteFailureReason.PERMISSION_DENIED_OR_LEGAL_HOLD,
            ),
            result.failedById,
        )
        assertFalse(result.allSucceeded)
        assertEquals(MailDeleteFailureReason.PERMISSION_DENIED_OR_LEGAL_HOLD, result.primaryFailureReason)
        assertTrue("Concurrency must stay bounded at <= 3, saw ${peakInFlight.get()}", peakInFlight.get() <= 3)
        assertEquals(listOf(setOf("m2", "m3", "m4", "m5", "m7")), cleanedBatches)
    }

    @Test
    fun deleteMailsUpdatesActivePagerWindowBufferedCursorsAndPreloadedPage() = runBlocking {
        val source1Items = (1..6).map { idx ->
            sampleMail("m-$idx", "s1", Instant.parse("2026-12-08T10:0$idx:00Z"))
        }.reversed()
        val api = object : OpenArchiverApi {
            override suspend fun sources(stamp: SessionStamp): List<SourceSummary> =
                listOf(SourceSummary("s1", "Primary"))

            override suspend fun page(
                stamp: SessionStamp,
                sourceId: String,
                page: Int,
                limit: Int,
            ): ArchivePage {
                val from = ((page - 1) * limit).coerceAtMost(source1Items.size)
                val to = (from + limit).coerceAtMost(source1Items.size)
                return ArchivePage(
                    items = source1Items.subList(from, to),
                    total = source1Items.size.toLong(),
                    page = page,
                    limit = limit,
                )
            }

            override suspend fun search(stamp: SessionStamp, query: SearchQuery): SearchPage =
                SearchPage(emptyList(), 0L, query.page, query.limit)

            override suspend fun facets(stamp: SessionStamp, field: String, query: String): List<String> =
                emptyList()

            override suspend fun deleteEmail(stamp: SessionStamp, id: String): DeleteEmailOutcome =
                DeleteEmailOutcome.Deleted
        }

        val cleaned = CopyOnWriteArrayList<Set<String>>()
        val repo = DefaultMailRepository(
            api = api,
            currentStamp = { stamp },
            persistSources = { _, _ -> },
            persistMetadata = { _, _, _ -> },
            readCachedWindow = { _, _, _, _ -> emptyList() },
            pageSize = 3,
            cleanupDeletedLocally = { _, ids -> cleaned += ids },
        )

        repo.stageColdStartPreload(
            stamp = stamp,
            query = ListQuery(),
            window = MailWindow(source1Items.take(3), emptySet(), endReached = false, orderingComplete = true),
            lastSyncedAtMillis = 123L,
        )

        val flow = repo.list(ListQuery())
        repo.refresh()
        assertEquals(listOf("m-6", "m-5", "m-4"), flow.first().items.map { it.key.id })

        // Delete one visible item (m-5) and one item currently buffered in page 2? Wait: page 1 has size 3 (m-6,m-5,m-4).
        val result = repo.deleteMails(listOf("m-5", ".."))
        assertEquals(setOf("m-5"), result.deletedIds)
        assertEquals(mapOf(".." to MailDeleteFailureReason.OTHER), result.failedById)
        assertEquals(listOf("m-6", "m-4"), flow.first().items.map { it.key.id })
        assertEquals(listOf(setOf("m-5")), cleaned)

        val preloaded = repo.consumePreloadedCachedPage(stamp, ListQuery())
        assertEquals(listOf("m-6", "m-4"), preloaded!!.window.items.map { it.key.id })
        assertNull(repo.consumePreloadedCachedPage(stamp, ListQuery()))
    }

    @Test
    fun mergedSourcePagerRemoveDeletedDropsRetainedAndBufferedTailWithoutResurrection() = runBlocking {
        val page1 = listOf(
            sampleMail("m-4", "s1", Instant.parse("2026-12-08T10:04:00Z")),
            sampleMail("m-3", "s1", Instant.parse("2026-12-08T10:03:00Z")),
            sampleMail("m-2", "s1", Instant.parse("2026-12-08T10:02:00Z")),
            sampleMail("m-1", "s1", Instant.parse("2026-12-08T10:01:00Z")),
        )
        val pager = MergedSourcePager(
            sources = listOf("s1"),
            pageSize = 4,
        ) { _, page, limit ->
            if (page == 1) ArchivePage(page1, total = 4L, page = 1, limit = limit)
            else ArchivePage(emptyList(), total = 4L, page = page, limit = limit)
        }

        val first = pager.next(2)
        assertEquals(listOf("m-4", "m-3"), first.items.map { it.key.id })

        // Remove one retained item (m-3) and one still-buffered tail item (m-2).
        val afterRemove = pager.removeDeleted(setOf("m-3", "m-2"))
        assertEquals(listOf("m-4"), afterRemove.items.map { it.key.id })

        val next = pager.next(2)
        assertEquals(listOf("m-4", "m-1"), next.items.map { it.key.id })
        assertTrue(next.endReached)
    }

    private fun createRepository(
        onDelete: suspend (String) -> DeleteEmailOutcome,
        onCleanup: suspend (Set<String>) -> Unit,
    ): DefaultMailRepository {
        val api = object : OpenArchiverApi {
            override suspend fun sources(stamp: SessionStamp): List<SourceSummary> = emptyList()
            override suspend fun page(
                stamp: SessionStamp,
                sourceId: String,
                page: Int,
                limit: Int,
            ): ArchivePage = ArchivePage(emptyList(), 0L, page, limit)
            override suspend fun search(stamp: SessionStamp, query: SearchQuery): SearchPage =
                SearchPage(emptyList(), 0L, query.page, query.limit)
            override suspend fun facets(stamp: SessionStamp, field: String, query: String): List<String> = emptyList()
            override suspend fun deleteEmail(stamp: SessionStamp, id: String): DeleteEmailOutcome = onDelete(id)
        }
        return DefaultMailRepository(
            api = api,
            currentStamp = { stamp },
            persistSources = { _, _ -> },
            persistMetadata = { _, _, _ -> },
            readCachedWindow = { _, _, _, _ -> emptyList() },
            cleanupDeletedLocally = { _, ids -> onCleanup(ids) },
        )
    }

    private fun sampleMail(id: String, sourceId: String, sentAt: Instant): MailSummary = MailSummary(
        key = MailKey(identity, id),
        sourceId = sourceId,
        subject = "Subject $id",
        senderAddress = "sender@example.test",
        senderName = "Sender",
        recipients = listOf("reader@example.test"),
        sentAt = sentAt,
        archivedAt = sentAt.plusSeconds(10),
        sizeBytes = 512L,
        storagePath = null,
        attachments = AttachmentPresence.NO,
        completeness = MetadataCompleteness.LIST,
    )
}
