package moe.flinty.oamail.ui.mail

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import moe.flinty.oamail.R
import moe.flinty.oamail.core.ReadStatus
import moe.flinty.oamail.mail.ListQuery
import moe.flinty.oamail.mail.MailSummary
import moe.flinty.oamail.mail.SearchScope
import moe.flinty.oamail.state.BatchUndoReadToken
import moe.flinty.oamail.state.ReadingDensity
import moe.flinty.oamail.ui.AppDependencies
import moe.flinty.oamail.ui.AppNavigationState
import moe.flinty.oamail.ui.AppRoute
import moe.flinty.oamail.ui.GoogleBottomNavBarDefaults
import moe.flinty.oamail.ui.SessionController
import moe.flinty.oamail.ui.SessionScope
import moe.flinty.oamail.ui.UiError
import moe.flinty.oamail.ui.mailDeleteFailureMessage
import moe.flinty.oamail.ui.scopedViewModel
import moe.flinty.oamail.ui.settings.SettingCategory
import moe.flinty.oamail.ui.settings.iconColors
import moe.flinty.oamail.ui.settings.isDarkSettingsScheme

@Composable
fun MailListRoute(
    dependencies: AppDependencies,
    scope: SessionScope,
    navigation: AppNavigationState,
    controller: SessionController? = null,
) {
    val viewModel = scopedViewModel(scope, key = "mail-list") {
        MailListViewModel(
            mailRepository = dependencies.mailRepository,
            readStateStore = scope.services.readStateStore,
            prefetchScheduler = dependencies.prefetchScheduler,
            currentStamp = { dependencies.currentSession.value },
            loadPreviews = scope.services::previews,
            searchRepository = dependencies.searchRepository,
            networkEligibilityProvider = dependencies.networkEligibilityProvider,
            sessionFlow = dependencies.currentSession,
            sharedOnlineDenied = scope.onlineSearchDenied,
        )
    }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val settings by remember(scope) { scope.services.settingsRepository.observe() }
        .collectAsStateWithLifecycle(initialValue = null)
    val density = settings?.appearance?.density ?: ReadingDensity.COMPACT
    LaunchedEffect(density) { viewModel.setPreviewsWanted(density == ReadingDensity.COMFORTABLE) }
    LaunchedEffect(state.isSelectionMode) {
        scope.mailSelectionActive.value = state.isSelectionMode
    }
    DisposableEffect(scope) {
        onDispose { scope.mailSelectionActive.value = false }
    }
    var showFilters by rememberSaveable { mutableStateOf(false) }
    var showSyncStatus by rememberSaveable { mutableStateOf(false) }

    MailListScreen(
        state = state,
        density = density,
        readStatus = viewModel::observeReadStatus,
        events = viewModel.events,
        onUndo = viewModel::undo,
        onUndoBatch = viewModel::undoBatch,
        onOpen = { mail ->
            scope.summaries[mail.key.id] = mail
            navigation.push(AppRoute.MailDetail(mail.key))
        },
        onMarkRead = viewModel::markRead,
        onEnterSelection = viewModel::enterSelection,
        onToggleSelection = viewModel::toggleSelection,
        onToggleSelectAll = viewModel::toggleSelectAll,
        onClearSelection = viewModel::clearSelection,
        onBatchMarkRead = viewModel::batchMarkRead,
        onBatchDelete = viewModel::batchDeleteSelected,
        onRefresh = viewModel::refresh,
        onLoadNext = viewModel::loadNext,
        onDismissLoadMoreError = viewModel::dismissLoadMoreError,
        onOpenAdvancedSearch = {
            val trimmed = state.quickSearch.inputText.trim()
            if (trimmed.isNotEmpty() || state.query.hasActiveFilters()) {
                scope.stageSearchPrefill(
                    SearchForm(
                        keywords = trimmed,
                        sources = state.query.sourceIds,
                        mailbox = state.query.mailbox.orEmpty(),
                    ),
                )
            } else {
                scope.consumeSearchPrefill()
            }
            navigation.push(AppRoute.MailSearch)
        },
        onOpenFilters = { showFilters = true },
        onClearFilters = { viewModel.setQuery(ListQuery()) },
        onOpenSyncStatus = { showSyncStatus = true },
        onOpenConnectionSettings = { navigation.push(AppRoute.ConnectionEditor) },
        onQuickSearchInputChange = viewModel::updateQuickSearchInput,
        onQuickSearchSubmit = viewModel::submitQuickSearch,
        onQuickSearchClear = viewModel::exitQuickSearch,
        onQuickSearchSwitchScope = viewModel::switchQuickSearchScope,
        onQuickSearchRetry = viewModel::retryQuickSearch,
        onQuickSearchRefresh = viewModel::refreshQuickSearch,
        onQuickSearchLoadMore = viewModel::loadMoreQuickSearch,
        isTopRoute = !navigation.canGoBack,
        isDemoMode = scope.isDemo,
        onExitDemo = controller?.let { { it.exitDemoMode() } },
    )
    if (showFilters) {
        MailFilterSheet(
            current = state.query,
            loadSources = scope.services::sources,
            suggestMailboxes = { text -> dependencies.searchRepository.facets("mailboxes", text) },
            onApply = { query ->
                showFilters = false
                viewModel.setQuery(query)
            },
            onDismiss = { showFilters = false },
        )
    }
    if (showSyncStatus) {
        MailSyncStatusSheet(
            status = state.syncStatus,
            onSyncNow = viewModel::refresh,
            onRetryFailedSources = viewModel::retryFailedSources,
            onOpenConnectionSettings = { navigation.push(AppRoute.ConnectionEditor) },
            onDismiss = { showSyncStatus = false },
            onPullNewEmails = viewModel::pullNewEmails,
            isDemoMode = scope.isDemo,
            onExitDemo = controller?.let { { it.exitDemoMode() } },
        )
    }
}

/** Floating bottom pill bar height (64dp pill + 8dp top spacing) reserved by root screens. */
private val FloatingNavBarHeight: Dp = 72.dp
private val FloatingNavBarMinBottomLift: Dp = 12.dp
private val MailListBottomBreathingRoom: Dp = 12.dp
private val MailArrivalStartOffsetY: Dp = (-12).dp
private const val MailArrivalInitialScale: Float = 0.96f
private const val MAIL_LIST_LOADING_MORE_KEY: String = "loading-more"
private const val MAIL_LIST_LOAD_MORE_ERROR_KEY: String = "load-more-error"
private const val MAX_ANIMATED_NEW_MAILS: Int = 20

private data class ArrivalAnimationBatch(
    val revision: Long,
    val ids: Set<String>,
) {
    fun without(id: String): ArrivalAnimationBatch? {
        if (id !in ids) return this
        val remaining = ids - id
        return if (remaining.isEmpty()) null else copy(ids = remaining)
    }
}

/**
 * Pure eligibility check for smoothly revealing newly prepended mail rows at the top of the list.
 *
 * Evaluated after `LazyColumn` has laid out the updated `items` so key-based scroll anchoring has
 * already moved `firstVisibleItemIndex` to [previousFirstItemNewIndex] when the old top item
 * remains in the window.
 */
internal fun shouldRevealTopPrepend(
    firstVisibleItemIndex: Int,
    firstVisibleItemScrollOffset: Int,
    headerHeightOffsetPx: Float,
    isScrollInProgress: Boolean,
    isAutoRevealing: Boolean,
    previousFirstItemNewIndex: Int?,
    wasAtTopBeforeUpdate: Boolean,
    canScrollForward: Boolean = true,
): Boolean {
    if (headerHeightOffsetPx < -0.5f) return false
    if (isScrollInProgress && !isAutoRevealing) return false
    if (isAutoRevealing) return true
    return if (previousFirstItemNewIndex != null && previousFirstItemNewIndex > 0) {
        (firstVisibleItemIndex == previousFirstItemNewIndex && firstVisibleItemScrollOffset == 0) ||
            (!canScrollForward && wasAtTopBeforeUpdate && firstVisibleItemIndex in 0 until previousFirstItemNewIndex)
    } else {
        wasAtTopBeforeUpdate && firstVisibleItemIndex == 0 && firstVisibleItemScrollOffset == 0
    }
}

/**
 * Returns `true` once `LazyColumn`'s measured `visibleItemsInfo` matches [items] (guaranteeing
 * key-based scroll anchoring has completed before prepend reveal eligibility is evaluated).
 */
internal fun isLazyListLayoutSynced(
    visibleItems: List<Pair<Int, Any>>,
    items: List<MailSummary>,
): Boolean {
    if (items.isEmpty()) return true
    if (visibleItems.isEmpty()) return false
    var checkedMailItem = false
    for ((index, key) in visibleItems) {
        if (key == MAIL_LIST_LOADING_MORE_KEY || key == MAIL_LIST_LOAD_MORE_ERROR_KEY) continue
        checkedMailItem = true
        if (items.getOrNull(index)?.key?.id != key) return false
    }
    return checkedMailItem
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun MailListScreen(
    state: MailListUiState,
    density: ReadingDensity,
    readStatus: (moe.flinty.oamail.core.MailKey, MailSummary) -> Flow<ReadStatus>,
    events: Flow<MailListEvent>,
    onUndo: (moe.flinty.oamail.state.UndoReadToken) -> Unit,
    onOpen: (MailSummary) -> Unit,
    onMarkRead: (MailSummary) -> Unit,
    onRefresh: () -> Unit,
    onLoadNext: () -> Unit,
    onOpenAdvancedSearch: () -> Unit,
    onOpenFilters: () -> Unit,
    onUndoBatch: (BatchUndoReadToken) -> Unit = {},
    onEnterSelection: (String) -> Unit = {},
    onToggleSelection: (String) -> Unit = {},
    onToggleSelectAll: () -> Unit = {},
    onClearSelection: () -> Unit = {},
    onBatchMarkRead: (Boolean) -> Unit = {},
    onBatchDelete: () -> Unit = {},
    onClearFilters: () -> Unit = {},
    onDismissLoadMoreError: () -> Unit = {},
    onOpenSyncStatus: () -> Unit = {},
    onOpenConnectionSettings: () -> Unit = {},
    onQuickSearchInputChange: (String) -> Unit = {},
    onQuickSearchSubmit: () -> Unit = {},
    onQuickSearchClear: () -> Unit = {},
    onQuickSearchSwitchScope: (SearchScope) -> Unit = {},
    onQuickSearchRetry: () -> Unit = {},
    onQuickSearchRefresh: () -> Unit = {},
    onQuickSearchLoadMore: () -> Unit = {},
    isTopRoute: Boolean = true,
    isDemoMode: Boolean = false,
    onExitDemo: (() -> Unit)? = null,
    listState: LazyListState = rememberLazyListState(),
    quickSearchListState: LazyListState = rememberLazyListState(),
    headerScrollState: MailListHeaderScrollState = rememberMailListHeaderScrollState(),
) {
    val resources = LocalResources.current
    val motionScheme = MaterialTheme.motionScheme
    val focusManager = LocalFocusManager.current
    val haptic = LocalHapticFeedback.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val coroutineScope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    var searchFocused by remember { mutableStateOf(false) }
    val quickSearch = state.quickSearch
    val quickSearchActive = quickSearch.active
    val selectionActive = state.isSelectionMode
    var showDeleteConfirm by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(selectionActive) {
        if (selectionActive) {
            if (searchFocused) {
                keyboardController?.hide()
                focusManager.clearFocus(force = true)
                searchFocused = false
            }
        } else {
            showDeleteConfirm = false
        }
    }
    var lastHandledPrependRevision by rememberSaveable {
        mutableLongStateOf(state.topPrepend?.revision ?: 0L)
    }
    var animatingBatch by remember { mutableStateOf<ArrivalAnimationBatch?>(null) }
    var isAutoRevealing by remember { mutableStateOf(false) }
    var autoRevealJob by remember { mutableStateOf<Job?>(null) }
    var autoRevealToken by remember { mutableLongStateOf(0L) }
    var wasAtTopBeforeUpdate by remember {
        mutableStateOf(
            state.items.isNotEmpty() &&
                state.topPrepend == null &&
                listState.firstVisibleItemIndex == 0 &&
                listState.firstVisibleItemScrollOffset == 0 &&
                headerScrollState.heightOffsetPx >= -0.5f,
        )
    }
    val currentTopPrepend by rememberUpdatedState(state.topPrepend)
    val currentItems by rememberUpdatedState(state.items)
    val pendingPrepend = state.topPrepend?.takeIf { prepend ->
        val effectiveHandled = if (prepend.revision < lastHandledPrependRevision) 0L else lastHandledPrependRevision
        !quickSearchActive &&
            !selectionActive &&
            prepend.revision > effectiveHandled &&
            wasAtTopBeforeUpdate &&
            headerScrollState.heightOffsetPx >= -0.5f &&
            (!listState.isScrollInProgress || isAutoRevealing)
    }
    val pendingArrivalIds: Set<String> = remember(pendingPrepend?.revision) {
        pendingPrepend?.prependedIds?.take(MAX_ANIMATED_NEW_MAILS)?.toSet().orEmpty()
    }

    BackHandler(enabled = isTopRoute && (selectionActive || searchFocused || quickSearchActive)) {
        if (selectionActive) {
            if (!state.selectionBusy) {
                haptic.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
                showDeleteConfirm = false
                onClearSelection()
            }
        } else {
            haptic.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
            focusManager.clearFocus(force = true)
            keyboardController?.hide()
            searchFocused = false
            if (quickSearchActive) {
                onQuickSearchClear()
            }
        }
    }

    LaunchedEffect(events) {
        var snackbarJob: Job? = null
        events.collect { event ->
            snackbarJob?.cancel()
            snackbar.currentSnackbarData?.dismiss()
            snackbarJob = launch {
                when (event) {
                    is MailListEvent.MarkedRead -> {
                        val messageRes = if (event.token.targetStatus == ReadStatus.UNREAD) {
                            R.string.mail_marked_unread
                        } else {
                            R.string.mail_marked_read
                        }
                        val result = snackbar.showSnackbar(
                            message = resources.getString(messageRes),
                            actionLabel = resources.getString(R.string.action_undo),
                            duration = SnackbarDuration.Short,
                        )
                        if (result == SnackbarResult.ActionPerformed) onUndo(event.token)
                    }
                    is MailListEvent.BatchMarkedRead -> {
                        val messageRes = if (event.token.targetStatus == ReadStatus.UNREAD) {
                            R.string.mail_batch_marked_unread
                        } else {
                            R.string.mail_batch_marked_read
                        }
                        val result = snackbar.showSnackbar(
                            message = resources.getString(messageRes, event.token.count),
                            actionLabel = resources.getString(R.string.action_undo),
                            duration = SnackbarDuration.Short,
                        )
                        if (result == SnackbarResult.ActionPerformed) onUndoBatch(event.token)
                    }
                    MailListEvent.UndoExpired -> snackbar.showSnackbar(resources.getString(R.string.mail_undo_expired))
                    MailListEvent.BatchUndoExpired -> snackbar.showSnackbar(resources.getString(R.string.mail_batch_undo_expired))
                    is MailListEvent.BatchUndoPartial -> snackbar.showSnackbar(
                        resources.getString(R.string.mail_batch_undo_partial, event.restoredCount),
                    )
                    MailListEvent.UndoApplied -> Unit
                    is MailListEvent.BatchDeleted -> snackbar.showSnackbar(
                        resources.getString(R.string.mail_batch_deleted, event.deletedCount),
                    )
                    is MailListEvent.BatchDeletePartial -> {
                        val reasonText = resources.getString(mailDeleteFailureMessage(event.reason))
                        snackbar.showSnackbar(
                            message = resources.getString(
                                R.string.mail_batch_delete_partial,
                                event.deletedCount,
                                event.failedCount,
                                reasonText,
                            ),
                            duration = SnackbarDuration.Long,
                        )
                    }
                    is MailListEvent.BatchDeleteFailed -> {
                        val reasonText = resources.getString(mailDeleteFailureMessage(event.reason))
                        snackbar.showSnackbar(
                            message = resources.getString(R.string.mail_batch_delete_failed, reasonText),
                            duration = SnackbarDuration.Long,
                        )
                    }
                    is MailListEvent.RemotePullCompleted -> {
                        val text = when {
                            event.localRefreshSucceeded && event.syncedSourcesCount > 0 ->
                                resources.getString(R.string.sync_pull_completed, event.syncedSourcesCount)
                            event.localRefreshSucceeded ->
                                resources.getString(R.string.sync_pull_completed_refreshed)
                            else ->
                                resources.getString(R.string.sync_pull_completed_refresh_failed)
                        }
                        snackbar.showSnackbar(message = text, duration = SnackbarDuration.Short)
                    }
                    is MailListEvent.RemotePullPartial -> snackbar.showSnackbar(
                        message = resources.getString(
                            R.string.sync_pull_partial,
                            event.completedCount,
                            event.failedCount,
                        ),
                        duration = SnackbarDuration.Long,
                    )
                    is MailListEvent.RemotePullTimedOutRefreshed -> snackbar.showSnackbar(
                        message = resources.getString(
                            if (event.localRefreshSucceeded) {
                                R.string.sync_pull_timed_out_refreshed
                            } else {
                                R.string.sync_pull_timed_out_refresh_failed
                            },
                        ),
                        duration = SnackbarDuration.Long,
                    )
                    is MailListEvent.RemotePullNoEligibleSources -> snackbar.showSnackbar(
                        message = resources.getString(
                            if (event.localRefreshSucceeded) {
                                R.string.sync_pull_no_eligible_refreshed
                            } else {
                                R.string.sync_pull_no_eligible
                            },
                        ),
                        duration = SnackbarDuration.Short,
                    )
                    MailListEvent.RemotePullPermissionDenied -> snackbar.showSnackbar(
                        message = resources.getString(R.string.sync_pull_error_permission_denied),
                        duration = SnackbarDuration.Long,
                    )
                    MailListEvent.RemotePullRateLimited -> snackbar.showSnackbar(
                        message = resources.getString(R.string.sync_pull_error_rate_limited),
                        duration = SnackbarDuration.Long,
                    )
                    is MailListEvent.Failed -> snackbar.showSnackbar(resources.getString(event.error.messageRes))
                }
            }
        }
    }
    LaunchedEffect(listState, state.items.size, quickSearchActive) {
        if (quickSearchActive) return@LaunchedEffect
        snapshotFlow {
            val info = listState.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull()?.index ?: -1
            info.totalItemsCount > 0 && last >= info.totalItemsCount - 5
        }.distinctUntilChanged().filter { it }.collect { onLoadNext() }
    }
    LaunchedEffect(quickSearchListState, quickSearch.results.size, quickSearchActive) {
        if (!quickSearchActive) return@LaunchedEffect
        snapshotFlow {
            val info = quickSearchListState.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull()?.index ?: -1
            info.totalItemsCount > 0 && last >= info.totalItemsCount - 5
        }.distinctUntilChanged().filter { it }.collect { onQuickSearchLoadMore() }
    }

    val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val floatingBarBottomLift = maxOf(navBarBottom, FloatingNavBarMinBottomLift)
    val snackbarBottomOffset = FloatingNavBarHeight + floatingBarBottomLift
    val listBottomPadding = FloatingNavBarHeight + MailListBottomBreathingRoom + floatingBarBottomLift
    val pullToRefreshState = rememberPullToRefreshState()
    val refreshing = if (quickSearchActive) {
        quickSearch.loading && quickSearch.results.isNotEmpty()
    } else {
        state.loading && state.initialized
    }
    val headerSnapSpec = motionScheme.fastSpatialSpec<Float>()
    val canCollapseHeader by rememberUpdatedState {
        !selectionActive &&
            !searchFocused &&
            !quickSearchActive &&
            state.items.isNotEmpty() &&
            pullToRefreshState.distanceFraction <= 0f &&
            (listState.canScrollForward || listState.canScrollBackward || headerScrollState.heightOffsetPx < 0f)
    }
    val headerNestedScrollConnection = remember(headerScrollState, headerSnapSpec) {
        MailListHeaderNestedScrollConnection(
            state = headerScrollState,
            canCollapse = { canCollapseHeader() },
            snapSpec = headerSnapSpec,
        )
    }
    val headerDragState = rememberDraggableState { delta ->
        headerScrollState.consumeScrollDelta(
            deltaY = delta,
            canCollapse = canCollapseHeader(),
        )
    }
    LaunchedEffect(selectionActive, searchFocused, quickSearchActive, state.items.isEmpty()) {
        if (selectionActive || searchFocused || quickSearchActive || state.items.isEmpty()) {
            headerScrollState.resetExpanded()
        }
    }
    var lastQuery by remember { mutableStateOf(state.query) }
    LaunchedEffect(state.query) {
        if (state.query != lastQuery) {
            lastQuery = state.query
            autoRevealToken++
            autoRevealJob?.cancel()
            autoRevealJob = null
            isAutoRevealing = false
            animatingBatch = null
            headerScrollState.resetExpanded()
            if (quickSearchActive) {
                quickSearchListState.scrollToItem(0)
            } else {
                listState.scrollToItem(0)
            }
        }
    }
    LaunchedEffect(quickSearchActive) {
        if (quickSearchActive) {
            autoRevealToken++
            autoRevealJob?.cancel()
            autoRevealJob = null
            isAutoRevealing = false
            animatingBatch = null
        }
    }
    LaunchedEffect(listState, headerScrollState, quickSearchActive, state.items.isNotEmpty()) {
        if (quickSearchActive || state.items.isEmpty()) return@LaunchedEffect
        snapshotFlow {
            val pendingRevision = currentTopPrepend?.revision ?: 0L
            if (pendingRevision > lastHandledPrependRevision || isAutoRevealing) {
                null
            } else {
                listState.firstVisibleItemIndex == 0 &&
                    listState.firstVisibleItemScrollOffset == 0 &&
                    headerScrollState.heightOffsetPx >= -0.5f &&
                    !listState.isScrollInProgress
            }
        }.collect { atTop ->
            if (atTop != null) {
                wasAtTopBeforeUpdate = atTop
            }
        }
    }
    LaunchedEffect(state.topPrepend?.revision, quickSearchActive, selectionActive, state.items.isNotEmpty()) {
        val prepend = state.topPrepend
        if (prepend == null) {
            lastHandledPrependRevision = 0L
            return@LaunchedEffect
        }
        if (prepend.revision < lastHandledPrependRevision) {
            lastHandledPrependRevision = 0L
        }
        if (prepend.revision <= lastHandledPrependRevision) return@LaunchedEffect
        if (quickSearchActive || selectionActive || state.items.isEmpty()) return@LaunchedEffect

        // Wait until LazyColumn has measured and laid out the updated items so key-based
        // scroll anchoring has already updated firstVisibleItemIndex before checking eligibility.
        snapshotFlow {
            val items = currentItems
            val visible = listState.layoutInfo.visibleItemsInfo.map { it.index to it.key }
            isLazyListLayoutSynced(visible, items)
        }.first { it }

        val eligible = shouldRevealTopPrepend(
            firstVisibleItemIndex = listState.firstVisibleItemIndex,
            firstVisibleItemScrollOffset = listState.firstVisibleItemScrollOffset,
            headerHeightOffsetPx = headerScrollState.heightOffsetPx,
            isScrollInProgress = listState.isScrollInProgress,
            isAutoRevealing = isAutoRevealing,
            previousFirstItemNewIndex = prepend.previousFirstItemNewIndex,
            wasAtTopBeforeUpdate = wasAtTopBeforeUpdate,
            canScrollForward = listState.canScrollForward,
        )
        lastHandledPrependRevision = prepend.revision
        if (!eligible) return@LaunchedEffect

        val idsToAnimate = prepend.prependedIds.take(MAX_ANIMATED_NEW_MAILS).toSet()
        if (idsToAnimate.isNotEmpty()) {
            animatingBatch = ArrivalAnimationBatch(
                revision = prepend.revision,
                ids = idsToAnimate,
            )
        }
        if (listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0) {
            val token = ++autoRevealToken
            autoRevealJob?.cancel()
            isAutoRevealing = true
            autoRevealJob = coroutineScope.launch {
                try {
                    listState.animateScrollToItem(0)
                } finally {
                    if (autoRevealToken == token) {
                        isAutoRevealing = false
                        autoRevealJob = null
                    }
                }
            }
        }
    }
    LaunchedEffect(animatingBatch?.revision, quickSearchActive) {
        val batchRevision = animatingBatch?.revision ?: return@LaunchedEffect
        if (quickSearchActive) {
            animatingBatch = null
            return@LaunchedEffect
        }
        snapshotFlow {
            val batch = animatingBatch
            when {
                batch == null || batch.revision != batchRevision -> true
                !isAutoRevealing && listState.isScrollInProgress -> true
                !isAutoRevealing -> {
                    val visible = listState.layoutInfo.visibleItemsInfo
                    visible.isNotEmpty() && visible.none { it.key in batch.ids }
                }
                else -> false
            }
        }.first { it }
        if (animatingBatch?.revision == batchRevision) {
            animatingBatch = null
        }
    }
    var lastSubmittedKeywords by remember { mutableStateOf(quickSearch.submittedKeywords) }
    LaunchedEffect(quickSearch.submittedKeywords, quickSearchActive) {
        if (quickSearchActive && quickSearch.submittedKeywords != lastSubmittedKeywords) {
            lastSubmittedKeywords = quickSearch.submittedKeywords
            quickSearchListState.scrollToItem(0)
        } else if (!quickSearchActive) {
            lastSubmittedKeywords = ""
        }
    }

    Scaffold(
        containerColor = mailListCanvasColor(),
        contentWindowInsets = WindowInsets.systemBars.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top),
        snackbarHost = {
            SnackbarHost(
                hostState = snackbar,
                modifier = Modifier.padding(bottom = snackbarBottomOffset),
            )
        },
    ) { padding ->
        Box(
            Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            Column(
                Modifier
                    .fillMaxSize()
                    .nestedScroll(headerNestedScrollConnection),
            ) {
                if (isDemoMode) {
                    DemoModeBanner(onExitDemo = onExitDemo)
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clipToBounds()
                        .testTag("mail-list-header")
                        .draggable(
                            orientation = Orientation.Vertical,
                            state = headerDragState,
                            enabled = !selectionActive,
                            onDragStopped = { velocity ->
                                headerScrollState.settle(
                                    velocityYPxPerSec = velocity,
                                    canCollapse = canCollapseHeader(),
                                    snapSpec = headerSnapSpec,
                                )
                            },
                        )
                        .layout { measurable, constraints ->
                            val placeable = measurable.measure(constraints.copy(minHeight = 0))
                            headerScrollState.updateHeightLimit(placeable.height.toFloat())
                            val visibleHeight = headerScrollState.visibleHeightPx(placeable.height)
                            layout(placeable.width, visibleHeight) {
                                if (visibleHeight > 0) {
                                    placeable.placeRelative(0, visibleHeight - placeable.height)
                                }
                            }
                        },
                ) {
                    AnimatedContent(
                        targetState = selectionActive,
                        transitionSpec = {
                            fadeIn(motionScheme.fastEffectsSpec())
                                .togetherWith(fadeOut(motionScheme.fastEffectsSpec()))
                                .using(SizeTransform(clip = true))
                        },
                        label = "mail-list-header-mode",
                    ) { inSelection ->
                        if (inSelection) {
                            MailSelectionTopBar(
                                selectedCount = state.selectedIds.size,
                                allLoadedSelected = state.allLoadedSelected,
                                hasLoadedItems = state.activeListItems.isNotEmpty(),
                                busy = state.selectionBusy,
                                onClose = onClearSelection,
                                onToggleSelectAll = onToggleSelectAll,
                            )
                        } else {
                            MailListHeader(
                                query = state.query,
                                syncStatus = state.syncStatus,
                                quickSearch = quickSearch,
                                onSearchFocusChanged = { searchFocused = it },
                                onQuickSearchInputChange = onQuickSearchInputChange,
                                onQuickSearchSubmit = {
                                    keyboardController?.hide()
                                    focusManager.clearFocus(force = true)
                                    searchFocused = false
                                    onQuickSearchSubmit()
                                },
                                onQuickSearchClear = {
                                    keyboardController?.hide()
                                    focusManager.clearFocus(force = true)
                                    searchFocused = false
                                    onQuickSearchClear()
                                },
                                onOpenAdvancedSearch = {
                                    keyboardController?.hide()
                                    focusManager.clearFocus(force = true)
                                    searchFocused = false
                                    onOpenAdvancedSearch()
                                },
                                onOpenFilters = onOpenFilters,
                                onClearFilters = onClearFilters,
                                onOpenSyncStatus = onOpenSyncStatus,
                            )
                        }
                    }
                }
                PullToRefreshBox(
                    isRefreshing = !selectionActive && refreshing,
                    onRefresh = if (quickSearchActive) onQuickSearchRefresh else onRefresh,
                    state = pullToRefreshState,
                    enabled = !selectionActive,
                    indicator = {
                        PullToRefreshDefaults.LoadingIndicator(
                            state = pullToRefreshState,
                            isRefreshing = !selectionActive && refreshing,
                            modifier = Modifier.align(Alignment.TopCenter),
                        )
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                ) {
                    if (quickSearchActive) {
                        QuickSearchContent(
                            quickSearch = quickSearch,
                            hasActiveFilters = state.query.hasActiveFilters(),
                            isOffline = state.syncStatus is MailSyncStatus.Offline,
                            previews = state.previews,
                            density = density,
                            readStatus = readStatus,
                            listState = quickSearchListState,
                            bottomPadding = listBottomPadding,
                            selectionMode = selectionActive,
                            selectedIds = state.selectedIds,
                            onOpen = onOpen,
                            onToggleSelection = onToggleSelection,
                            onEnterSelection = { mailId ->
                                keyboardController?.hide()
                                focusManager.clearFocus(force = true)
                                searchFocused = false
                                onEnterSelection(mailId)
                            },
                            onSwitchScope = onQuickSearchSwitchScope,
                            onRetry = onQuickSearchRetry,
                        )
                    } else {
                        when {
                            !state.initialized && state.items.isEmpty() -> Box(
                                Modifier.fillMaxSize(),
                                contentAlignment = Alignment.Center,
                            ) {
                                CircularProgressIndicator()
                            }
                            state.items.isEmpty() -> EmptyList(
                                text = emptyListMessage(state),
                                bottomPadding = listBottomPadding,
                                primaryActionLabel = when {
                                    state.syncStatus is MailSyncStatus.AuthRequired ->
                                        stringResource(R.string.sync_action_open_connection_settings)
                                    state.syncStatus is MailSyncStatus.Offline ||
                                        state.syncStatus is MailSyncStatus.Error ||
                                        state.error != null -> stringResource(R.string.action_retry)
                                    else -> null
                                },
                                onPrimaryAction = when {
                                    state.syncStatus is MailSyncStatus.AuthRequired -> onOpenConnectionSettings
                                    else -> onRefresh
                                },
                                secondaryActionLabel = if (state.syncStatus is MailSyncStatus.AuthRequired) {
                                    stringResource(R.string.action_retry)
                                } else {
                                    null
                                },
                                onSecondaryAction = onRefresh,
                            )
                            else -> LazyColumn(
                                state = listState,
                                contentPadding = PaddingValues(top = 4.dp, bottom = listBottomPadding),
                                verticalArrangement = Arrangement.spacedBy(MailListItemGap),
                                modifier = Modifier
                                    .fillMaxSize()
                                    .testTag("mail-list"),
                            ) {
                                itemsIndexed(state.items, key = { _, mail -> mail.key.id }) { index, mail ->
                                    val flow = remember(mail.key, mail.sentAt, mail.archivedAt) { readStatus(mail.key, mail) }
                                    val read by flow.collectAsStateWithLifecycle(initialValue = ReadStatus.UNKNOWN)
                                    val arrivalRevision = animatingBatch?.takeIf { mail.key.id in it.ids }?.revision
                                    val pendingArrival = arrivalRevision == null && mail.key.id in pendingArrivalIds
                                    MailArrivalSlot(
                                        arrivalRevision = arrivalRevision,
                                        pendingArrival = pendingArrival,
                                        onFinished = { finishedRevision ->
                                            val current = animatingBatch
                                            if (current != null && current.revision == finishedRevision) {
                                                animatingBatch = current.without(mail.key.id)
                                            }
                                        },
                                        modifier = Modifier.animateItem(
                                            fadeInSpec = if (arrivalRevision != null || pendingArrival) {
                                                null
                                            } else {
                                                motionScheme.defaultEffectsSpec()
                                            },
                                            placementSpec = motionScheme.defaultSpatialSpec(),
                                            fadeOutSpec = motionScheme.fastEffectsSpec(),
                                        ),
                                    ) { rowModifier ->
                                        MailRow(
                                            item = MailRowUi(mail, read, state.previews[mail.key.id]),
                                            density = density,
                                            onOpen = { onOpen(mail) },
                                            onMarkRead = { onMarkRead(mail) },
                                            position = mailCardPosition(index, state.items.size),
                                            horizontalInset = MailListHorizontalInset,
                                            selectionMode = selectionActive,
                                            selected = mail.key.id in state.selectedIds,
                                            onToggleSelect = { onToggleSelection(mail.key.id) },
                                            onLongPressSelect = {
                                                keyboardController?.hide()
                                                focusManager.clearFocus(force = true)
                                                searchFocused = false
                                                onEnterSelection(mail.key.id)
                                            },
                                            modifier = rowModifier,
                                        )
                                    }
                                }
                                if (state.loadingMore) {
                                    item(key = MAIL_LIST_LOADING_MORE_KEY) {
                                        Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                                            CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                                        }
                                    }
                                }
                                state.loadMoreError?.let { error ->
                                    item(key = MAIL_LIST_LOAD_MORE_ERROR_KEY) {
                                        InlineNotice(
                                            text = stringResource(error.messageRes),
                                            action = stringResource(R.string.action_retry),
                                            onAction = {
                                                onDismissLoadMoreError()
                                                onLoadNext()
                                            },
                                            modifier = Modifier.testTag("mail-load-more-error"),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            AnimatedVisibility(
                visible = selectionActive,
                modifier = Modifier.align(Alignment.BottomCenter),
                enter = slideInVertically(animationSpec = motionScheme.fastSpatialSpec()) { it } +
                    fadeIn(animationSpec = motionScheme.fastEffectsSpec()),
                exit = slideOutVertically(animationSpec = motionScheme.fastSpatialSpec()) { it } +
                    fadeOut(animationSpec = motionScheme.fastEffectsSpec()),
            ) {
                MailSelectionActionBar(
                    primaryMarkAsRead = state.primaryBatchMarkAsRead,
                    isMixedReadSelection = state.isMixedReadSelection,
                    busy = state.selectionBusy,
                    bottomLift = floatingBarBottomLift,
                    onMarkRead = { onBatchMarkRead(true) },
                    onMarkUnread = { onBatchMarkRead(false) },
                    onRequestDelete = { showDeleteConfirm = true },
                )
            }
        }
    }

    if (showDeleteConfirm && selectionActive) {
        MailDeleteConfirmDialog(
            selectedCount = state.selectedIds.size,
            onConfirm = {
                showDeleteConfirm = false
                onBatchDelete()
            },
            onDismiss = { showDeleteConfirm = false },
        )
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun MailArrivalSlot(
    arrivalRevision: Long?,
    pendingArrival: Boolean,
    onFinished: (Long) -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable (Modifier) -> Unit,
) {
    val effectiveModifier = if (arrivalRevision != null) {
        val motionScheme = MaterialTheme.motionScheme
        val startOffsetYPx = with(LocalDensity.current) { MailArrivalStartOffsetY.toPx() }
        val alpha = remember(arrivalRevision) { Animatable(0f) }
        val spatial = remember(arrivalRevision) { Animatable(0f) }
        var settled by remember(arrivalRevision) { mutableStateOf(false) }
        val currentOnFinished by rememberUpdatedState(onFinished)

        LaunchedEffect(arrivalRevision) {
            try {
                coroutineScope {
                    launch {
                        alpha.animateTo(
                            targetValue = 1f,
                            animationSpec = motionScheme.slowEffectsSpec(),
                        )
                    }
                    launch {
                        spatial.animateTo(
                            targetValue = 1f,
                            animationSpec = motionScheme.defaultSpatialSpec(),
                        )
                    }
                }
            } finally {
                settled = true
                currentOnFinished(arrivalRevision)
            }
        }

        if (settled) {
            modifier
        } else {
            modifier.graphicsLayer {
                val progress = spatial.value
                this.alpha = alpha.value.coerceIn(0f, 1f)
                val scale = lerp(MailArrivalInitialScale, 1f, progress)
                scaleX = scale
                scaleY = scale
                translationY = lerp(startOffsetYPx, 0f, progress)
            }
        }
    } else if (pendingArrival) {
        val startOffsetYPx = with(LocalDensity.current) { MailArrivalStartOffsetY.toPx() }
        modifier.graphicsLayer {
            alpha = 0f
            scaleX = MailArrivalInitialScale
            scaleY = MailArrivalInitialScale
            translationY = startOffsetYPx
        }
    } else {
        modifier
    }

    // Single content invocation preserves MailRow/MarkReadSwipeBox/SegmentedListItem state across transitions.
    content(effectiveModifier)
}

@Composable
private fun emptyListMessage(state: MailListUiState): String = when (val status = state.syncStatus) {
    is MailSyncStatus.AuthRequired -> stringResource(R.string.error_authentication)
    is MailSyncStatus.Offline -> stringResource(R.string.sync_detail_offline)
    is MailSyncStatus.Error -> stringResource(status.error.messageRes)
    else -> stringResource(
        when {
            state.query.cachedOnly || state.offline -> R.string.mail_empty_cached
            state.error != null -> R.string.mail_empty_error
            else -> R.string.mail_empty
        },
    )
}

internal fun ListQuery.hasActiveFilters(): Boolean = sourceIds.isNotEmpty() || mailbox != null

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun MailSelectionTopBar(
    selectedCount: Int,
    allLoadedSelected: Boolean,
    hasLoadedItems: Boolean,
    busy: Boolean,
    onClose: () -> Unit,
    onToggleSelectAll: () -> Unit,
) {
    val haptic = LocalHapticFeedback.current
    val closeDesc = stringResource(R.string.mail_selection_close)
    val selectAllDesc = stringResource(
        if (allLoadedSelected) R.string.mail_action_deselect_all else R.string.mail_action_select_all,
    )

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .padding(horizontal = 8.dp, vertical = 8.dp)
            .testTag("mail-selection-bar"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(
            onClick = {
                haptic.performHapticFeedback(HapticFeedbackType.SegmentTick)
                onClose()
            },
            enabled = !busy,
            shapes = IconButtonDefaults.shapes(),
            modifier = Modifier
                .size(48.dp)
                .testTag("mail-selection-close"),
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_close),
                contentDescription = closeDesc,
            )
        }
        Text(
            text = stringResource(R.string.mail_selection_count, selectedCount),
            style = MaterialTheme.typography.titleLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = 8.dp)
                .testTag("mail-selection-count")
                .semantics { heading() },
        )
        IconButton(
            onClick = {
                haptic.performHapticFeedback(HapticFeedbackType.SegmentTick)
                onToggleSelectAll()
            },
            enabled = !busy && hasLoadedItems,
            shapes = IconButtonDefaults.shapes(),
            modifier = Modifier
                .size(48.dp)
                .testTag("mail-selection-select-all"),
        ) {
            Icon(
                painter = painterResource(
                    if (allLoadedSelected) R.drawable.ic_deselect else R.drawable.ic_select_all,
                ),
                contentDescription = selectAllDesc,
                tint = if (allLoadedSelected) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
            )
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun MailSelectionActionBar(
    primaryMarkAsRead: Boolean,
    isMixedReadSelection: Boolean,
    busy: Boolean,
    bottomLift: Dp,
    onMarkRead: () -> Unit,
    onMarkUnread: () -> Unit,
    onRequestDelete: () -> Unit,
) {
    val colorScheme = MaterialTheme.colorScheme
    val haptic = LocalHapticFeedback.current
    val fontScale = LocalDensity.current.fontScale
    val showDeleteLabel = fontScale < 1.4f
    val isLight = colorScheme.surface.luminance() > 0.5f
    val containerShape = RoundedCornerShape(GoogleBottomNavBarDefaults.ContainerCornerRadius)
    val borderColor = colorScheme.outlineVariant.copy(alpha = if (isLight) 0.5f else 0.4f)
    val ambientShadowAlpha = if (isLight) 0.08f else 0.18f
    val keyShadowAlpha = if (isLight) 0.04f else 0.10f
    var overflowOpen by remember { mutableStateOf(false) }

    LaunchedEffect(isMixedReadSelection, busy) {
        if (!isMixedReadSelection || busy) overflowOpen = false
    }

    val primaryIconRes = if (primaryMarkAsRead) R.drawable.ic_mark_email_read else R.drawable.ic_mark_email_unread
    val primaryLabelRes = if (primaryMarkAsRead) R.string.mail_selection_mark_read else R.string.mail_selection_mark_unread
    val primaryTag = if (primaryMarkAsRead) "mail-selection-mark-read" else "mail-selection-mark-unread"
    val primaryLabel = stringResource(primaryLabelRes)
    val deleteLabel = stringResource(R.string.mail_action_delete)

    Box(
        modifier = Modifier.padding(
            start = GoogleBottomNavBarDefaults.OuterHorizontalPadding,
            end = GoogleBottomNavBarDefaults.OuterHorizontalPadding,
            top = GoogleBottomNavBarDefaults.OuterTopPadding,
            bottom = bottomLift,
        ),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier
                .testTag("mail-selection-action-bar")
                .dropShadow(
                    shape = containerShape,
                    shadow = Shadow(
                        radius = 30.dp,
                        color = Color.Black,
                        alpha = ambientShadowAlpha,
                        offset = DpOffset(0.dp, 10.dp),
                    ),
                )
                .dropShadow(
                    shape = containerShape,
                    shadow = Shadow(
                        radius = 10.dp,
                        color = Color.Black,
                        alpha = keyShadowAlpha,
                        offset = DpOffset(0.dp, 2.dp),
                    ),
                )
                .background(
                    color = colorScheme.surfaceContainer,
                    shape = containerShape,
                )
                .border(
                    width = GoogleBottomNavBarDefaults.ContainerBorderWidth,
                    color = borderColor,
                    shape = containerShape,
                )
                .clip(containerShape)
                .pointerInput(Unit) {
                    // Block taps inside the floating pill container from falling through to mail rows below.
                }
                .padding(
                    horizontal = GoogleBottomNavBarDefaults.ContainerHorizontalPadding,
                    vertical = GoogleBottomNavBarDefaults.ContainerVerticalPadding,
                ),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Surface(
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.SegmentTick)
                    if (primaryMarkAsRead) onMarkRead() else onMarkUnread()
                },
                enabled = !busy,
                shape = CircleShape,
                color = colorScheme.secondaryContainer,
                contentColor = colorScheme.onSecondaryContainer,
                modifier = Modifier
                    .weight(1f, fill = false)
                    .heightIn(min = 48.dp)
                    .widthIn(min = 48.dp)
                    .testTag(primaryTag)
                    .semantics {
                        role = Role.Button
                        contentDescription = primaryLabel
                    },
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (busy) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = colorScheme.onSecondaryContainer,
                        )
                    } else {
                        Icon(
                            painter = painterResource(primaryIconRes),
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    Text(
                        text = primaryLabel,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            if (isMixedReadSelection) {
                Box {
                    IconButton(
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.SegmentTick)
                            overflowOpen = true
                        },
                        enabled = !busy,
                        shapes = IconButtonDefaults.shapes(),
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("mail-selection-more"),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_more_vert),
                            contentDescription = stringResource(R.string.mail_selection_more),
                        )
                    }
                    DropdownMenu(
                        expanded = overflowOpen,
                        onDismissRequest = { overflowOpen = false },
                    ) {
                        val secondaryLabelRes = if (primaryMarkAsRead) {
                            R.string.mail_action_mark_all_unread
                        } else {
                            R.string.mail_action_mark_all_read
                        }
                        val secondaryIconRes = if (primaryMarkAsRead) {
                            R.drawable.ic_mark_email_unread
                        } else {
                            R.drawable.ic_mark_email_read
                        }
                        val secondaryTag = if (primaryMarkAsRead) {
                            "mail-selection-mark-unread"
                        } else {
                            "mail-selection-mark-read"
                        }
                        DropdownMenuItem(
                            text = { Text(stringResource(secondaryLabelRes)) },
                            leadingIcon = {
                                Icon(
                                    painter = painterResource(secondaryIconRes),
                                    contentDescription = null,
                                )
                            },
                            onClick = {
                                overflowOpen = false
                                if (primaryMarkAsRead) onMarkUnread() else onMarkRead()
                            },
                            modifier = Modifier.testTag(secondaryTag),
                        )
                    }
                }
            }

            Surface(
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.SegmentTick)
                    onRequestDelete()
                },
                enabled = !busy,
                shape = CircleShape,
                color = colorScheme.errorContainer,
                contentColor = colorScheme.onErrorContainer,
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .widthIn(min = 48.dp)
                    .testTag("mail-selection-delete")
                    .semantics {
                        role = Role.Button
                        contentDescription = deleteLabel
                    },
            ) {
                Row(
                    modifier = Modifier.padding(
                        horizontal = if (showDeleteLabel) 14.dp else 12.dp,
                        vertical = 10.dp,
                    ),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_delete),
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                    )
                    if (showDeleteLabel) {
                        Text(
                            text = deleteLabel,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MailDeleteConfirmDialog(
    selectedCount: Int,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("mail-delete-confirm-dialog"),
        title = {
            Text(stringResource(R.string.mail_delete_confirm_title, selectedCount))
        },
        text = {
            Text(stringResource(R.string.mail_delete_confirm_body))
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                shapes = ButtonDefaults.shapes(),
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                modifier = Modifier.testTag("mail-delete-confirm-button"),
            ) {
                Text(stringResource(R.string.mail_delete_confirm_action))
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun MailListHeader(
    query: ListQuery,
    syncStatus: MailSyncStatus,
    quickSearch: QuickSearchState,
    onSearchFocusChanged: (Boolean) -> Unit,
    onQuickSearchInputChange: (String) -> Unit,
    onQuickSearchSubmit: () -> Unit,
    onQuickSearchClear: () -> Unit,
    onOpenAdvancedSearch: () -> Unit,
    onOpenFilters: () -> Unit,
    onClearFilters: () -> Unit,
    onOpenSyncStatus: () -> Unit,
) {
    val motionScheme = MaterialTheme.motionScheme
    val hasActiveFilters = query.hasActiveFilters()
    val searchBarContainer = mailSearchBarContainerColor()
    val showClear = quickSearch.inputText.isNotEmpty() || quickSearch.active
    val titleText = stringResource(
        when {
            query.mailbox != null -> R.string.mail_title_mailbox
            query.sourceIds.isNotEmpty() -> R.string.mail_title_sources
            else -> R.string.mail_title_all
        },
    )
    val filterSummary = activeFilterSummary(query)
    val filterStateDescription = if (filterSummary != null) {
        stringResource(R.string.mail_filter_state_active, filterSummary)
    } else {
        stringResource(R.string.mail_filter_state_inactive)
    }
    val searchInteractionSource = remember { MutableInteractionSource() }
    val searchColors = OutlinedTextFieldDefaults.colors(
        focusedContainerColor = searchBarContainer,
        unfocusedContainerColor = searchBarContainer,
        disabledContainerColor = searchBarContainer,
        focusedBorderColor = MaterialTheme.colorScheme.primary,
        unfocusedBorderColor = Color.Transparent,
        disabledBorderColor = Color.Transparent,
        focusedLeadingIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
        unfocusedLeadingIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
        focusedTrailingIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
        unfocusedTrailingIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
        focusedPlaceholderColor = MaterialTheme.colorScheme.onSurfaceVariant,
        unfocusedPlaceholderColor = MaterialTheme.colorScheme.onSurfaceVariant,
    )

    Column(
        Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 8.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    stringResource(R.string.app_name),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = titleText,
                    style = MaterialTheme.typography.headlineSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .padding(vertical = 4.dp)
                        .testTag("mail-list-title")
                        .semantics { heading() },
                )
            }
            MailSyncStatusButton(
                status = syncStatus,
                onClick = onOpenSyncStatus,
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicTextField(
                value = quickSearch.inputText,
                onValueChange = onQuickSearchInputChange,
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyLarge.copy(
                    color = MaterialTheme.colorScheme.onSurface,
                ),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { onQuickSearchSubmit() }),
                interactionSource = searchInteractionSource,
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 56.dp)
                    .onFocusChanged { onSearchFocusChanged(it.isFocused) }
                    .testTag("mail-search-bar"),
                decorationBox = { innerTextField ->
                    OutlinedTextFieldDefaults.DecorationBox(
                        value = quickSearch.inputText,
                        innerTextField = innerTextField,
                        enabled = true,
                        singleLine = true,
                        visualTransformation = VisualTransformation.None,
                        interactionSource = searchInteractionSource,
                        placeholder = {
                            Text(
                                text = stringResource(R.string.mail_search_entry),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        leadingIcon = {
                            Icon(
                                painter = painterResource(R.drawable.ic_search),
                                contentDescription = null,
                            )
                        },
                        trailingIcon = if (showClear) {
                            {
                                IconButton(
                                    onClick = onQuickSearchClear,
                                    shapes = IconButtonDefaults.shapes(),
                                    modifier = Modifier
                                        .size(48.dp)
                                        .testTag("mail-search-clear"),
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_close),
                                        contentDescription = stringResource(R.string.mail_search_clear),
                                    )
                                }
                            }
                        } else {
                            null
                        },
                        colors = searchColors,
                        contentPadding = OutlinedTextFieldDefaults.contentPadding(
                            top = 10.dp,
                            bottom = 10.dp,
                        ),
                        container = {
                            OutlinedTextFieldDefaults.Container(
                                enabled = true,
                                isError = false,
                                interactionSource = searchInteractionSource,
                                colors = searchColors,
                                shape = RoundedCornerShape(50),
                            )
                        },
                    )
                },
            )
            MailFilterIconButton(
                hasActiveFilters = hasActiveFilters,
                stateDescriptionText = filterStateDescription,
                onClick = onOpenFilters,
            )
            MailAdvancedSearchButton(onClick = onOpenAdvancedSearch)
        }
        AnimatedVisibility(
            visible = hasActiveFilters,
            enter = fadeIn(motionScheme.fastEffectsSpec()) + expandVertically(motionScheme.defaultSpatialSpec()),
            exit = fadeOut(motionScheme.fastEffectsSpec()) + shrinkVertically(motionScheme.defaultSpatialSpec()),
        ) {
            Row(
                modifier = Modifier
                    .padding(top = 8.dp)
                    .horizontalScroll(rememberScrollState())
                    .testTag("mail-active-filters"),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (query.sourceIds.isNotEmpty()) {
                    FilterChip(
                        selected = true,
                        onClick = onOpenFilters,
                        label = { Text(stringResource(R.string.mail_filter_sources_count, query.sourceIds.size)) },
                        shapes = FilterChipDefaults.shapes(),
                    )
                }
                query.mailbox?.let { mailbox ->
                    FilterChip(
                        selected = true,
                        onClick = onOpenFilters,
                        label = { Text(mailbox) },
                        shapes = FilterChipDefaults.shapes(),
                    )
                }
                AssistChip(
                    onClick = onClearFilters,
                    label = { Text(stringResource(R.string.filter_clear)) },
                    modifier = Modifier.testTag("mail-filter-clear"),
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun MailFilterIconButton(
    hasActiveFilters: Boolean,
    stateDescriptionText: String,
    onClick: () -> Unit,
) {
    val motionScheme = MaterialTheme.motionScheme
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val corner by animateDpAsState(
        targetValue = if (pressed) 16.dp else 28.dp,
        animationSpec = motionScheme.fastSpatialSpec(),
        label = "mail-filter-button-corner",
    )
    val containerColor by animateColorAsState(
        targetValue = if (hasActiveFilters) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            mailSearchBarContainerColor()
        },
        animationSpec = motionScheme.fastEffectsSpec(),
        label = "mail-filter-button-container",
    )
    val contentColor by animateColorAsState(
        targetValue = if (hasActiveFilters) {
            MaterialTheme.colorScheme.onPrimaryContainer
        } else {
            MaterialTheme.colorScheme.onSurface
        },
        animationSpec = motionScheme.fastEffectsSpec(),
        label = "mail-filter-button-content",
    )
    val label = stringResource(R.string.filter_title)

    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(corner),
        color = containerColor,
        contentColor = contentColor,
        interactionSource = interactionSource,
        modifier = Modifier
            .size(56.dp)
            .testTag("mail-filter-button")
            .semantics {
                role = Role.Button
                contentDescription = label
                stateDescription = stateDescriptionText
            },
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                painter = painterResource(R.drawable.ic_filter),
                contentDescription = null,
                tint = contentColor,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun MailAdvancedSearchButton(
    onClick: () -> Unit,
) {
    val motionScheme = MaterialTheme.motionScheme
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val corner by animateDpAsState(
        targetValue = if (pressed) 16.dp else 28.dp,
        animationSpec = motionScheme.fastSpatialSpec(),
        label = "mail-advanced-search-button-corner",
    )
    val label = stringResource(R.string.mail_advanced_search)

    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(corner),
        color = mailSearchBarContainerColor(),
        contentColor = MaterialTheme.colorScheme.onSurface,
        interactionSource = interactionSource,
        modifier = Modifier
            .size(56.dp)
            .testTag("mail-advanced-search-button")
            .semantics {
                role = Role.Button
                contentDescription = label
            },
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                painter = painterResource(R.drawable.ic_tune),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun QuickSearchContent(
    quickSearch: QuickSearchState,
    hasActiveFilters: Boolean,
    isOffline: Boolean,
    previews: Map<String, String>,
    density: ReadingDensity,
    readStatus: (moe.flinty.oamail.core.MailKey, MailSummary) -> Flow<ReadStatus>,
    listState: LazyListState,
    bottomPadding: Dp,
    selectionMode: Boolean,
    selectedIds: Set<String>,
    onOpen: (MailSummary) -> Unit,
    onToggleSelection: (String) -> Unit,
    onEnterSelection: (String) -> Unit,
    onSwitchScope: (SearchScope) -> Unit,
    onRetry: () -> Unit,
) {
    val motionScheme = MaterialTheme.motionScheme
    if (quickSearch.loading && quickSearch.results.isEmpty()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
        return
    }
    LazyColumn(
        state = listState,
        contentPadding = PaddingValues(top = 4.dp, bottom = bottomPadding),
        verticalArrangement = Arrangement.spacedBy(MailListItemGap),
        modifier = Modifier
            .fillMaxSize()
            .testTag("mail-quick-search-list"),
    ) {
        if (quickSearch.error == null || quickSearch.results.isNotEmpty() || quickSearch.scope == SearchScope.LOCAL_CACHE) {
            item(key = "quick-search-scope") {
                QuickSearchScopeBar(
                    quickSearch = quickSearch,
                    hasActiveFilters = hasActiveFilters,
                    isOffline = isOffline,
                    onSwitchScope = onSwitchScope,
                )
            }
        }
        quickSearch.error?.let { error ->
            item(key = "quick-search-error") {
                QuickSearchErrorCard(
                    error = error,
                    canSwitchToLocal = quickSearch.scope == SearchScope.ONLINE,
                    onRetry = onRetry,
                    onSearchLocal = { onSwitchScope(SearchScope.LOCAL_CACHE) },
                )
            }
        }
        if (quickSearch.results.isEmpty() && quickSearch.error == null) {
            item(key = "quick-search-empty") {
                Text(
                    text = stringResource(
                        if (quickSearch.scope == SearchScope.LOCAL_CACHE) {
                            R.string.search_empty_local
                        } else {
                            R.string.search_empty_online
                        },
                    ),
                    textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp, vertical = 48.dp),
                )
            }
        }
        itemsIndexed(quickSearch.results, key = { _, mail -> "qs-${mail.key.id}" }) { index, mail ->
            val flow = remember(mail.key, mail.sentAt, mail.archivedAt) { readStatus(mail.key, mail) }
            val read by flow.collectAsStateWithLifecycle(initialValue = ReadStatus.UNKNOWN)
            MailRow(
                item = MailRowUi(mail, read, previews[mail.key.id]),
                density = density,
                onOpen = { onOpen(mail) },
                onMarkRead = {},
                markReadEnabled = false,
                position = mailCardPosition(index, quickSearch.results.size),
                horizontalInset = MailListHorizontalInset,
                selectionMode = selectionMode,
                selected = mail.key.id in selectedIds,
                onToggleSelect = { onToggleSelection(mail.key.id) },
                onLongPressSelect = { onEnterSelection(mail.key.id) },
                modifier = Modifier.animateItem(
                    fadeInSpec = motionScheme.defaultEffectsSpec(),
                    placementSpec = motionScheme.defaultSpatialSpec(),
                    fadeOutSpec = motionScheme.fastEffectsSpec(),
                ),
            )
        }
        if (quickSearch.loadingMore) {
            item(key = "quick-search-loading-more") {
                Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun QuickSearchScopeBar(
    quickSearch: QuickSearchState,
    hasActiveFilters: Boolean,
    isOffline: Boolean,
    onSwitchScope: (SearchScope) -> Unit,
) {
    val isLocal = quickSearch.scope == SearchScope.LOCAL_CACHE
    val dark = isDarkSettingsScheme(MaterialTheme.colorScheme)
    val containerColor: Color
    val primaryContentColor: Color
    val secondaryContentColor: Color
    if (isLocal) {
        val amber = SettingCategory.STORAGE.iconColors(darkTheme = dark)
        containerColor = amber.container
        primaryContentColor = amber.content
        secondaryContentColor = amber.content
    } else {
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
        primaryContentColor = MaterialTheme.colorScheme.onSurface
        secondaryContentColor = MaterialTheme.colorScheme.onSurfaceVariant
    }
    val scopeLabel = if (isLocal) {
        stringResource(R.string.quick_search_scope_local, quickSearch.estimatedTotal)
    } else {
        stringResource(R.string.quick_search_scope_online, quickSearch.estimatedTotal)
    }
    val subtitle = when {
        isLocal && quickSearch.fallbackReason != null -> stringResource(
            when (quickSearch.fallbackReason) {
                QuickSearchFallbackReason.OFFLINE -> R.string.quick_search_reason_offline
                QuickSearchFallbackReason.ONLINE_DENIED -> R.string.quick_search_reason_online_denied
                QuickSearchFallbackReason.USER_SELECTED -> R.string.quick_search_reason_user_selected
            },
        )
        hasActiveFilters -> stringResource(R.string.quick_search_filter_hint)
        else -> null
    }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = containerColor,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = MailListHorizontalInset, vertical = 4.dp)
            .testTag("mail-search-scope-bar"),
    ) {
        FlowRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalArrangement = Arrangement.spacedBy(4.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier.padding(vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = scopeLabel,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = primaryContentColor,
                )
                if (subtitle != null) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = secondaryContentColor,
                    )
                }
            }
            if (isLocal) {
                if (!quickSearch.onlineDenied && !isOffline) {
                    TextButton(
                        onClick = { onSwitchScope(SearchScope.ONLINE) },
                        shapes = ButtonDefaults.shapes(),
                        colors = ButtonDefaults.textButtonColors(contentColor = primaryContentColor),
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(stringResource(R.string.quick_search_switch_to_online))
                    }
                }
            } else {
                TextButton(
                    onClick = { onSwitchScope(SearchScope.LOCAL_CACHE) },
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(stringResource(R.string.quick_search_switch_to_local))
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun QuickSearchErrorCard(
    error: UiError,
    canSwitchToLocal: Boolean,
    onRetry: () -> Unit,
    onSearchLocal: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = MailListHorizontalInset, vertical = 4.dp)
            .testTag("mail-search-error"),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(error.messageRes),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Button(
                    onClick = onRetry,
                    shapes = ButtonDefaults.shapes(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(stringResource(R.string.action_retry))
                }
                if (canSwitchToLocal) {
                    OutlinedButton(
                        onClick = onSearchLocal,
                        shapes = ButtonDefaults.shapes(),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        ),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.5f)),
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(stringResource(R.string.quick_search_error_local_action))
                    }
                }
            }
        }
    }
}

@Composable
private fun DemoModeBanner(
    onExitDemo: (() -> Unit)?,
) {
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 8.dp)
            .testTag("demo-mode-banner"),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 6.dp, top = 2.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.demo_banner_label),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .padding(vertical = 8.dp),
            )
            if (onExitDemo != null) {
                TextButton(
                    onClick = onExitDemo,
                    shapes = ButtonDefaults.shapes(),
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    ),
                    modifier = Modifier
                        .heightIn(min = 40.dp)
                        .testTag("demo-mode-exit"),
                ) {
                    Text(
                        text = stringResource(R.string.demo_exit_action),
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
    }
}

@Composable
private fun activeFilterSummary(query: ListQuery): String? {
    val parts = buildList {
        if (query.sourceIds.isNotEmpty()) {
            add(stringResource(R.string.mail_filter_sources_count, query.sourceIds.size))
        }
        query.mailbox?.let(::add)
    }
    return parts.takeIf { it.isNotEmpty() }?.joinToString(stringResource(R.string.list_separator))
}

@Composable
internal fun InlineNotice(
    text: String,
    action: String?,
    onAction: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        shape = RoundedCornerShape(16.dp),
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = MailListHorizontalInset, vertical = 4.dp),
    ) {
        Row(
            Modifier.padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text,
                modifier = Modifier
                    .weight(1f)
                    .padding(vertical = 8.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            if (action != null) {
                TextButton(onClick = onAction, shapes = ButtonDefaults.shapes()) { Text(action) }
            }
        }
    }
}

@Composable
internal fun EmptyList(
    text: String,
    bottomPadding: Dp = 0.dp,
    primaryActionLabel: String? = null,
    onPrimaryAction: () -> Unit = {},
    secondaryActionLabel: String? = null,
    onSecondaryAction: () -> Unit = {},
) {
    // Scrollable so pull-to-refresh still works on an empty result.
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = bottomPadding),
    ) {
        item {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 48.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text,
                    textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (primaryActionLabel != null) {
                    Spacer(Modifier.height(4.dp))
                    Button(
                        onClick = onPrimaryAction,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(primaryActionLabel)
                    }
                }
                if (secondaryActionLabel != null) {
                    OutlinedButton(
                        onClick = onSecondaryAction,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(secondaryActionLabel)
                    }
                }
            }
        }
    }
}
