package moe.flinty.oamail.cache

import moe.flinty.oamail.core.FetchPriority

data class EvictionEntry(
    val id: String,
    val bytes: Long,
    val opened: Boolean,
    val prefetched: Boolean,
    val age: Long,
    val pinned: Boolean,
)

fun evictionOrder(entries: List<EvictionEntry>, priority: FetchPriority): List<EvictionEntry> =
    entries.asSequence()
        .filterNot { it.pinned }
        .filter { priority != FetchPriority.PREFETCH || (it.prefetched && !it.opened) }
        .sortedWith(
            compareBy<EvictionEntry> { if (it.prefetched && !it.opened) 0 else 1 }
                .thenBy { it.age }
                .thenBy { it.id },
        )
        .toList()
