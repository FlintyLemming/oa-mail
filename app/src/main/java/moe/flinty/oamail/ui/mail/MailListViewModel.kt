package moe.flinty.oamail.ui.mail

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import moe.flinty.oamail.R
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.core.ReadStatus
import moe.flinty.oamail.core.SessionStamp
import moe.flinty.oamail.mail.ListQuery
import moe.flinty.oamail.mail.MailDeleteFailureReason
import moe.flinty.oamail.mail.MailRepository
import moe.flinty.oamail.mail.MailSummary
import moe.flinty.oamail.mail.MailWindow
import moe.flinty.oamail.mail.MergedSourcePager
import moe.flinty.oamail.mail.PreloadedCachedPage
import moe.flinty.oamail.mail.RemotePullPhase
import moe.flinty.oamail.mail.RemotePullProgress
import moe.flinty.oamail.mail.RemotePullResult
import moe.flinty.oamail.mail.RemotePullStatus
import moe.flinty.oamail.mail.SearchQuery
import moe.flinty.oamail.mail.SearchRepository
import moe.flinty.oamail.mail.SearchScope
import moe.flinty.oamail.mail.SearchSort
import moe.flinty.oamail.prefetch.NetworkEligibilityProvider
import moe.flinty.oamail.prefetch.PrefetchScheduler
import moe.flinty.oamail.prefetch.TriggerReason
import moe.flinty.oamail.state.BatchUndoReadToken
import moe.flinty.oamail.state.ReadFacts
import moe.flinty.oamail.state.ReadStateStore
import moe.flinty.oamail.state.UndoReadToken
import moe.flinty.oamail.state.normalizeSenderAddress
import moe.flinty.oamail.ui.UiError
import moe.flinty.oamail.ui.remotePullFailureMessage
import moe.flinty.oamail.ui.toUiError

@Immutable
data class MailListTopPrepend(
    val revision: Long,
    val prependedIds: List<String>,
    val previousFirstItemId: String?,
    val previousFirstItemNewIndex: Int?,
    val triggerSource: SyncTriggerSource,
)

/**
 * Returns the leading prefix of mail IDs in [updated] that were not present anywhere in [previous].
 *
 * Returns an empty list when [previous] or [updated] is empty (initial cold-start cache load,
 * empty-cache first connect, or filter reset) and stops at the first previously seen ID so bottom
 * pagination, unchanged refreshes, deletions, and mid-list merges never trigger top-prepend reveals.
 */
internal fun detectPrependedMailIds(
    previous: List<MailSummary>,
    updated: List<MailSummary>,
): List<String> {
    if (previous.isEmpty() || updated.isEmpty()) return emptyList()
    val previousIds = previous.mapTo(HashSet(previous.size * 2)) { it.key.id }
    val prepended = ArrayList<String>()
    for (mail in updated) {
        val id = mail.key.id
        if (id in previousIds) break
        prepended.add(id)
    }
    return prepended
}

data class MailListUiState(
    val items: List<MailSummary> = emptyList(),
    val previews: Map<String, String> = emptyMap(),
    val loading: Boolean = false,
    val loadingMore: Boolean = false,
    val initialized: Boolean = false,
    val partialSources: Set<String> = emptySet(),
    val orderingComplete: Boolean = true,
    val endReached: Boolean = false,
    val error: UiError? = null,
    /** Online refresh failed for network reasons; the list shows cached mail only. */
    val offline: Boolean = false,
    val query: ListQuery = ListQuery(),
    val syncStatus: MailSyncStatus = MailSyncStatus.Syncing(SyncTriggerSource.AUTO, lastSyncedAtMillis = null),
    val loadMoreError: UiError? = null,
    val quickSearch: QuickSearchState = QuickSearchState(),
    val topPrepend: MailListTopPrepend? = null,
    val selectedIds: Set<String> = emptySet(),
    val selectionBusy: Boolean = false,
    val hasUnreadOrUnknownSelected: Boolean = false,
    val hasReadSelected: Boolean = false,
) {
    val isSelectionMode: Boolean get() = selectedIds.isNotEmpty()
    val activeListItems: List<MailSummary> get() = if (quickSearch.active) quickSearch.results else items
    val allLoadedSelected: Boolean
        get() {
            val loaded = activeListItems
            return loaded.isNotEmpty() && selectedIds.size >= loaded.size && loaded.all { it.key.id in selectedIds }
        }
    val primaryBatchMarkAsRead: Boolean get() = hasUnreadOrUnknownSelected
    val isMixedReadSelection: Boolean get() = hasUnreadOrUnknownSelected && hasReadSelected
}

sealed interface MailListEvent {
    data class MarkedRead(val token: UndoReadToken) : MailListEvent
    data class BatchMarkedRead(val token: BatchUndoReadToken) : MailListEvent
    data object UndoExpired : MailListEvent
    data object BatchUndoExpired : MailListEvent
    data class BatchUndoPartial(val restoredCount: Int) : MailListEvent
    data object UndoApplied : MailListEvent
    data class BatchDeleted(val deletedCount: Int) : MailListEvent
    data class BatchDeletePartial(
        val deletedCount: Int,
        val failedCount: Int,
        val reason: MailDeleteFailureReason,
    ) : MailListEvent
    data class BatchDeleteFailed(val reason: MailDeleteFailureReason) : MailListEvent
    data class RemotePullCompleted(
        val syncedSourcesCount: Int,
        val localRefreshSucceeded: Boolean,
    ) : MailListEvent
    data class RemotePullPartial(
        val completedCount: Int,
        val failedCount: Int,
    ) : MailListEvent
    data class RemotePullTimedOutRefreshed(
        val localRefreshSucceeded: Boolean,
    ) : MailListEvent
    data class RemotePullNoEligibleSources(
        val localRefreshSucceeded: Boolean,
    ) : MailListEvent
    data object RemotePullPermissionDenied : MailListEvent
    data object RemotePullRateLimited : MailListEvent
    data class Failed(val error: UiError) : MailListEvent
}

/**
 * Lives in the identity session scope so switching tabs or opening a detail keeps the window.
 * Renders cached mail first on cold start / filter switches and never blanks shown rows on sync errors.
 */
class MailListViewModel(
    private val mailRepository: MailRepository,
    private val readStateStore: ReadStateStore,
    private val prefetchScheduler: PrefetchScheduler,
    private val currentStamp: () -> SessionStamp?,
    private val loadPreviews: suspend (List<String>) -> Map<String, String>,
    private val searchRepository: SearchRepository? = null,
    private val networkEligibilityProvider: NetworkEligibilityProvider? = null,
    private val sessionFlow: StateFlow<SessionStamp?>? = null,
    private val sharedOnlineDenied: MutableStateFlow<Boolean> = MutableStateFlow(false),
    private val clockMillis: () -> Long = System::currentTimeMillis,
    private val recentSyncDurationMillis: Long = DEFAULT_RECENT_SYNC_DURATION_MILLIS,
    private val networkRetryDebounceMillis: Long = DEFAULT_NETWORK_RETRY_DEBOUNCE_MILLIS,
) : ViewModel() {
    private val initialPreloaded: PreloadedCachedPage? =
        mailRepository.consumePreloadedCachedPage(currentStamp(), ListQuery())

    private val initialHasCachedItems: Boolean =
        initialPreloaded != null && initialPreloaded.window.items.isNotEmpty()

    private val stateFlow = MutableStateFlow(
        if (initialHasCachedItems) {
            val preloaded = initialPreloaded!!
            MailListUiState(
                items = preloaded.window.items,
                previews = emptyMap(),
                loading = false,
                loadingMore = false,
                initialized = true,
                partialSources = emptySet(),
                orderingComplete = preloaded.window.orderingComplete,
                endReached = preloaded.window.endReached,
                error = null,
                offline = false,
                query = preloaded.query,
                syncStatus = MailSyncStatus.Syncing(
                    SyncTriggerSource.AUTO,
                    lastSyncedAtMillis = preloaded.lastSyncedAtMillis,
                ),
                quickSearch = QuickSearchState(onlineDenied = sharedOnlineDenied.value),
            )
        } else {
            MailListUiState(
                loading = true,
                syncStatus = MailSyncStatus.Syncing(
                    SyncTriggerSource.AUTO,
                    lastSyncedAtMillis = initialPreloaded?.lastSyncedAtMillis,
                ),
                quickSearch = QuickSearchState(onlineDenied = sharedOnlineDenied.value),
            )
        },
    )
    val state: StateFlow<MailListUiState> = stateFlow.asStateFlow()

    private val eventChannel = Channel<MailListEvent>(Channel.BUFFERED)
    val events: Flow<MailListEvent> = eventChannel.receiveAsFlow()

    private var queryGeneration: Long = 0L
    private var syncGeneration: Long = 0L
    private var quickSearchGeneration: Long = 0L
    private var topPrependRevision: Long = 0L
    private var activeSyncUpdates: Int = 0

    private var syncJob: Job? = null
    private var loadMoreJob: Job? = null
    private var collectJob: Job? = null
    private var recentBadgeDecayJob: Job? = null
    private var networkRetryJob: Job? = null
    private var quickSearchJob: Job? = null

    private var displayedQuery: ListQuery? =
        if (initialHasCachedItems) initialPreloaded!!.query else null
    private var displayedFlow: Flow<MailWindow>? = null
    private var usingCachedPaging: Boolean = initialHasCachedItems
    private var cachedOffset: Int =
        if (initialHasCachedItems) initialPreloaded!!.window.items.size else 0
    private var lastKnownSyncedAtMillis: Long? = initialPreloaded?.lastSyncedAtMillis
    private var previewsWanted: Boolean = false
    private var browseQueryDirty: Boolean = false
    private var quickSearchLastQuery: SearchQuery? = null
    private var latestReadOverrides: Map<String, Boolean> = emptyMap()

    init {
        observeReadOverrides()
        observeSharedOnlineDenied()
        observeNetworkRecovery()
        observeSessionRotation()
        if (initialPreloaded != null) {
            launchSync(stateFlow.value.query, SyncTriggerSource.AUTO)
        } else {
            startQueryLoad(stateFlow.value.query, readPersistedSyncTime = true)
        }
    }

    /** Pull-to-refresh / manual sync: refresh the current list first, then ask for a deduplicated prefetch. */
    fun refresh() {
        launchSync(stateFlow.value.query, SyncTriggerSource.MANUAL)
    }

    fun retryFailedSources() {
        retryFailedSourcesInternal(SyncTriggerSource.MANUAL)
    }

    /**
     * Triggers an active remote mailbox sync on OpenArchiver (`POST /ingestion-sources/{id}/sync`)
     * for eligible sources and quickly refreshes newly arrived emails into the inbox.
     */
    fun pullNewEmails() {
        val currentState = stateFlow.value
        val query = currentState.query
        val previousStatus = currentState.syncStatus
        val qGen = queryGeneration
        val sGen = ++syncGeneration
        syncJob?.cancel()
        networkRetryJob?.cancel()
        networkRetryJob = null
        recentBadgeDecayJob?.cancel()

        syncJob = viewModelScope.launch {
            val initialProgress = RemotePullProgress(phase = RemotePullPhase.LOADING_SOURCES)
            stateFlow.update { current ->
                current.copy(
                    loading = !current.initialized,
                    error = null,
                    loadMoreError = null,
                    syncStatus = MailSyncStatus.Syncing(
                        source = SyncTriggerSource.MANUAL,
                        lastSyncedAtMillis = lastKnownSyncedAtMillis,
                        remotePull = initialProgress,
                    ),
                )
            }
            try {
                // Ensure the repository session for [query] is active so intermediate and final
                // refreshes populate this flow without blanking cached rows before data arrives.
                val flow = mailRepository.list(query)
                val result = mailRepository.pullNewEmails(query = query) { progress ->
                    if (qGen != queryGeneration || sGen != syncGeneration) return@pullNewEmails
                    stateFlow.update { current ->
                        if (qGen != queryGeneration || sGen != syncGeneration) return@update current
                        current.copy(
                            syncStatus = MailSyncStatus.Syncing(
                                source = SyncTriggerSource.MANUAL,
                                lastSyncedAtMillis = lastKnownSyncedAtMillis,
                                remotePull = progress,
                            ),
                        )
                    }
                }
                if (qGen != queryGeneration || sGen != syncGeneration) return@launch
                applyRemotePullResult(
                    query = query,
                    flow = flow,
                    previousStatus = previousStatus,
                    result = result,
                    expectedQueryGen = qGen,
                    expectedSyncGen = sGen,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (qGen != queryGeneration || sGen != syncGeneration) return@launch
                val uiError = failure.toUiError()
                val isOffline = uiError.failure == AppFailure.Network
                val nextStatus = failureToSyncStatus(uiError, lastKnownSyncedAtMillis)
                stateFlow.update { current ->
                    current.copy(
                        loading = false,
                        initialized = true,
                        offline = isOffline,
                        error = if (isOffline && current.items.isNotEmpty()) null else uiError,
                        syncStatus = nextStatus,
                    )
                }
                eventChannel.send(MailListEvent.Failed(uiError))
            }
        }
    }

    fun setQuery(query: ListQuery) {
        val current = stateFlow.value
        if (current.quickSearch.active) {
            if (query == current.query) return
            stateFlow.update {
                it.copy(
                    query = query,
                    selectedIds = emptySet(),
                    hasUnreadOrUnknownSelected = false,
                    hasReadSelected = false,
                )
            }
            browseQueryDirty = true
            val keywords = current.quickSearch.submittedKeywords.ifBlank { current.quickSearch.inputText.trim() }
            if (keywords.isNotEmpty()) {
                val activeScope = current.quickSearch.scope
                executeQuickSearch(
                    keywords = keywords,
                    requestedScope = activeScope,
                    requestedFallbackReason = current.quickSearch.fallbackReason,
                    append = false,
                    allowAutoFallback = activeScope == SearchScope.ONLINE,
                )
            }
            return
        }
        if (query == current.query && (displayedQuery != null || syncJob?.isActive == true)) return
        browseQueryDirty = false
        stateFlow.update {
            it.copy(
                query = query,
                items = emptyList(),
                previews = emptyMap(),
                initialized = false,
                loading = true,
                loadingMore = false,
                loadMoreError = null,
                partialSources = emptySet(),
                orderingComplete = true,
                endReached = false,
                error = null,
                offline = false,
                syncStatus = MailSyncStatus.Syncing(SyncTriggerSource.AUTO, lastKnownSyncedAtMillis),
                topPrepend = null,
                selectedIds = emptySet(),
                hasUnreadOrUnknownSelected = false,
                hasReadSelected = false,
            )
        }
        startQueryLoad(query, readPersistedSyncTime = false)
    }

    fun loadNext() {
        val current = stateFlow.value
        if (current.loading || current.loadingMore || current.endReached || !current.initialized) return
        if (!usingCachedPaging && (displayedFlow == null || syncJob?.isActive == true)) return

        val expectedQueryGen = queryGeneration
        val cachedMode = usingCachedPaging
        val query = current.query
        val offset = cachedOffset

        loadMoreJob?.cancel()
        loadMoreJob = viewModelScope.launch {
            stateFlow.update { it.copy(loadingMore = true, loadMoreError = null) }
            try {
                if (cachedMode) {
                    val page = mailRepository.readAllCachedPage(query, CACHE_PAGE_SIZE, offset)
                    if (expectedQueryGen != queryGeneration || !usingCachedPaging) return@launch
                    cachedOffset += page.items.size
                    stateFlow.update { state ->
                        if (expectedQueryGen != queryGeneration || !usingCachedPaging) return@update state
                        val seen = state.items.mapTo(HashSet()) { it.key.id }
                        val merged = state.items + page.items.filter { seen.add(it.key.id) }
                        state.copy(
                            items = merged,
                            endReached = page.endReached || page.items.isEmpty(),
                            loadingMore = false,
                            loadMoreError = null,
                        )
                    }
                    if (previewsWanted && page.items.isNotEmpty()) {
                        viewModelScope.launch { updatePreviews(page.items) }
                    }
                } else {
                    mailRepository.loadNext()
                    if (expectedQueryGen == queryGeneration && !usingCachedPaging) {
                        stateFlow.update { it.copy(loadingMore = false, loadMoreError = null) }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (expectedQueryGen == queryGeneration && cachedMode == usingCachedPaging) {
                    stateFlow.update { it.copy(loadMoreError = failure.toUiError(), loadingMore = false) }
                }
            } finally {
                if (expectedQueryGen == queryGeneration && cachedMode == usingCachedPaging) {
                    stateFlow.update { if (it.loadingMore) it.copy(loadingMore = false) else it }
                }
            }
        }
    }

    fun dismissLoadMoreError() {
        stateFlow.update { it.copy(loadMoreError = null) }
    }

    fun updateQuickSearchInput(text: String) {
        stateFlow.update { current ->
            current.copy(quickSearch = current.quickSearch.copy(inputText = text))
        }
    }

    fun submitQuickSearch() {
        val current = stateFlow.value
        val trimmed = current.quickSearch.inputText.trim()
        if (trimmed.isEmpty()) {
            if (current.quickSearch.active) {
                exitQuickSearch()
            }
            return
        }
        val isDenied = current.quickSearch.onlineDenied || sharedOnlineDenied.value
        val isOffline = current.syncStatus is MailSyncStatus.Offline
        val (scope, fallbackReason) = when {
            isDenied -> SearchScope.LOCAL_CACHE to QuickSearchFallbackReason.ONLINE_DENIED
            isOffline -> SearchScope.LOCAL_CACHE to QuickSearchFallbackReason.OFFLINE
            else -> SearchScope.ONLINE to null
        }
        executeQuickSearch(
            keywords = trimmed,
            requestedScope = scope,
            requestedFallbackReason = fallbackReason,
            append = false,
            allowAutoFallback = scope == SearchScope.ONLINE,
        )
    }

    fun switchQuickSearchScope(scope: SearchScope) {
        val current = stateFlow.value.quickSearch
        val keywords = current.submittedKeywords.ifBlank { current.inputText.trim() }
        if (keywords.isEmpty()) return
        if (scope == SearchScope.ONLINE && (current.onlineDenied || sharedOnlineDenied.value)) {
            stateFlow.update { state ->
                state.copy(
                    quickSearch = state.quickSearch.copy(
                        onlineDenied = true,
                        scope = SearchScope.LOCAL_CACHE,
                        fallbackReason = QuickSearchFallbackReason.ONLINE_DENIED,
                    ),
                )
            }
            return
        }
        val fallbackReason = if (scope == SearchScope.LOCAL_CACHE) {
            QuickSearchFallbackReason.USER_SELECTED
        } else {
            null
        }
        executeQuickSearch(
            keywords = keywords,
            requestedScope = scope,
            requestedFallbackReason = fallbackReason,
            append = false,
            allowAutoFallback = scope == SearchScope.ONLINE,
        )
    }

    fun retryQuickSearch() {
        val current = stateFlow.value.quickSearch
        val keywords = current.submittedKeywords.ifBlank { current.inputText.trim() }
        if (keywords.isEmpty()) return
        executeQuickSearch(
            keywords = keywords,
            requestedScope = current.scope,
            requestedFallbackReason = current.fallbackReason,
            append = false,
            allowAutoFallback = current.scope == SearchScope.ONLINE,
        )
    }

    fun refreshQuickSearch() {
        val current = stateFlow.value.quickSearch
        if (!current.active) return
        val keywords = current.submittedKeywords.ifBlank { current.inputText.trim() }
        if (keywords.isEmpty()) return
        executeQuickSearch(
            keywords = keywords,
            requestedScope = current.scope,
            requestedFallbackReason = current.fallbackReason,
            append = false,
            allowAutoFallback = current.scope == SearchScope.ONLINE,
        )
    }

    fun loadMoreQuickSearch() {
        val current = stateFlow.value.quickSearch
        val previous = quickSearchLastQuery ?: return
        if (!current.active || current.loading || current.loadingMore || current.endReached) return
        executeQuickSearch(
            keywords = previous.keywords,
            requestedScope = current.scope,
            requestedFallbackReason = current.fallbackReason,
            append = true,
            allowAutoFallback = false,
            nextPage = previous.page + 1,
        )
    }

    fun exitQuickSearch() {
        quickSearchGeneration++
        quickSearchJob?.cancel()
        quickSearchJob = null
        quickSearchLastQuery = null
        val shouldReloadBrowse = browseQueryDirty
        browseQueryDirty = false
        val currentQuery = stateFlow.value.query
        stateFlow.update { current ->
            current.copy(
                quickSearch = QuickSearchState(onlineDenied = sharedOnlineDenied.value),
                selectedIds = emptySet(),
                hasUnreadOrUnknownSelected = false,
                hasReadSelected = false,
            )
        }
        if (shouldReloadBrowse) {
            stateFlow.update {
                it.copy(
                    items = emptyList(),
                    previews = emptyMap(),
                    initialized = false,
                    loading = true,
                    loadingMore = false,
                    loadMoreError = null,
                    partialSources = emptySet(),
                    orderingComplete = true,
                    endReached = false,
                    error = null,
                    offline = false,
                    syncStatus = MailSyncStatus.Syncing(SyncTriggerSource.AUTO, lastKnownSyncedAtMillis),
                    topPrepend = null,
                )
            }
            startQueryLoad(currentQuery, readPersistedSyncTime = false)
        }
    }

    fun markRead(mail: MailSummary) {
        viewModelScope.launch {
            try {
                val token = readStateStore.toggleSwipe(mail.key, ReadFacts(mail.sentAt, mail.archivedAt))
                if (token != null) eventChannel.send(MailListEvent.MarkedRead(token))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                eventChannel.send(MailListEvent.Failed(failure.toUiError()))
            }
        }
    }

    /** Reverts only the exact version written by that swipe; a later real read is never undone. */
    fun undo(token: UndoReadToken) {
        viewModelScope.launch {
            try {
                eventChannel.send(if (readStateStore.undo(token)) MailListEvent.UndoApplied else MailListEvent.UndoExpired)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                eventChannel.send(MailListEvent.Failed(failure.toUiError()))
            }
        }
    }

    fun enterSelection(mailId: String) {
        val current = stateFlow.value
        if (current.selectionBusy) return
        if (current.activeListItems.none { it.key.id == mailId }) return
        stateFlow.update { state ->
            state.copy(selectedIds = state.selectedIds + mailId).withSelectionSummary()
        }
    }

    fun toggleSelection(mailId: String) {
        if (stateFlow.value.selectionBusy) return
        stateFlow.update { state ->
            val next = if (mailId in state.selectedIds) {
                state.selectedIds - mailId
            } else if (state.activeListItems.any { it.key.id == mailId }) {
                state.selectedIds + mailId
            } else {
                state.selectedIds
            }
            state.copy(selectedIds = next).withSelectionSummary()
        }
    }

    fun toggleSelectAll() {
        if (stateFlow.value.selectionBusy) return
        stateFlow.update { state ->
            val loaded = state.activeListItems
            if (loaded.isEmpty()) return@update state
            val next = if (state.allLoadedSelected) {
                emptySet()
            } else {
                loaded.mapTo(LinkedHashSet(loaded.size * 2)) { it.key.id }
            }
            state.copy(selectedIds = next).withSelectionSummary()
        }
    }

    fun clearSelection() {
        if (stateFlow.value.selectionBusy) return
        stateFlow.update { state ->
            if (state.selectedIds.isEmpty()) {
                state
            } else {
                state.copy(
                    selectedIds = emptySet(),
                    hasUnreadOrUnknownSelected = false,
                    hasReadSelected = false,
                )
            }
        }
    }

    fun batchMarkRead(read: Boolean) {
        val snapshot = stateFlow.value
        if (snapshot.selectionBusy || snapshot.selectedIds.isEmpty()) return
        val targets = snapshot.activeListItems
            .filter { it.key.id in snapshot.selectedIds }
            .map { it.key to ReadFacts(it.sentAt, it.archivedAt) }
        if (targets.isEmpty()) {
            clearSelection()
            return
        }
        stateFlow.update { it.copy(selectionBusy = true) }
        viewModelScope.launch {
            try {
                val token = readStateStore.setReadBatch(targets, read = read)
                stateFlow.update {
                    it.copy(
                        selectedIds = emptySet(),
                        selectionBusy = false,
                        hasUnreadOrUnknownSelected = false,
                        hasReadSelected = false,
                    )
                }
                if (token != null && token.count > 0) {
                    eventChannel.send(MailListEvent.BatchMarkedRead(token))
                }
            } catch (cancelled: CancellationException) {
                stateFlow.update { it.copy(selectionBusy = false) }
                throw cancelled
            } catch (failure: Exception) {
                stateFlow.update { it.copy(selectionBusy = false) }
                eventChannel.send(MailListEvent.Failed(failure.toUiError()))
            }
        }
    }

    fun undoBatch(token: BatchUndoReadToken) {
        viewModelScope.launch {
            try {
                val restored = readStateStore.undoBatch(token)
                val event = when {
                    restored <= 0 -> MailListEvent.BatchUndoExpired
                    restored < token.count -> MailListEvent.BatchUndoPartial(restored)
                    else -> MailListEvent.UndoApplied
                }
                eventChannel.send(event)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                eventChannel.send(MailListEvent.Failed(failure.toUiError()))
            }
        }
    }

    fun batchDeleteSelected() {
        val snapshot = stateFlow.value
        if (snapshot.selectionBusy || snapshot.selectedIds.isEmpty()) return
        val targetIds = snapshot.activeListItems
            .map { it.key.id }
            .filter { it in snapshot.selectedIds }
        if (targetIds.isEmpty()) {
            clearSelection()
            return
        }
        stateFlow.update { it.copy(selectionBusy = true) }
        viewModelScope.launch {
            try {
                val result = mailRepository.deleteMails(targetIds)
                val deletedIds = result.deletedIds
                if (usingCachedPaging && deletedIds.isNotEmpty()) {
                    val removedFromBrowse = stateFlow.value.items.count { it.key.id in deletedIds }
                    cachedOffset = (cachedOffset - removedFromBrowse).coerceAtLeast(0)
                }
                stateFlow.update { current ->
                    val nextItems = if (deletedIds.isEmpty()) {
                        current.items
                    } else {
                        current.items.filterNot { it.key.id in deletedIds }
                    }
                    val nextQuickResults = if (deletedIds.isEmpty() || !current.quickSearch.active) {
                        current.quickSearch.results
                    } else {
                        current.quickSearch.results.filterNot { it.key.id in deletedIds }
                    }
                    val removedFromQuick = current.quickSearch.results.size - nextQuickResults.size
                    val nextQuick = if (removedFromQuick > 0) {
                        current.quickSearch.copy(
                            results = nextQuickResults,
                            estimatedTotal = (current.quickSearch.estimatedTotal - removedFromQuick).coerceAtLeast(0L),
                        )
                    } else {
                        current.quickSearch
                    }
                    val nextSelected = if (result.allSucceeded) {
                        emptySet()
                    } else {
                        val remaining = current.selectedIds - deletedIds
                        val activeIds = (if (nextQuick.active) nextQuick.results else nextItems)
                            .mapTo(HashSet()) { it.key.id }
                        remaining.filterTo(LinkedHashSet()) { it in activeIds }
                    }
                    current.copy(
                        items = nextItems,
                        previews = if (deletedIds.isEmpty()) current.previews else current.previews - deletedIds,
                        quickSearch = nextQuick,
                        selectedIds = nextSelected,
                        selectionBusy = false,
                    ).withSelectionSummary()
                }
                when {
                    result.allSucceeded && deletedIds.isNotEmpty() -> {
                        eventChannel.send(MailListEvent.BatchDeleted(deletedIds.size))
                    }
                    deletedIds.isNotEmpty() && result.failedById.isNotEmpty() -> {
                        eventChannel.send(
                            MailListEvent.BatchDeletePartial(
                                deletedCount = deletedIds.size,
                                failedCount = result.failedById.size,
                                reason = result.primaryFailureReason ?: MailDeleteFailureReason.OTHER,
                            ),
                        )
                    }
                    result.failedById.isNotEmpty() -> {
                        eventChannel.send(
                            MailListEvent.BatchDeleteFailed(
                                reason = result.primaryFailureReason ?: MailDeleteFailureReason.OTHER,
                            ),
                        )
                    }
                }
            } catch (cancelled: CancellationException) {
                stateFlow.update { it.copy(selectionBusy = false) }
                throw cancelled
            } catch (failure: Exception) {
                stateFlow.update { it.copy(selectionBusy = false) }
                eventChannel.send(MailListEvent.Failed(failure.toUiError()))
            }
        }
    }

    fun setPreviewsWanted(wanted: Boolean) {
        if (previewsWanted == wanted) return
        previewsWanted = wanted
        if (wanted) {
            viewModelScope.launch {
                val state = stateFlow.value
                updatePreviews(state.items)
                if (state.quickSearch.active && state.quickSearch.results.isNotEmpty()) {
                    updatePreviews(state.quickSearch.results)
                }
            }
        }
    }

    fun dismissError() {
        stateFlow.update { it.copy(error = null) }
    }

    fun observeReadStatus(key: MailKey, mail: MailSummary) =
        readStateStore.observe(key, ReadFacts(mail.sentAt, mail.archivedAt))

    private fun observeReadOverrides() {
        viewModelScope.launch {
            readStateStore.observeOverrides().collect { overrides ->
                latestReadOverrides = overrides
                stateFlow.update { current ->
                    if (current.selectedIds.isEmpty()) current else current.withSelectionSummary()
                }
            }
        }
    }

    private fun MailListUiState.withSelectionSummary(): MailListUiState {
        if (selectedIds.isEmpty()) {
            return if (hasUnreadOrUnknownSelected || hasReadSelected) {
                copy(hasUnreadOrUnknownSelected = false, hasReadSelected = false)
            } else {
                this
            }
        }
        val activeById = activeListItems.associateBy { it.key.id }
        var unreadOrUnknown = false
        var read = false
        for (id in selectedIds) {
            val mail = activeById[id] ?: continue
            val status = readStateStore.resolveStatus(
                facts = ReadFacts(mail.sentAt, mail.archivedAt),
                overrideRead = latestReadOverrides[id],
            )
            if (status == ReadStatus.READ) {
                read = true
            } else {
                unreadOrUnknown = true
            }
            if (read && unreadOrUnknown) break
        }
        return if (hasUnreadOrUnknownSelected == unreadOrUnknown && hasReadSelected == read) {
            this
        } else {
            copy(hasUnreadOrUnknownSelected = unreadOrUnknown, hasReadSelected = read)
        }
    }

    private fun pruneSelectedIdsForBrowse(current: MailListUiState, updatedItems: List<MailSummary>): Set<String> {
        if (current.quickSearch.active || current.selectedIds.isEmpty()) return current.selectedIds
        val present = updatedItems.mapTo(HashSet(updatedItems.size * 2)) { it.key.id }
        return current.selectedIds.filterTo(LinkedHashSet()) { it in present }
    }

    private fun observeSharedOnlineDenied() {
        viewModelScope.launch {
            sharedOnlineDenied.collect { denied ->
                stateFlow.update { current ->
                    if (current.quickSearch.onlineDenied == denied) {
                        current
                    } else {
                        current.copy(quickSearch = current.quickSearch.copy(onlineDenied = denied))
                    }
                }
            }
        }
    }

    private fun observeNetworkRecovery() {
        val provider = networkEligibilityProvider ?: return
        viewModelScope.launch {
            var wasConnected: Boolean? = null
            provider.observe().collect { snapshot ->
                val connected = snapshot.connected
                val previous = wasConnected
                wasConnected = connected
                if (!connected) {
                    networkRetryJob?.cancel()
                    networkRetryJob = null
                    return@collect
                }
                if (previous == false) {
                    networkRetryJob?.cancel()
                    networkRetryJob = viewModelScope.launch {
                        delay(networkRetryDebounceMillis)
                        if (wasConnected != true) return@launch
                        val status = stateFlow.value.syncStatus
                        if (!status.isEligibleForNetworkAutoRetry()) return@launch
                        if (status is MailSyncStatus.PartialFailure) {
                            retryFailedSourcesInternal(SyncTriggerSource.NETWORK_RECOVERY)
                        } else {
                            launchSync(stateFlow.value.query, SyncTriggerSource.NETWORK_RECOVERY)
                        }
                    }
                }
            }
        }
    }

    private fun observeSessionRotation() {
        val flow = sessionFlow ?: return
        viewModelScope.launch {
            var lastSeen: SessionStamp? = flow.value
            flow.collect { stamp ->
                val previous = lastSeen
                if (stamp != null) {
                    lastSeen = stamp
                }
                if (previous != null && stamp != null &&
                    stamp.identity == previous.identity &&
                    stamp.epoch > previous.epoch
                ) {
                    sharedOnlineDenied.value = false
                    val status = stateFlow.value.syncStatus
                    if (status is MailSyncStatus.AuthRequired || status is MailSyncStatus.Error) {
                        launchSync(stateFlow.value.query, SyncTriggerSource.AUTO)
                    }
                }
            }
        }
    }

    private fun startQueryLoad(query: ListQuery, readPersistedSyncTime: Boolean) {
        val qGen = ++queryGeneration
        val sGen = ++syncGeneration
        syncJob?.cancel()
        networkRetryJob?.cancel()
        networkRetryJob = null
        loadMoreJob?.cancel()
        loadMoreJob = null
        recentBadgeDecayJob?.cancel()
        collectJob?.cancel()
        collectJob = null
        displayedQuery = null
        displayedFlow = null
        usingCachedPaging = false
        cachedOffset = 0

        syncJob = viewModelScope.launch {
            if (readPersistedSyncTime) {
                val persisted = runCatchingSuspend { mailRepository.lastSyncedAtMillis() }
                if (qGen != queryGeneration || sGen != syncGeneration) return@launch
                if (persisted != null) {
                    lastKnownSyncedAtMillis = persisted
                    stateFlow.update { current ->
                        val status = current.syncStatus
                        if (status is MailSyncStatus.Syncing && status.lastSyncedAtMillis == null) {
                            current.copy(syncStatus = status.copy(lastSyncedAtMillis = persisted))
                        } else {
                            current
                        }
                    }
                }
            }

            val cachedPage = runCatchingSuspend {
                mailRepository.readAllCachedPage(query, CACHE_PAGE_SIZE, 0)
            }
            if (qGen != queryGeneration || sGen != syncGeneration) return@launch

            if (cachedPage != null && cachedPage.items.isNotEmpty()) {
                usingCachedPaging = true
                cachedOffset = cachedPage.items.size
                displayedQuery = query
                stateFlow.update { current ->
                    current.copy(
                        items = cachedPage.items,
                        previews = emptyMap(),
                        initialized = true,
                        loading = false,
                        loadingMore = false,
                        loadMoreError = null,
                        partialSources = emptySet(),
                        orderingComplete = true,
                        endReached = cachedPage.endReached,
                        error = null,
                        offline = false,
                        syncStatus = MailSyncStatus.Syncing(SyncTriggerSource.AUTO, lastKnownSyncedAtMillis),
                    )
                }
                if (previewsWanted) {
                    viewModelScope.launch { updatePreviews(cachedPage.items) }
                }
            } else {
                stateFlow.update { current ->
                    current.copy(
                        initialized = false,
                        loading = true,
                        syncStatus = MailSyncStatus.Syncing(SyncTriggerSource.AUTO, lastKnownSyncedAtMillis),
                    )
                }
            }

            runOnlineSync(query, SyncTriggerSource.AUTO, qGen, sGen)
        }
    }

    private fun launchSync(query: ListQuery, source: SyncTriggerSource) {
        val qGen = queryGeneration
        val sGen = ++syncGeneration
        syncJob?.cancel()
        if (source != SyncTriggerSource.NETWORK_RECOVERY) {
            networkRetryJob?.cancel()
            networkRetryJob = null
        }
        recentBadgeDecayJob?.cancel()
        syncJob = viewModelScope.launch {
            runOnlineSync(query, source, qGen, sGen)
        }
    }

    private suspend fun runOnlineSync(
        query: ListQuery,
        source: SyncTriggerSource,
        expectedQueryGen: Long,
        expectedSyncGen: Long,
    ) {
        stateFlow.update { current ->
            current.copy(
                loading = source == SyncTriggerSource.MANUAL || !current.initialized,
                error = null,
                loadMoreError = null,
                syncStatus = MailSyncStatus.Syncing(source, lastKnownSyncedAtMillis),
            )
        }
        try {
            val flow: Flow<MailWindow>
            val window: MailWindow
            val nextStatus: MailSyncStatus
            val needsCollectorAttach: Boolean
            activeSyncUpdates++
            try {
                flow = mailRepository.list(query)
                mailRepository.refresh()
                if (expectedQueryGen != queryGeneration || expectedSyncGen != syncGeneration) return
                window = flow.first()
                if (expectedQueryGen != queryGeneration || expectedSyncGen != syncGeneration) return

                if (usingCachedPaging) {
                    loadMoreJob?.cancel()
                    loadMoreJob = null
                    usingCachedPaging = false
                    cachedOffset = 0
                }

                needsCollectorAttach = flow !== displayedFlow
                if (needsCollectorAttach) {
                    collectJob?.cancel()
                    displayedFlow = flow
                }
                displayedQuery = query

                nextStatus = if (window.failedSources.isNotEmpty()) {
                    MailSyncStatus.PartialFailure(window.failedSources.size, lastKnownSyncedAtMillis)
                } else {
                    val now = clockMillis()
                    lastKnownSyncedAtMillis = now
                    MailSyncStatus.Synced(syncedAtMillis = now, recent = true)
                }
                stateFlow.update { current ->
                    val nextTopPrepend = computeTopPrepend(current, window.items, source)
                    val nextSelected = pruneSelectedIdsForBrowse(current, window.items)
                    current.copy(
                        items = window.items,
                        partialSources = window.failedSources,
                        orderingComplete = window.orderingComplete,
                        endReached = window.endReached,
                        loading = false,
                        loadingMore = false,
                        initialized = true,
                        error = null,
                        loadMoreError = null,
                        offline = false,
                        syncStatus = nextStatus,
                        topPrepend = nextTopPrepend,
                        selectedIds = nextSelected,
                    ).withSelectionSummary()
                }
            } finally {
                activeSyncUpdates--
            }

            if (needsCollectorAttach) {
                collectJob = viewModelScope.launch {
                    flow.distinctUntilChanged().collect { nextWindow ->
                        if (expectedQueryGen == queryGeneration && displayedFlow === flow) {
                            onOnlineWindow(nextWindow)
                        }
                    }
                }
            }
            if (nextStatus is MailSyncStatus.Synced) {
                scheduleRecentBadgeDecay(nextStatus.syncedAtMillis)
            }
            if (previewsWanted) {
                viewModelScope.launch { updatePreviews(window.items) }
            }
            if (source == SyncTriggerSource.MANUAL) {
                currentStamp()?.let { stamp ->
                    runCatchingSuspend { prefetchScheduler.trigger(stamp, TriggerReason.MANUAL_REFRESH) }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (expectedQueryGen != queryGeneration || expectedSyncGen != syncGeneration) return
            if (displayedFlow != null && displayedQuery != null && displayedQuery != query) {
                restoreDisplayed()
            }
            val uiError = failure.toUiError()
            val isOffline = uiError.failure == AppFailure.Network
            val nextStatus = failureToSyncStatus(uiError, lastKnownSyncedAtMillis)
            stateFlow.update { current ->
                current.copy(
                    loading = false,
                    initialized = true,
                    offline = isOffline,
                    error = if (isOffline && current.items.isNotEmpty()) null else uiError,
                    syncStatus = nextStatus,
                )
            }
        }
    }

    private fun retryFailedSourcesInternal(source: SyncTriggerSource) {
        val flow = displayedFlow
        if (flow == null || usingCachedPaging) {
            launchSync(stateFlow.value.query, source)
            return
        }
        val qGen = queryGeneration
        val sGen = ++syncGeneration
        syncJob?.cancel()
        if (source != SyncTriggerSource.NETWORK_RECOVERY) {
            networkRetryJob?.cancel()
            networkRetryJob = null
        }
        recentBadgeDecayJob?.cancel()
        syncJob = viewModelScope.launch {
            stateFlow.update { current ->
                current.copy(
                    error = null,
                    loadMoreError = null,
                    syncStatus = MailSyncStatus.Syncing(source, lastKnownSyncedAtMillis),
                )
            }
            try {
                val window: MailWindow
                val nextStatus: MailSyncStatus
                activeSyncUpdates++
                try {
                    mailRepository.retryFailed()
                    if (qGen != queryGeneration || sGen != syncGeneration) return@launch
                    window = flow.first()
                    if (qGen != queryGeneration || sGen != syncGeneration) return@launch
                    nextStatus = if (window.failedSources.isNotEmpty()) {
                        MailSyncStatus.PartialFailure(window.failedSources.size, lastKnownSyncedAtMillis)
                    } else {
                        val now = clockMillis()
                        lastKnownSyncedAtMillis = now
                        MailSyncStatus.Synced(syncedAtMillis = now, recent = true)
                    }
                    stateFlow.update { current ->
                        val nextTopPrepend = computeTopPrepend(current, window.items, source)
                        val nextSelected = pruneSelectedIdsForBrowse(current, window.items)
                        current.copy(
                            items = window.items,
                            partialSources = window.failedSources,
                            orderingComplete = window.orderingComplete,
                            endReached = window.endReached,
                            error = null,
                            offline = false,
                            syncStatus = nextStatus,
                            topPrepend = nextTopPrepend,
                            selectedIds = nextSelected,
                        ).withSelectionSummary()
                    }
                } finally {
                    activeSyncUpdates--
                }
                if (nextStatus is MailSyncStatus.Synced) {
                    scheduleRecentBadgeDecay(nextStatus.syncedAtMillis)
                }
                if (previewsWanted) {
                    viewModelScope.launch { updatePreviews(window.items) }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (qGen != queryGeneration || sGen != syncGeneration) return@launch
                val uiError = failure.toUiError()
                val isOffline = uiError.failure == AppFailure.Network
                stateFlow.update { current ->
                    current.copy(
                        offline = isOffline,
                        error = if (isOffline && current.items.isNotEmpty()) null else uiError,
                        syncStatus = failureToSyncStatus(uiError, lastKnownSyncedAtMillis),
                    )
                }
            }
        }
    }

    private fun scheduleRecentBadgeDecay(syncedAtMillis: Long) {
        recentBadgeDecayJob?.cancel()
        recentBadgeDecayJob = viewModelScope.launch {
            delay(recentSyncDurationMillis)
            stateFlow.update { current ->
                val status = current.syncStatus
                if (status is MailSyncStatus.Synced && status.recent && status.syncedAtMillis == syncedAtMillis) {
                    current.copy(syncStatus = status.copy(recent = false))
                } else {
                    current
                }
            }
        }
    }

    private fun executeQuickSearch(
        keywords: String,
        requestedScope: SearchScope,
        requestedFallbackReason: QuickSearchFallbackReason?,
        append: Boolean,
        allowAutoFallback: Boolean,
        nextPage: Int = 1,
    ) {
        val repo = searchRepository ?: return
        val token = ++quickSearchGeneration
        quickSearchJob?.cancel()

        val query = buildQuickSearchQuery(keywords, stateFlow.value.query, page = nextPage)
        if (!append) {
            quickSearchLastQuery = null
            stateFlow.update { current ->
                val preserveResults = current.quickSearch.submittedKeywords == keywords &&
                    current.quickSearch.scope == requestedScope
                current.copy(
                    quickSearch = current.quickSearch.copy(
                        submittedKeywords = keywords,
                        active = true,
                        scope = requestedScope,
                        fallbackReason = if (requestedScope == SearchScope.LOCAL_CACHE) requestedFallbackReason else null,
                        results = if (preserveResults) current.quickSearch.results else emptyList(),
                        estimatedTotal = if (preserveResults) current.quickSearch.estimatedTotal else 0L,
                        loading = true,
                        loadingMore = false,
                        endReached = true,
                        error = null,
                    ),
                    selectedIds = emptySet(),
                    hasUnreadOrUnknownSelected = false,
                    hasReadSelected = false,
                )
            }
        } else {
            stateFlow.update { current ->
                current.copy(
                    quickSearch = current.quickSearch.copy(
                        loadingMore = true,
                        error = null,
                    ),
                )
            }
        }

        quickSearchJob = viewModelScope.launch {
            try {
                val result = repo.search(query, requestedScope)
                if (quickSearchGeneration != token) return@launch
                quickSearchLastQuery = query
                stateFlow.update { current ->
                    if (quickSearchGeneration != token) return@update current
                    val merged = if (append && current.quickSearch.scope == result.scope) {
                        val seen = current.quickSearch.results.mapTo(HashSet()) { it.key.id }
                        current.quickSearch.results + result.page.items.filter { seen.add(it.key.id) }
                    } else {
                        result.page.items
                    }
                    current.copy(
                        quickSearch = current.quickSearch.copy(
                            submittedKeywords = keywords,
                            active = true,
                            scope = result.scope,
                            fallbackReason = if (result.scope == SearchScope.LOCAL_CACHE) requestedFallbackReason else null,
                            results = merged,
                            estimatedTotal = result.page.estimatedTotal,
                            loading = false,
                            loadingMore = false,
                            endReached = result.page.items.size < query.limit,
                            error = null,
                        ),
                    )
                }
                if (previewsWanted && result.page.items.isNotEmpty()) {
                    viewModelScope.launch { updatePreviews(result.page.items) }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (quickSearchGeneration != token) return@launch
                val appFailure = (failure as? AppFailureException)?.failure
                if (requestedScope == SearchScope.ONLINE && appFailure == AppFailure.CapabilityDenied) {
                    sharedOnlineDenied.value = true
                    if (!append && allowAutoFallback) {
                        runQuickSearchLocalFallback(
                            repo = repo,
                            keywords = keywords,
                            reason = QuickSearchFallbackReason.ONLINE_DENIED,
                            token = token,
                        )
                    } else {
                        stateFlow.update { current ->
                            if (quickSearchGeneration != token) return@update current
                            current.copy(
                                quickSearch = current.quickSearch.copy(
                                    loading = false,
                                    loadingMore = false,
                                    onlineDenied = true,
                                    error = UiError(R.string.search_online_denied, AppFailure.CapabilityDenied),
                                ),
                            )
                        }
                    }
                } else if (requestedScope == SearchScope.ONLINE && appFailure == AppFailure.Network && !append && allowAutoFallback) {
                    runQuickSearchLocalFallback(
                        repo = repo,
                        keywords = keywords,
                        reason = QuickSearchFallbackReason.OFFLINE,
                        token = token,
                    )
                } else {
                    stateFlow.update { current ->
                        if (quickSearchGeneration != token) return@update current
                        current.copy(
                            quickSearch = current.quickSearch.copy(
                                loading = false,
                                loadingMore = false,
                                error = failure.toUiError(),
                            ),
                        )
                    }
                }
            }
        }
    }

    private suspend fun runQuickSearchLocalFallback(
        repo: SearchRepository,
        keywords: String,
        reason: QuickSearchFallbackReason,
        token: Long,
    ) {
        val localQuery = buildQuickSearchQuery(keywords, stateFlow.value.query, page = 1)
        try {
            val localResult = repo.search(localQuery, SearchScope.LOCAL_CACHE)
            if (quickSearchGeneration != token) return
            quickSearchLastQuery = localQuery
            stateFlow.update { current ->
                if (quickSearchGeneration != token) return@update current
                current.copy(
                    quickSearch = current.quickSearch.copy(
                        submittedKeywords = keywords,
                        active = true,
                        scope = SearchScope.LOCAL_CACHE,
                        fallbackReason = reason,
                        results = localResult.page.items,
                        estimatedTotal = localResult.page.estimatedTotal,
                        loading = false,
                        loadingMore = false,
                        endReached = localResult.page.items.size < localQuery.limit,
                        error = null,
                        onlineDenied = current.quickSearch.onlineDenied || reason == QuickSearchFallbackReason.ONLINE_DENIED,
                    ),
                    selectedIds = emptySet(),
                    hasUnreadOrUnknownSelected = false,
                    hasReadSelected = false,
                )
            }
            if (previewsWanted && localResult.page.items.isNotEmpty()) {
                viewModelScope.launch { updatePreviews(localResult.page.items) }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (localFailure: Exception) {
            if (quickSearchGeneration != token) return
            stateFlow.update { current ->
                if (quickSearchGeneration != token) return@update current
                current.copy(
                    quickSearch = current.quickSearch.copy(
                        submittedKeywords = keywords,
                        active = true,
                        scope = SearchScope.LOCAL_CACHE,
                        fallbackReason = reason,
                        results = emptyList(),
                        estimatedTotal = 0L,
                        loading = false,
                        loadingMore = false,
                        endReached = true,
                        error = localFailure.toUiError(),
                        onlineDenied = current.quickSearch.onlineDenied || reason == QuickSearchFallbackReason.ONLINE_DENIED,
                    ),
                )
            }
        }
    }

    private fun buildQuickSearchQuery(
        keywords: String,
        listQuery: ListQuery,
        page: Int,
    ): SearchQuery {
        val normalizedMailbox = listQuery.mailbox
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { raw -> runCatching { normalizeSenderAddress(raw) }.getOrNull() ?: raw }
        return SearchQuery(
            keywords = keywords,
            sources = listQuery.sourceIds,
            mailboxes = setOfNotNull(normalizedMailbox),
            sort = SearchSort.DATE_DESC,
            page = page,
            limit = SEARCH_PAGE_SIZE,
        )
    }

    private suspend fun restoreDisplayed() {
        val shown = displayedQuery ?: return
        if (mailRepository.list(shown) !== displayedFlow) {
            runCatchingSuspend {
                val flow = mailRepository.list(shown)
                mailRepository.refresh()
                displayedFlow = flow
            }
        }
    }

    private fun computeTopPrepend(
        current: MailListUiState,
        updatedItems: List<MailSummary>,
        triggerSource: SyncTriggerSource,
    ): MailListTopPrepend? {
        if (!current.initialized || current.items.isEmpty()) return current.topPrepend
        val prependedIds = detectPrependedMailIds(current.items, updatedItems)
        if (prependedIds.isEmpty()) return current.topPrepend
        val previousFirstId = current.items.firstOrNull()?.key?.id
        val previousFirstNewIndex = previousFirstId?.let { id ->
            updatedItems.indexOfFirst { it.key.id == id }.takeIf { it >= 0 }
        }
        return MailListTopPrepend(
            revision = ++topPrependRevision,
            prependedIds = prependedIds,
            previousFirstItemId = previousFirstId,
            previousFirstItemNewIndex = previousFirstNewIndex,
            triggerSource = triggerSource,
        )
    }

    private suspend fun onOnlineWindow(window: MailWindow) {
        if (activeSyncUpdates > 0) return
        stateFlow.update { current ->
            val nextStatus = if (window.failedSources.isNotEmpty() && current.syncStatus !is MailSyncStatus.Syncing) {
                MailSyncStatus.PartialFailure(window.failedSources.size, lastKnownSyncedAtMillis)
            } else {
                current.syncStatus
            }
            if (current.items == window.items &&
                current.partialSources == window.failedSources &&
                current.orderingComplete == window.orderingComplete &&
                current.endReached == window.endReached &&
                current.syncStatus == nextStatus
            ) {
                return@update current
            }
            val nextTopPrepend = computeTopPrepend(current, window.items, SyncTriggerSource.AUTO)
            val nextSelected = pruneSelectedIdsForBrowse(current, window.items)
            current.copy(
                items = window.items,
                partialSources = window.failedSources,
                orderingComplete = window.orderingComplete,
                endReached = window.endReached,
                syncStatus = nextStatus,
                topPrepend = nextTopPrepend,
                selectedIds = nextSelected,
            ).withSelectionSummary()
        }
        if (previewsWanted) updatePreviews(window.items)
    }

    private suspend fun updatePreviews(items: List<MailSummary>) {
        val missing = items.map { it.key.id }.filter { it !in stateFlow.value.previews }
        if (missing.isEmpty()) return
        val loaded = runCatchingSuspend { loadPreviews(missing) }.orEmpty()
        if (loaded.isNotEmpty()) stateFlow.update { it.copy(previews = it.previews + loaded) }
    }

    private suspend fun applyRemotePullResult(
        query: ListQuery,
        flow: Flow<MailWindow>,
        previousStatus: MailSyncStatus,
        result: RemotePullResult,
        expectedQueryGen: Long,
        expectedSyncGen: Long,
    ) {
        var refreshedWindow: MailWindow? = null
        var needsCollectorAttach = false

        activeSyncUpdates++
        try {
            if (result.localRefreshSucceeded) {
                val candidate = flow.first()
                if (expectedQueryGen != queryGeneration || expectedSyncGen != syncGeneration) return
                val hasPopulatedWindow = flow === displayedFlow ||
                    candidate.items.isNotEmpty() ||
                    candidate.endReached ||
                    candidate.failedSources.isNotEmpty() ||
                    candidate.orderingComplete
                if (hasPopulatedWindow) {
                    refreshedWindow = candidate
                    if (usingCachedPaging) {
                        loadMoreJob?.cancel()
                        loadMoreJob = null
                        usingCachedPaging = false
                        cachedOffset = 0
                    }
                    needsCollectorAttach = flow !== displayedFlow
                    if (needsCollectorAttach) {
                        collectJob?.cancel()
                        displayedFlow = flow
                    }
                    displayedQuery = query
                }
            }

            val effectivePartialSources = maxOf(
                result.localPartialSources,
                refreshedWindow?.failedSources?.size ?: 0,
            )

            val nextStatus: MailSyncStatus = when (result.status) {
                RemotePullStatus.COMPLETED,
                RemotePullStatus.COMPLETED_PARTIAL,
                RemotePullStatus.TIMED_OUT_REFRESHED,
                -> if (result.localRefreshSucceeded) {
                    if (effectivePartialSources > 0) {
                        MailSyncStatus.PartialFailure(effectivePartialSources, lastKnownSyncedAtMillis)
                    } else {
                        val now = clockMillis()
                        lastKnownSyncedAtMillis = now
                        MailSyncStatus.Synced(syncedAtMillis = now, recent = true)
                    }
                } else {
                    val uiError = remotePullError(RemotePullStatus.FAILED, result.failure)
                    failureToSyncStatus(uiError, lastKnownSyncedAtMillis)
                }

                RemotePullStatus.NO_ELIGIBLE_SOURCES -> if (result.localRefreshSucceeded) {
                    if (effectivePartialSources > 0) {
                        MailSyncStatus.PartialFailure(effectivePartialSources, lastKnownSyncedAtMillis)
                    } else {
                        val now = clockMillis()
                        lastKnownSyncedAtMillis = now
                        MailSyncStatus.Synced(syncedAtMillis = now, recent = true)
                    }
                } else {
                    restoreStatusAfterNonFatalPull(
                        previous = previousStatus,
                        fallbackError = UiError(R.string.sync_pull_no_eligible, result.failure),
                    )
                }

                RemotePullStatus.PERMISSION_DENIED -> restoreStatusAfterNonFatalPull(
                    previous = previousStatus,
                    fallbackError = remotePullError(RemotePullStatus.PERMISSION_DENIED, AppFailure.CapabilityDenied),
                )

                RemotePullStatus.RATE_LIMITED -> restoreStatusAfterNonFatalPull(
                    previous = previousStatus,
                    fallbackError = remotePullError(
                        RemotePullStatus.RATE_LIMITED,
                        result.failure ?: AppFailure.RateLimited(null),
                    ),
                )

                RemotePullStatus.AUTH_REQUIRED -> MailSyncStatus.AuthRequired(lastKnownSyncedAtMillis)

                RemotePullStatus.OFFLINE -> MailSyncStatus.Offline(lastKnownSyncedAtMillis)

                RemotePullStatus.FAILED -> {
                    val uiError = remotePullError(RemotePullStatus.FAILED, result.failure)
                    failureToSyncStatus(uiError, lastKnownSyncedAtMillis)
                }
            }

            val isOffline = nextStatus is MailSyncStatus.Offline
            val statusUiError = (nextStatus as? MailSyncStatus.Error)?.error

            stateFlow.update { current ->
                val window = refreshedWindow
                if (window != null) {
                    val nextTopPrepend = computeTopPrepend(current, window.items, SyncTriggerSource.MANUAL)
                    val nextSelected = pruneSelectedIdsForBrowse(current, window.items)
                    current.copy(
                        items = window.items,
                        partialSources = window.failedSources,
                        orderingComplete = window.orderingComplete,
                        endReached = window.endReached,
                        loading = false,
                        loadingMore = false,
                        initialized = true,
                        error = null,
                        loadMoreError = null,
                        offline = isOffline,
                        syncStatus = nextStatus,
                        topPrepend = nextTopPrepend,
                        selectedIds = nextSelected,
                    ).withSelectionSummary()
                } else {
                    current.copy(
                        loading = false,
                        initialized = true,
                        offline = isOffline,
                        error = if (isOffline && current.items.isNotEmpty()) null else statusUiError,
                        syncStatus = nextStatus,
                    )
                }
            }

            if (nextStatus is MailSyncStatus.Synced && nextStatus.recent) {
                scheduleRecentBadgeDecay(nextStatus.syncedAtMillis)
            }
        } finally {
            activeSyncUpdates--
        }

        if (needsCollectorAttach) {
            collectJob = viewModelScope.launch {
                flow.distinctUntilChanged().collect { nextWindow ->
                    if (expectedQueryGen == queryGeneration && displayedFlow === flow) {
                        onOnlineWindow(nextWindow)
                    }
                }
            }
        }

        val updatedItems = refreshedWindow?.items
        if (previewsWanted && !updatedItems.isNullOrEmpty()) {
            viewModelScope.launch { updatePreviews(updatedItems) }
        }

        if (result.localRefreshSucceeded &&
            result.status in setOf(
                RemotePullStatus.COMPLETED,
                RemotePullStatus.COMPLETED_PARTIAL,
                RemotePullStatus.TIMED_OUT_REFRESHED,
            )
        ) {
            currentStamp()?.let { stamp ->
                runCatchingSuspend { prefetchScheduler.trigger(stamp, TriggerReason.MANUAL_REFRESH) }
            }
        }

        val event: MailListEvent = when (result.status) {
            RemotePullStatus.COMPLETED -> MailListEvent.RemotePullCompleted(
                syncedSourcesCount = result.completedCount,
                localRefreshSucceeded = result.localRefreshSucceeded,
            )
            RemotePullStatus.COMPLETED_PARTIAL -> MailListEvent.RemotePullPartial(
                completedCount = result.completedCount,
                failedCount = result.failedTriggerCount,
            )
            RemotePullStatus.TIMED_OUT_REFRESHED -> MailListEvent.RemotePullTimedOutRefreshed(
                localRefreshSucceeded = result.localRefreshSucceeded,
            )
            RemotePullStatus.NO_ELIGIBLE_SOURCES -> MailListEvent.RemotePullNoEligibleSources(
                localRefreshSucceeded = result.localRefreshSucceeded,
            )
            RemotePullStatus.PERMISSION_DENIED -> MailListEvent.RemotePullPermissionDenied
            RemotePullStatus.RATE_LIMITED -> MailListEvent.RemotePullRateLimited
            RemotePullStatus.AUTH_REQUIRED -> MailListEvent.Failed(
                UiError(R.string.error_authentication, AppFailure.Authentication),
            )
            RemotePullStatus.OFFLINE -> MailListEvent.Failed(
                UiError(R.string.sync_pull_error_offline, AppFailure.Network),
            )
            RemotePullStatus.FAILED -> MailListEvent.Failed(
                remotePullError(RemotePullStatus.FAILED, result.failure),
            )
        }
        eventChannel.send(event)
    }

    private fun restoreStatusAfterNonFatalPull(
        previous: MailSyncStatus,
        fallbackError: UiError,
    ): MailSyncStatus = when (previous) {
        is MailSyncStatus.Syncing -> {
            val ts = previous.lastSyncedAtMillis ?: lastKnownSyncedAtMillis
            if (ts != null) {
                MailSyncStatus.Synced(syncedAtMillis = ts, recent = false)
            } else {
                MailSyncStatus.Error(fallbackError, lastSyncedAtMillis = null)
            }
        }
        is MailSyncStatus.Synced -> previous.copy(recent = false)
        else -> previous
    }

    private fun remotePullError(status: RemotePullStatus, failure: AppFailure?): UiError = UiError(
        messageRes = remotePullFailureMessage(status, failure),
        failure = failure,
    )

    private fun failureToSyncStatus(uiError: UiError, lastSyncedAtMillis: Long?): MailSyncStatus =
        when (uiError.failure) {
            AppFailure.Network -> MailSyncStatus.Offline(lastSyncedAtMillis)
            AppFailure.Authentication -> MailSyncStatus.AuthRequired(lastSyncedAtMillis)
            else -> MailSyncStatus.Error(uiError, lastSyncedAtMillis)
        }

    private suspend inline fun <T> runCatchingSuspend(block: () -> T): T? =
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }

    private companion object {
        const val CACHE_PAGE_SIZE = MergedSourcePager.DEFAULT_PAGE_SIZE
        const val SEARCH_PAGE_SIZE = 50
        const val DEFAULT_RECENT_SYNC_DURATION_MILLIS = 2_500L
        const val DEFAULT_NETWORK_RETRY_DEBOUNCE_MILLIS = 800L
    }
}
