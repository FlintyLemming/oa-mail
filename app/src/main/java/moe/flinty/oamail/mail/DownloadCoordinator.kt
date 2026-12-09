package moe.flinty.oamail.mail

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.ContinuationInterceptor
import moe.flinty.oamail.connection.IdentityLifecycle
import moe.flinty.oamail.core.FetchPriority
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.core.SessionStamp

data class DownloadKey(
    val stamp: SessionStamp,
    val resource: String,
) {
    init {
        require(resource.isNotBlank()) { "Download resource key must not be blank" }
    }
}

/**
 * Coordinates all content downloads (MIME, attachments, exports, external images) under a global
 * concurrency limit (default 2) with request coalescing, foreground priority, pure-prefetch
 * preemption, and per-identity / per-resource cancellation.
 *
 * Callers supply their own isolated HTTP/auth clients inside [block] and distinct [DownloadKey.resource]
 * prefixes (`mime:<id>`, `attachment:<mailId>:<attId>`, `image:<...>`, etc.) so credentials and
 * authentication policies are never shared across download classes.
 */
class DownloadCoordinator(
    private val maxDownloads: Int = DEFAULT_MAX_DOWNLOADS,
) : IdentityLifecycle.Participant {
    init {
        require(maxDownloads >= 1) { "maxDownloads must be at least 1" }
    }

    private class SharedTask(
        val key: DownloadKey,
        val block: suspend () -> Any?,
    ) {
        val permitReady = CompletableDeferred<Unit>()
        val result = CompletableDeferred<Any?>()
        var foregroundSubscribers: Int = 0
        var prefetchSubscribers: Int = 0
        var running: Boolean = false
        var preempted: Boolean = false
        var finished: Boolean = false
        var runnerJob: Job? = null

        val hasForeground: Boolean
            get() = foregroundSubscribers > 0

        val totalSubscribers: Int
            get() = foregroundSubscribers + prefetchSubscribers
    }

    private val stateLock = Any()
    private val internalScope = CoroutineScope(SupervisorJob())
    private val tasksByKey = LinkedHashMap<DownloadKey, SharedTask>()
    private val activeRunning = ArrayList<SharedTask>()
    private val waitingForeground = ArrayDeque<SharedTask>()
    private val waitingPrefetch = ArrayDeque<SharedTask>()

    suspend fun <T> run(
        key: DownloadKey,
        priority: FetchPriority,
        block: suspend () -> T,
    ): T {
        currentCoroutineContext().ensureActive()
        val interceptor = currentCoroutineContext()[ContinuationInterceptor] ?: Dispatchers.Default

        var preemptedJob: Job? = null
        val task: SharedTask = synchronized(stateLock) {
            val existing = tasksByKey[key]
            if (existing != null && !existing.finished && !existing.preempted) {
                addSubscriberLocked(existing, priority)
                if (priority == FetchPriority.FOREGROUND && !existing.running) {
                    if (waitingPrefetch.remove(existing)) {
                        waitingForeground.addLast(existing)
                    }
                    preemptedJob = tryPreemptPurePrefetchLocked()
                }
                existing
            } else {
                val created = SharedTask(key = key) { block() }
                addSubscriberLocked(created, priority)
                tasksByKey[key] = created
                if (activeRunning.size < maxDownloads) {
                    created.running = true
                    activeRunning += created
                    created.permitReady.complete(Unit)
                } else {
                    if (priority == FetchPriority.FOREGROUND) {
                        waitingForeground.addLast(created)
                        preemptedJob = tryPreemptPurePrefetchLocked()
                    } else {
                        waitingPrefetch.addLast(created)
                    }
                }
                startRunnerLocked(created, interceptor)
                created
            }
        }

        preemptedJob?.cancel()

        return try {
            @Suppress("UNCHECKED_CAST")
            task.result.await() as T
        } finally {
            var jobToCancel: Job? = null
            var preemptForWaiter: Job? = null
            synchronized(stateLock) {
                removeSubscriberLocked(task, priority)
                if (!task.finished) {
                    if (task.totalSubscribers == 0) {
                        detachTaskLocked(task)
                        jobToCancel = task.runnerJob
                    } else if (!task.hasForeground) {
                        if (!task.running && waitingForeground.remove(task)) {
                            waitingPrefetch.addLast(task)
                        } else if (task.running && waitingForeground.isNotEmpty()) {
                            preemptForWaiter = tryPreemptPurePrefetchLocked()
                        }
                    }
                }
            }
            preemptForWaiter?.cancel()
            if (jobToCancel != null) {
                withContext(NonCancellable) {
                    jobToCancel.cancelAndJoin()
                }
            }
        }
    }

    suspend fun cancelIdentity(identity: IdentityKey) {
        cancelMatching { it.key.stamp.identity == identity }
    }

    suspend fun cancelPrefetch() {
        cancelMatching { !it.hasForeground }
    }

    suspend fun cancelResource(identity: IdentityKey, resource: String) {
        cancelMatching { it.key.stamp.identity == identity && it.key.resource == resource }
    }

    suspend fun cancelMailResources(key: MailKey) {
        val mimeResource = mimeResourceKey(key.id)
        val attachmentPrefix = attachmentResourcePrefix(key.id)
        cancelMatching { task ->
            task.key.stamp.identity == key.identity && (
                task.key.resource == mimeResource ||
                    task.key.resource.startsWith(attachmentPrefix)
                )
        }
    }

    suspend fun cancelAll() {
        cancelMatching { true }
    }

    override suspend fun stop(identity: IdentityKey) = cancelIdentity(identity)

    override suspend fun stopAndPurge(identity: IdentityKey) = cancelIdentity(identity)

    override suspend fun stopAll() = cancelAll()

    override suspend fun stopAndPurgeAll() = cancelAll()

    private suspend fun cancelMatching(predicate: (SharedTask) -> Boolean) {
        val jobs = synchronized(stateLock) {
            val matched = LinkedHashSet<SharedTask>()
            tasksByKey.values.filterTo(matched, predicate)
            activeRunning.filterTo(matched, predicate)
            waitingForeground.filterTo(matched, predicate)
            waitingPrefetch.filterTo(matched, predicate)
            matched.mapNotNull { task ->
                task.preempted = true
                detachTaskLocked(task)
                task.runnerJob
            }
        }
        jobs.forEach { it.cancel() }
        jobs.forEach { it.join() }
    }

    private fun startRunnerLocked(task: SharedTask, interceptor: ContinuationInterceptor) {
        val job = internalScope.launch(interceptor) {
            var outcomeValue: Any? = null
            var outcomeError: Throwable? = null
            var hasValue = false
            try {
                task.permitReady.await()
                currentCoroutineContext().ensureActive()
                outcomeValue = task.block()
                hasValue = true
            } catch (error: Throwable) {
                outcomeError = error
            } finally {
                synchronized(stateLock) {
                    finishTaskLocked(task)
                }
                if (hasValue) {
                    task.result.complete(outcomeValue)
                } else {
                    task.result.completeExceptionally(
                        outcomeError ?: CancellationException("Download cancelled"),
                    )
                }
            }
        }
        task.runnerJob = job
        // Handle cancellation before the coroutine body even enters try/finally.
        job.invokeOnCompletion { cause ->
            val wasAlreadyFinished = synchronized(stateLock) {
                if (task.finished) {
                    true
                } else {
                    finishTaskLocked(task)
                    false
                }
            }
            if (!wasAlreadyFinished) {
                task.result.completeExceptionally(cause ?: CancellationException("Download cancelled"))
            }
        }
    }

    private fun finishTaskLocked(task: SharedTask) {
        if (task.finished) return
        task.finished = true
        task.running = false
        detachTaskLocked(task)
        activeRunning.remove(task)
        dispatchNextLocked()
    }

    private fun detachTaskLocked(task: SharedTask) {
        if (tasksByKey[task.key] === task) {
            tasksByKey.remove(task.key)
        }
        waitingForeground.remove(task)
        waitingPrefetch.remove(task)
    }

    private fun dispatchNextLocked() {
        while (activeRunning.size < maxDownloads) {
            val next = pollNextValidLocked(waitingForeground) ?: pollNextValidLocked(waitingPrefetch) ?: break
            next.running = true
            activeRunning += next
            next.permitReady.complete(Unit)
        }
    }

    private fun pollNextValidLocked(queue: ArrayDeque<SharedTask>): SharedTask? {
        while (queue.isNotEmpty()) {
            val candidate = queue.removeFirst()
            if (!candidate.finished && !candidate.preempted && candidate.totalSubscribers > 0) {
                return candidate
            }
        }
        return null
    }

    private fun tryPreemptPurePrefetchLocked(): Job? {
        val inFlightPreemptions = activeRunning.count { it.preempted && !it.finished }
        if (inFlightPreemptions >= waitingForeground.size) {
            return null
        }
        val victim = activeRunning.lastOrNull { !it.hasForeground && !it.preempted && !it.finished }
            ?: return null
        victim.preempted = true
        if (tasksByKey[victim.key] === victim) {
            tasksByKey.remove(victim.key)
        }
        return victim.runnerJob
    }

    private fun addSubscriberLocked(task: SharedTask, priority: FetchPriority) {
        when (priority) {
            FetchPriority.FOREGROUND -> task.foregroundSubscribers++
            FetchPriority.PREFETCH -> task.prefetchSubscribers++
        }
    }

    private fun removeSubscriberLocked(task: SharedTask, priority: FetchPriority) {
        when (priority) {
            FetchPriority.FOREGROUND -> if (task.foregroundSubscribers > 0) task.foregroundSubscribers--
            FetchPriority.PREFETCH -> if (task.prefetchSubscribers > 0) task.prefetchSubscribers--
        }
    }

    companion object {
        const val DEFAULT_MAX_DOWNLOADS: Int = 2

        fun mimeResourceKey(mailId: String): String = "mime:$mailId"

        fun attachmentResourceKey(mailId: String, attachmentId: String): String =
            "attachment:$mailId:$attachmentId"

        private fun attachmentResourcePrefix(mailId: String): String = "attachment:$mailId:"
    }
}
