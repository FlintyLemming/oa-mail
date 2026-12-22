package moe.flinty.oamail.mail

import androidx.room.withTransaction
import com.squareup.moshi.JsonReader
import com.squareup.moshi.JsonWriter
import java.io.IOException
import java.io.InputStream
import java.time.DateTimeException
import java.time.Instant
import java.util.Collections
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import moe.flinty.oamail.cache.BudgetedDatabaseWriter
import moe.flinty.oamail.cache.CacheBodyState
import moe.flinty.oamail.cache.CacheManager
import moe.flinty.oamail.cache.CacheObjectKind
import moe.flinty.oamail.cache.CacheTicket
import moe.flinty.oamail.cache.DefaultCacheManager
import moe.flinty.oamail.cache.IdentityStorageHandle
import moe.flinty.oamail.cache.KIB
import moe.flinty.oamail.cache.MIB
import moe.flinty.oamail.cache.MailEntity
import moe.flinty.oamail.cache.MailSourceEntity
import moe.flinty.oamail.cache.ObjectId
import moe.flinty.oamail.cache.SourceEntity
import moe.flinty.oamail.cache.StaleCacheGenerationException
import moe.flinty.oamail.connection.StaleSessionException
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.AttachmentPresence
import moe.flinty.oamail.core.FetchPriority
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.LimitCause
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.core.SessionStamp
import moe.flinty.oamail.state.maxMimeBytes
import moe.flinty.oamail.state.normalizeSenderAddress
import okio.Buffer
import okio.Pipe
import okio.Sink
import okio.Timeout
import okio.buffer

data class FetchedMime(
    val ticket: CacheTicket,
    val metadata: MailSummary,
    val attachments: List<RemoteAttachment>,
    val objectId: ObjectId,
)

/**
 * Internal signal distinguishing a prefetch-only size/budget limit rejection so a coalesced
 * foreground caller can retry once under foreground limits without elevating prefetch itself.
 */
internal class PrefetchMimeLimitException(
    val limitCause: LimitCause = LimitCause.CONTENT_SIZE,
) : IOException("Prefetch MIME limit exceeded")

data class PreloadedCachedPage(
    val query: ListQuery,
    val window: MailWindow,
    val lastSyncedAtMillis: Long?,
)

data class BatchDeleteResult(
    val deletedIds: Set<String>,
    val failedById: Map<String, MailDeleteFailureReason>,
) {
    val allSucceeded: Boolean
        get() = failedById.isEmpty()

    val primaryFailureReason: MailDeleteFailureReason?
        get() = failedById.values.firstOrNull()
}

interface MailRepository {
    fun list(query: ListQuery): Flow<MailWindow>
    suspend fun loadNext()
    suspend fun refresh()
    suspend fun retryFailed()
    suspend fun fetchMime(key: MailKey, priority: FetchPriority): FetchedMime
    suspend fun readAllCachedPage(
        query: ListQuery,
        limit: Int = MergedSourcePager.DEFAULT_PAGE_SIZE,
        offset: Int = 0,
    ): MailWindow = MailWindow(
        items = emptyList(),
        failedSources = emptySet(),
        endReached = true,
        orderingComplete = true,
    )

    suspend fun lastSyncedAtMillis(): Long? = null

    /**
     * Synchronously consumes a one-shot preloaded cached page staged for [stamp] and [query]
     * during cold start, returning `null` if unavailable, stale, or already consumed.
     */
    fun consumePreloadedCachedPage(
        stamp: SessionStamp?,
        query: ListQuery,
    ): PreloadedCachedPage? = null

    /**
     * Permanently deletes the specified emails on the OpenArchiver server (`DELETE /api/v1/archived-emails/{id}`)
     * with bounded concurrency and cleans up local encrypted cache, read records, and active list windows
     * for all confirmed-deleted (and already-404) IDs.
     */
    suspend fun deleteMails(mailIds: List<String>): BatchDeleteResult = BatchDeleteResult(
        deletedIds = emptySet(),
        failedById = mailIds.associateWith { MailDeleteFailureReason.OTHER },
    )

    /**
     * Triggers an immediate incremental remote sync on eligible live OpenArchiver ingestion sources
     * (`POST /api/v1/ingestion-sources/{id}/sync`), polls `GET /api/v1/ingestion-sources` until
     * completion (or timeout), and refreshes the active local mail list window for [query].
     */
    suspend fun pullNewEmails(
        query: ListQuery = ListQuery(),
        onProgress: suspend (RemotePullProgress) -> Unit = {},
    ): RemotePullResult = RemotePullResult(status = RemotePullStatus.FAILED)
}

class DefaultMailRepository(
    private val api: OpenArchiverApi,
    private val currentStamp: () -> SessionStamp,
    private val persistSources: suspend (SessionStamp, List<SourceSummary>) -> Unit,
    private val persistMetadata: suspend (SessionStamp, String?, List<MailSummary>) -> Unit,
    private val readCachedWindow: suspend (SessionStamp, ListQuery, Int, Int) -> List<MailSummary>,
    private val downloadCoordinator: DownloadCoordinator = DownloadCoordinator(),
    private val findCachedMime: suspend (SessionStamp, MailKey, FetchPriority) -> FetchedMime? = { _, _, _ -> null },
    private val downloadMime: suspend (SessionStamp, MailKey, FetchPriority, Long) -> FetchedMime = { _, _, _, _ ->
        throw AppFailureException(AppFailure.Storage)
    },
    private val availableForegroundMimeBudget: suspend (SessionStamp, IdentityKey) -> Long = { _, _ ->
        FOREGROUND_MAX_MIME_BYTES
    },
    private val prefetchMaxMimeBytes: suspend () -> Long = { DEFAULT_PREFETCH_MAX_MIME_BYTES },
    private val prefetchMaxMimeBytesFor: (suspend (IdentityKey) -> Long)? = null,
    private val pageSize: Int = MergedSourcePager.DEFAULT_PAGE_SIZE,
    private val readAllCachedWindow: suspend (SessionStamp, ListQuery, Int, Int) -> List<MailSummary> = { _, _, _, _ ->
        emptyList()
    },
    private val readLastSyncedAtMillis: suspend (SessionStamp) -> Long? = { null },
    private val persistBatchedMetadata: suspend (SessionStamp, List<Pair<String?, List<MailSummary>>>) -> Unit = { stamp, batches ->
        val combined = batches.flatMap { it.second }
        if (combined.isNotEmpty()) {
            val singleSource = batches.map { it.first }.distinct().singleOrNull()
            persistMetadata(stamp, singleSource, combined)
        }
    },
    private val cleanupDeletedLocally: suspend (SessionStamp, Set<String>) -> Unit = { _, _ -> },
    private val initialPollDelayMillis: Long = DEFAULT_INITIAL_POLL_DELAY_MILLIS,
    private val pollIntervalMillis: Long = DEFAULT_POLL_INTERVAL_MILLIS,
    private val maxPollWindowMillis: Long = DEFAULT_MAX_POLL_WINDOW_MILLIS,
    private val intermediateRefreshIntervalMillis: Long = DEFAULT_INTERMEDIATE_REFRESH_INTERVAL_MILLIS,
    private val remoteSyncClockMillis: () -> Long = System::currentTimeMillis,
    private val remoteSyncDelay: suspend (Long) -> Unit = { millis -> if (millis > 0L) delay(millis) },
) : MailRepository {
    constructor(
        api: OpenArchiverApi,
        currentStamp: () -> SessionStamp,
        cacheManagerFor: suspend (IdentityKey) -> DefaultCacheManager,
        clockMillis: () -> Long = System::currentTimeMillis,
        pageSize: Int = MergedSourcePager.DEFAULT_PAGE_SIZE,
    ) : this(
        api = api,
        currentStamp = currentStamp,
        persistSources = { stamp, sources ->
            val manager = cacheManagerFor(stamp.identity)
            persistSourcesBestEffort(manager, stamp, sources, clockMillis())
        },
        persistMetadata = { stamp, queriedSourceId, items ->
            val manager = cacheManagerFor(stamp.identity)
            persistMailSummariesBestEffort(manager, stamp, queriedSourceId, items, clockMillis())
        },
        readCachedWindow = { stamp, query, limit, offset ->
            val manager = cacheManagerFor(stamp.identity)
            manager.readExistingCache(stamp) { db ->
                LocalSearch(stamp.identity).listCached(db, query, limit, offset)
            } ?: emptyList()
        },
        pageSize = pageSize,
        readAllCachedWindow = { stamp, query, limit, offset ->
            val manager = cacheManagerFor(stamp.identity)
            manager.readExistingCache(stamp) { db ->
                LocalSearch(stamp.identity).listAllCached(db, query, limit, offset)
            } ?: emptyList()
        },
        readLastSyncedAtMillis = { stamp ->
            val manager = cacheManagerFor(stamp.identity)
            manager.readExistingCache(stamp) { db ->
                LocalSearch(stamp.identity).lastSyncedAtMillis(db)
            }
        },
        persistBatchedMetadata = { stamp, sourceBatches ->
            val manager = cacheManagerFor(stamp.identity)
            persistMultiSourceSummariesBestEffort(manager, stamp, sourceBatches, clockMillis())
        },
        cleanupDeletedLocally = { stamp, deletedIds ->
            val manager = cacheManagerFor(stamp.identity)
            reclaimDeletedCacheRowsOnly(manager, deletedIds)
        },
    )

    constructor(
        api: OpenArchiverApi,
        remoteContentSource: RemoteContentSource,
        downloadCoordinator: DownloadCoordinator,
        currentStamp: () -> SessionStamp,
        storageHandleFor: suspend (IdentityKey) -> IdentityStorageHandle,
        prefetchMaxMimeBytes: (suspend () -> Long)? = null,
        clockMillis: () -> Long = System::currentTimeMillis,
        pageSize: Int = MergedSourcePager.DEFAULT_PAGE_SIZE,
        onInvalidateDeletedMails: suspend (IdentityKey, Set<String>) -> Unit = { _, _ -> },
    ) : this(
        api = api,
        currentStamp = currentStamp,
        persistSources = { stamp, sources ->
            val handle = storageHandleFor(stamp.identity)
            persistSourcesBestEffort(handle.cacheManager, stamp, sources, clockMillis())
        },
        persistMetadata = { stamp, queriedSourceId, items ->
            val handle = storageHandleFor(stamp.identity)
            persistMailSummariesBestEffort(handle.cacheManager, stamp, queriedSourceId, items, clockMillis())
        },
        readCachedWindow = { stamp, query, limit, offset ->
            val handle = storageHandleFor(stamp.identity)
            handle.cacheManager.readExistingCache(stamp) { db ->
                LocalSearch(stamp.identity).listCached(db, query, limit, offset)
            } ?: emptyList()
        },
        downloadCoordinator = downloadCoordinator,
        findCachedMime = { stamp, key, priority ->
            val handle = storageHandleFor(stamp.identity)
            findVerifiedCachedMime(handle, stamp, key, priority)
        },
        downloadMime = { stamp, key, priority, mimeLimitBytes ->
            val handle = storageHandleFor(stamp.identity)
            downloadMimeToEncryptedStore(
                remoteContentSource = remoteContentSource,
                handle = handle,
                stamp = stamp,
                key = key,
                priority = priority,
                mimeLimitBytes = mimeLimitBytes,
                nowMillis = clockMillis(),
            )
        },
        availableForegroundMimeBudget = { _, identity ->
            val handle = storageHandleFor(identity)
            minOf(FOREGROUND_MAX_MIME_BYTES, handle.cacheManager.usage().limit)
        },
        prefetchMaxMimeBytes = prefetchMaxMimeBytes ?: { DEFAULT_PREFETCH_MAX_MIME_BYTES },
        prefetchMaxMimeBytesFor = if (prefetchMaxMimeBytes != null) {
            null
        } else {
            { identity ->
                storageHandleFor(identity).settingsRepository.observe().first().prefetch.maxMimeBytes()
            }
        },
        pageSize = pageSize,
        readAllCachedWindow = { stamp, query, limit, offset ->
            val handle = storageHandleFor(stamp.identity)
            handle.cacheManager.readExistingCache(stamp) { db ->
                LocalSearch(stamp.identity).listAllCached(db, query, limit, offset)
            } ?: emptyList()
        },
        readLastSyncedAtMillis = { stamp ->
            val handle = storageHandleFor(stamp.identity)
            handle.cacheManager.readExistingCache(stamp) { db ->
                LocalSearch(stamp.identity).lastSyncedAtMillis(db)
            }
        },
        persistBatchedMetadata = { stamp, sourceBatches ->
            val handle = storageHandleFor(stamp.identity)
            persistMultiSourceSummariesBestEffort(handle.cacheManager, stamp, sourceBatches, clockMillis())
        },
        cleanupDeletedLocally = { stamp, deletedIds ->
            val handle = storageHandleFor(stamp.identity)
            cleanupDeletedMailsLocally(
                handle = handle,
                downloadCoordinator = downloadCoordinator,
                identity = stamp.identity,
                deletedIds = deletedIds,
                onInvalidateDeletedMails = onInvalidateDeletedMails,
            )
        },
    )

    private class QuerySession(
        val query: ListQuery,
        val flow: MutableStateFlow<MailWindow> = MutableStateFlow(EMPTY_WINDOW),
        val mutex: Mutex = Mutex(),
        var stamp: SessionStamp? = null,
        var pager: MergedSourcePager? = null,
        var searchNextPage: Int = 1,
        var searchEndReached: Boolean = false,
        var retainedSearch: ArrayList<MailSummary> = ArrayList(),
        var retainedSearchById: HashMap<String, MailSummary> = HashMap(),
        var cachedLoadedCount: Int = 0,
    )

    private data class StagedColdStartPreload(
        val stamp: SessionStamp,
        val page: PreloadedCachedPage,
    )

    private val sessionLock = Any()
    private var activeSession: QuerySession = QuerySession(ListQuery())
    private val stagedColdStartPreload = AtomicReference<StagedColdStartPreload?>(null)

    internal fun stageColdStartPreload(
        stamp: SessionStamp,
        query: ListQuery,
        window: MailWindow,
        lastSyncedAtMillis: Long?,
    ) {
        stagedColdStartPreload.set(
            StagedColdStartPreload(
                stamp = stamp,
                page = PreloadedCachedPage(
                    query = query,
                    window = window,
                    lastSyncedAtMillis = lastSyncedAtMillis,
                ),
            ),
        )
    }

    internal fun clearColdStartPreload() {
        stagedColdStartPreload.set(null)
    }

    override fun consumePreloadedCachedPage(
        stamp: SessionStamp?,
        query: ListQuery,
    ): PreloadedCachedPage? {
        if (stamp == null) return null
        val staged = stagedColdStartPreload.get() ?: return null
        if (staged.stamp != stamp) {
            stagedColdStartPreload.compareAndSet(staged, null)
            return null
        }
        if (staged.page.query != query) return null
        return if (stagedColdStartPreload.compareAndSet(staged, null)) {
            staged.page
        } else {
            null
        }
    }

    override fun list(query: ListQuery): Flow<MailWindow> {
        val session = synchronized(sessionLock) {
            if (activeSession.query == query) {
                activeSession
            } else {
                QuerySession(query).also { activeSession = it }
            }
        }
        return session.flow.asStateFlow()
    }

    override suspend fun loadNext() {
        val session = synchronized(sessionLock) { activeSession }
        session.mutex.withLock {
            val stamp = currentStamp()
            resetIfIdentityChanged(session, stamp)
            when {
                session.query.cachedOnly -> loadNextCached(session, stamp)
                session.query.mailbox != null -> loadNextMailboxSearch(session, stamp)
                else -> loadNextMergedSources(session, stamp)
            }
        }
    }

    override suspend fun refresh() {
        val session = synchronized(sessionLock) { activeSession }
        session.mutex.withLock {
            val stamp = currentStamp()
            resetIfIdentityChanged(session, stamp)
            when {
                session.query.cachedOnly -> refreshCached(session, stamp)
                session.query.mailbox != null -> refreshMailboxSearch(session, stamp)
                else -> refreshMergedSources(session, stamp)
            }
        }
    }

    override suspend fun retryFailed() {
        val session = synchronized(sessionLock) { activeSession }
        session.mutex.withLock {
            val stamp = currentStamp()
            resetIfIdentityChanged(session, stamp)
            if (session.query.cachedOnly || session.query.mailbox != null) {
                return@withLock
            }
            val pager = session.pager ?: return@withLock
            session.flow.value = pager.retryFailed()
        }
    }

    override suspend fun readAllCachedPage(
        query: ListQuery,
        limit: Int,
        offset: Int,
    ): MailWindow {
        require(limit >= 0) { "limit must be non-negative" }
        require(offset >= 0) { "offset must be non-negative" }
        val stamp = currentStamp()
        if (limit == 0) {
            return MailWindow(
                items = emptyList(),
                failedSources = emptySet(),
                endReached = true,
                orderingComplete = true,
            )
        }
        val fetchLimit = if (limit == Int.MAX_VALUE) Int.MAX_VALUE else limit + 1
        val fetched = readAllCachedWindow(stamp, query, fetchLimit, offset)
        val hasMore = limit < Int.MAX_VALUE && fetched.size > limit
        val items = if (hasMore) fetched.take(limit) else fetched
        return MailWindow(
            items = items,
            failedSources = emptySet(),
            endReached = !hasMore,
            orderingComplete = true,
        )
    }

    override suspend fun lastSyncedAtMillis(): Long? {
        val stamp = currentStamp()
        return readLastSyncedAtMillis(stamp)
    }

    override suspend fun pullNewEmails(
        query: ListQuery,
        onProgress: suspend (RemotePullProgress) -> Unit,
    ): RemotePullResult {
        currentCoroutineContext().ensureActive()
        val initialStamp = currentStamp()
        val expectedIdentity = initialStamp.identity

        // Step 1: Load current ingestion sources from OpenArchiver.
        onProgress(RemotePullProgress(phase = RemotePullPhase.LOADING_SOURCES))
        val initialSources = try {
            val activeStamp = requireMatchingCurrentStamp(expectedIdentity)
            api.sources(activeStamp).also { sources ->
                try {
                    persistSources(activeStamp, sources)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (stale: StaleSessionException) {
                    throw stale
                } catch (_: Exception) {
                    // Best-effort source cache update; never block remote pull.
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (stale: StaleSessionException) {
            throw stale
        } catch (failure: AppFailureException) {
            return RemotePullResult(
                status = mapAppFailureToPullStatus(failure.failure),
                failure = failure.failure,
            )
        } catch (_: Exception) {
            return RemotePullResult(status = RemotePullStatus.FAILED)
        }

        // Step 2: Client-side safety guards (never call /sync on paused, file imports, push journaling,
        // unauthenticated/partial, or already-running sources).
        val dedupedSources = LinkedHashMap<String, SourceSummary>(initialSources.size)
        for (source in initialSources) {
            dedupedSources.putIfAbsent(source.id, source)
        }

        val eligibleSources = ArrayList<SourceSummary>()
        val alreadyRunningSources = ArrayList<SourceSummary>()
        var skippedCount = 0

        for (source in dedupedSources.values) {
            if (!isValidOpaqueSourceId(source.id) || !isLivePollableProvider(source.provider)) {
                skippedCount++
                continue
            }
            val normalizedStatus = source.status?.trim()?.lowercase(Locale.ROOT)
            when {
                normalizedStatus != null && normalizedStatus in ALREADY_SYNCING_STATUSES -> {
                    alreadyRunningSources += source
                }
                normalizedStatus == null || normalizedStatus in ELIGIBLE_TRIGGER_STATUSES -> {
                    eligibleSources += source
                }
                else -> {
                    skippedCount++
                }
            }
        }

        if (eligibleSources.isEmpty() && alreadyRunningSources.isEmpty()) {
            onProgress(RemotePullProgress(phase = RemotePullPhase.REFRESHING_MAILS))
            val localRefresh = runLocalRefreshBestEffort(query, expectedIdentity)
            if (localRefresh.authFailed) {
                return RemotePullResult(
                    status = RemotePullStatus.AUTH_REQUIRED,
                    skippedCount = skippedCount,
                    localRefreshSucceeded = false,
                    failure = AppFailure.Authentication,
                )
            }
            return RemotePullResult(
                status = RemotePullStatus.NO_ELIGIBLE_SOURCES,
                skippedCount = skippedCount,
                localRefreshSucceeded = localRefresh.succeeded,
                localPartialSources = localRefresh.partialSources,
                failure = localRefresh.failure,
            )
        }

        // Snapshot pre-trigger baselines for every candidate source before triggering.
        val alreadyRunningIds = alreadyRunningSources.mapTo(LinkedHashSet()) { it.id }
        val baselines = HashMap<String, SourceSyncBaseline>(eligibleSources.size + alreadyRunningSources.size)
        for (source in alreadyRunningSources) {
            baselines[source.id] = SourceSyncBaseline(
                lastSyncFinishedAt = source.lastSyncFinishedAt,
                lastSyncFinishedInstant = parseServerInstant(source.lastSyncFinishedAt),
                sawSyncing = true,
            )
        }
        for (source in eligibleSources) {
            baselines[source.id] = SourceSyncBaseline(
                lastSyncFinishedAt = source.lastSyncFinishedAt,
                lastSyncFinishedInstant = parseServerInstant(source.lastSyncFinishedAt),
                sawSyncing = false,
            )
        }

        // Step 3: Trigger eligible roots first (OpenArchiver cascades automatically to live active/error children),
        // then trigger any remaining eligible children whose root was not triggered.
        val watchedIds = LinkedHashSet<String>(alreadyRunningIds)
        var triggeredCount = 0
        var failedTriggerCount = 0
        val failedOutcomes = ArrayList<TriggerSourceSyncOutcome.Failed>()
        var globalStop: TriggerGlobalStop? = null

        if (eligibleSources.isNotEmpty()) {
            val targetCount = eligibleSources.size + alreadyRunningSources.size
            onProgress(
                RemotePullProgress(
                    phase = RemotePullPhase.TRIGGERING_SOURCES,
                    targetCount = targetCount,
                    triggeredCount = 0,
                    completedCount = 0,
                ),
            )

            val eligibleRoots = eligibleSources.filter { it.mergedIntoId.isNullOrBlank() }
            val eligibleChildren = eligibleSources.filter { !it.mergedIntoId.isNullOrBlank() }
            val triggeredRootIds = LinkedHashSet<String>()

            if (eligibleRoots.isNotEmpty()) {
                val rootBatch = triggerSourceBatch(eligibleRoots, expectedIdentity)
                globalStop = rootBatch.globalStop
                for ((source, outcome) in rootBatch.outcomes) {
                    when (outcome) {
                        TriggerSourceSyncOutcome.Accepted -> {
                            triggeredRootIds += source.id
                            if (watchedIds.add(source.id)) {
                                triggeredCount++
                            }
                            for (child in eligibleChildren) {
                                if (child.mergedIntoId == source.id && watchedIds.add(child.id)) {
                                    triggeredCount++
                                }
                            }
                        }
                        is TriggerSourceSyncOutcome.Failed -> {
                            failedTriggerCount++
                            failedOutcomes += outcome
                        }
                        null -> {
                            // Short-circuited before sending request.
                            failedTriggerCount++
                            rootBatch.globalStop?.let { stop ->
                                failedOutcomes += TriggerSourceSyncOutcome.Failed(
                                    reason = stop.reason,
                                    retryAfterSeconds = stop.retryAfterSeconds,
                                    failure = stop.failure,
                                )
                            }
                        }
                    }
                }
            }

            val remainingChildren = eligibleChildren.filter { it.mergedIntoId !in triggeredRootIds }
            if (remainingChildren.isNotEmpty()) {
                val currentStop = globalStop
                if (currentStop != null) {
                    failedTriggerCount += remainingChildren.size
                    val synthesized = TriggerSourceSyncOutcome.Failed(
                        reason = currentStop.reason,
                        retryAfterSeconds = currentStop.retryAfterSeconds,
                        failure = currentStop.failure,
                    )
                    repeat(remainingChildren.size) { failedOutcomes += synthesized }
                } else {
                    val childBatch = triggerSourceBatch(remainingChildren, expectedIdentity)
                    globalStop = childBatch.globalStop
                    for ((child, outcome) in childBatch.outcomes) {
                        when (outcome) {
                            TriggerSourceSyncOutcome.Accepted -> {
                                if (watchedIds.add(child.id)) {
                                    triggeredCount++
                                }
                            }
                            is TriggerSourceSyncOutcome.Failed -> {
                                failedTriggerCount++
                                failedOutcomes += outcome
                            }
                            null -> {
                                failedTriggerCount++
                                childBatch.globalStop?.let { stop ->
                                    failedOutcomes += TriggerSourceSyncOutcome.Failed(
                                        reason = stop.reason,
                                        retryAfterSeconds = stop.retryAfterSeconds,
                                        failure = stop.failure,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        val authFailedDuringTrigger = globalStop?.reason == RemoteSyncTriggerFailureReason.AUTH_REQUIRED ||
            failedOutcomes.any { it.reason == RemoteSyncTriggerFailureReason.AUTH_REQUIRED }
        if (authFailedDuringTrigger) {
            return RemotePullResult(
                status = RemotePullStatus.AUTH_REQUIRED,
                triggeredCount = triggeredCount,
                alreadySyncingCount = alreadyRunningSources.size,
                completedCount = 0,
                failedTriggerCount = failedTriggerCount,
                skippedCount = skippedCount,
                localRefreshSucceeded = false,
                failure = AppFailure.Authentication,
            )
        }

        val stopBeforePolling = globalStop
        if (stopBeforePolling != null && (watchedIds.isEmpty() || triggeredCount == 0)) {
            return buildGlobalStopPullResult(
                stop = stopBeforePolling,
                triggeredCount = triggeredCount,
                alreadySyncingCount = alreadyRunningSources.size,
                failedTriggerCount = failedTriggerCount,
                skippedCount = skippedCount,
            )
        }

        if (watchedIds.isEmpty()) {
            val status = if (failedOutcomes.isNotEmpty() &&
                failedOutcomes.all { it.reason == RemoteSyncTriggerFailureReason.PERMISSION_DENIED }
            ) {
                RemotePullStatus.PERMISSION_DENIED
            } else {
                RemotePullStatus.FAILED
            }
            val failure = when (status) {
                RemotePullStatus.PERMISSION_DENIED -> AppFailure.CapabilityDenied
                else -> failedOutcomes.firstNotNullOfOrNull { it.failure ?: mapTriggerReasonToAppFailure(it.reason) }
            }
            return RemotePullResult(
                status = status,
                triggeredCount = triggeredCount,
                alreadySyncingCount = alreadyRunningSources.size,
                completedCount = 0,
                failedTriggerCount = failedTriggerCount,
                skippedCount = skippedCount,
                localRefreshSucceeded = false,
                failure = failure,
            )
        }

        // Step 4: Poll GET /ingestion-sources (1 request per tick) until all watched sources complete or window expires.
        val completedIds = LinkedHashSet<String>()
        onProgress(
            RemotePullProgress(
                phase = RemotePullPhase.WAITING_REMOTE_SYNC,
                targetCount = watchedIds.size,
                triggeredCount = triggeredCount,
                completedCount = 0,
            ),
        )

        val pollStartMillis = remoteSyncClockMillis()
        val deadlineMillis = pollStartMillis + maxPollWindowMillis.coerceAtLeast(0L)
        var lastIntermediateRefreshMillis = pollStartMillis
        var lastRefreshedCompletedCount = 0
        var pollAuthFailed = false
        var pollTerminalFailure: AppFailure? = null
        var firstPoll = true

        while (completedIds.size < watchedIds.size) {
            currentCoroutineContext().ensureActive()
            val now = remoteSyncClockMillis()
            val remaining = deadlineMillis - now
            if (remaining <= 0L) break

            val waitMillis = if (firstPoll) {
                minOf(initialPollDelayMillis.coerceAtLeast(0L), remaining)
            } else {
                minOf(pollIntervalMillis.coerceAtLeast(1L), remaining)
            }
            firstPoll = false
            if (waitMillis > 0L) {
                remoteSyncDelay(waitMillis)
            }
            currentCoroutineContext().ensureActive()

            val polledSources = try {
                val activeStamp = requireMatchingCurrentStamp(expectedIdentity)
                api.sources(activeStamp)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (stale: StaleSessionException) {
                throw stale
            } catch (failure: AppFailureException) {
                when (failure.failure) {
                    AppFailure.Authentication -> {
                        pollAuthFailed = true
                        break
                    }
                    AppFailure.ServerTls,
                    AppFailure.ClientTlsUncertain,
                    -> {
                        pollTerminalFailure = failure.failure
                        break
                    }
                    is AppFailure.RateLimited -> {
                        break
                    }
                    else -> continue
                }
            } catch (_: Exception) {
                continue
            }

            val polledById = HashMap<String, SourceSummary>(polledSources.size)
            for (source in polledSources) {
                polledById.putIfAbsent(source.id, source)
            }

            val previousCompleted = completedIds.size
            for (watchedId in watchedIds) {
                if (watchedId in completedIds) continue
                val baseline = baselines[watchedId] ?: continue
                val current = polledById[watchedId]
                if (current == null) {
                    completedIds += watchedId
                    continue
                }
                val currentStatus = current.status?.trim()?.lowercase(Locale.ROOT)
                val isSyncingNow = currentStatus != null && currentStatus in ALREADY_SYNCING_STATUSES
                if (isSyncingNow) {
                    baseline.sawSyncing = true
                }
                val finishedAdvanced = hasTimestampAdvanced(
                    baselineRaw = baseline.lastSyncFinishedAt,
                    baselineInstant = baseline.lastSyncFinishedInstant,
                    currentRaw = current.lastSyncFinishedAt,
                )
                if (finishedAdvanced || (baseline.sawSyncing && !isSyncingNow)) {
                    completedIds += watchedId
                }
            }

            if (completedIds.size != previousCompleted) {
                onProgress(
                    RemotePullProgress(
                        phase = RemotePullPhase.WAITING_REMOTE_SYNC,
                        targetCount = watchedIds.size,
                        triggeredCount = triggeredCount,
                        completedCount = completedIds.size,
                    ),
                )
            }

            if (completedIds.size >= watchedIds.size) break

            val nowAfterPoll = remoteSyncClockMillis()
            if (completedIds.size > lastRefreshedCompletedCount &&
                completedIds.size < watchedIds.size &&
                nowAfterPoll - lastIntermediateRefreshMillis >= intermediateRefreshIntervalMillis
            ) {
                val intermediateRefresh = runLocalRefreshBestEffort(query, expectedIdentity)
                if (intermediateRefresh.authFailed) {
                    pollAuthFailed = true
                    break
                }
                if (isTlsFailure(intermediateRefresh.failure)) {
                    pollTerminalFailure = intermediateRefresh.failure
                    break
                }
                if (intermediateRefresh.succeeded) {
                    lastRefreshedCompletedCount = completedIds.size
                    lastIntermediateRefreshMillis = remoteSyncClockMillis()
                }
            }
        }

        if (pollAuthFailed) {
            return RemotePullResult(
                status = RemotePullStatus.AUTH_REQUIRED,
                triggeredCount = triggeredCount,
                alreadySyncingCount = alreadyRunningSources.size,
                completedCount = completedIds.size,
                failedTriggerCount = failedTriggerCount,
                skippedCount = skippedCount,
                localRefreshSucceeded = false,
                failure = AppFailure.Authentication,
            )
        }
        if (pollTerminalFailure != null) {
            return RemotePullResult(
                status = RemotePullStatus.FAILED,
                triggeredCount = triggeredCount,
                alreadySyncingCount = alreadyRunningSources.size,
                completedCount = completedIds.size,
                failedTriggerCount = failedTriggerCount,
                skippedCount = skippedCount,
                localRefreshSucceeded = false,
                failure = pollTerminalFailure,
            )
        }

        // Step 5: Final local refresh of archived emails into the active mail list window.
        onProgress(
            RemotePullProgress(
                phase = RemotePullPhase.REFRESHING_MAILS,
                targetCount = watchedIds.size,
                triggeredCount = triggeredCount,
                completedCount = completedIds.size,
            ),
        )
        val finalRefresh = runLocalRefreshBestEffort(query, expectedIdentity)
        if (finalRefresh.authFailed) {
            return RemotePullResult(
                status = RemotePullStatus.AUTH_REQUIRED,
                triggeredCount = triggeredCount,
                alreadySyncingCount = alreadyRunningSources.size,
                completedCount = completedIds.size,
                failedTriggerCount = failedTriggerCount,
                skippedCount = skippedCount,
                localRefreshSucceeded = false,
                failure = AppFailure.Authentication,
            )
        }
        if (isTlsFailure(finalRefresh.failure)) {
            return RemotePullResult(
                status = RemotePullStatus.FAILED,
                triggeredCount = triggeredCount,
                alreadySyncingCount = alreadyRunningSources.size,
                completedCount = completedIds.size,
                failedTriggerCount = failedTriggerCount,
                skippedCount = skippedCount,
                localRefreshSucceeded = false,
                failure = finalRefresh.failure,
            )
        }

        val allWatchedCompleted = completedIds.size == watchedIds.size
        val finalStatus = when {
            allWatchedCompleted && failedTriggerCount == 0 -> RemotePullStatus.COMPLETED
            allWatchedCompleted -> RemotePullStatus.COMPLETED_PARTIAL
            else -> RemotePullStatus.TIMED_OUT_REFRESHED
        }
        return RemotePullResult(
            status = finalStatus,
            triggeredCount = triggeredCount,
            alreadySyncingCount = alreadyRunningSources.size,
            completedCount = completedIds.size,
            failedTriggerCount = failedTriggerCount,
            skippedCount = skippedCount,
            localRefreshSucceeded = finalRefresh.succeeded,
            localPartialSources = finalRefresh.partialSources,
            failure = finalRefresh.failure,
        )
    }

    private data class SourceSyncBaseline(
        val lastSyncFinishedAt: String?,
        val lastSyncFinishedInstant: Instant?,
        var sawSyncing: Boolean,
    )

    private data class TriggerGlobalStop(
        val reason: RemoteSyncTriggerFailureReason,
        val retryAfterSeconds: Long? = null,
        val failure: AppFailure? = null,
    )

    private data class TriggerBatchResult(
        val outcomes: List<Pair<SourceSummary, TriggerSourceSyncOutcome?>>,
        val globalStop: TriggerGlobalStop?,
    )

    private data class LocalRefreshOutcome(
        val succeeded: Boolean,
        val partialSources: Int = 0,
        val authFailed: Boolean = false,
        val failure: AppFailure? = null,
    )

    private fun buildGlobalStopPullResult(
        stop: TriggerGlobalStop,
        triggeredCount: Int,
        alreadySyncingCount: Int,
        failedTriggerCount: Int,
        skippedCount: Int,
    ): RemotePullResult {
        if (isTlsFailure(stop.failure)) {
            return RemotePullResult(
                status = RemotePullStatus.FAILED,
                triggeredCount = triggeredCount,
                alreadySyncingCount = alreadySyncingCount,
                completedCount = 0,
                failedTriggerCount = failedTriggerCount,
                skippedCount = skippedCount,
                localRefreshSucceeded = false,
                failure = stop.failure,
            )
        }
        val status = when (stop.reason) {
            RemoteSyncTriggerFailureReason.AUTH_REQUIRED -> RemotePullStatus.AUTH_REQUIRED
            RemoteSyncTriggerFailureReason.RATE_LIMITED -> RemotePullStatus.RATE_LIMITED
            RemoteSyncTriggerFailureReason.OFFLINE -> RemotePullStatus.OFFLINE
            else -> RemotePullStatus.FAILED
        }
        val failure = when (status) {
            RemotePullStatus.AUTH_REQUIRED -> AppFailure.Authentication
            RemotePullStatus.RATE_LIMITED -> {
                val retryAt = stop.retryAfterSeconds?.let { seconds ->
                    try {
                        Instant.ofEpochMilli(remoteSyncClockMillis()).plusSeconds(seconds)
                    } catch (_: DateTimeException) {
                        null
                    } catch (_: ArithmeticException) {
                        null
                    }
                }
                AppFailure.RateLimited(retryAt)
            }
            RemotePullStatus.OFFLINE -> AppFailure.Network
            else -> stop.failure ?: mapTriggerReasonToAppFailure(stop.reason)
        }
        return RemotePullResult(
            status = status,
            triggeredCount = triggeredCount,
            alreadySyncingCount = alreadySyncingCount,
            completedCount = 0,
            failedTriggerCount = failedTriggerCount,
            skippedCount = skippedCount,
            localRefreshSucceeded = false,
            failure = failure,
        )
    }

    private suspend fun triggerSourceBatch(
        sources: List<SourceSummary>,
        expectedIdentity: IdentityKey,
    ): TriggerBatchResult {
        if (sources.isEmpty()) {
            return TriggerBatchResult(emptyList(), globalStop = null)
        }
        val first = sources.first()
        currentCoroutineContext().ensureActive()
        val firstOutcome = api.triggerSourceSync(requireMatchingCurrentStamp(expectedIdentity), first.id)
        if (firstOutcome is TriggerSourceSyncOutcome.Failed && shouldShortCircuitTrigger(firstOutcome)) {
            val outcomes = ArrayList<Pair<SourceSummary, TriggerSourceSyncOutcome?>>(sources.size)
            outcomes += first to firstOutcome
            for (index in 1 until sources.size) {
                outcomes += sources[index] to null
            }
            return TriggerBatchResult(
                outcomes = outcomes,
                globalStop = TriggerGlobalStop(
                    reason = firstOutcome.reason,
                    retryAfterSeconds = firstOutcome.retryAfterSeconds,
                    failure = firstOutcome.failure,
                ),
            )
        }

        val remaining = sources.drop(1)
        if (remaining.isEmpty()) {
            return TriggerBatchResult(
                outcomes = listOf(first to firstOutcome),
                globalStop = null,
            )
        }

        val globalStop = AtomicReference<TriggerGlobalStop?>(null)
        val semaphore = Semaphore(REMOTE_SYNC_TRIGGER_CONCURRENCY)
        val restOutcomes = coroutineScope {
            remaining.map { source ->
                async {
                    if (globalStop.get() != null) {
                        return@async source to null
                    }
                    semaphore.withPermit {
                        if (globalStop.get() != null) {
                            return@withPermit source to null
                        }
                        currentCoroutineContext().ensureActive()
                        val outcome = api.triggerSourceSync(requireMatchingCurrentStamp(expectedIdentity), source.id)
                        if (outcome is TriggerSourceSyncOutcome.Failed && shouldShortCircuitTrigger(outcome)) {
                            val candidate = TriggerGlobalStop(
                                reason = outcome.reason,
                                retryAfterSeconds = outcome.retryAfterSeconds,
                                failure = outcome.failure,
                            )
                            globalStop.updateAndGet { current -> mergeGlobalStop(current, candidate) }
                        }
                        source to outcome
                    }
                }
            }.awaitAll()
        }

        val allOutcomes = ArrayList<Pair<SourceSummary, TriggerSourceSyncOutcome?>>(sources.size)
        allOutcomes += first to firstOutcome
        allOutcomes += restOutcomes
        return TriggerBatchResult(
            outcomes = allOutcomes,
            globalStop = globalStop.get(),
        )
    }

    private fun mergeGlobalStop(
        existing: TriggerGlobalStop?,
        incoming: TriggerGlobalStop,
    ): TriggerGlobalStop = when {
        existing == null -> incoming
        existing.reason == RemoteSyncTriggerFailureReason.AUTH_REQUIRED -> existing
        incoming.reason == RemoteSyncTriggerFailureReason.AUTH_REQUIRED -> incoming
        else -> existing
    }

    private suspend fun runLocalRefreshBestEffort(
        query: ListQuery,
        expectedIdentity: IdentityKey,
    ): LocalRefreshOutcome = try {
        val session = synchronized(sessionLock) {
            if (activeSession.query == query) {
                activeSession
            } else {
                QuerySession(query).also { activeSession = it }
            }
        }
        val partialSources = session.mutex.withLock {
            val stamp = requireMatchingCurrentStamp(expectedIdentity)
            resetIfIdentityChanged(session, stamp)
            when {
                session.query.cachedOnly -> refreshCached(session, stamp)
                session.query.mailbox != null -> refreshMailboxSearch(session, stamp)
                else -> refreshMergedSources(session, stamp)
            }
            session.flow.value.failedSources.size
        }
        LocalRefreshOutcome(succeeded = true, partialSources = partialSources)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (stale: StaleSessionException) {
        throw stale
    } catch (failure: AppFailureException) {
        LocalRefreshOutcome(
            succeeded = false,
            authFailed = failure.failure == AppFailure.Authentication,
            failure = failure.failure,
        )
    } catch (_: Exception) {
        LocalRefreshOutcome(succeeded = false)
    }

    private fun shouldShortCircuitTrigger(outcome: TriggerSourceSyncOutcome.Failed): Boolean = when {
        outcome.reason == RemoteSyncTriggerFailureReason.AUTH_REQUIRED -> true
        outcome.reason == RemoteSyncTriggerFailureReason.RATE_LIMITED -> true
        outcome.reason == RemoteSyncTriggerFailureReason.OFFLINE -> true
        isTlsFailure(outcome.failure) -> true
        else -> false
    }

    private fun isTlsFailure(failure: AppFailure?): Boolean =
        failure == AppFailure.ServerTls || failure == AppFailure.ClientTlsUncertain

    private fun isValidOpaqueSourceId(sourceId: String): Boolean =
        sourceId.isNotBlank() && sourceId != "." && sourceId != ".."

    private fun isLivePollableProvider(provider: String?): Boolean {
        val normalized = provider?.trim()?.lowercase(Locale.ROOT) ?: return true
        return normalized !in NON_POLLABLE_PROVIDERS
    }

    private fun hasTimestampAdvanced(
        baselineRaw: String?,
        baselineInstant: Instant?,
        currentRaw: String?,
    ): Boolean {
        if (currentRaw.isNullOrBlank()) return false
        val currentInstant = parseServerInstant(currentRaw)
        if (baselineInstant != null && currentInstant != null) {
            return currentInstant.isAfter(baselineInstant)
        }
        return baselineRaw == null || currentRaw != baselineRaw
    }

    private fun mapAppFailureToPullStatus(failure: AppFailure): RemotePullStatus = when (failure) {
        AppFailure.Authentication -> RemotePullStatus.AUTH_REQUIRED
        AppFailure.CapabilityDenied -> RemotePullStatus.PERMISSION_DENIED
        AppFailure.Network -> RemotePullStatus.OFFLINE
        is AppFailure.RateLimited -> RemotePullStatus.RATE_LIMITED
        else -> RemotePullStatus.FAILED
    }

    private fun mapTriggerReasonToAppFailure(reason: RemoteSyncTriggerFailureReason): AppFailure? = when (reason) {
        RemoteSyncTriggerFailureReason.AUTH_REQUIRED -> AppFailure.Authentication
        RemoteSyncTriggerFailureReason.PERMISSION_DENIED -> AppFailure.CapabilityDenied
        RemoteSyncTriggerFailureReason.NOT_FOUND -> AppFailure.ResourceUnconfirmed
        RemoteSyncTriggerFailureReason.RATE_LIMITED -> AppFailure.RateLimited(null)
        RemoteSyncTriggerFailureReason.OFFLINE -> AppFailure.Network
        RemoteSyncTriggerFailureReason.SERVER_ERROR -> AppFailure.Server
        RemoteSyncTriggerFailureReason.UNSUPPORTED_SOURCE,
        RemoteSyncTriggerFailureReason.CLIENT_ERROR,
        RemoteSyncTriggerFailureReason.UNKNOWN,
        -> null
    }

    override suspend fun deleteMails(mailIds: List<String>): BatchDeleteResult {
        val orderedIds = LinkedHashSet<String>()
        for (raw in mailIds) {
            if (raw.isNotBlank()) orderedIds += raw
        }
        if (orderedIds.isEmpty()) {
            return BatchDeleteResult(deletedIds = emptySet(), failedById = emptyMap())
        }
        val stamp = currentStamp()
        val validIds = ArrayList<String>(orderedIds.size)
        val failedById = LinkedHashMap<String, MailDeleteFailureReason>()
        for (id in orderedIds) {
            if (id == "." || id == "..") {
                failedById[id] = MailDeleteFailureReason.OTHER
            } else {
                validIds += id
            }
        }

        val confirmedDeleted = Collections.synchronizedSet(LinkedHashSet<String>())
        try {
            if (validIds.isNotEmpty()) {
                val firstId = validIds.first()
                val firstOutcome = api.deleteEmail(requireMatchingCurrentStamp(stamp.identity), firstId)
                val stopAfterProbe: MailDeleteFailureReason? = when (firstOutcome) {
                    DeleteEmailOutcome.Deleted,
                    DeleteEmailOutcome.AlreadyDeleted,
                    -> {
                        confirmedDeleted += firstId
                        null
                    }
                    is DeleteEmailOutcome.Failed -> {
                        failedById[firstId] = firstOutcome.reason
                        if (shouldShortCircuitOnProbe(firstOutcome)) firstOutcome.reason else null
                    }
                }

                val remaining = validIds.drop(1)
                if (stopAfterProbe != null) {
                    for (id in remaining) {
                        failedById[id] = stopAfterProbe
                    }
                } else if (remaining.isNotEmpty()) {
                    val globalStop = AtomicReference<MailDeleteFailureReason?>(null)
                    val semaphore = Semaphore(DELETE_CONCURRENCY)
                    val outcomes = coroutineScope {
                        remaining.map { id ->
                            async {
                                globalStop.get()?.let { stopped ->
                                    return@async id to DeleteEmailOutcome.Failed(stopped)
                                }
                                semaphore.withPermit {
                                    globalStop.get()?.let { stopped ->
                                        return@withPermit id to DeleteEmailOutcome.Failed(stopped)
                                    }
                                    currentCoroutineContext().ensureActive()
                                    val activeStamp = requireMatchingCurrentStamp(stamp.identity)
                                    val outcome = api.deleteEmail(activeStamp, id)
                                    when (outcome) {
                                        DeleteEmailOutcome.Deleted,
                                        DeleteEmailOutcome.AlreadyDeleted,
                                        -> confirmedDeleted += id
                                        is DeleteEmailOutcome.Failed -> {
                                            if (shouldShortCircuitMidBatch(outcome)) {
                                                globalStop.compareAndSet(null, outcome.reason)
                                            }
                                        }
                                    }
                                    id to outcome
                                }
                            }
                        }.awaitAll()
                    }
                    for ((id, outcome) in outcomes) {
                        if (outcome is DeleteEmailOutcome.Failed) {
                            failedById[id] = outcome.reason
                        }
                    }
                }
            }
        } finally {
            val deletedSnapshot = synchronized(confirmedDeleted) { confirmedDeleted.toSet() }
            if (deletedSnapshot.isNotEmpty()) {
                val cleanupStamp = runCatching { requireMatchingCurrentStamp(stamp.identity) }.getOrDefault(stamp)
                withContext(NonCancellable) {
                    runCatching { cleanupDeletedLocally(cleanupStamp, deletedSnapshot) }
                    removeDeletedFromMemory(stamp.identity, deletedSnapshot)
                }
            }
        }

        val orderedDeleted = LinkedHashSet<String>()
        val deletedSnapshot = synchronized(confirmedDeleted) { confirmedDeleted.toSet() }
        for (id in validIds) {
            if (id in deletedSnapshot) orderedDeleted += id
        }
        return BatchDeleteResult(
            deletedIds = orderedDeleted,
            failedById = failedById,
        )
    }

    private fun shouldShortCircuitOnProbe(failure: DeleteEmailOutcome.Failed): Boolean = when (failure.reason) {
        MailDeleteFailureReason.AUTH_FAILED,
        MailDeleteFailureReason.NETWORK,
        MailDeleteFailureReason.RATE_LIMITED,
        -> true
        MailDeleteFailureReason.DELETION_DISABLED_OR_BLOCKED,
        MailDeleteFailureReason.PERMISSION_DENIED_OR_LEGAL_HOLD,
        -> !failure.isLikelyPerItem
        MailDeleteFailureReason.SERVER_ERROR,
        MailDeleteFailureReason.OTHER,
        -> false
    }

    private fun shouldShortCircuitMidBatch(failure: DeleteEmailOutcome.Failed): Boolean = when (failure.reason) {
        MailDeleteFailureReason.AUTH_FAILED,
        MailDeleteFailureReason.NETWORK,
        MailDeleteFailureReason.RATE_LIMITED,
        -> true
        MailDeleteFailureReason.DELETION_DISABLED_OR_BLOCKED,
        MailDeleteFailureReason.PERMISSION_DENIED_OR_LEGAL_HOLD,
        MailDeleteFailureReason.SERVER_ERROR,
        MailDeleteFailureReason.OTHER,
        -> false
    }

    private suspend fun removeDeletedFromMemory(identity: IdentityKey, deletedIds: Set<String>) {
        if (deletedIds.isEmpty()) return
        while (true) {
            val staged = stagedColdStartPreload.get() ?: break
            if (staged.stamp.identity != identity) break
            val filtered = staged.page.window.items.filter { it.key.id !in deletedIds }
            if (filtered.size == staged.page.window.items.size) break
            val updated = staged.copy(
                page = staged.page.copy(
                    window = staged.page.window.copy(items = filtered),
                ),
            )
            if (stagedColdStartPreload.compareAndSet(staged, updated)) break
        }
        val session = synchronized(sessionLock) { activeSession }
        session.mutex.withLock {
            if (session.stamp?.identity != identity) return@withLock
            val pager = session.pager
            if (pager != null) {
                session.flow.value = pager.removeDeleted(deletedIds)
            } else if (session.query.mailbox != null) {
                session.retainedSearch.removeAll { it.key.id in deletedIds }
                deletedIds.forEach { session.retainedSearchById.remove(it) }
                session.flow.value = session.flow.value.copy(items = session.retainedSearch.toList())
            } else {
                val currentWindow = session.flow.value
                val filtered = currentWindow.items.filter { it.key.id !in deletedIds }
                if (session.query.cachedOnly) {
                    session.cachedLoadedCount = filtered.size
                }
                if (filtered.size != currentWindow.items.size) {
                    session.flow.value = currentWindow.copy(items = filtered)
                }
            }
        }
    }

    override suspend fun fetchMime(key: MailKey, priority: FetchPriority): FetchedMime {
        require(key.id.isNotBlank()) { "MailKey id must not be blank" }
        val stamp = requireMatchingCurrentStamp(key.identity)

        findCachedMime(stamp, key, priority)?.let { cached ->
            return cached
        }

        val resource = DownloadCoordinator.mimeResourceKey(key.id)
        val fetched = try {
            executeCoordinatedMimeFetch(stamp, key, priority, resource)
        } catch (prefetchLimited: PrefetchMimeLimitException) {
            if (priority == FetchPriority.FOREGROUND) {
                // Coalesced onto a prefetch that failed only because of the lower prefetch cap;
                // the old task is already removed and its slot released, so retry ONCE with foreground budget.
                val retryStamp = requireMatchingCurrentStamp(key.identity)
                executeCoordinatedMimeFetch(retryStamp, key, FetchPriority.FOREGROUND, resource)
            } else {
                throw AppFailureException(AppFailure.Limit, prefetchLimited.limitCause)
            }
        }
        // Preserve the download's exact stamp and cacheGeneration while aligning ticket priority
        // to the calling subscriber (e.g., foreground caller coalesced onto a successful prefetch).
        return if (fetched.ticket.priority != priority) {
            fetched.copy(ticket = fetched.ticket.copy(priority = priority))
        } else {
            fetched
        }
    }

    private suspend fun executeCoordinatedMimeFetch(
        stamp: SessionStamp,
        key: MailKey,
        priority: FetchPriority,
        resource: String,
    ): FetchedMime = downloadCoordinator.run(DownloadKey(stamp, resource), priority) {
        val activeStamp = requireMatchingCurrentStamp(key.identity)
        findCachedMime(activeStamp, key, priority)?.let { return@run it }
        val mimeLimitBytes = when (priority) {
            FetchPriority.FOREGROUND -> minOf(
                FOREGROUND_MAX_MIME_BYTES,
                maxOf(0L, availableForegroundMimeBudget(activeStamp, key.identity)),
            )
            FetchPriority.PREFETCH -> maxOf(
                0L,
                prefetchMaxMimeBytesFor?.invoke(key.identity) ?: prefetchMaxMimeBytes(),
            )
        }
        downloadMime(activeStamp, key, priority, mimeLimitBytes)
    }

    private fun requireMatchingCurrentStamp(expectedIdentity: IdentityKey): SessionStamp {
        val stamp = currentStamp()
        if (stamp.identity != expectedIdentity) {
            throw StaleSessionException()
        }
        return stamp
    }

    private fun resetIfIdentityChanged(session: QuerySession, stamp: SessionStamp) {
        if (session.stamp?.identity != stamp.identity) {
            session.stamp = stamp
            session.pager = null
            session.searchNextPage = 1
            session.searchEndReached = false
            session.retainedSearch.clear()
            session.retainedSearchById.clear()
            session.cachedLoadedCount = 0
            session.flow.value = EMPTY_WINDOW
        } else {
            session.stamp = stamp
        }
    }

    private suspend fun loadNextMergedSources(session: QuerySession, stamp: SessionStamp) {
        val pager = session.pager ?: createPager(stamp, session.query).also { session.pager = it }
        session.flow.value = pager.next(pageSize)
    }

    private suspend fun refreshMergedSources(session: QuerySession, stamp: SessionStamp) {
        // Resolve sources first; failure leaves previous pager and window untouched.
        val resolvedSources = resolveSourceIds(stamp, session.query)
        val pendingRefreshLock = Any()
        val pendingRefreshPages = LinkedHashMap<String, List<MailSummary>>()
        val bufferingRefresh = AtomicBoolean(true)
        val freshPager = buildPager(
            expectedIdentity = stamp.identity,
            sourceIds = resolvedSources,
            onPageLoaded = { activeStamp, sourceId, items ->
                val buffered = if (bufferingRefresh.get()) {
                    synchronized(pendingRefreshLock) {
                        if (bufferingRefresh.get()) {
                            if (items.isNotEmpty()) {
                                pendingRefreshPages[sourceId] = items
                            }
                            true
                        } else {
                            false
                        }
                    }
                } else {
                    false
                }
                if (!buffered) {
                    persistMetadata(activeStamp, sourceId, items)
                }
            },
        )
        try {
            freshPager.refresh()
        } finally {
            synchronized(pendingRefreshLock) {
                bufferingRefresh.set(false)
            }
        }
        val collected = synchronized(pendingRefreshLock) {
            resolvedSources.distinct().mapNotNull { sourceId ->
                pendingRefreshPages[sourceId]?.takeIf { it.isNotEmpty() }?.let { sourceId to it }
            }.also { pendingRefreshPages.clear() }
        }
        if (collected.isNotEmpty()) {
            val persistStamp = requireMatchingCurrentStamp(stamp.identity)
            persistBatchedMetadata(persistStamp, collected)
        }
        val refreshedWindow = freshPager.next(pageSize)
        session.pager = freshPager
        session.flow.value = refreshedWindow
    }

    private suspend fun createPager(stamp: SessionStamp, query: ListQuery): MergedSourcePager {
        val sourceIds = resolveSourceIds(stamp, query)
        return buildPager(stamp.identity, sourceIds)
    }

    private suspend fun resolveSourceIds(stamp: SessionStamp, query: ListQuery): List<String> {
        if (query.sourceIds.isNotEmpty()) {
            return query.sourceIds.sorted()
        }
        val sources = api.sources(stamp)
        persistSources(stamp, sources)
        return sources.map { it.id }
    }

    private fun buildPager(
        expectedIdentity: IdentityKey,
        sourceIds: List<String>,
        onPageLoaded: suspend (SessionStamp, String, List<MailSummary>) -> Unit = { activeStamp, sourceId, items ->
            persistMetadata(activeStamp, sourceId, items)
        },
    ): MergedSourcePager =
        MergedSourcePager(sourceIds, pageSize = pageSize) { sourceId, page, limit ->
            val activeStamp = requireMatchingCurrentStamp(expectedIdentity)
            val result = api.page(activeStamp, sourceId, page, limit)
            onPageLoaded(activeStamp, sourceId, result.items)
            result
        }

    private suspend fun loadNextMailboxSearch(session: QuerySession, stamp: SessionStamp) {
        if (session.searchEndReached || session.retainedSearch.size >= MergedSourcePager.MAX_RETAINED_ROWS) {
            return
        }
        val normalizedMailbox = normalizeSenderAddress(session.query.mailbox!!.trim())
        val page = api.search(
            stamp,
            SearchQuery(
                sources = session.query.sourceIds,
                mailboxes = setOf(normalizedMailbox),
                sort = SearchSort.DATE_DESC,
                page = session.searchNextPage,
                limit = pageSize,
            ),
        )
        persistMetadata(stamp, null, page.items)
        mergeSearchItems(session.retainedSearch, session.retainedSearchById, page.items)
        session.searchNextPage++
        val effectiveLimit = if (page.limit > 0) page.limit else pageSize
        // Search total is an estimate; never stop pagination early on a full page.
        session.searchEndReached = page.items.isEmpty() || page.items.size < effectiveLimit
        session.flow.value = MailWindow(
            items = session.retainedSearch.toList(),
            failedSources = emptySet(),
            endReached = session.searchEndReached,
            orderingComplete = true,
        )
    }

    private suspend fun refreshMailboxSearch(session: QuerySession, stamp: SessionStamp) {
        val normalizedMailbox = normalizeSenderAddress(session.query.mailbox!!.trim())
        val page = api.search(
            stamp,
            SearchQuery(
                sources = session.query.sourceIds,
                mailboxes = setOf(normalizedMailbox),
                sort = SearchSort.DATE_DESC,
                page = 1,
                limit = pageSize,
            ),
        )
        persistMetadata(stamp, null, page.items)
        val freshList = ArrayList<MailSummary>()
        val freshMap = HashMap<String, MailSummary>()
        mergeSearchItems(freshList, freshMap, page.items)
        val effectiveLimit = if (page.limit > 0) page.limit else pageSize
        // Search total is an estimate; never stop pagination early on a full page.
        val endReached = page.items.isEmpty() || page.items.size < effectiveLimit

        session.retainedSearch = freshList
        session.retainedSearchById = freshMap
        session.searchNextPage = 2
        session.searchEndReached = endReached
        session.flow.value = MailWindow(
            items = freshList.toList(),
            failedSources = emptySet(),
            endReached = endReached,
            orderingComplete = true,
        )
    }

    private suspend fun loadNextCached(session: QuerySession, stamp: SessionStamp) {
        val targetLimit = minOf(MergedSourcePager.MAX_RETAINED_ROWS, session.cachedLoadedCount + pageSize)
        val fetched = readCachedWindow(stamp, session.query, targetLimit + 1, 0)
        val hasMore = fetched.size > targetLimit
        val items = if (hasMore) fetched.take(targetLimit) else fetched
        session.cachedLoadedCount = items.size
        session.flow.value = MailWindow(
            items = items,
            failedSources = emptySet(),
            endReached = !hasMore,
            orderingComplete = true,
        )
    }

    private suspend fun refreshCached(session: QuerySession, stamp: SessionStamp) {
        val targetLimit = maxOf(pageSize, minOf(MergedSourcePager.MAX_RETAINED_ROWS, session.cachedLoadedCount))
        val fetched = readCachedWindow(stamp, session.query, targetLimit + 1, 0)
        val hasMore = fetched.size > targetLimit
        val items = if (hasMore) fetched.take(targetLimit) else fetched
        session.cachedLoadedCount = items.size
        session.flow.value = MailWindow(
            items = items,
            failedSources = emptySet(),
            endReached = !hasMore,
            orderingComplete = true,
        )
    }

    private fun mergeSearchItems(
        list: ArrayList<MailSummary>,
        byId: HashMap<String, MailSummary>,
        incoming: List<MailSummary>,
    ) {
        for (item in incoming) {
            val existing = byId[item.key.id]
            if (existing != null) {
                val merged = mergeMetadata(existing, item)
                byId[merged.key.id] = merged
                val idx = list.indexOfFirst { it.key.id == merged.key.id }
                if (idx >= 0) list[idx] = merged
            } else {
                list.add(item)
                byId[item.key.id] = item
            }
        }
        list.sortWith(newestFirst)
        while (list.size > MergedSourcePager.MAX_RETAINED_ROWS) {
            val evicted = list.removeAt(list.lastIndex)
            byId.remove(evicted.key.id)
        }
    }

    companion object {
        const val DEFAULT_PREFETCH_MAX_MIME_BYTES: Long = 5L * MIB
        const val FOREGROUND_MAX_MIME_BYTES: Long = 128L * MIB
        private const val MIME_PIPE_BUFFER_BYTES: Long = 128L * KIB
        private const val DELETE_CONCURRENCY: Int = 3
        private const val REMOTE_SYNC_TRIGGER_CONCURRENCY: Int = 3
        private const val DELETE_CACHE_BATCH_ROWS: Int = 25
        private const val SQLITE_BIND_CHUNK_SIZE: Int = 500
        const val DEFAULT_INITIAL_POLL_DELAY_MILLIS: Long = 1_200L
        const val DEFAULT_POLL_INTERVAL_MILLIS: Long = 1_500L
        const val DEFAULT_MAX_POLL_WINDOW_MILLIS: Long = 20_000L
        const val DEFAULT_INTERMEDIATE_REFRESH_INTERVAL_MILLIS: Long = 3_500L
        private val NON_POLLABLE_PROVIDERS: Set<String> = setOf(
            "pst_import",
            "eml_import",
            "mbox_import",
            "smtp_journaling",
        )
        private val ALREADY_SYNCING_STATUSES: Set<String> = setOf(
            "syncing",
            "importing",
        )
        private val ELIGIBLE_TRIGGER_STATUSES: Set<String> = setOf(
            "active",
            "error",
        )

        private suspend fun reclaimDeletedCacheRowsOnly(
            cacheManager: DefaultCacheManager,
            deletedIds: Set<String>,
        ) {
            if (deletedIds.isEmpty()) return
            val idList = deletedIds.toList()
            cacheManager.withMaintenanceBarrier(bumpGeneration = true) {
                val db = cacheManager.openExistingDatabaseForRecovery()
                if (db == null) {
                    cacheManager.reconcile()
                    return@withMaintenanceBarrier
                }
                for (chunk in idList.chunked(DELETE_CACHE_BATCH_ROWS)) {
                    cacheManager.writeRecoveryMetadata(growthPages = 0) { txDb ->
                        txDb.cacheObjectDao().deleteByMailIds(chunk)
                        txDb.bodyManifestDao().deleteByMailIds(chunk)
                        txDb.attachmentDao().deleteByMailIds(chunk)
                        txDb.mailSourceDao().deleteForMails(chunk)
                        txDb.mailDao().deleteByIds(chunk)
                    }
                }
                cacheManager.reconcile()
            }
        }

        private suspend fun cleanupDeletedMailsLocally(
            handle: IdentityStorageHandle,
            downloadCoordinator: DownloadCoordinator,
            identity: IdentityKey,
            deletedIds: Set<String>,
            onInvalidateDeletedMails: suspend (IdentityKey, Set<String>) -> Unit,
        ) {
            if (deletedIds.isEmpty()) return
            val idList = deletedIds.toList()
            handle.cacheManager.withMaintenanceBarrier(
                bumpGeneration = true,
                onCancelOverride = {
                    for (id in idList) {
                        downloadCoordinator.cancelMailResources(MailKey(identity, id))
                    }
                    // Global bumpGeneration=true invalidates all active tickets for this identity,
                    // so cancel in-flight identity downloads to unblock awaitWritersDrained() immediately.
                    downloadCoordinator.cancelIdentity(identity)
                    onInvalidateDeletedMails(identity, deletedIds)
                },
            ) {
                val db = handle.cacheManager.openExistingDatabaseForRecovery()
                if (db == null) {
                    handle.cacheManager.reconcile()
                    return@withMaintenanceBarrier
                }
                val objectIds = withContext(Dispatchers.IO) {
                    val ids = LinkedHashSet<String>()
                    for (chunk in idList.chunked(SQLITE_BIND_CHUNK_SIZE)) {
                        db.cacheObjectDao().findByMailIds(chunk).forEach { ids += it.objectId }
                        db.bodyManifestDao().findByMailIds(chunk).forEach { manifest ->
                            ids += manifest.mimeObjectId
                            manifest.htmlObjectId?.let(ids::add)
                            manifest.textObjectId?.let(ids::add)
                        }
                        db.attachmentDao().findByMailIds(chunk).mapNotNull { it.objectId }.forEach(ids::add)
                    }
                    ids.toList()
                }
                var objectsDeletedOnDisk = false
                val chunks = idList.chunked(DELETE_CACHE_BATCH_ROWS)
                for (chunk in chunks) {
                    try {
                        handle.cacheManager.writeRecoveryMetadata(growthPages = 0) { txDb ->
                            txDb.cacheObjectDao().deleteByMailIds(chunk)
                            txDb.bodyManifestDao().deleteByMailIds(chunk)
                            txDb.attachmentDao().deleteByMailIds(chunk)
                            txDb.mailSourceDao().deleteForMails(chunk)
                            txDb.mailDao().deleteByIds(chunk)
                        }
                    } catch (limitFailure: AppFailureException) {
                        if (limitFailure.failure != AppFailure.Limit || objectsDeletedOnDisk || objectIds.isEmpty()) {
                            throw limitFailure
                        }
                        withContext(Dispatchers.IO) {
                            objectIds.forEach { objectId ->
                                runCatching { handle.objectStore.deleteIfExists(ObjectId(objectId)) }
                            }
                        }
                        objectsDeletedOnDisk = true
                        handle.cacheManager.reconcile()
                        handle.cacheManager.writeRecoveryMetadata(growthPages = 0) { txDb ->
                            txDb.cacheObjectDao().deleteByMailIds(chunk)
                            txDb.bodyManifestDao().deleteByMailIds(chunk)
                            txDb.attachmentDao().deleteByMailIds(chunk)
                            txDb.mailSourceDao().deleteForMails(chunk)
                            txDb.mailDao().deleteByIds(chunk)
                        }
                    }
                }
                if (!objectsDeletedOnDisk && objectIds.isNotEmpty()) {
                    withContext(Dispatchers.IO) {
                        objectIds.forEach { objectId ->
                            runCatching { handle.objectStore.deleteIfExists(ObjectId(objectId)) }
                        }
                    }
                }
                handle.cacheManager.reconcile()
            }
            withContext(Dispatchers.IO) {
                handle.userStateDatabase.withTransaction {
                    for (chunk in idList.chunked(SQLITE_BIND_CHUNK_SIZE)) {
                        handle.userStateDatabase.readRecordDao().deleteByMailIds(chunk)
                    }
                }
            }
        }

        private val EMPTY_WINDOW = MailWindow(
            items = emptyList(),
            failedSources = emptySet(),
            endReached = false,
            orderingComplete = false,
        )

        private suspend fun findVerifiedCachedMime(
            handle: IdentityStorageHandle,
            stamp: SessionStamp,
            key: MailKey,
            priority: FetchPriority,
        ): FetchedMime? {
            val cached = handle.cacheManager.readExistingCache(stamp) { db ->
                withContext(Dispatchers.IO) {
                    val mail = db.mailDao().findById(key.id) ?: return@withContext null
                    val manifest = db.bodyManifestDao().findByMailId(key.id)
                    val committedMimeId = manifest?.mimeObjectId ?: db.cacheObjectDao()
                        .findByMailId(key.id)
                        .firstOrNull { it.committed && it.kind == CacheObjectKind.MIME }
                        ?.objectId
                        ?: return@withContext null
                    val remoteAttachments = db.attachmentDao()
                        .findByMailId(key.id)
                        .filter { !it.embedded && !it.remoteAttachmentId.isNullOrBlank() && !it.storagePath.isNullOrBlank() }
                        .map { att ->
                            RemoteAttachment(
                                id = att.remoteAttachmentId!!,
                                filename = att.filename,
                                mimeType = att.mimeType,
                                sizeBytes = att.sizeBytes,
                                storagePath = att.storagePath!!,
                            )
                        }
                    Triple(mail.toMailSummary(key.identity), committedMimeId, remoteAttachments)
                }
            } ?: return null

            val (summary, mimeIdStr, attachments) = cached
            val objectId = runCatching { ObjectId(mimeIdStr) }.getOrNull() ?: return null
            val verified = withContext(Dispatchers.IO) {
                runCatching { handle.objectStore.verify(objectId, CacheObjectKind.MIME) }.isSuccess
            }
            if (!verified) return null

            val ticket = handle.cacheManager.ticket(stamp, priority)
            return FetchedMime(
                ticket = ticket,
                metadata = summary,
                attachments = attachments,
                objectId = objectId,
            )
        }

        private suspend fun downloadMimeToEncryptedStore(
            remoteContentSource: RemoteContentSource,
            handle: IdentityStorageHandle,
            stamp: SessionStamp,
            key: MailKey,
            priority: FetchPriority,
            mimeLimitBytes: Long,
            nowMillis: Long,
        ): FetchedMime {
            val ticket = handle.cacheManager.ticket(stamp, priority)
            val limits = ContentLimits(
                mimeBytes = mimeLimitBytes,
                responseBytes = detailResponseLimit(mimeLimitBytes),
            )
            val (detail, objectId) = streamToEncryptedMimeStore(
                priority = priority,
                pipeBufferBytes = MIME_PIPE_BUFFER_BYTES,
                writeEncryptedObject = { stream ->
                    handle.objectStore.write(
                        ticket = ticket,
                        kind = CacheObjectKind.MIME,
                        source = stream,
                    )
                },
                downloadDetail = { sink ->
                    remoteContentSource.detail(
                        stamp = stamp,
                        id = key.id,
                        limits = limits,
                        mimeSink = sink,
                    )
                },
                deleteObject = { id -> handle.objectStore.deleteIfExists(id) },
                reconcile = { handle.cacheManager.reconcile() },
            )

            // Validate ticket and persist DETAIL metadata without setting bodyState = READY or touching ReadStateStore.
            try {
                handle.cacheManager.validateTicket(ticket)
                persistDetailMetadataStrict(handle.cacheManager, ticket, detail.summary, nowMillis)
            } catch (error: Throwable) {
                withContext(NonCancellable + Dispatchers.IO) {
                    runCatching { handle.objectStore.deleteIfExists(objectId) }
                }
                withContext(NonCancellable) {
                    runCatching { handle.cacheManager.reconcile() }
                }
                currentCoroutineContext().ensureActive()
                throw mapPrefetchLimitIfApplicable(priority, error)
            }

            return FetchedMime(
                ticket = ticket,
                metadata = detail.summary,
                attachments = detail.attachments,
                objectId = objectId,
            )
        }
    }
}

internal suspend fun <D> streamToEncryptedMimeStore(
    priority: FetchPriority,
    pipeBufferBytes: Long = 128L * KIB,
    writerDispatcher: CoroutineDispatcher = Dispatchers.IO,
    readerDispatcher: CoroutineDispatcher = Dispatchers.IO,
    writeEncryptedObject: suspend (InputStream) -> ObjectId,
    downloadDetail: suspend (Sink) -> D,
    deleteObject: suspend (ObjectId) -> Unit,
    reconcile: suspend () -> Unit,
): Pair<D, ObjectId> {
    currentCoroutineContext().ensureActive()
    val pipe = Pipe(pipeBufferBytes)
    val primaryFailure = AtomicReference<Throwable?>(null)
    val writtenObjectId = AtomicReference<ObjectId?>(null)
    var decodedDetail: D? = null
    var storedObjectId: ObjectId? = null

    try {
        coroutineScope {
            // Unblock any thread parked in okio.Pipe.wait() immediately on cancellation,
            // even if the peer async child has not entered its body yet.
            val pipeCancellation = launch(start = CoroutineStart.UNDISPATCHED) {
                suspendCancellableCoroutine<Nothing> { signal ->
                    signal.invokeOnCancellation { pipe.cancel() }
                }
            }
            try {
                val writerJob = async(writerDispatcher) {
                    try {
                        writeEncryptedObject(pipe.source.buffer().inputStream()).also {
                            writtenObjectId.set(it)
                        }
                    } catch (error: Throwable) {
                        val mapped = mapPrefetchLimitIfApplicable(priority, error)
                        if (mapped !is CancellationException) {
                            primaryFailure.compareAndSet(null, mapped)
                        }
                        pipe.cancel()
                        throw mapped
                    }
                }
                val readerJob = async(readerDispatcher) {
                    try {
                        // Wrap pipe.sink so an error inside RemoteContentSource does not send clean EOF;
                        // catch below calls pipe.cancel() so EncryptedObjectStore immediately aborts staging.
                        val detail = downloadDetail(NonClosingSink(pipe.sink))
                        pipe.sink.close()
                        detail
                    } catch (error: Throwable) {
                        val mapped = mapPrefetchLimitIfApplicable(priority, error)
                        if (mapped !is CancellationException) {
                            primaryFailure.compareAndSet(null, mapped)
                        }
                        pipe.cancel()
                        throw mapped
                    }
                }
                decodedDetail = readerJob.await()
                storedObjectId = writerJob.await()
            } finally {
                pipeCancellation.cancel()
            }
        }
    } catch (error: Throwable) {
        pipe.cancel()
        val cleanupId = storedObjectId ?: writtenObjectId.get()
        if (cleanupId != null) {
            withContext(NonCancellable + Dispatchers.IO) {
                runCatching { deleteObject(cleanupId) }
            }
            withContext(NonCancellable) {
                runCatching { reconcile() }
            }
        }
        currentCoroutineContext().ensureActive()
        val chosen = primaryFailure.get() ?: error
        throw when (chosen) {
            is AppFailureException -> AppFailureException(chosen.failure, chosen.limitCause)
            is PrefetchMimeLimitException -> PrefetchMimeLimitException(chosen.limitCause)
            is StaleSessionException -> StaleSessionException()
            is StaleCacheGenerationException -> StaleCacheGenerationException()
            else -> chosen
        }
    }

    val detail = decodedDetail ?: throw AppFailureException(AppFailure.CorruptContent)
    val objectId = storedObjectId ?: throw AppFailureException(AppFailure.Storage)
    return detail to objectId
}

private fun mapPrefetchLimitIfApplicable(priority: FetchPriority, error: Throwable): Throwable =
    if (priority == FetchPriority.PREFETCH && error is AppFailureException && error.failure == AppFailure.Limit) {
        PrefetchMimeLimitException(error.limitCause)
    } else {
        error
    }

private class NonClosingSink(
    private val delegate: Sink,
) : Sink {
    override fun write(source: Buffer, byteCount: Long) {
        delegate.write(source, byteCount)
    }

    override fun flush() {
        delegate.flush()
    }

    override fun timeout(): Timeout = delegate.timeout()

    override fun close() {
        // Intentionally left open so owner decides clean close vs pipe.cancel().
    }
}

private const val MAX_SEARCH_TEXT_CHARS = 32_768
private const val MAX_RECIPIENTS_JSON_CHARS = 16_384
private const val BODY_TEXT_DELIMITER = "\u001E"

private suspend fun persistDetailMetadataStrict(
    cacheManager: CacheManager,
    ticket: CacheTicket,
    summary: MailSummary,
    nowMillis: Long,
) {
    val extraReadyPages = estimateReadySearchGrowthPages(cacheManager, ticket.stamp, listOf(summary.key.id))
    cacheManager.writeMetadata(ticket, growthPages = 6 + extraReadyPages) { db ->
        val existing = db.mailDao().findById(summary.key.id)
        val merged = if (existing != null) {
            mergeMetadata(existing.toMailSummary(ticket.stamp.identity), summary)
        } else {
            summary
        }
        val preservedBody = existing?.takeIf { it.bodyState == CacheBodyState.READY }
            ?.let { extractBodyPortion(it.searchText) }
        val entity = merged.toMailEntity(
            existing = existing,
            preservedBodyText = preservedBody,
            nowMillis = nowMillis,
        )
        validateMailRowBounds(entity)
        db.mailDao().upsert(entity)
        db.mailSourceDao().upsertAll(listOf(MailSourceEntity(mailId = merged.key.id, sourceId = merged.sourceId)))
    }
}

internal suspend fun persistSourcesBestEffort(
    cacheManager: CacheManager,
    stamp: SessionStamp,
    sources: List<SourceSummary>,
    nowMillis: Long,
) {
    if (sources.isEmpty()) return
    try {
        val ticket = cacheManager.ticket(stamp, FetchPriority.FOREGROUND)
        for (chunk in sources.chunked(BudgetedDatabaseWriter.MAX_METADATA_BATCH_ROWS)) {
            val entities = chunk.map { src ->
                SourceEntity(
                    id = src.id,
                    name = src.name.take(BudgetedDatabaseWriter.MAX_FIELD_CHARS),
                    updatedAtMillis = nowMillis,
                ).also { BudgetedDatabaseWriter.validateSourceEntityBounds(it) }
            }
            cacheManager.writeMetadata(ticket, growthPages = maxOf(2, entities.size / 4 + 1)) { db ->
                db.sourceDao().upsertAll(entities)
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (stale: StaleSessionException) {
        throw stale
    } catch (_: StaleCacheGenerationException) {
        // Cache was cleared concurrently; online browsing stays valid without writing stale cache.
    } catch (failure: AppFailureException) {
        if (failure.failure != AppFailure.Limit) throw failure
    }
}

internal suspend fun persistMailSummariesBestEffort(
    cacheManager: CacheManager,
    stamp: SessionStamp,
    queriedSourceId: String?,
    items: List<MailSummary>,
    nowMillis: Long,
) {
    if (items.isEmpty()) return
    persistMultiSourceSummariesBestEffort(
        cacheManager = cacheManager,
        stamp = stamp,
        sourceBatches = listOf(queriedSourceId to items),
        nowMillis = nowMillis,
    )
}

internal suspend fun persistMultiSourceSummariesBestEffort(
    cacheManager: CacheManager,
    stamp: SessionStamp,
    sourceBatches: List<Pair<String?, List<MailSummary>>>,
    nowMillis: Long,
) {
    val deduped = LinkedHashMap<String, MailSummary>()
    val sourcesByMailId = LinkedHashMap<String, LinkedHashSet<String>>()
    for ((queriedSourceId, items) in sourceBatches) {
        for (item in items) {
            val mailId = item.key.id
            val prev = deduped[mailId]
            deduped[mailId] = if (prev == null) item else mergeMetadata(prev, item)
            val links = sourcesByMailId.getOrPut(mailId) { LinkedHashSet() }
            links += item.sourceId
            if (queriedSourceId != null) {
                links += queriedSourceId
            }
        }
    }
    if (deduped.isEmpty()) return
    try {
        val ticket = cacheManager.ticket(stamp, FetchPriority.FOREGROUND)
        val batches = deduped.values.toList().chunked(BudgetedDatabaseWriter.MAX_METADATA_BATCH_ROWS)
        for (batch in batches) {
            val ids = batch.map { it.key.id }
            val extraReadyPages = estimateReadySearchGrowthPages(cacheManager, stamp, ids)
            val totalLinks = batch.sumOf { summary ->
                maxOf(1, sourcesByMailId[summary.key.id]?.size ?: 1)
            }
            val extraLinks = maxOf(0, totalLinks - batch.size * 2)
            val extraLinkPages = (extraLinks + 15) / 16
            val growthPages = maxOf(4, batch.size * 2) + extraReadyPages + extraLinkPages
            cacheManager.writeMetadata(ticket, growthPages = growthPages) { db ->
                val existingById = db.mailDao().findByIds(ids).associateBy { it.id }
                val entities = ArrayList<MailEntity>(batch.size)
                val sourceLinks = ArrayList<MailSourceEntity>(maxOf(batch.size * 2, totalLinks))
                for (summary in batch) {
                    val existing = existingById[summary.key.id]
                    val merged = if (existing != null) {
                        mergeMetadata(existing.toMailSummary(stamp.identity), summary)
                    } else {
                        summary
                    }
                    val preservedBody = existing?.takeIf { it.bodyState == CacheBodyState.READY }
                        ?.let { extractBodyPortion(it.searchText) }
                    val entity = merged.toMailEntity(
                        existing = existing,
                        preservedBodyText = preservedBody,
                        nowMillis = nowMillis,
                    )
                    validateMailRowBounds(entity)
                    entities += entity
                    val linkedSources = LinkedHashSet<String>()
                    linkedSources += merged.sourceId
                    sourcesByMailId[merged.key.id]?.let { linkedSources.addAll(it) }
                    for (sourceId in linkedSources) {
                        sourceLinks += MailSourceEntity(mailId = merged.key.id, sourceId = sourceId)
                    }
                }
                db.mailDao().upsertAll(entities)
                db.mailSourceDao().upsertAll(sourceLinks)
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (stale: StaleSessionException) {
        throw stale
    } catch (_: StaleCacheGenerationException) {
        // Cache generation bumped concurrently; do not fail online browsing.
    } catch (failure: AppFailureException) {
        if (failure.failure != AppFailure.Limit) throw failure
    }
}

internal fun MailEntity.toMailSummary(identity: IdentityKey): MailSummary = MailSummary(
    key = MailKey(identity, id),
    sourceId = sourceId,
    subject = subject,
    senderAddress = senderAddress,
    senderName = senderName,
    recipients = decodeRecipientsJson(recipientsJson),
    sentAt = sentAtMillis?.let(Instant::ofEpochMilli),
    archivedAt = archivedAtMillis?.let(Instant::ofEpochMilli),
    sizeBytes = sizeBytes,
    storagePath = storagePath,
    attachments = attachmentPresence,
    completeness = runCatching { MetadataCompleteness.valueOf(completeness) }
        .getOrDefault(MetadataCompleteness.SEARCH),
)

internal fun MailSummary.toMailEntity(
    existing: MailEntity?,
    preservedBodyText: String?,
    nowMillis: Long,
): MailEntity {
    // Never silently truncate opaque server identifiers or storage paths; let
    // BudgetedDatabaseWriter.validateMailEntityBounds reject oversize values cleanly.
    val boundedSubject = subject?.take(BudgetedDatabaseWriter.MAX_FIELD_CHARS)
    val boundedSenderAddress = senderAddress?.take(BudgetedDatabaseWriter.MAX_FIELD_CHARS)
    val boundedSenderName = senderName?.take(BudgetedDatabaseWriter.MAX_FIELD_CHARS)
    val boundedRecipientsJson = encodeRecipientsJsonBounded(recipients)

    val metadataBytesUsed = key.id.length +
        sourceId.length +
        (boundedSubject?.length ?: 0) +
        (boundedSenderAddress?.length ?: 0) +
        (boundedSenderName?.length ?: 0) +
        boundedRecipientsJson.length +
        (storagePath?.length ?: 0) +
        completeness.name.length
    val maxSearchLen = maxOf(
        0,
        minOf(
            MAX_SEARCH_TEXT_CHARS,
            (BudgetedDatabaseWriter.MAX_ROW_TEXT_CHARS - metadataBytesUsed) / 2,
        ),
    )
    val preserveFullReadyBody = existing?.bodyState == CacheBodyState.READY && !preservedBodyText.isNullOrBlank()
    val searchText: String
    val searchFolded: String
    if (preserveFullReadyBody) {
        val headerPart = buildMailSearchText(
            subject = boundedSubject,
            senderAddress = boundedSenderAddress,
            senderName = boundedSenderName,
            recipients = recipients,
            extractedBodyText = null,
            maxChars = maxSearchLen,
        )
        val bodyPart = preservedBodyText.trim()
        searchText = if (headerPart.isEmpty()) {
            "$BODY_TEXT_DELIMITER$bodyPart"
        } else {
            "$headerPart$BODY_TEXT_DELIMITER$bodyPart"
        }
        searchFolded = foldSearchText(searchText)
    } else {
        searchText = buildMailSearchText(
            subject = boundedSubject,
            senderAddress = boundedSenderAddress,
            senderName = boundedSenderName,
            recipients = recipients,
            extractedBodyText = preservedBodyText,
            maxChars = maxSearchLen,
        )
        searchFolded = foldSearchText(searchText).take(maxSearchLen)
    }
    val effectivePresence = if (
        existing?.bodyState == CacheBodyState.READY &&
        existing.attachmentPresence != AttachmentPresence.UNKNOWN &&
        attachments == AttachmentPresence.UNKNOWN
    ) {
        existing.attachmentPresence
    } else {
        attachments
    }
    return MailEntity(
        id = key.id,
        sourceId = sourceId,
        sentAtMillis = sentAt?.toEpochMilli(),
        archivedAtMillis = archivedAt?.toEpochMilli(),
        subject = boundedSubject,
        senderAddress = boundedSenderAddress,
        senderName = boundedSenderName,
        recipientsJson = boundedRecipientsJson,
        attachmentPresence = effectivePresence,
        sizeBytes = sizeBytes,
        storagePath = storagePath,
        completeness = completeness.name,
        bodyState = existing?.bodyState ?: CacheBodyState.METADATA_ONLY,
        searchText = searchText,
        searchFolded = searchFolded,
        lastAccessMillis = existing?.lastAccessMillis ?: nowMillis,
        openedByUser = existing?.openedByUser ?: false,
        prefetchedAtMillis = existing?.prefetchedAtMillis,
    )
}

private fun validateMailRowBounds(entity: MailEntity) {
    if (entity.bodyState == CacheBodyState.READY) {
        BudgetedDatabaseWriter.validateReadyMailEntityBounds(entity)
    } else {
        BudgetedDatabaseWriter.validateMailEntityBounds(entity)
    }
}

private suspend fun estimateReadySearchGrowthPages(
    cacheManager: CacheManager,
    stamp: SessionStamp,
    ids: List<String>,
): Int {
    if (ids.isEmpty() || cacheManager !is DefaultCacheManager) return 0
    val readySearchBytes = cacheManager.readExistingCache(stamp) { db ->
        withContext(Dispatchers.IO) {
            db.mailDao().findByIds(ids)
                .asSequence()
                .filter { it.bodyState == CacheBodyState.READY }
                .sumOf { it.searchText.toByteArray(Charsets.UTF_8).size.toLong() }
        }
    } ?: 0L
    if (readySearchBytes <= 0L) return 0
    return ((Math.multiplyExact(readySearchBytes, 2L) + 2_047L) / 2_048L)
        .coerceAtMost(Int.MAX_VALUE.toLong())
        .toInt()
}

internal fun buildMailSearchText(
    subject: String?,
    senderAddress: String?,
    senderName: String?,
    recipients: List<String>,
    extractedBodyText: String? = null,
    maxChars: Int = MAX_SEARCH_TEXT_CHARS,
): String {
    if (maxChars <= 0) return ""
    val headerPart = buildString {
        if (!subject.isNullOrBlank()) {
            append(subject)
            append('\n')
        }
        if (!senderName.isNullOrBlank()) {
            append(senderName)
            append('\n')
        }
        if (!senderAddress.isNullOrBlank()) {
            append(senderAddress)
            append('\n')
        }
        if (recipients.isNotEmpty()) {
            recipients.joinTo(this, separator = " ")
        }
    }.trim()
    val bodyPart = extractedBodyText?.trim().orEmpty()
    val combined = if (bodyPart.isEmpty()) {
        headerPart
    } else if (headerPart.isEmpty()) {
        BODY_TEXT_DELIMITER + bodyPart
    } else {
        "$headerPart$BODY_TEXT_DELIMITER$bodyPart"
    }
    return combined.take(maxChars)
}

private fun extractBodyPortion(searchText: String): String? {
    val idx = searchText.indexOf(BODY_TEXT_DELIMITER)
    if (idx < 0) return null
    return searchText.substring(idx + BODY_TEXT_DELIMITER.length).takeIf { it.isNotBlank() }
}

/**
 * Short single-line plain-text preview of an already extracted (bounded, encrypted-at-rest)
 * body text. Never contains markup; `null` when no body text has been cached.
 */
fun cachedBodyPreview(searchText: String, maxChars: Int = 160): String? {
    require(maxChars > 0) { "maxChars must be positive" }
    val body = extractBodyPortion(searchText) ?: return null
    val collapsed = StringBuilder(minOf(body.length, maxChars))
    var pendingSpace = false
    for (ch in body) {
        if (collapsed.length >= maxChars) break
        if (ch.isWhitespace() || ch.isISOControl()) {
            pendingSpace = collapsed.isNotEmpty()
            continue
        }
        if (pendingSpace) {
            collapsed.append(' ')
            pendingSpace = false
            if (collapsed.length >= maxChars) break
        }
        collapsed.append(ch)
    }
    return collapsed.toString().takeIf { it.isNotBlank() }
}

internal fun encodeRecipientsJsonBounded(recipients: List<String>): String {
    val buffer = Buffer()
    JsonWriter.of(buffer).use { writer ->
        writer.beginArray()
        var approxChars = 2
        for (recipient in recipients) {
            val nextApprox = approxChars + recipient.length + 4
            if (nextApprox > MAX_RECIPIENTS_JSON_CHARS) break
            writer.value(recipient)
            approxChars = nextApprox
        }
        writer.endArray()
    }
    val json = buffer.readUtf8()
    return if (json.length <= MAX_RECIPIENTS_JSON_CHARS) json else "[]"
}

internal fun decodeRecipientsJson(json: String): List<String> {
    if (json.isBlank()) return emptyList()
    return runCatching {
        val result = mutableListOf<String>()
        JsonReader.of(Buffer().writeUtf8(json)).use { reader ->
            if (reader.peek() != JsonReader.Token.BEGIN_ARRAY) return emptyList()
            reader.beginArray()
            while (reader.hasNext() && result.size < MAX_RECIPIENTS_PER_EMAIL) {
                if (reader.peek() == JsonReader.Token.STRING) {
                    val value = reader.nextString()
                    if (value.isNotBlank()) result += value
                } else {
                    reader.skipValue()
                }
            }
            reader.endArray()
        }
        result
    }.getOrDefault(emptyList())
}
