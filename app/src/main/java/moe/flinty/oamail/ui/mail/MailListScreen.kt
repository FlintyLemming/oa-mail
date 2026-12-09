package moe.flinty.oamail.ui.mail

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import moe.flinty.oamail.R
import moe.flinty.oamail.core.ReadStatus
import moe.flinty.oamail.mail.ListQuery
import moe.flinty.oamail.mail.MailSummary
import moe.flinty.oamail.state.ReadingDensity
import moe.flinty.oamail.ui.AppDependencies
import moe.flinty.oamail.ui.AppNavigationState
import moe.flinty.oamail.ui.AppRoute
import moe.flinty.oamail.ui.SessionScope
import moe.flinty.oamail.ui.scopedViewModel

@Composable
fun MailListRoute(
    dependencies: AppDependencies,
    scope: SessionScope,
    navigation: AppNavigationState,
) {
    val viewModel = scopedViewModel(scope, key = "mail-list") {
        MailListViewModel(
            mailRepository = dependencies.mailRepository,
            readStateStore = scope.services.readStateStore,
            prefetchScheduler = dependencies.prefetchScheduler,
            currentStamp = { dependencies.currentSession.value },
            loadPreviews = scope.services::previews,
        )
    }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val settings by remember(scope) { scope.services.settingsRepository.observe() }
        .collectAsStateWithLifecycle(initialValue = null)
    val density = settings?.appearance?.density ?: ReadingDensity.COMPACT
    LaunchedEffect(density) { viewModel.setPreviewsWanted(density == ReadingDensity.COMFORTABLE) }
    var showFilters by rememberSaveable { mutableStateOf(false) }

    MailListScreen(
        state = state,
        density = density,
        readStatus = viewModel::observeReadStatus,
        events = viewModel.events,
        onUndo = viewModel::undo,
        onOpen = { mail ->
            scope.summaries[mail.key.id] = mail
            navigation.push(AppRoute.MailDetail(mail.key))
        },
        onMarkRead = viewModel::markRead,
        onRefresh = viewModel::refresh,
        onLoadNext = viewModel::loadNext,
        onRetrySources = viewModel::retryFailedSources,
        onOpenSearch = { navigation.push(AppRoute.MailSearch) },
        onOpenFilters = { showFilters = true },
        onToggleCachedOnly = { viewModel.setQuery(state.query.copy(cachedOnly = !state.query.cachedOnly)) },
        onDismissError = viewModel::dismissError,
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
}

/** Floating bottom pill bar height (64dp pill + 8dp top spacing) reserved by root screens. */
private val FloatingNavBarHeight: Dp = 72.dp
private val FloatingNavBarMinBottomLift: Dp = 12.dp
private val MailListBottomBreathingRoom: Dp = 12.dp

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
    onRetrySources: () -> Unit,
    onOpenSearch: () -> Unit,
    onOpenFilters: () -> Unit,
    onToggleCachedOnly: () -> Unit,
    onDismissError: () -> Unit,
    listState: LazyListState = rememberLazyListState(),
) {
    val resources = LocalResources.current
    val motionScheme = MaterialTheme.motionScheme
    val snackbar = remember { SnackbarHostState() }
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
                    MailListEvent.UndoExpired -> snackbar.showSnackbar(resources.getString(R.string.mail_undo_expired))
                    MailListEvent.UndoApplied -> Unit
                    is MailListEvent.Failed -> snackbar.showSnackbar(resources.getString(event.error.messageRes))
                }
            }
        }
    }
    LaunchedEffect(listState, state.items.size) {
        snapshotFlow {
            val info = listState.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull()?.index ?: -1
            info.totalItemsCount > 0 && last >= info.totalItemsCount - 5
        }.distinctUntilChanged().filter { it }.collect { onLoadNext() }
    }

    val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val floatingBarBottomLift = maxOf(navBarBottom, FloatingNavBarMinBottomLift)
    val snackbarBottomOffset = FloatingNavBarHeight + floatingBarBottomLift
    val listBottomPadding = FloatingNavBarHeight + MailListBottomBreathingRoom + floatingBarBottomLift
    val pullToRefreshState = rememberPullToRefreshState()
    val refreshing = state.loading && state.initialized
    val bannerEnter = fadeIn(motionScheme.fastEffectsSpec()) + expandVertically(motionScheme.defaultSpatialSpec())
    val bannerExit = fadeOut(motionScheme.fastEffectsSpec()) + shrinkVertically(motionScheme.defaultSpatialSpec())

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
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            MailListHeader(
                query = state.query,
                onOpenSearch = onOpenSearch,
                onOpenFilters = onOpenFilters,
                onToggleCachedOnly = onToggleCachedOnly,
            )
            AnimatedVisibility(visible = state.offline, enter = bannerEnter, exit = bannerExit) {
                Text(
                    stringResource(R.string.mail_offline_hint),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
                )
            }
            AnimatedVisibility(
                visible = state.partialSources.isNotEmpty() || !state.orderingComplete,
                enter = bannerEnter,
                exit = bannerExit,
            ) {
                InlineNotice(
                    text = stringResource(R.string.mail_partial_sources, state.partialSources.size),
                    action = stringResource(R.string.action_retry),
                    onAction = onRetrySources,
                )
            }
            AnimatedVisibility(visible = state.error != null, enter = bannerEnter, exit = bannerExit) {
                state.error?.let { error ->
                    InlineNotice(
                        text = stringResource(error.messageRes),
                        action = stringResource(R.string.action_retry),
                        onAction = {
                            onDismissError()
                            onRefresh()
                        },
                    )
                }
            }
            PullToRefreshBox(
                isRefreshing = refreshing,
                onRefresh = onRefresh,
                state = pullToRefreshState,
                indicator = {
                    PullToRefreshDefaults.LoadingIndicator(
                        state = pullToRefreshState,
                        isRefreshing = refreshing,
                        modifier = Modifier.align(Alignment.TopCenter),
                    )
                },
                modifier = Modifier.fillMaxSize(),
            ) {
                when {
                    !state.initialized && state.items.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                    state.items.isEmpty() -> EmptyList(
                        text = stringResource(
                            when {
                                state.query.cachedOnly || state.offline -> R.string.mail_empty_cached
                                state.error != null -> R.string.mail_empty_error
                                else -> R.string.mail_empty
                            },
                        ),
                        bottomPadding = listBottomPadding,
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
                            MailRow(
                                item = MailRowUi(mail, read, state.previews[mail.key.id]),
                                density = density,
                                onOpen = { onOpen(mail) },
                                onMarkRead = { onMarkRead(mail) },
                                position = mailCardPosition(index, state.items.size),
                                horizontalInset = MailListHorizontalInset,
                                modifier = Modifier.animateItem(
                                    fadeInSpec = motionScheme.defaultEffectsSpec(),
                                    placementSpec = motionScheme.defaultSpatialSpec(),
                                    fadeOutSpec = motionScheme.fastEffectsSpec(),
                                ),
                            )
                        }
                        if (state.loadingMore) {
                            item(key = "loading-more") {
                                Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                                    CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MailListHeader(
    query: ListQuery,
    onOpenSearch: () -> Unit,
    onOpenFilters: () -> Unit,
    onToggleCachedOnly: () -> Unit,
) {
    val motionScheme = MaterialTheme.motionScheme
    val searchInteractionSource = remember { MutableInteractionSource() }
    val searchPressed by searchInteractionSource.collectIsPressedAsState()
    val searchCorner by animateDpAsState(
        targetValue = if (searchPressed) 16.dp else 28.dp,
        animationSpec = motionScheme.fastSpatialSpec(),
        label = "mail-search-bar-corner",
    )

    Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 4.dp)) {
        Text(
            stringResource(R.string.app_name),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
        )
        Text(
            stringResource(
                when {
                    query.mailbox != null -> R.string.mail_title_mailbox
                    query.sourceIds.isNotEmpty() -> R.string.mail_title_sources
                    else -> R.string.mail_title_all
                },
            ),
            style = MaterialTheme.typography.headlineSmall,
            modifier = Modifier
                .padding(vertical = 4.dp)
                .semantics { heading() },
        )
        Surface(
            onClick = onOpenSearch,
            shape = RoundedCornerShape(searchCorner),
            color = mailSearchBarContainerColor(),
            interactionSource = searchInteractionSource,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 52.dp)
                .semantics { role = Role.Button },
        ) {
            Row(Modifier.padding(horizontal = 16.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(painterResource(R.drawable.ic_search), contentDescription = null)
                Spacer(Modifier.width(12.dp))
                Text(
                    stringResource(R.string.mail_search_entry),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyLarge,
                )
            }
        }
        Row(
            Modifier
                .padding(top = 8.dp)
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FilterChip(
                selected = query.sourceIds.isNotEmpty() || query.mailbox != null,
                onClick = onOpenFilters,
                label = {
                    Text(
                        when {
                            query.mailbox != null -> query.mailbox
                            query.sourceIds.isNotEmpty() -> stringResource(R.string.mail_filter_sources_count, query.sourceIds.size)
                            else -> stringResource(R.string.mail_filter_all_sources)
                        },
                    )
                },
                shapes = FilterChipDefaults.shapes(),
                leadingIcon = { Icon(painterResource(R.drawable.ic_filter), contentDescription = null, Modifier.size(18.dp)) },
            )
            FilterChip(
                selected = query.cachedOnly,
                onClick = onToggleCachedOnly,
                label = { Text(stringResource(R.string.mail_filter_cached_only)) },
                shapes = FilterChipDefaults.shapes(),
            )
        }
    }
}

@Composable
internal fun InlineNotice(text: String, action: String?, onAction: () -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = MailListHorizontalInset, vertical = 4.dp),
    ) {
        Row(Modifier.padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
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
internal fun EmptyList(text: String, bottomPadding: Dp = 0.dp) {
    // Scrollable so pull-to-refresh still works on an empty result.
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = bottomPadding),
    ) {
        item {
            Text(
                text,
                textAlign = TextAlign.Center,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 48.dp),
            )
        }
    }
}
