package moe.flinty.oamail.ui.settings

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.ListItemColors
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.ListItemShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.Flow
import moe.flinty.oamail.R
import moe.flinty.oamail.ui.AppDependencies
import moe.flinty.oamail.ui.AppNavigationState
import moe.flinty.oamail.ui.AppRoute
import moe.flinty.oamail.ui.GoogleBottomNavBarDefaults
import moe.flinty.oamail.ui.SessionController
import moe.flinty.oamail.ui.SessionScope
import moe.flinty.oamail.ui.connection.CertificateCard
import moe.flinty.oamail.ui.formatBytes
import moe.flinty.oamail.ui.formatFullTime
import moe.flinty.oamail.ui.scopedViewModel
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

@Composable
internal fun settingsViewModel(
    dependencies: AppDependencies,
    scope: SessionScope,
    controller: SessionController,
): SettingsViewModel = scopedViewModel(scope, key = "settings") {
    SettingsViewModel(scope.services, dependencies.connectionRepository, controller)
}

@Composable
fun SettingsRoute(
    dependencies: AppDependencies,
    scope: SessionScope,
    controller: SessionController,
    navigation: AppNavigationState,
) {
    val viewModel = settingsViewModel(dependencies, scope, controller)
    LaunchedEffect(viewModel) {
        viewModel.refreshUsage()
        viewModel.refreshCertificate()
    }
    val resources = LocalResources.current
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val storage by viewModel.storage.collectAsStateWithLifecycle()
    val certificate by viewModel.certificate.collectAsStateWithLifecycle()
    var query by rememberSaveable { mutableStateOf("") }

    val summaries = mapOf(
        SettingCategory.CONNECTION to (
            viewModel.identity.apiBase.toHttpUrlOrNull()?.host ?: stringResource(SettingCategory.CONNECTION.descriptionRes)
            ),
        SettingCategory.CERTIFICATE to (
            certificate?.let { stringResource(R.string.settings_certificate_until, formatFullTime(it.notAfter).orEmpty()) }
                ?: stringResource(R.string.cert_none)
            ),
        SettingCategory.STORAGE to (
            storage.usage?.let {
                stringResource(R.string.settings_storage_summary, formatBytes(resources, it.usedBytes), formatBytes(resources, it.limit))
            } ?: stringResource(SettingCategory.STORAGE.descriptionRes)
            ),
        SettingCategory.PREFETCH to (
            settings?.prefetch?.let {
                if (it.enabled) stringResource(R.string.settings_prefetch_on, it.days, it.count) else stringResource(R.string.settings_prefetch_off)
            } ?: stringResource(SettingCategory.PREFETCH.descriptionRes)
            ),
        SettingCategory.APPEARANCE to stringResource(SettingCategory.APPEARANCE.descriptionRes),
    )

    val surfaces = rememberSettingsSurfaceColors()
    val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val bottomClearance = GoogleBottomNavBarDefaults.reserveHeight(navBarBottom) + 16.dp
    Scaffold(
        containerColor = surfaces.canvas,
        contentWindowInsets = WindowInsets.systemBars.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top),
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(
                    start = 16.dp,
                    top = 16.dp,
                    end = 16.dp,
                    bottom = bottomClearance,
                ),
        ) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text(stringResource(R.string.settings_search_hint)) },
                leadingIcon = { Icon(painterResource(R.drawable.ic_search), contentDescription = null) },
                singleLine = true,
                shape = RoundedCornerShape(50),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = surfaces.searchBar,
                    unfocusedContainerColor = surfaces.searchBar,
                    disabledContainerColor = surfaces.searchBar,
                    focusedBorderColor = MaterialTheme.colorScheme.primary,
                    unfocusedBorderColor = Color.Transparent,
                    disabledBorderColor = Color.Transparent,
                    focusedLeadingIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    unfocusedLeadingIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    focusedPlaceholderColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    unfocusedPlaceholderColor = MaterialTheme.colorScheme.onSurfaceVariant,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 56.dp)
                    .testTag("settings-search"),
            )
            Spacer(Modifier.height(20.dp))
            val motionScheme = MaterialTheme.motionScheme
            AnimatedContent(
                targetState = query.isBlank(),
                transitionSpec = {
                    fadeIn(animationSpec = motionScheme.defaultEffectsSpec())
                        .togetherWith(fadeOut(animationSpec = motionScheme.fastEffectsSpec()))
                        .using(SizeTransform(clip = false))
                },
                label = "settings-search-mode",
            ) { browsing ->
                if (browsing) {
                    Column {
                        SettingsGroup {
                            listOf(SettingCategory.CONNECTION, SettingCategory.CERTIFICATE).forEachIndexed { index, category ->
                                CategoryRow(category, summaries.getValue(category), settingsGroupShapes(index, 2)) {
                                    navigation.push(AppRoute.SettingPage(category))
                                }
                            }
                        }
                        SettingsGroup {
                            listOf(SettingCategory.STORAGE, SettingCategory.PREFETCH).forEachIndexed { index, category ->
                                CategoryRow(category, summaries.getValue(category), settingsGroupShapes(index, 2)) {
                                    navigation.push(AppRoute.SettingPage(category))
                                }
                            }
                        }
                        SettingsGroup {
                            CategoryRow(
                                SettingCategory.APPEARANCE,
                                summaries.getValue(SettingCategory.APPEARANCE),
                                settingsGroupShapes(0, 1),
                            ) {
                                navigation.push(AppRoute.SettingPage(SettingCategory.APPEARANCE))
                            }
                        }
                    }
                } else {
                    val results = remember(query) { SettingsCatalog.search(query) { resources.getString(it) } }
                    if (results.isEmpty()) {
                        Text(
                            stringResource(R.string.settings_search_empty),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(16.dp),
                        )
                    } else {
                        SettingsGroup {
                            results.forEachIndexed { index, entry ->
                                CategoryRow(
                                    category = entry.category,
                                    summary = stringResource(entry.descriptionRes),
                                    shapes = settingsGroupShapes(index, results.size),
                                    title = stringResource(entry.titleRes),
                                ) { navigation.push(entry.destination) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun SettingCategoryRoute(
    category: SettingCategory,
    dependencies: AppDependencies,
    scope: SessionScope,
    @Suppress("UNUSED_PARAMETER") owner: ViewModelStoreOwner,
    controller: SessionController,
    navigation: AppNavigationState,
) {
    val viewModel = settingsViewModel(dependencies, scope, controller)
    val onBack = { navigation.back(); Unit }
    when (category) {
        SettingCategory.CONNECTION -> ConnectionSettingsPage(viewModel, onBack) { navigation.push(AppRoute.ConnectionEditor) }
        SettingCategory.CERTIFICATE -> CertificateSettingsPage(
            viewModel = viewModel,
            onBack = onBack,
            onReplace = { navigation.push(AppRoute.CertificateImport) },
            onEditConnection = { navigation.push(AppRoute.ConnectionEditor) },
        )
        SettingCategory.STORAGE -> StorageSettingsScreen(viewModel, onBack)
        SettingCategory.PREFETCH -> PrefetchSettingsScreen(viewModel, onBack)
        SettingCategory.APPEARANCE -> AppearanceSettingsScreen(viewModel, onBack) { navigation.push(AppRoute.ImagePermissions) }
    }
}

@Composable
private fun ConnectionSettingsPage(viewModel: SettingsViewModel, onBack: () -> Unit, onEdit: () -> Unit) {
    var confirmStep by rememberSaveable { mutableIntStateOf(0) }
    val removing by viewModel.removing.collectAsStateWithLifecycle()
    SettingsPage(SettingCategory.CONNECTION.titleRes, onBack, viewModel.events) {
        SettingsGroup {
            InfoRow(stringResource(R.string.settings_item_address), viewModel.identity.apiBase, settingsGroupShapes(0, 2))
            InfoRow(stringResource(R.string.settings_user_id), viewModel.identity.userId, settingsGroupShapes(1, 2))
        }
        SettingsGroup {
            ActionRow(
                stringResource(R.string.settings_edit_connection),
                stringResource(R.string.settings_edit_connection_desc),
                settingsGroupShapes(0, 1),
                onEdit,
            )
        }
        Text(
            stringResource(R.string.settings_remove_explain),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp),
        )
        Button(
            onClick = { confirmStep = 1 },
            shapes = ButtonDefaults.shapes(),
            enabled = !removing,
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.error,
                contentColor = MaterialTheme.colorScheme.onError,
            ),
            modifier = Modifier.fillMaxWidth(),
        ) { Text(stringResource(R.string.settings_item_remove)) }
    }
    when (confirmStep) {
        1 -> AlertDialog(
            onDismissRequest = { confirmStep = 0 },
            title = { Text(stringResource(R.string.remove_confirm_title)) },
            text = { Text(stringResource(R.string.remove_confirm_body)) },
            confirmButton = {
                TextButton(onClick = { confirmStep = 2 }, shapes = ButtonDefaults.shapes()) {
                    Text(stringResource(R.string.action_continue))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmStep = 0 }, shapes = ButtonDefaults.shapes()) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
        2 -> AlertDialog(
            onDismissRequest = { confirmStep = 0 },
            title = { Text(stringResource(R.string.remove_final_title)) },
            text = { Text(stringResource(R.string.remove_final_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmStep = 0
                        viewModel.removeConnection()
                    },
                    shapes = ButtonDefaults.shapes(),
                ) { Text(stringResource(R.string.remove_final_action)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmStep = 0 }, shapes = ButtonDefaults.shapes()) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
}

@Composable
private fun CertificateSettingsPage(
    viewModel: SettingsViewModel,
    onBack: () -> Unit,
    onReplace: () -> Unit,
    onEditConnection: () -> Unit,
) {
    LaunchedEffect(viewModel) { viewModel.refreshCertificate() }
    val certificate by viewModel.certificate.collectAsStateWithLifecycle()
    SettingsPage(SettingCategory.CERTIFICATE.titleRes, onBack, viewModel.events) {
        CertificateCard(certificate, containerColor = rememberSettingsSurfaceColors().card)
        Spacer(Modifier.height(12.dp))
        Text(
            stringResource(R.string.settings_certificate_explain),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(12.dp))
        SettingsGroup {
            ActionRow(
                stringResource(R.string.settings_item_cert_replace),
                stringResource(R.string.settings_item_cert_replace_desc),
                settingsGroupShapes(0, 2),
                onReplace,
            )
            ActionRow(
                stringResource(R.string.settings_item_mtls),
                stringResource(R.string.settings_item_mtls_desc),
                settingsGroupShapes(1, 2),
                onEditConnection,
            )
        }
    }
}

/** Second-level page frame: top bar with back, scrollable body and a snackbar for results. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SettingsPage(
    titleRes: Int,
    onBack: () -> Unit,
    events: Flow<SettingsEvent>?,
    content: @Composable ColumnScope.() -> Unit,
) {
    val resources = LocalResources.current
    val snackbar = remember { SnackbarHostState() }
    if (events != null) {
        LaunchedEffect(events) {
            events.collect { event ->
                when (event) {
                    is SettingsEvent.Message -> snackbar.showSnackbar(
                        resources.getString(event.messageRes, *event.args.toTypedArray()),
                    )
                }
            }
        }
    }
    val surfaces = rememberSettingsSurfaceColors()
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = surfaces.canvas,
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = { Text(stringResource(titleRes)) },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = surfaces.canvas,
                    scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                ),
                scrollBehavior = scrollBehavior,
                navigationIcon = {
                    IconButton(onClick = onBack, shapes = IconButtonDefaults.shapes()) {
                        Icon(painterResource(R.drawable.ic_arrow_back), stringResource(R.string.action_back))
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            content = content,
        )
    }
}

@Composable
internal fun SettingsGroup(content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
        content = content,
    )
}

@Composable
internal fun settingsGroupShapes(index: Int, count: Int): ListItemShapes {
    val base = ListItemDefaults.shapes(
        shape = RoundedCornerShape(4.dp),
        pressedShape = RoundedCornerShape(12.dp),
        selectedShape = RoundedCornerShape(16.dp),
    )
    val segmented = ListItemDefaults.segmentedShapes(index = index, count = count, defaultShapes = base)
    val outer = CornerSize(24.dp)
    val inner = CornerSize(4.dp)
    val top = if (index == 0) outer else inner
    val bottom = if (index == count - 1) outer else inner
    return segmented.copy(
        shape = RoundedCornerShape(topStart = top, topEnd = top, bottomEnd = bottom, bottomStart = bottom),
        pressedShape = RoundedCornerShape(12.dp),
    )
}

@Composable
internal fun standaloneListItemShapes(): ListItemShapes = ListItemDefaults.shapes(
    shape = RoundedCornerShape(16.dp),
    pressedShape = RoundedCornerShape(10.dp),
    selectedShape = RoundedCornerShape(16.dp),
)

@Composable
internal fun settingsRowColors(containerColor: Color = rememberSettingsSurfaceColors().card): ListItemColors =
    ListItemDefaults.segmentedColors(
        containerColor = containerColor,
        contentColor = MaterialTheme.colorScheme.onSurface,
        overlineContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        supportingContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        disabledContainerColor = containerColor,
    )

@Composable
private fun CategoryRow(
    category: SettingCategory,
    summary: String,
    shapes: ListItemShapes,
    title: String = stringResource(category.titleRes),
    onClick: () -> Unit,
) {
    val (container, content) = category.containerColors()
    SegmentedListItem(
        onClick = onClick,
        shapes = shapes,
        colors = settingsRowColors(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .semantics { role = Role.Button }
            .testTag("settings-row"),
        leadingContent = {
            Box(
                Modifier
                    .size(40.dp)
                    .background(container, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painterResource(category.iconRes),
                    contentDescription = null,
                    tint = content,
                    modifier = Modifier.size(22.dp),
                )
            }
        },
        supportingContent = {
            Text(summary, style = MaterialTheme.typography.bodySmall)
        },
    ) {
        Text(title, style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
internal fun ActionRow(title: String, description: String?, shapes: ListItemShapes, onClick: () -> Unit) {
    SegmentedListItem(
        onClick = onClick,
        shapes = shapes,
        colors = settingsRowColors(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .semantics { role = Role.Button }
            .testTag("settings-row"),
        supportingContent = if (!description.isNullOrBlank()) {
            { Text(description, style = MaterialTheme.typography.bodySmall) }
        } else {
            null
        },
    ) {
        Text(title, style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
internal fun InfoRow(title: String, value: String, shapes: ListItemShapes) {
    SegmentedListItem(
        shapes = shapes,
        colors = settingsRowColors(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        modifier = Modifier.fillMaxWidth(),
        overlineContent = { Text(title, style = MaterialTheme.typography.bodySmall) },
    ) {
        Text(value, style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
internal fun DangerOutlinedButton(text: String, enabled: Boolean, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        shapes = ButtonDefaults.shapes(),
        enabled = enabled,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(text, color = MaterialTheme.colorScheme.error)
    }
}
