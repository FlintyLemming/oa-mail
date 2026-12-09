package moe.flinty.oamail.ui.mail

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import moe.flinty.oamail.R
import moe.flinty.oamail.core.ReadStatus
import moe.flinty.oamail.mail.MailSummary
import moe.flinty.oamail.mail.SearchScope
import moe.flinty.oamail.mail.SearchSort
import moe.flinty.oamail.state.ReadingDensity
import moe.flinty.oamail.ui.AppDependencies
import moe.flinty.oamail.ui.AppNavigationState
import moe.flinty.oamail.ui.AppRoute
import moe.flinty.oamail.ui.SessionScope
import moe.flinty.oamail.ui.scopedViewModel

@Composable
fun MailSearchRoute(
    dependencies: AppDependencies,
    scope: SessionScope,
    owner: ViewModelStoreOwner,
    navigation: AppNavigationState,
) {
    val viewModel = scopedViewModel(owner, key = "mail-search") {
        MailSearchViewModel(
            searchRepository = dependencies.searchRepository,
            readStateStore = scope.services.readStateStore,
            loadSources = scope.services::sources,
            initialForm = scope.consumeSearchPrefill() ?: SearchForm(),
            sharedOnlineDenied = scope.onlineSearchDenied,
        )
    }
    val settings by remember(scope) { scope.services.settingsRepository.observe() }
        .collectAsStateWithLifecycle(initialValue = null)
    MailSearchScreen(
        viewModel = viewModel,
        density = settings?.appearance?.density ?: ReadingDensity.COMPACT,
        onOpen = { mail ->
            scope.summaries[mail.key.id] = mail
            navigation.push(AppRoute.MailDetail(mail.key))
        },
        onBack = { navigation.back() },
    )
}

private enum class DateField { FROM, TO }

private const val STATUS_ITEM_INDEX = 1

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun MailSearchScreen(
    viewModel: MailSearchViewModel,
    density: ReadingDensity = ReadingDensity.COMPACT,
    onOpen: (MailSummary) -> Unit = {},
    onBack: (() -> Unit)? = null,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val form = state.query
    val motionScheme = MaterialTheme.motionScheme
    var picking by rememberSaveable { mutableStateOf<DateField?>(null) }
    val listState = rememberLazyListState()
    val keyboard = LocalSoftwareKeyboardController.current
    val submit: (Boolean) -> Unit = { local ->
        keyboard?.hide()
        if (local) viewModel.searchLocal() else viewModel.search()
    }
    // Only react to submissions made after this screen instance appeared (not on back navigation).
    var seenSubmissions by rememberSaveable { mutableIntStateOf(state.submissions) }
    LaunchedEffect(state.submissions) {
        if (state.submissions != seenSubmissions) {
            seenSubmissions = state.submissions
            listState.animateScrollToItem(STATUS_ITEM_INDEX)
        }
    }

    LaunchedEffect(listState) {
        snapshotFlow {
            val info = listState.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull()?.index ?: -1
            info.totalItemsCount > 0 && last >= info.totalItemsCount - 3
        }.distinctUntilChanged().filter { it }.collect { viewModel.loadMore() }
    }

    val canvasColor = mailListCanvasColor()
    val sectionEnter = fadeIn(motionScheme.fastEffectsSpec()) + expandVertically(motionScheme.defaultSpatialSpec())
    val sectionExit = fadeOut(motionScheme.fastEffectsSpec()) + shrinkVertically(motionScheme.defaultSpatialSpec())

    Scaffold(
        containerColor = canvasColor,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.search_title)) },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = canvasColor),
                navigationIcon = {
                    if (onBack != null) {
                        IconButton(onClick = onBack, shapes = IconButtonDefaults.shapes()) {
                            Icon(painterResource(R.drawable.ic_arrow_back), stringResource(R.string.action_back))
                        }
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            state = listState,
            contentPadding = PaddingValues(bottom = 16.dp),
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .imePadding()
                .testTag("search-list"),
        ) {
            item(key = "form") {
                Column(
                    Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = form.keywords,
                        onValueChange = { viewModel.update(form.copy(keywords = it)) },
                        label = { Text(stringResource(R.string.search_keywords)) },
                        trailingIcon = if (form.keywords.isNotEmpty()) {
                            {
                                IconButton(
                                    onClick = { viewModel.update(form.copy(keywords = "")) },
                                    shapes = IconButtonDefaults.shapes(),
                                    modifier = Modifier
                                        .size(48.dp)
                                        .testTag("search-keywords-clear"),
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
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { submit(state.onlineDenied) }),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("search-keywords"),
                    )
                    if (state.sources.isNotEmpty()) {
                        Text(stringResource(R.string.filter_sources), style = MaterialTheme.typography.labelLarge)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            state.sources.forEach { source ->
                                val selected = source.id in form.sources
                                FilterChip(
                                    selected = selected,
                                    onClick = {
                                        viewModel.update(
                                            form.copy(sources = if (selected) form.sources - source.id else form.sources + source.id),
                                        )
                                    },
                                    label = { Text(source.name.ifBlank { source.id }) },
                                    shapes = FilterChipDefaults.shapes(),
                                )
                            }
                        }
                    }
                    AddressField(
                        value = form.mailbox,
                        label = R.string.search_mailbox,
                        hint = R.string.filter_mailbox_hint,
                        enabled = true,
                        suggestions = if (state.suggestionField == SuggestionField.MAILBOX) state.suggestions else emptyList(),
                        onChange = {
                            viewModel.update(form.copy(mailbox = it))
                            viewModel.updateSuggestions(SuggestionField.MAILBOX, it)
                        },
                        onPick = {
                            viewModel.update(form.copy(mailbox = it))
                            viewModel.clearSuggestions()
                        },
                        fieldTestTag = "search-mailbox",
                    )
                    AddressField(
                        value = form.from,
                        label = R.string.search_from,
                        hint = R.string.search_from_hint,
                        enabled = true,
                        suggestions = if (state.suggestionField == SuggestionField.FROM) state.suggestions else emptyList(),
                        onChange = {
                            viewModel.update(form.copy(from = it))
                            viewModel.updateSuggestions(SuggestionField.FROM, it)
                        },
                        onPick = {
                            viewModel.update(form.copy(from = it))
                            viewModel.clearSuggestions()
                        },
                    )
                    Text(stringResource(R.string.search_dates_utc), style = MaterialTheme.typography.labelLarge)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        DateButton(R.string.search_date_from, form.dateFrom, Modifier.weight(1f)) { picking = DateField.FROM }
                        DateButton(R.string.search_date_to, form.dateTo, Modifier.weight(1f)) { picking = DateField.TO }
                    }
                    AnimatedVisibility(
                        visible = form.dateFrom != null || form.dateTo != null,
                        enter = sectionEnter,
                        exit = sectionExit,
                    ) {
                        TextButton(
                            onClick = { viewModel.update(form.copy(dateFrom = null, dateTo = null)) },
                            shapes = ButtonDefaults.shapes(),
                        ) {
                            Text(stringResource(R.string.search_clear_dates))
                        }
                    }
                    Text(stringResource(R.string.search_attachments), style = MaterialTheme.typography.labelLarge)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(null to R.string.search_attachments_any, true to R.string.search_attachments_yes, false to R.string.search_attachments_no)
                            .forEach { (value, label) ->
                                FilterChip(
                                    selected = form.hasAttachments == value,
                                    onClick = { viewModel.update(form.copy(hasAttachments = value)) },
                                    label = { Text(stringResource(label)) },
                                    shapes = FilterChipDefaults.shapes(),
                                )
                            }
                    }
                    Text(stringResource(R.string.search_sort), style = MaterialTheme.typography.labelLarge)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(
                            SearchSort.DATE_DESC to R.string.search_sort_desc,
                            SearchSort.DATE_ASC to R.string.search_sort_asc,
                            SearchSort.RELEVANCE to R.string.search_sort_relevance,
                        ).forEach { (sort, label) ->
                            FilterChip(
                                selected = form.sort == sort,
                                onClick = { viewModel.update(form.copy(sort = sort)) },
                                label = { Text(stringResource(label)) },
                                shapes = FilterChipDefaults.shapes(),
                            )
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Button(
                            onClick = { submit(false) },
                            shapes = ButtonDefaults.shapes(),
                            enabled = !state.loading && !state.onlineDenied,
                        ) {
                            Text(stringResource(R.string.search_submit))
                        }
                        OutlinedButton(
                            onClick = { submit(true) },
                            shapes = ButtonDefaults.shapes(),
                            enabled = !state.loading,
                        ) {
                            Text(stringResource(R.string.search_local))
                        }
                        if (state.loading) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                    }
                    AnimatedVisibility(visible = state.formError != null, enter = sectionEnter, exit = sectionExit) {
                        state.formError?.let { error ->
                            Text(
                                stringResource(error),
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                }
                HorizontalDivider()
            }
            // Status right above the results: outcome of the last submit, its scope and the explicit fallback.
            item(key = "status") {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                    state.error?.let { error ->
                        Text(
                            stringResource(error.messageRes),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        if (state.scope == SearchScope.ONLINE || !state.searched) {
                            TextButton(
                                onClick = { submit(true) },
                                shapes = ButtonDefaults.shapes(),
                                enabled = !state.loading,
                            ) {
                                Text(stringResource(R.string.search_local_instead))
                            }
                        }
                    }
                    if (state.searched) {
                        Text(
                            text = when (state.scope) {
                                SearchScope.ONLINE -> stringResource(R.string.search_scope_online, state.estimatedTotal)
                                SearchScope.LOCAL_CACHE -> stringResource(R.string.search_scope_local, state.estimatedTotal)
                            },
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier
                                .padding(vertical = 4.dp)
                                .testTag("search-scope"),
                        )
                    }
                }
            }
            if (state.searched) {
                if (state.results.isEmpty()) {
                    item(key = "empty") {
                        Text(
                            stringResource(
                                if (state.scope == SearchScope.LOCAL_CACHE) R.string.search_empty_local else R.string.search_empty_online,
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 24.dp),
                        )
                    }
                }
                itemsIndexed(state.results, key = { _, mail -> "r-" + mail.key.id }) { index, mail ->
                    val flow = remember(mail.key, mail.sentAt, mail.archivedAt) { viewModel.observeReadStatus(mail) }
                    val read by flow.collectAsStateWithLifecycle(initialValue = ReadStatus.UNKNOWN)
                    val bottomGap = if (index < state.results.lastIndex) MailListItemGap else 0.dp
                    MailRow(
                        item = MailRowUi(mail, read, null),
                        density = density,
                        onOpen = { onOpen(mail) },
                        onMarkRead = {},
                        markReadEnabled = false,
                        position = mailCardPosition(index, state.results.size),
                        horizontalInset = MailListHorizontalInset,
                        modifier = Modifier
                            .animateItem(
                                fadeInSpec = motionScheme.defaultEffectsSpec(),
                                placementSpec = motionScheme.defaultSpatialSpec(),
                                fadeOutSpec = motionScheme.fastEffectsSpec(),
                            )
                            .padding(bottom = bottomGap),
                    )
                }
                if (state.loading && state.results.isNotEmpty()) {
                    item(key = "loading") {
                        Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                        }
                    }
                }
            }
        }
    }

    picking?.let { field ->
        val initial = if (field == DateField.FROM) form.dateFrom else form.dateTo
        val pickerState = rememberDatePickerState(
            initialSelectedDateMillis = initial?.atStartOfDay(ZoneOffset.UTC)?.toInstant()?.toEpochMilli(),
        )
        DatePickerDialog(
            onDismissRequest = { picking = null },
            confirmButton = {
                TextButton(
                    onClick = {
                        // Material's picker reports UTC midnight; keep the calendar day, never the device zone.
                        val date = pickerState.selectedDateMillis?.let { Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate() }
                        viewModel.update(if (field == DateField.FROM) form.copy(dateFrom = date) else form.copy(dateTo = date))
                        picking = null
                    },
                    shapes = ButtonDefaults.shapes(),
                ) { Text(stringResource(R.string.action_ok)) }
            },
            dismissButton = {
                TextButton(
                    onClick = { picking = null },
                    shapes = ButtonDefaults.shapes(),
                ) { Text(stringResource(R.string.action_cancel)) }
            },
        ) {
            DatePicker(
                state = pickerState,
                title = {
                    Text(
                        stringResource(R.string.search_dates_utc),
                        modifier = Modifier.padding(start = 24.dp, end = 12.dp, top = 16.dp),
                    )
                },
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AddressField(
    value: String,
    label: Int,
    hint: Int,
    enabled: Boolean,
    suggestions: List<String>,
    onChange: (String) -> Unit,
    onPick: (String) -> Unit,
    fieldTestTag: String? = null,
) {
    val motionScheme = MaterialTheme.motionScheme
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        enabled = enabled,
        label = { Text(stringResource(label)) },
        supportingText = { Text(stringResource(hint)) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, autoCorrectEnabled = false),
        modifier = Modifier
            .fillMaxWidth()
            .then(if (fieldTestTag != null) Modifier.testTag(fieldTestTag) else Modifier),
    )
    AnimatedVisibility(
        visible = suggestions.isNotEmpty(),
        enter = fadeIn(motionScheme.fastEffectsSpec()) + expandVertically(motionScheme.defaultSpatialSpec()),
        exit = fadeOut(motionScheme.fastEffectsSpec()) + shrinkVertically(motionScheme.defaultSpatialSpec()),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                stringResource(R.string.filter_suggestions),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                suggestions.forEach { suggestion -> AssistChip(onClick = { onPick(suggestion) }, label = { Text(suggestion) }) }
            }
        }
    }
}

@Composable
private fun DateButton(label: Int, value: LocalDate?, modifier: Modifier, onClick: () -> Unit) {
    OutlinedButton(onClick = onClick, shapes = ButtonDefaults.shapes(), modifier = modifier) {
        Text(
            stringResource(label, value?.toString() ?: stringResource(R.string.search_date_unset)),
            maxLines = 2,
        )
    }
}
