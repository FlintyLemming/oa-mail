package moe.flinty.oamail.prefetch

import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.atomic.AtomicInteger
import moe.flinty.oamail.cache.MIB
import moe.flinty.oamail.core.AttachmentPresence
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.mail.MailSummary
import moe.flinty.oamail.mail.MetadataCompleteness
import moe.flinty.oamail.state.PrefetchPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PrefetchCandidatesTest {
    private val identity = IdentityKey("https://archive.example/api/v1/", "u1")
    private val now = Instant.parse("2026-12-08T12:00:00Z")

    @Test
    fun exactSevenDayBoundaryIsKeptAndOlderStopsLazyConsumption() {
        val cutoff = now.minus(7, ChronoUnit.DAYS)
        val pulled = AtomicInteger(0)
        val rawItems = listOf(
            mail("future", sentAt = now.plus(2, ChronoUnit.DAYS)),
            mail("newest", sentAt = now.minusSeconds(10)),
            mail("exact-boundary", sentAt = cutoff),
            mail("one-ms-before-cutoff", sentAt = cutoff.minusMillis(1)),
            mail("very-old", sentAt = cutoff.minus(30, ChronoUnit.DAYS)),
        )
        val lazy = sequence {
            for (item in rawItems) {
                pulled.incrementAndGet()
                yield(item)
            }
        }

        val selected = selectCandidates(lazy, now, PrefetchPolicy(days = 7, count = 100)).toList()
        assertEquals(listOf("future", "newest", "exact-boundary"), selected.map { it.key.id })
        // Stopped at one-ms-before-cutoff without pulling very-old!
        assertEquals(4, pulled.get())
    }

    @Test
    fun selectsTop100BeforeSkippingCachedOrOversizedAndNeverBackfills101() {
        val pulled = AtomicInteger(0)
        val allItems = (1..110).map { idx ->
            mail(
                id = "m-$idx",
                sentAt = now.minusSeconds(idx.toLong() * 60L),
                // Simulate cached / oversized entries inside the top 100.
                sizeBytes = if (idx in 11..20) 10L * MIB else 1024L,
            )
        }
        val lazy = sequence {
            for (item in allItems) {
                pulled.incrementAndGet()
                yield(item)
            }
        }

        val candidates = selectCandidates(lazy, now, PrefetchPolicy(days = 7, count = 100)).toList()
        assertEquals(100, candidates.size)
        assertEquals((1..100).map { "m-$it" }, candidates.map { it.key.id })
        assertEquals(100, pulled.get())
    }

    @Test
    fun deduplicatesSameIdAcrossSourcesAndKeepsDistinctIds() {
        val items = sequenceOf(
            mail("dup-1", sourceId = "src-a", sentAt = now.minusSeconds(10)),
            mail("dup-1", sourceId = "src-b", sentAt = now.minusSeconds(10)),
            mail("copy-a", sourceId = "src-a", sentAt = now.minusSeconds(20), subject = "Same Message-ID"),
            mail("copy-b", sourceId = "src-b", sentAt = now.minusSeconds(20), subject = "Same Message-ID"),
            mail("no-date", sourceId = "src-a", sentAt = null),
            mail("after-null", sourceId = "src-a", sentAt = now.minusSeconds(30)),
        )

        val candidates = selectCandidates(items, now, PrefetchPolicy(days = 7, count = 10)).toList()
        assertEquals(listOf("dup-1", "copy-a", "copy-b", "after-null"), candidates.map { it.key.id })
    }

    @Test
    fun enforces32MiBWorkingSetBudgetAndThrowsCandidateBudgetExceeded() {
        // Use long IDs so we hit the real 32 MiB budget quickly without allocating gigabytes.
        val longIdPrefix = "x".repeat(16_384) // cost = 16384 * 2 + 128 = 32,896 bytes per ID -> ~1020 IDs exceed 32 MiB
        val hugeStream = sequence {
            var i = 0
            while (true) {
                yield(mail("$longIdPrefix-$i", sentAt = now.minusSeconds(i.toLong())))
                i++
            }
        }

        val consumed = mutableListOf<String>()
        assertThrows(CandidateBudgetExceeded::class.java) {
            for (item in selectCandidates(hugeStream, now, PrefetchPolicy(days = 7, count = 10_000))) {
                consumed += item.key.id
            }
        }
        assertTrue("Expected ~1000 items before hitting 32 MiB budget, got ${consumed.size}", consumed.size in 900..1100)
    }

    @Test
    fun lazyConsumptionDoesNotMaterializeFullSequenceUpfront() {
        val pulled = AtomicInteger(0)
        val infinite = sequence {
            var i = 1
            while (true) {
                pulled.incrementAndGet()
                yield(mail("lazy-$i", sentAt = now.minusSeconds(i.toLong())))
                i++
            }
        }

        val firstThree = selectCandidates(infinite, now, PrefetchPolicy(days = 7, count = 100)).take(3).toList()
        assertEquals(listOf("lazy-1", "lazy-2", "lazy-3"), firstThree.map { it.key.id })
        assertEquals(3, pulled.get())
    }

    private fun mail(
        id: String,
        sourceId: String = "s1",
        sentAt: Instant? = now,
        sizeBytes: Long? = 1024L,
        subject: String = "Subject $id",
    ) = MailSummary(
        key = MailKey(identity, id),
        sourceId = sourceId,
        subject = subject,
        senderAddress = "sender@example.test",
        senderName = "Sender",
        recipients = listOf("reader@example.test"),
        sentAt = sentAt,
        archivedAt = sentAt?.plusSeconds(5),
        sizeBytes = sizeBytes,
        storagePath = "storage/$id",
        attachments = AttachmentPresence.NO,
        completeness = MetadataCompleteness.LIST,
    )
}
