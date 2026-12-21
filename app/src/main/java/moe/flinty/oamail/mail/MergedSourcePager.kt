package moe.flinty.oamail.mail

import java.time.Instant
import java.util.PriorityQueue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import moe.flinty.oamail.connection.StaleSessionException

data class MergedCandidateBatch(
    val items: List<MailSummary>,
    val failedSources: Set<String>,
    val failedSourceErrors: Map<String, Throwable>,
    val endReached: Boolean,
)

/**
 * Bounded K-way merge pager over visible OpenArchiver ingestion sources.
 *
 * Each source keeps only its active page buffer, page index, and failure/exhaustion flags.
 * Deduplication is strictly by server mail record ID ([MailSummary.key.id]), never Message-ID.
 * Retained history is capped at [MAX_RETAINED_ROWS] newest items so memory stays bounded.
 */
class MergedSourcePager(
    sources: List<String>,
    private val pageSize: Int = DEFAULT_PAGE_SIZE,
    private val maxConcurrentRefresh: Int = DEFAULT_REFRESH_CONCURRENCY,
    private val loadPage: suspend (String, Int, Int) -> ArchivePage,
) {
    init {
        require(pageSize in 1..MAX_PAGE_SIZE) { "pageSize must be in 1..$MAX_PAGE_SIZE" }
        require(maxConcurrentRefresh >= 1) { "maxConcurrentRefresh must be at least 1" }
    }

    private val sourceOrder: List<String> = sources.distinct()
    private val mutex = Mutex()

    private class SourceCursor(
        val sourceId: String,
        var pageNumber: Int = 0,
        var items: List<MailSummary> = emptyList(),
        var index: Int = 0,
        var exhausted: Boolean = false,
        var failed: Boolean = false,
        var initialized: Boolean = false,
        var lastError: Throwable? = null,
        var lastPageWasNullOnly: Boolean = false,
        var lastDatedSentAt: Instant? = null,
    ) {
        fun hasBufferedItem(): Boolean = !failed && index < items.size
        fun head(): MailSummary = items[index]
        fun needsRefill(): Boolean = !failed && !exhausted && index >= items.size
    }

    private var cursors: List<SourceCursor> = sourceOrder.map { SourceCursor(it) }
    private val retained = ArrayList<MailSummary>()
    private val retainedById = HashMap<String, MailSummary>()
    private var requestedTarget: Int = 0

    @Volatile
    private var snapshot: MailWindow = MailWindow(
        items = emptyList(),
        failedSources = emptySet(),
        endReached = sourceOrder.isEmpty(),
        orderingComplete = sourceOrder.isEmpty(),
    )

    fun currentWindow(): MailWindow = snapshot

    suspend fun next(count: Int): MailWindow {
        require(count >= 0) { "count must be non-negative" }
        return mutex.withLock {
            currentCoroutineContext().ensureActive()
            if (sourceOrder.isEmpty()) {
                return@withLock publishSnapshot()
            }
            if (count == 0) {
                return@withLock snapshot
            }

            // Ensure every source has attempted its initial head page before declaring ordering complete.
            for (cursor in cursors) {
                if (!cursor.initialized && !cursor.failed) {
                    loadNextPageInto(cursor)
                }
            }

            requestedTarget = minOf(MAX_RETAINED_ROWS, retained.size + count)

            // Refill any active non-exhausted cursor whose previous page was fully consumed,
            // only if we still have room below the 500-row cap.
            if (retained.size < MAX_RETAINED_ROWS) {
                for (cursor in cursors) {
                    if (cursor.needsRefill()) {
                        loadNextPageInto(cursor)
                    }
                }
            }

            mergeIntoWindow(newItemsGoal = count)
            publishSnapshot()
        }
    }

    /**
     * Atomically reloads page 1 of every source into staged cursors.
     * On cancellation or total refresh failure (all sources fail), the previous window and cursors
     * are preserved intact so the caller never loses the displayed list or scroll anchor.
     */
    suspend fun refresh() {
        mutex.withLock {
            currentCoroutineContext().ensureActive()
            if (sourceOrder.isEmpty()) {
                cursors = emptyList()
                retained.clear()
                retainedById.clear()
                requestedTarget = 0
                publishSnapshot()
                return@withLock
            }

            val staged = sourceOrder.map { SourceCursor(it) }
            val semaphore = Semaphore(maxConcurrentRefresh)
            val failures = coroutineScope {
                staged.map { cursor ->
                    async {
                        semaphore.withPermit {
                            currentCoroutineContext().ensureActive()
                            loadNextPageInto(cursor)
                        }
                    }
                }.awaitAll()
            }

            val succeededCount = failures.count { it == null }
            val firstFailure = failures.firstOrNull { it != null }
            if (succeededCount == 0 && firstFailure != null) {
                throw firstFailure
            }

            // Atomic swap only after at least one source succeeded without cancellation.
            cursors = staged
            retained.clear()
            retainedById.clear()
            requestedTarget = 0
            publishSnapshot()
        }
    }

    /**
     * Reloads ONLY sources currently in [MailWindow.failedSources], re-merges any recovered items
     * that belong inside or ahead of the currently displayed window, and fills any shortfall up
     * to the last requested target size.
     */
    suspend fun retryFailed(): MailWindow = mutex.withLock {
        currentCoroutineContext().ensureActive()
        val failedCursors = cursors.filter { it.failed }
        if (failedCursors.isEmpty()) {
            return@withLock snapshot
        }

        val recovered = mutableListOf<SourceCursor>()
        for (cursor in failedCursors) {
            currentCoroutineContext().ensureActive()
            val failure = loadNextPageInto(cursor)
            if (failure == null) {
                recovered += cursor
            }
        }

        // Pull recovered items that belong at or ahead of the current retained tail.
        if (recovered.isNotEmpty() && retained.isNotEmpty()) {
            for (cursor in recovered) {
                while (true) {
                    currentCoroutineContext().ensureActive()
                    if (!cursor.hasBufferedItem()) {
                        if (cursor.needsRefill()) {
                            loadNextPageInto(cursor)
                        }
                        if (!cursor.hasBufferedItem()) break
                    }
                    val tail = retained.last()
                    val head = cursor.head()
                    val cmp = newestFirst.compare(head, tail)
                    if (cmp > 0) {
                        break
                    }
                    if (retained.size >= MAX_RETAINED_ROWS && cmp == 0 && head.key.id !in retainedById) {
                        break
                    }
                    cursor.index++
                    insertOrMergeRetained(head)
                }
            }
        }

        val deficit = maxOf(0, minOf(MAX_RETAINED_ROWS, requestedTarget) - retained.size)
        if (deficit > 0) {
            for (cursor in cursors) {
                if (cursor.needsRefill()) {
                    loadNextPageInto(cursor)
                }
            }
            mergeIntoWindow(newItemsGoal = deficit)
        }

        publishSnapshot()
    }

    /**
     * Removes permanently deleted mail IDs from the retained window and unconsumed cursor buffers
     * without issuing network requests.
     */
    suspend fun removeDeleted(ids: Set<String>): MailWindow = mutex.withLock {
        if (ids.isEmpty()) return@withLock snapshot
        var changed = false
        for (id in ids) {
            if (retainedById.remove(id) != null) {
                changed = true
            }
        }
        if (changed) {
            retained.removeAll { it.key.id in ids }
        }
        for (cursor in cursors) {
            if (cursor.index < cursor.items.size) {
                val tail = cursor.items.subList(cursor.index, cursor.items.size)
                if (tail.any { it.key.id in ids }) {
                    val consumedPrefix = cursor.items.subList(0, cursor.index)
                    val filteredTail = tail.filter { it.key.id !in ids }
                    cursor.items = consumedPrefix + filteredTail
                }
            }
        }
        publishSnapshot()
    }

    private suspend fun mergeIntoWindow(newItemsGoal: Int) {
        val queue = PriorityQueue<SourceCursor> { a, b ->
            val cmp = newestFirst.compare(a.head(), b.head())
            if (cmp != 0) cmp else a.sourceId.compareTo(b.sourceId)
        }
        for (cursor in cursors) {
            if (cursor.hasBufferedItem()) {
                queue.add(cursor)
            }
        }

        var delivered = 0
        while (delivered < newItemsGoal && queue.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            val best = queue.poll() ?: break
            val candidate = best.head()

            // When already at the 500-row cap, never scan further into older history.
            if (retained.size >= MAX_RETAINED_ROWS) {
                val tail = retained.last()
                val cmp = newestFirst.compare(candidate, tail)
                if (cmp > 0 || (cmp == 0 && candidate.key.id !in retainedById)) {
                    break
                }
            }

            best.index++
            val insertedNew = insertOrMergeRetained(candidate)
            if (insertedNew) {
                delivered++
            }

            if (best.hasBufferedItem()) {
                queue.add(best)
            } else if (best.needsRefill() && delivered < newItemsGoal) {
                // Only fetch the next page for the cursor whose head was consumed when more items are needed.
                val shouldRefill = retained.size < MAX_RETAINED_ROWS ||
                    newestFirst.compare(candidate, retained.last()) < 0
                if (shouldRefill) {
                    loadNextPageInto(best)
                    if (best.hasBufferedItem()) {
                        queue.add(best)
                    }
                }
            }
        }
    }

    private fun insertOrMergeRetained(candidate: MailSummary): Boolean {
        val existing = retainedById[candidate.key.id]
        if (existing != null) {
            val merged = mergeMetadata(existing, candidate)
            retainedById[merged.key.id] = merged
            val idx = retained.indexOfFirst { it.key.id == merged.key.id }
            if (idx >= 0) {
                retained[idx] = merged
                retained.sortWith(newestFirst)
            }
            return false
        }

        retained.add(candidate)
        retained.sortWith(newestFirst)
        retainedById[candidate.key.id] = candidate
        while (retained.size > MAX_RETAINED_ROWS) {
            val evicted = retained.removeAt(retained.lastIndex)
            retainedById.remove(evicted.key.id)
        }
        return candidate.key.id in retainedById
    }

    /**
     * Streams up to [count] next items in global descending [newestFirst] order directly from the
     * K-way source cursors without retaining unbounded history in memory (no 500-row UI cap).
     *
     * When [stopBeforeSentAt] is non-null, stops pulling additional pages once the merged head is
     * strictly older than [stopBeforeSentAt] or a source yields an all-dateless page.
     */
    suspend fun nextStreamingBatch(
        count: Int,
        stopBeforeSentAt: Instant? = null,
    ): MergedCandidateBatch {
        require(count >= 0) { "count must be non-negative" }
        return mutex.withLock {
            currentCoroutineContext().ensureActive()
            if (sourceOrder.isEmpty()) {
                return@withLock MergedCandidateBatch(
                    items = emptyList(),
                    failedSources = emptySet(),
                    failedSourceErrors = emptyMap(),
                    endReached = true,
                )
            }
            if (count == 0) {
                val failedErrors = cursors.filter { it.failed && it.lastError != null }
                    .associate { it.sourceId to it.lastError!! }
                val failedIds = cursors.filter { it.failed }.map { it.sourceId }.toSet()
                return@withLock MergedCandidateBatch(
                    items = emptyList(),
                    failedSources = failedIds,
                    failedSourceErrors = failedErrors,
                    endReached = false,
                )
            }

            for (cursor in cursors) {
                if (!cursor.initialized && !cursor.failed) {
                    loadNextPageInto(cursor)
                }
            }
            for (cursor in cursors) {
                if (cursor.needsRefill() && shouldRefillForCutoff(cursor, stopBeforeSentAt)) {
                    loadNextPageInto(cursor)
                }
            }

            val queue = PriorityQueue<SourceCursor> { a, b ->
                val cmp = newestFirst.compare(a.head(), b.head())
                if (cmp != 0) cmp else a.sourceId.compareTo(b.sourceId)
            }
            for (cursor in cursors) {
                if (cursor.hasBufferedItem()) {
                    queue.add(cursor)
                }
            }

            val batch = ArrayList<MailSummary>(minOf(count, MAX_PAGE_SIZE))
            var stoppedAtCutoff = false
            while (batch.size < count && queue.isNotEmpty()) {
                currentCoroutineContext().ensureActive()
                val best = queue.poll() ?: break
                val candidate = best.head()
                val sentAt = candidate.sentAt
                if (stopBeforeSentAt != null && sentAt != null && sentAt.isBefore(stopBeforeSentAt)) {
                    stoppedAtCutoff = true
                    break
                }
                best.index++
                batch.add(candidate)

                if (best.hasBufferedItem()) {
                    queue.add(best)
                } else if (best.needsRefill() && batch.size < count && shouldRefillForCutoff(best, stopBeforeSentAt)) {
                    loadNextPageInto(best)
                    if (best.hasBufferedItem()) {
                        queue.add(best)
                    }
                }
            }

            val failedErrors = LinkedHashMap<String, Throwable>()
            val failedIds = LinkedHashSet<String>()
            for (cursor in cursors) {
                if (cursor.failed) {
                    failedIds += cursor.sourceId
                    cursor.lastError?.let { failedErrors[cursor.sourceId] = it }
                }
            }
            val noMoreSources = cursors.all { cursor ->
                cursor.failed || (cursor.index >= cursor.items.size && (cursor.exhausted || !shouldRefillForCutoff(cursor, stopBeforeSentAt)))
            }
            MergedCandidateBatch(
                items = batch,
                failedSources = failedIds,
                failedSourceErrors = failedErrors,
                endReached = stoppedAtCutoff || noMoreSources,
            )
        }
    }

    private fun shouldRefillForCutoff(cursor: SourceCursor, stopBeforeSentAt: Instant?): Boolean {
        if (stopBeforeSentAt == null) return true
        if (!cursor.initialized) return true
        if (cursor.lastPageWasNullOnly) return false
        val oldestDated = cursor.lastDatedSentAt
        return oldestDated == null || !oldestDated.isBefore(stopBeforeSentAt)
    }

    private suspend fun loadNextPageInto(cursor: SourceCursor): Throwable? {
        val nextPage = cursor.pageNumber + 1
        return try {
            val loaded = loadPage(cursor.sourceId, nextPage, pageSize)
            cursor.pageNumber = nextPage
            cursor.initialized = true
            cursor.failed = false
            cursor.lastError = null
            cursor.items = loaded.items.sortedWith(newestFirst)
            cursor.index = 0
            val datedSentAts = cursor.items.mapNotNull { it.sentAt }
            cursor.lastPageWasNullOnly = cursor.items.isNotEmpty() && datedSentAts.isEmpty()
            cursor.lastDatedSentAt = datedSentAts.minOrNull()
            val effectiveLimit = if (loaded.limit > 0) loaded.limit else pageSize
            cursor.exhausted = loaded.items.isEmpty() ||
                loaded.items.size < effectiveLimit ||
                (loaded.total > 0L && loaded.page.toLong() * effectiveLimit.toLong() >= loaded.total)
            null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (stale: StaleSessionException) {
            throw stale
        } catch (error: Throwable) {
            cursor.failed = true
            cursor.lastError = error
            error
        }
    }

    private fun publishSnapshot(): MailWindow {
        val failed = cursors.filter { it.failed }.map { it.sourceId }.toSet()
        val allInitialized = cursors.all { it.initialized }
        val orderingComplete = failed.isEmpty() && allInitialized
        val endReached = orderingComplete && cursors.all { it.exhausted && it.index >= it.items.size }
        return MailWindow(
            items = retained.toList(),
            failedSources = failed,
            endReached = endReached,
            orderingComplete = orderingComplete,
        ).also { snapshot = it }
    }

    companion object {
        const val DEFAULT_PAGE_SIZE: Int = 50
        const val MAX_PAGE_SIZE: Int = 100
        const val MAX_RETAINED_ROWS: Int = 500
        const val DEFAULT_REFRESH_CONCURRENCY: Int = 4
    }
}
