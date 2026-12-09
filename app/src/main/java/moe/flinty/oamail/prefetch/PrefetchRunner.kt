package moe.flinty.oamail.prefetch

import java.time.Clock
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import moe.flinty.oamail.cache.CacheBodyState
import moe.flinty.oamail.cache.CacheManager
import moe.flinty.oamail.cache.IdentityStorageHandle
import moe.flinty.oamail.cache.StaleCacheGenerationException
import moe.flinty.oamail.cache.prefetchCeiling
import moe.flinty.oamail.connection.StaleSessionException
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.FetchPriority
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.LimitCause
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.core.SessionStamp
import moe.flinty.oamail.mail.DownloadCoordinator
import moe.flinty.oamail.mail.MailSummary
import moe.flinty.oamail.mail.MergedSourcePager
import moe.flinty.oamail.mail.OpenArchiverApi
import moe.flinty.oamail.reader.BodyRepository
import moe.flinty.oamail.state.SettingsRepository
import moe.flinty.oamail.state.SettingsSnapshot
import moe.flinty.oamail.state.maxMimeBytes

class PrefetchRunner internal constructor(
    private val api: OpenArchiverApi,
    private val bodyRepository: BodyRepository,
    private val cacheManagerFor: suspend (IdentityKey) -> CacheManager,
    private val settingsRepositoryFor: suspend (IdentityKey) -> SettingsRepository,
    private val resultStoreFor: suspend (IdentityKey) -> PrefetchResultStore,
    private val currentStamp: () -> SessionStamp?,
    private val networkProvider: NetworkEligibilityProvider,
    private val deviceConditionsProvider: DeviceConditionsProvider,
    private val readReadyMailIds: suspend (SessionStamp, Set<String>) -> Set<String>,
    private val isKnownUnavailable: suspend (MailKey) -> Boolean = { false },
    private val clock: Clock = Clock.systemUTC(),
    private val maxConcurrency: Int = DownloadCoordinator.DEFAULT_MAX_DOWNLOADS,
    private val pageSize: Int = MergedSourcePager.DEFAULT_PAGE_SIZE,
    private val candidateIdBudgetBytes: Long = CANDIDATE_ID_WORKING_SET_BUDGET_BYTES,
    private val persistentEpochFor: suspend (SessionStamp) -> Long = { it.epoch },
) {
    constructor(
        api: OpenArchiverApi,
        bodyRepository: BodyRepository,
        storageHandleFor: suspend (IdentityKey) -> IdentityStorageHandle,
        currentStamp: () -> SessionStamp?,
        networkProvider: NetworkEligibilityProvider,
        deviceConditionsProvider: DeviceConditionsProvider,
        isKnownUnavailable: suspend (MailKey) -> Boolean = { false },
        clock: Clock = Clock.systemUTC(),
        maxConcurrency: Int = DownloadCoordinator.DEFAULT_MAX_DOWNLOADS,
        pageSize: Int = MergedSourcePager.DEFAULT_PAGE_SIZE,
        persistentEpochFor: suspend (SessionStamp) -> Long = { it.epoch },
    ) : this(
        api = api,
        bodyRepository = bodyRepository,
        cacheManagerFor = { identity -> storageHandleFor(identity).cacheManager },
        settingsRepositoryFor = { identity -> storageHandleFor(identity).settingsRepository },
        resultStoreFor = { identity -> storageHandleFor(identity).prefetchResultStore },
        currentStamp = currentStamp,
        networkProvider = networkProvider,
        deviceConditionsProvider = deviceConditionsProvider,
        readReadyMailIds = { stamp, ids ->
            if (ids.isEmpty()) {
                emptySet()
            } else {
                val handle = storageHandleFor(stamp.identity)
                handle.cacheManager.readExistingCache(stamp) { db ->
                    withContext(Dispatchers.IO) {
                        val ready = HashSet<String>()
                        for (chunk in ids.chunked(READY_LOOKUP_CHUNK_SIZE)) {
                            db.mailDao().findByIds(chunk)
                                .asSequence()
                                .filter { it.bodyState == CacheBodyState.READY }
                                .mapTo(ready) { it.id }
                        }
                        ready
                    }
                } ?: emptySet()
            }
        },
        isKnownUnavailable = isKnownUnavailable,
        clock = clock,
        maxConcurrency = maxConcurrency,
        pageSize = pageSize,
        persistentEpochFor = persistentEpochFor,
    )

    init {
        require(maxConcurrency >= 1) { "maxConcurrency must be at least 1" }
        require(pageSize in 1..MergedSourcePager.MAX_PAGE_SIZE) {
            "pageSize must be in 1..${MergedSourcePager.MAX_PAGE_SIZE}"
        }
    }

    private class IdentityLockEntry(
        val mutex: Mutex = Mutex(),
        var waiters: Int = 0,
        var cancelEpoch: Long = 0L,
        val trackedRuns: MutableSet<Job> = LinkedHashSet(),
    )

    private val lockGuard = Any()
    private val identityLocks = HashMap<IdentityKey, IdentityLockEntry>()

    /**
     * Cancels all active AND queued prefetch runs for [identity] and waits until every tracked
     * run has completely unwound (releasing pins, downloads, and any UserStateDatabase work)
     * before returning.
     */
    suspend fun cancelIdentity(identity: IdentityKey) {
        val runsToJoin = synchronized(lockGuard) {
            val entry = identityLocks[identity] ?: return
            entry.cancelEpoch++
            val snapshot = entry.trackedRuns.toList()
            snapshot.forEach { it.cancel(CancellationException("Prefetch cancelled for identity")) }
            snapshot
        }
        runsToJoin.forEach { runJob ->
            runCatching { runJob.join() }
        }
    }

    suspend fun cancelAll() {
        val runsToJoin = synchronized(lockGuard) {
            val snapshot = ArrayList<Job>()
            for (entry in identityLocks.values) {
                entry.cancelEpoch++
                for (job in entry.trackedRuns) {
                    job.cancel(CancellationException("Prefetch cancelled for all identities"))
                    snapshot += job
                }
            }
            snapshot
        }
        runsToJoin.forEach { runJob ->
            runCatching { runJob.join() }
        }
    }

    suspend fun run(stamp: SessionStamp, settingsRevision: Long): PrefetchResult {
        val invocationJob = Job(currentCoroutineContext()[Job])
        val (entry, capturedCancelEpoch) = synchronized(lockGuard) {
            val e = identityLocks.getOrPut(stamp.identity) { IdentityLockEntry() }
            e.waiters++
            e.trackedRuns += invocationJob
            e to e.cancelEpoch
        }
        return try {
            withContext(invocationJob) {
                entry.mutex.withLock {
                    checkNotCancelledForIdentity(entry, capturedCancelEpoch)
                    executeLocked(entry, capturedCancelEpoch, stamp, settingsRevision)
                }
            }
        } finally {
            invocationJob.complete()
            synchronized(lockGuard) {
                entry.trackedRuns.remove(invocationJob)
                entry.waiters--
                if (entry.waiters <= 0 && entry.trackedRuns.isEmpty()) {
                    identityLocks.remove(stamp.identity)
                }
            }
        }
    }

    private fun checkNotCancelledForIdentity(entry: IdentityLockEntry, capturedCancelEpoch: Long) {
        val cancelled = synchronized(lockGuard) {
            entry.cancelEpoch != capturedCancelEpoch
        }
        if (cancelled) {
            throw CancellationException("Prefetch cancelled for identity")
        }
    }

    private suspend fun executeLocked(
        lockEntry: IdentityLockEntry,
        capturedCancelEpoch: Long,
        stamp: SessionStamp,
        settingsRevision: Long,
    ): PrefetchResult {
        currentCoroutineContext().ensureActive()
        checkNotCancelledForIdentity(lockEntry, capturedCancelEpoch)
        requireMatchingStamp(stamp)
        val currentAuthEpoch = persistentEpochFor(stamp)

        val settingsRepo = settingsRepositoryFor(stamp.identity)
        val resultStore = resultStoreFor(stamp.identity)
        val cacheManager = cacheManagerFor(stamp.identity)

        val previous = resultStore.read()
        val preservedAuthFailedEpoch = previous.authFailedEpoch?.takeIf { it == currentAuthEpoch }
        val initialSettings = settingsRepo.observe().first()

        // Stale settings revision: never overwrite a newer run's status.
        if (initialSettings.revision != settingsRevision) {
            return PrefetchResult(
                completed = 0,
                skipped = 0,
                failed = 0,
                pauseReason = PauseReason.SETTINGS_CHANGED,
                lastSuccess = previous.result.lastSuccess,
            )
        }

        val policy = initialSettings.prefetch
        val now = clock.instant()

        if (!policy.enabled) {
            val disabled = PrefetchResult(
                completed = 0,
                skipped = 0,
                failed = 0,
                pauseReason = PauseReason.DISABLED,
                lastSuccess = previous.result.lastSuccess,
            )
            persistIfCurrent(
                lockEntry = lockEntry,
                capturedCancelEpoch = capturedCancelEpoch,
                stamp = stamp,
                resultStore = resultStore,
                snapshot = PrefetchStatusSnapshot(
                    result = disabled,
                    notBefore = null,
                    consecutiveTransientFailures = 0,
                    authFailedEpoch = preservedAuthFailedEpoch,
                    updatedAt = now,
                ),
            )
            return disabled
        }

        // Never retry automatically after 401 until a new credential/session epoch is published.
        if (preservedAuthFailedEpoch != null) {
            return PrefetchResult(
                completed = 0,
                skipped = 0,
                failed = 0,
                pauseReason = PauseReason.AUTHENTICATION,
                lastSuccess = previous.result.lastSuccess,
            )
        }

        // Respect active Retry-After / backoff window without issuing network requests.
        val activeNotBefore = previous.notBefore
        if (activeNotBefore != null && now.isBefore(activeNotBefore)) {
            return PrefetchResult(
                completed = 0,
                skipped = 0,
                failed = 0,
                pauseReason = previous.result.pauseReason.takeIf { it != PauseReason.NONE } ?: PauseReason.NETWORK,
                lastSuccess = previous.result.lastSuccess,
            )
        }

        // Any prior notBefore is now null or expired; non-transient pauses MUST clear expired
        // retry state so schedulers never enter a 0-delay retry loop on cellular/battery/storage pauses.
        if (!eligibleNetwork(policy, networkProvider.currentSnapshot())) {
            val paused = PrefetchResult(
                completed = 0,
                skipped = 0,
                failed = 0,
                pauseReason = PauseReason.NETWORK,
                lastSuccess = previous.result.lastSuccess,
            )
            persistIfCurrent(
                lockEntry = lockEntry,
                capturedCancelEpoch = capturedCancelEpoch,
                stamp = stamp,
                resultStore = resultStore,
                snapshot = PrefetchStatusSnapshot(
                    result = paused,
                    notBefore = null,
                    consecutiveTransientFailures = 0,
                    authFailedEpoch = preservedAuthFailedEpoch,
                    updatedAt = now,
                ),
            )
            return paused
        }

        val initialConditions = deviceConditionsProvider.currentConditions()
        if (!initialConditions.batteryNotLow) {
            val paused = PrefetchResult(
                completed = 0,
                skipped = 0,
                failed = 0,
                pauseReason = PauseReason.BATTERY,
                lastSuccess = previous.result.lastSuccess,
            )
            persistIfCurrent(
                lockEntry = lockEntry,
                capturedCancelEpoch = capturedCancelEpoch,
                stamp = stamp,
                resultStore = resultStore,
                snapshot = PrefetchStatusSnapshot(
                    result = paused,
                    notBefore = null,
                    consecutiveTransientFailures = 0,
                    authFailedEpoch = preservedAuthFailedEpoch,
                    updatedAt = now,
                ),
            )
            return paused
        }
        if (!initialConditions.storageNotLow) {
            val paused = PrefetchResult(
                completed = 0,
                skipped = 0,
                failed = 0,
                pauseReason = PauseReason.STORAGE,
                lastSuccess = previous.result.lastSuccess,
            )
            persistIfCurrent(
                lockEntry = lockEntry,
                capturedCancelEpoch = capturedCancelEpoch,
                stamp = stamp,
                resultStore = resultStore,
                snapshot = PrefetchStatusSnapshot(
                    result = paused,
                    notBefore = null,
                    consecutiveTransientFailures = 0,
                    authFailedEpoch = preservedAuthFailedEpoch,
                    updatedAt = now,
                ),
            )
            return paused
        }

        checkNotCancelledForIdentity(lockEntry, capturedCancelEpoch)
        val initialGeneration = cacheManager.ticket(stamp, FetchPriority.PREFETCH).generation
        val maxMimeBytes = policy.maxMimeBytes()

        val completedCount = AtomicInteger(0)
        val skippedCount = AtomicInteger(0)
        val failedCount = AtomicInteger(0)
        val abortReason = AtomicReference<PauseReason?>(null)
        val staleSessionDetected = AtomicBoolean(false)
        val hadTransientFailure = AtomicBoolean(false)
        val latestServerRetryAt = AtomicReference<Instant?>(null)
        val latestSettings = AtomicReference<SettingsSnapshot>(initialSettings)
        var hadPartialSources = false

        val parentJob = currentCoroutineContext()[Job]
        val workJob = Job(parentJob)
        val workScope = CoroutineScope(currentCoroutineContext() + workJob)
        val monitorJob = SupervisorJob(parentJob)
        val monitorScope = CoroutineScope(currentCoroutineContext() + monitorJob)
        val unexpectedError = AtomicReference<Throwable?>(null)

        fun triggerAbort(reason: PauseReason) {
            if (abortReason.compareAndSet(null, reason)) {
                workJob.cancel(CancellationException("Prefetch paused: $reason"))
            }
        }

        fun recordTransientFailure(failure: AppFailure) {
            hadTransientFailure.set(true)
            if (failure is AppFailure.RateLimited && failure.retryAt != null) {
                while (true) {
                    val existing = latestServerRetryAt.get()
                    if (existing != null && !failure.retryAt.isAfter(existing)) break
                    if (latestServerRetryAt.compareAndSet(existing, failure.retryAt)) break
                }
            }
        }

        suspend fun checkPreCandidateGuard(): PauseReason? {
            currentCoroutineContext().ensureActive()
            checkNotCancelledForIdentity(lockEntry, capturedCancelEpoch)
            abortReason.get()?.let { return it }
            if (currentStamp() != stamp) {
                staleSessionDetected.set(true)
                throw StaleSessionException()
            }
            val liveSettings = latestSettings.get()
            if (!liveSettings.prefetch.enabled) return PauseReason.DISABLED
            if (liveSettings.revision != settingsRevision) return PauseReason.SETTINGS_CHANGED

            val currentGen = try {
                cacheManager.ticket(stamp, FetchPriority.PREFETCH).generation
            } catch (stale: StaleSessionException) {
                staleSessionDetected.set(true)
                throw stale
            } catch (_: StaleCacheGenerationException) {
                return PauseReason.SETTINGS_CHANGED
            }
            if (currentGen != initialGeneration) {
                return PauseReason.SETTINGS_CHANGED
            }
            if (!eligibleNetwork(policy, networkProvider.currentSnapshot())) {
                return PauseReason.NETWORK
            }
            val cond = deviceConditionsProvider.currentConditions()
            if (!cond.batteryNotLow) return PauseReason.BATTERY
            if (!cond.storageNotLow) return PauseReason.STORAGE
            return null
        }

        val networkMonitor = monitorScope.launch {
            networkProvider.observe().collect { snapshot ->
                if (!eligibleNetwork(policy, snapshot)) {
                    triggerAbort(PauseReason.NETWORK)
                }
            }
        }
        val settingsMonitor = monitorScope.launch {
            settingsRepo.observe().collect { snapshot ->
                latestSettings.set(snapshot)
                if (!snapshot.prefetch.enabled) {
                    triggerAbort(PauseReason.DISABLED)
                } else if (snapshot.revision != settingsRevision) {
                    triggerAbort(PauseReason.SETTINGS_CHANGED)
                }
            }
        }

        val activeJobs = ArrayList<Job>()
        val workPhase = workScope.launch {
            try {
                val sources = try {
                    api.sources(stamp)
                } catch (cancelled: CancellationException) {
                    if (!currentCoroutineContext().isActive) throw cancelled
                    null
                } catch (_: StaleSessionException) {
                    staleSessionDetected.set(true)
                    workJob.cancel(CancellationException("Stale session"))
                    return@launch
                } catch (failure: AppFailureException) {
                    failedCount.incrementAndGet()
                    handleListingFailure(failure.failure, ::recordTransientFailure, ::triggerAbort)
                    null
                }

                if (sources != null && sources.isNotEmpty() && abortReason.get() == null) {
                    val selector = CandidateSelector(
                        now = now,
                        policy = policy,
                        idBudgetBytes = candidateIdBudgetBytes,
                    )
                    val pager = MergedSourcePager(
                        sources = sources.map { it.id },
                        pageSize = pageSize,
                    ) { sourceId, page, limit ->
                        checkPreCandidateGuard()?.let { reason ->
                            triggerAbort(reason)
                            throw CancellationException("Prefetch paused: $reason")
                        }
                        api.page(stamp, sourceId, page, limit)
                    }

                    val semaphore = Semaphore(maxConcurrency)
                    var candidateLoopDone = false
                    while (!candidateLoopDone && !selector.finished && abortReason.get() == null && workJob.isActive) {
                        val guardPause = try {
                            checkPreCandidateGuard()
                        } catch (_: StaleSessionException) {
                            staleSessionDetected.set(true)
                            workJob.cancel(CancellationException("Stale session"))
                            break
                        }
                        if (guardPause != null) {
                            triggerAbort(guardPause)
                            break
                        }

                        val batch = try {
                            pager.nextStreamingBatch(
                                count = minOf(pageSize, maxOf(1, policy.count - selector.selectedCount)),
                                stopBeforeSentAt = selector.cutoff,
                            )
                        } catch (cancelled: CancellationException) {
                            if (!currentCoroutineContext().isActive) throw cancelled
                            break
                        } catch (_: StaleSessionException) {
                            staleSessionDetected.set(true)
                            workJob.cancel(CancellationException("Stale session"))
                            break
                        }

                        // Inspect source-level failures for fatal auth/TLS, 429 Retry-After, or total transient failure.
                        if (batch.failedSources.isNotEmpty()) {
                            val fatalPause = classifySourceErrors(
                                totalSources = sources.size,
                                failedCountInBatch = batch.failedSources.size,
                                itemsInBatch = batch.items.size,
                                errors = batch.failedSourceErrors.values,
                                onTransient = ::recordTransientFailure,
                            )
                            if (fatalPause != null) {
                                failedCount.incrementAndGet()
                                triggerAbort(fatalPause)
                                break
                            }
                            hadPartialSources = true
                        }

                        // Select top-N candidates FIRST (before skipping already-cached / oversized / unavailable).
                        val accepted = ArrayList<MailSummary>(batch.items.size)
                        try {
                            for (item in batch.items) {
                                when (selector.offer(item)) {
                                    CandidateSelector.Decision.ACCEPT -> {
                                        accepted += item
                                        if (selector.finished) break
                                    }
                                    CandidateSelector.Decision.SKIP -> continue
                                    CandidateSelector.Decision.STOP -> break
                                }
                            }
                        } catch (_: CandidateBudgetExceeded) {
                            triggerAbort(PauseReason.BUDGET)
                            break
                        }

                        if (accepted.isNotEmpty() && abortReason.get() == null && workJob.isActive) {
                            val readyIds = try {
                                readReadyMailIds(stamp, accepted.mapTo(HashSet()) { it.key.id })
                            } catch (_: StaleSessionException) {
                                staleSessionDetected.set(true)
                                workJob.cancel(CancellationException("Stale session"))
                                break
                            }

                            for (candidate in accepted) {
                                val preGuard = try {
                                    checkPreCandidateGuard()
                                } catch (_: StaleSessionException) {
                                    staleSessionDetected.set(true)
                                    workJob.cancel(CancellationException("Stale session"))
                                    break
                                }
                                if (preGuard != null) {
                                    triggerAbort(preGuard)
                                    break
                                }

                                if (candidate.key.id in readyIds) {
                                    skippedCount.incrementAndGet()
                                    continue
                                }
                                if (candidate.sizeBytes != null && candidate.sizeBytes > maxMimeBytes) {
                                    skippedCount.incrementAndGet()
                                    continue
                                }
                                if (isKnownUnavailable(candidate.key)) {
                                    skippedCount.incrementAndGet()
                                    continue
                                }

                                semaphore.acquire()
                                val postPermitGuard = try {
                                    checkPreCandidateGuard()
                                } catch (_: StaleSessionException) {
                                    semaphore.release()
                                    staleSessionDetected.set(true)
                                    workJob.cancel(CancellationException("Stale session"))
                                    break
                                } catch (error: Throwable) {
                                    semaphore.release()
                                    throw error
                                }
                                if (postPermitGuard != null) {
                                    semaphore.release()
                                    triggerAbort(postPermitGuard)
                                    break
                                }

                                activeJobs.removeAll { it.isCompleted }
                                val job = launch {
                                    try {
                                        executeCandidateDownload(
                                            candidate = candidate,
                                            initialGeneration = initialGeneration,
                                            cacheManager = cacheManager,
                                            checkGuard = ::checkPreCandidateGuard,
                                            completedCount = completedCount,
                                            skippedCount = skippedCount,
                                            failedCount = failedCount,
                                            abortReason = abortReason,
                                            staleSessionDetected = staleSessionDetected,
                                            recordTransientFailure = ::recordTransientFailure,
                                            triggerAbort = ::triggerAbort,
                                            cancelWorkJob = { workJob.cancel(CancellationException("Stale session")) },
                                        )
                                    } finally {
                                        semaphore.release()
                                    }
                                }
                                activeJobs += job
                            }
                        }

                        if (batch.endReached || (batch.items.isEmpty() && batch.failedSources.size >= sources.size)) {
                            candidateLoopDone = true
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                unexpectedError.compareAndSet(null, error)
                workJob.cancel(CancellationException("Unexpected prefetch error"))
            }
        }

        try {
            workPhase.join()
        } finally {
            withContext(NonCancellable) {
                if (abortReason.get() != null || staleSessionDetected.get() || parentJob?.isActive != true) {
                    workJob.cancel(CancellationException("Prefetch finishing"))
                }
                runCatching { workPhase.join() }
                runCatching { networkMonitor.cancelAndJoin() }
                runCatching { settingsMonitor.cancelAndJoin() }
                monitorJob.cancel()
                workJob.cancel()
            }
        }

        currentCoroutineContext().ensureActive()
        checkNotCancelledForIdentity(lockEntry, capturedCancelEpoch)
        unexpectedError.get()?.let { throw it }
        if (staleSessionDetected.get() || currentStamp() != stamp) {
            throw StaleSessionException()
        }

        val finalPause = abortReason.get() ?: if (hadPartialSources) PauseReason.PARTIAL_SOURCES else PauseReason.NONE
        val completed = completedCount.get()
        val skipped = skippedCount.get()
        val failed = failedCount.get()
        val finishNow = clock.instant()

        val roundSucceeded = finalPause == PauseReason.NONE && (failed == 0 || completed > 0)
        val nextLastSuccess = if (roundSucceeded) finishNow else previous.result.lastSuccess

        val baseFailures = if (
            previous.notBefore != null &&
            !now.isBefore(previous.notBefore) &&
            previous.consecutiveTransientFailures in 1 until MAX_TRANSIENT_ATTEMPTS
        ) {
            previous.consecutiveTransientFailures
        } else {
            0
        }

        val (nextTransientFailures, nextNotBefore) = if (hadTransientFailure.get()) {
            val attempts = baseFailures + 1
            val serverRetryAt = latestServerRetryAt.get()
            val localBackoffTarget = finishNow.plus(computeExponentialBackoff(attempts))
            val computedNotBefore = when {
                serverRetryAt != null && serverRetryAt.isAfter(localBackoffTarget) -> serverRetryAt
                attempts < MAX_TRANSIENT_ATTEMPTS -> localBackoffTarget
                serverRetryAt != null && serverRetryAt.isAfter(finishNow) -> serverRetryAt
                else -> null
            }
            attempts to computedNotBefore
        } else {
            // Non-transient outcomes (success or non-transient pause) MUST clear any expired
            // notBefore / transient failure counter so 05.3 never enters a 0-delay retry loop.
            0 to null
        }

        val nextAuthFailedEpoch = when {
            finalPause == PauseReason.AUTHENTICATION -> currentAuthEpoch
            roundSucceeded -> null
            previous.authFailedEpoch != null && previous.authFailedEpoch != currentAuthEpoch -> null
            else -> previous.authFailedEpoch
        }

        val result = PrefetchResult(
            completed = completed,
            skipped = skipped,
            failed = failed,
            pauseReason = finalPause,
            lastSuccess = nextLastSuccess,
        )

        persistIfCurrent(
            lockEntry = lockEntry,
            capturedCancelEpoch = capturedCancelEpoch,
            stamp = stamp,
            resultStore = resultStore,
            snapshot = PrefetchStatusSnapshot(
                result = result,
                notBefore = nextNotBefore,
                consecutiveTransientFailures = nextTransientFailures,
                authFailedEpoch = nextAuthFailedEpoch,
                updatedAt = finishNow,
            ),
        )
        return result
    }

    private suspend fun executeCandidateDownload(
        candidate: MailSummary,
        initialGeneration: Long,
        cacheManager: CacheManager,
        checkGuard: suspend () -> PauseReason?,
        completedCount: AtomicInteger,
        skippedCount: AtomicInteger,
        failedCount: AtomicInteger,
        abortReason: AtomicReference<PauseReason?>,
        staleSessionDetected: AtomicBoolean,
        recordTransientFailure: (AppFailure) -> Unit,
        triggerAbort: (PauseReason) -> Unit,
        cancelWorkJob: () -> Unit,
    ) {
        while (true) {
            val guard = try {
                checkGuard()
            } catch (_: StaleSessionException) {
                staleSessionDetected.set(true)
                cancelWorkJob()
                return
            }
            if (guard != null) {
                triggerAbort(guard)
                return
            }
            try {
                var handleGeneration = -1L
                bodyRepository.ensureBody(candidate.key, FetchPriority.PREFETCH).use { handle ->
                    handleGeneration = handle.cacheGeneration
                }
                if (handleGeneration != initialGeneration) {
                    triggerAbort(PauseReason.SETTINGS_CHANGED)
                    return
                }
                completedCount.incrementAndGet()
                return
            } catch (cancelled: CancellationException) {
                if (!currentCoroutineContext().isActive || abortReason.get() != null || staleSessionDetected.get()) {
                    throw cancelled
                }
                // Foreground preempted this pure-prefetch task inside DownloadCoordinator while our
                // runner is still active; yield and re-queue peacefully behind foreground so the
                // candidate is never silently dropped or falsely counted as complete.
                yield()
            } catch (_: StaleSessionException) {
                staleSessionDetected.set(true)
                cancelWorkJob()
                return
            } catch (_: StaleCacheGenerationException) {
                triggerAbort(PauseReason.SETTINGS_CHANGED)
                return
            } catch (failure: AppFailureException) {
                when (val f = failure.failure) {
                    AppFailure.Authentication -> {
                        failedCount.incrementAndGet()
                        triggerAbort(PauseReason.AUTHENTICATION)
                        return
                    }
                    AppFailure.ServerTls, AppFailure.ClientTlsUncertain -> {
                        failedCount.incrementAndGet()
                        triggerAbort(PauseReason.CERTIFICATE)
                        return
                    }
                    AppFailure.Limit -> {
                        val budgetExhausted = when (failure.limitCause) {
                            LimitCause.CACHE_BUDGET -> true
                            LimitCause.CONTENT_SIZE -> false
                            LimitCause.UNSPECIFIED -> isCacheAtPrefetchCeiling(cacheManager)
                        }
                        if (budgetExhausted) {
                            triggerAbort(PauseReason.BUDGET)
                        } else {
                            skippedCount.incrementAndGet()
                        }
                        return
                    }
                    AppFailure.Storage, AppFailure.KeyUnavailable -> {
                        failedCount.incrementAndGet()
                        triggerAbort(PauseReason.STORAGE)
                        return
                    }
                    AppFailure.CorruptContent,
                    AppFailure.CapabilityDenied,
                    AppFailure.ResourceUnconfirmed,
                    AppFailure.Redirect,
                    -> {
                        failedCount.incrementAndGet()
                        return
                    }
                    AppFailure.Network,
                    AppFailure.Server,
                    AppFailure.Gateway,
                    is AppFailure.RateLimited,
                    -> {
                        failedCount.incrementAndGet()
                        recordTransientFailure(f)
                        triggerAbort(PauseReason.NETWORK)
                        return
                    }
                }
            }
        }
    }

    private fun handleListingFailure(
        failure: AppFailure,
        recordTransientFailure: (AppFailure) -> Unit,
        triggerAbort: (PauseReason) -> Unit,
    ) {
        when (failure) {
            AppFailure.Authentication -> triggerAbort(PauseReason.AUTHENTICATION)
            AppFailure.ServerTls, AppFailure.ClientTlsUncertain -> triggerAbort(PauseReason.CERTIFICATE)
            AppFailure.Storage, AppFailure.KeyUnavailable -> triggerAbort(PauseReason.STORAGE)
            AppFailure.Network, AppFailure.Server, AppFailure.Gateway, is AppFailure.RateLimited -> {
                recordTransientFailure(failure)
                triggerAbort(PauseReason.NETWORK)
            }
            AppFailure.CapabilityDenied,
            AppFailure.ResourceUnconfirmed,
            AppFailure.Redirect,
            AppFailure.Limit,
            AppFailure.CorruptContent,
            -> triggerAbort(PauseReason.PARTIAL_SOURCES)
        }
    }

    private fun classifySourceErrors(
        totalSources: Int,
        failedCountInBatch: Int,
        itemsInBatch: Int,
        errors: Collection<Throwable>,
        onTransient: (AppFailure) -> Unit,
    ): PauseReason? {
        var sawCert = false
        var sawRateLimited = false
        for (error in errors) {
            if (error is AppFailureException) {
                when (val f = error.failure) {
                    AppFailure.Authentication -> return PauseReason.AUTHENTICATION
                    AppFailure.ServerTls, AppFailure.ClientTlsUncertain -> sawCert = true
                    is AppFailure.RateLimited -> {
                        onTransient(f)
                        sawRateLimited = true
                    }
                    else -> Unit
                }
            }
        }
        if (sawCert) return PauseReason.CERTIFICATE
        // Any 429 RateLimited source immediately honors Retry-After and stops firing more requests.
        if (sawRateLimited) return PauseReason.NETWORK

        if (failedCountInBatch >= totalSources && itemsInBatch == 0) {
            var sawTransient = false
            var sawStorage = false
            for (error in errors) {
                if (error is AppFailureException) {
                    when (val f = error.failure) {
                        AppFailure.Network, AppFailure.Server, AppFailure.Gateway, is AppFailure.RateLimited -> {
                            onTransient(f)
                            sawTransient = true
                        }
                        AppFailure.Storage, AppFailure.KeyUnavailable -> sawStorage = true
                        else -> Unit
                    }
                }
            }
            return when {
                sawTransient -> PauseReason.NETWORK
                sawStorage -> PauseReason.STORAGE
                else -> PauseReason.PARTIAL_SOURCES
            }
        }
        return null
    }

    private suspend fun isCacheAtPrefetchCeiling(cacheManager: CacheManager): Boolean {
        val usage = runCatching { cacheManager.usage() }.getOrNull() ?: return false
        val ceiling = prefetchCeiling(usage.limit)
        val committed = try {
            Math.addExact(usage.usedBytes, usage.reserved)
        } catch (_: ArithmeticException) {
            Long.MAX_VALUE
        }
        return committed >= ceiling
    }

    private suspend fun persistIfCurrent(
        lockEntry: IdentityLockEntry,
        capturedCancelEpoch: Long,
        stamp: SessionStamp,
        resultStore: PrefetchResultStore,
        snapshot: PrefetchStatusSnapshot,
    ) {
        currentCoroutineContext().ensureActive()
        checkNotCancelledForIdentity(lockEntry, capturedCancelEpoch)
        if (currentStamp() != stamp) {
            throw StaleSessionException()
        }
        resultStore.save(snapshot)
    }

    private fun requireMatchingStamp(expected: SessionStamp) {
        if (currentStamp() != expected) {
            throw StaleSessionException()
        }
    }

    override fun toString(): String = "PrefetchRunner(redacted)"

    private companion object {
        const val READY_LOOKUP_CHUNK_SIZE = 200
    }
}
