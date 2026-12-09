package moe.flinty.oamail.cache

import java.time.Instant
import moe.flinty.oamail.core.FetchPriority
import moe.flinty.oamail.core.ReadStatus
import moe.flinty.oamail.state.ReadFacts
import moe.flinty.oamail.state.resolveReadStatus
import org.junit.Assert.assertEquals
import org.junit.Test

class EvictionPolicyTest {

    @Test
    fun prefetchCannotEvictOpenedOrPinnedMail() {
        val entries = listOf(
            EvictionEntry(id = "opened", bytes = 10, opened = true, prefetched = false, age = 1, pinned = false),
            EvictionEntry(id = "old-prefetch", bytes = 10, opened = false, prefetched = true, age = 2, pinned = false),
            EvictionEntry(id = "pinned", bytes = 10, opened = false, prefetched = true, age = 0, pinned = true),
        )
        assertEquals(
            listOf("old-prefetch"),
            evictionOrder(entries, FetchPriority.PREFETCH).map { it.id },
        )
    }

    @Test
    fun prefetchCanEvictHistoricalDefaultReadAndSwipedMailWhenNeverOpened() {
        val baseline = Instant.parse("2026-12-08T00:00:00Z")
        // Historical mail resolves as READ by baseline, and swiped mail resolves as READ by override,
        // yet neither sets opened = true; both prefetched entries remain evictable by prefetch.
        val historicalStatus = resolveReadStatus(
            ReadFacts(baseline.minusSeconds(3600), baseline.minusSeconds(1800)),
            baseline,
            hasOverride = false,
        )
        val swipedStatus = resolveReadStatus(
            ReadFacts(baseline.plusSeconds(60), baseline.plusSeconds(120)),
            baseline,
            hasOverride = true,
        )
        assertEquals(ReadStatus.READ, historicalStatus)
        assertEquals(ReadStatus.READ, swipedStatus)

        val entries = listOf(
            EvictionEntry(id = "historical-prefetched", bytes = 100, opened = false, prefetched = true, age = 10, pinned = false),
            EvictionEntry(id = "swiped-prefetched", bytes = 100, opened = false, prefetched = true, age = 20, pinned = false),
            EvictionEntry(id = "opened-prefetched", bytes = 100, opened = true, prefetched = true, age = 5, pinned = false),
            EvictionEntry(id = "foreground-unopened", bytes = 100, opened = false, prefetched = false, age = 1, pinned = false),
        )
        assertEquals(
            listOf("historical-prefetched", "swiped-prefetched"),
            evictionOrder(entries, FetchPriority.PREFETCH).map { it.id },
        )
    }

    @Test
    fun foregroundEvictsUnopenedPrefetchFirstThenNormalLruAndSkipsPinned() {
        val entries = listOf(
            EvictionEntry(id = "opened-newest", bytes = 50, opened = true, prefetched = false, age = 300, pinned = false),
            EvictionEntry(id = "opened-oldest", bytes = 50, opened = true, prefetched = false, age = 100, pinned = false),
            EvictionEntry(id = "prefetch-newer", bytes = 50, opened = false, prefetched = true, age = 250, pinned = false),
            EvictionEntry(id = "prefetch-older", bytes = 50, opened = false, prefetched = true, age = 150, pinned = false),
            EvictionEntry(id = "pinned-oldest", bytes = 50, opened = false, prefetched = true, age = 1, pinned = true),
            EvictionEntry(id = "opened-prefetch", bytes = 50, opened = true, prefetched = true, age = 200, pinned = false),
        )
        assertEquals(
            listOf("prefetch-older", "prefetch-newer", "opened-oldest", "opened-prefetch", "opened-newest"),
            evictionOrder(entries, FetchPriority.FOREGROUND).map { it.id },
        )
    }

    @Test
    fun metadataOnlyRowsAreEvictableByForegroundInLruOrder() {
        val entries = listOf(
            EvictionEntry(id = "meta-new", bytes = 512, opened = false, prefetched = false, age = 200, pinned = false),
            EvictionEntry(id = "meta-old", bytes = 512, opened = false, prefetched = false, age = 50, pinned = false),
            EvictionEntry(id = "meta-tie-b", bytes = 512, opened = false, prefetched = false, age = 100, pinned = false),
            EvictionEntry(id = "meta-tie-a", bytes = 512, opened = false, prefetched = false, age = 100, pinned = false),
        )
        assertEquals(
            listOf("meta-old", "meta-tie-a", "meta-tie-b", "meta-new"),
            evictionOrder(entries, FetchPriority.FOREGROUND).map { it.id },
        )
        assertEquals(emptyList<String>(), evictionOrder(entries, FetchPriority.PREFETCH).map { it.id })
    }
}
