package moe.flinty.oamail.ui.mail

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.core.SessionStamp
import moe.flinty.oamail.mail.ListQuery
import moe.flinty.oamail.mail.MailRepository
import moe.flinty.oamail.mail.MailSummary
import moe.flinty.oamail.mail.MailWindow
import moe.flinty.oamail.prefetch.PrefetchScheduler
import moe.flinty.oamail.prefetch.TriggerReason
import moe.flinty.oamail.state.ReadFacts
import moe.flinty.oamail.state.ReadStateStore
import moe.flinty.oamail.state.UndoReadToken
import moe.flinty.oamail.ui.UiError
import moe.flinty.oamail.ui.toUiError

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
    /** Online refresh failed for network reasons; the list shows body-cached mail only. */
    val offline: Boolean = false,
    val query: ListQuery = ListQuery(),
)

sealed interface MailListEvent {
    data class MarkedRead(val token: UndoReadToken) : MailListEvent
    data object UndoExpired : MailListEvent
    data object UndoApplied : MailListEvent
    data class Failed(val error: UiError) : MailListEvent
}

/**
 * Lives in the identity session scope so switching tabs or opening a detail keeps the window.
 * The visible window only changes after a refresh succeeds, so failures never blank the list.
 */
class MailListViewModel(
    private val mailRepository: MailRepository,
    private val readStateStore: ReadStateStore,
    private val prefetchScheduler: PrefetchScheduler,
    private val currentStamp: () -> SessionStamp?,
    private val loadPreviews: suspend (List<String>) -> Map<String, String>,
) : ViewModel() {
    private val stateFlow = MutableStateFlow(MailListUiState(loading = true))
    val state: StateFlow<MailListUiState> = stateFlow.asStateFlow()

    private val eventChannel = Channel<MailListEvent>(Channel.BUFFERED)
    val events: Flow<MailListEvent> = eventChannel.receiveAsFlow()

    private val operationMutex = Mutex()
    private var collectJob: Job? = null
    private var displayedQuery: ListQuery? = null
    private var displayedFlow: Flow<MailWindow>? = null
    private var previewsWanted = false

    init {
        viewModelScope.launch { reload(stateFlow.value.query, manual = false) }
    }

    /** Pull-to-refresh / retry: refresh the current list first, then ask for a deduplicated prefetch. */
    fun refresh() {
        viewModelScope.launch { reload(stateFlow.value.query, manual = true) }
    }

    fun setQuery(query: ListQuery) {
        if (query == stateFlow.value.query && displayedQuery != null) return
        stateFlow.update { it.copy(query = query, items = emptyList(), previews = emptyMap(), initialized = false) }
        displayedQuery = null
        displayedFlow = null
        collectJob?.cancel()
        viewModelScope.launch { reload(query, manual = false) }
    }

    fun loadNext() {
        val current = stateFlow.value
        if (current.loading || current.loadingMore || current.endReached || displayedQuery == null) return
        viewModelScope.launch {
            operationMutex.withLock {
                stateFlow.update { it.copy(loadingMore = true) }
                try {
                    mailRepository.loadNext()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    stateFlow.update { it.copy(error = failure.toUiError()) }
                } finally {
                    stateFlow.update { it.copy(loadingMore = false) }
                }
            }
        }
    }

    fun retryFailedSources() {
        viewModelScope.launch {
            operationMutex.withLock {
                try {
                    mailRepository.retryFailed()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    stateFlow.update { it.copy(error = failure.toUiError()) }
                }
            }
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

    fun setPreviewsWanted(wanted: Boolean) {
        if (previewsWanted == wanted) return
        previewsWanted = wanted
        if (wanted) viewModelScope.launch { updatePreviews(stateFlow.value.items) }
    }

    fun dismissError() {
        stateFlow.update { it.copy(error = null) }
    }

    fun observeReadStatus(key: MailKey, mail: MailSummary) =
        readStateStore.observe(key, ReadFacts(mail.sentAt, mail.archivedAt))

    private suspend fun reload(userQuery: ListQuery, manual: Boolean) = operationMutex.withLock {
        stateFlow.update { it.copy(loading = true, error = null) }
        try {
            val online = tryRefresh(userQuery)
            if (online != null) {
                stateFlow.update { it.copy(offline = false, error = null) }
                if (manual) currentStamp()?.let { stamp -> runCatching { prefetchScheduler.trigger(stamp, TriggerReason.MANUAL_REFRESH) } }
                return@withLock
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: AppFailureException) {
            val showingOnlineWindow = displayedQuery?.cachedOnly == false && stateFlow.value.items.isNotEmpty()
            if (failure.failure == AppFailure.Network && !userQuery.cachedOnly && !showingOnlineWindow) {
                // Keep reading what is on this device; say so once instead of per row.
                val cachedQuery = userQuery.copy(cachedOnly = true)
                val shown = runCatching { tryRefresh(cachedQuery) }.getOrNull()
                stateFlow.update {
                    it.copy(offline = true, error = if (shown == null) failure.toUiError() else null)
                }
            } else {
                restoreDisplayed()
                stateFlow.update { it.copy(error = failure.toUiError()) }
            }
        } catch (failure: Exception) {
            restoreDisplayed()
            stateFlow.update { it.copy(error = failure.toUiError()) }
        } finally {
            stateFlow.update { it.copy(loading = false, initialized = true) }
        }
    }

    /**
     * Activates [query] in the repository and refreshes it; only on success does the screen switch
     * to that window. Returns the query on success, rethrows on failure.
     */
    private suspend fun tryRefresh(query: ListQuery): ListQuery? {
        val flow = mailRepository.list(query)
        mailRepository.refresh()
        if (flow !== displayedFlow) {
            collectJob?.cancel()
            displayedQuery = query
            displayedFlow = flow
            collectJob = viewModelScope.launch { flow.collect(::onWindow) }
        }
        return query
    }

    /**
     * After a failed attempt with another query the repository's single active session no longer
     * matches the shown window; re-activate it so paging keeps feeding what is on screen.
     */
    private suspend fun restoreDisplayed() {
        val shown = displayedQuery ?: return
        if (mailRepository.list(shown) !== displayedFlow) {
            runCatching { tryRefresh(shown) }
        }
    }

    private suspend fun onWindow(window: MailWindow) {
        stateFlow.update {
            it.copy(
                items = window.items,
                partialSources = window.failedSources,
                orderingComplete = window.orderingComplete,
                endReached = window.endReached,
            )
        }
        if (previewsWanted) updatePreviews(window.items)
    }

    private suspend fun updatePreviews(items: List<MailSummary>) {
        val missing = items.map { it.key.id }.filter { it !in stateFlow.value.previews }
        if (missing.isEmpty()) return
        val loaded = runCatching { loadPreviews(missing) }.getOrDefault(emptyMap())
        if (loaded.isNotEmpty()) stateFlow.update { it.copy(previews = it.previews + loaded) }
    }
}
