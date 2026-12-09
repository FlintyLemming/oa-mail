package moe.flinty.oamail.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import moe.flinty.oamail.R
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.SessionStamp
import moe.flinty.oamail.mail.MailSummary
import moe.flinty.oamail.state.Appearance
import moe.flinty.oamail.state.ThemeMode
import moe.flinty.oamail.ui.connection.ConnectionEditorRoute
import moe.flinty.oamail.ui.mail.MailListRoute
import moe.flinty.oamail.ui.mail.MailSearchRoute
import moe.flinty.oamail.ui.reader.MailDetailRoute
import moe.flinty.oamail.ui.settings.ImagePermissionsRoute
import moe.flinty.oamail.ui.settings.SettingCategoryRoute
import moe.flinty.oamail.ui.settings.SettingsRoute
import moe.flinty.oamail.ui.theme.OAMailTheme

/** App-level transitions requested by connection and settings screens. */
interface SessionController {
    /** Same-identity commits and first connections: re-bind the session without dropping state. */
    fun connectionCommitted()

    /** Identity replacement: hides old content first, then runs [commit] outside any page scope. */
    fun commitIdentityChange(commit: suspend () -> Unit)

    fun connectionRemoved()

    fun reload()
}

/** Owns ViewModels of one identity; cleared on identity change so old content never leaks. */
class SessionScope(val identity: IdentityKey, val services: IdentityServices) : ViewModelStoreOwner {
    override val viewModelStore: ViewModelStore = ViewModelStore()
    private val entryStores = ConcurrentHashMap<String, ScopedStoreOwner>()

    /** Non-sensitive metadata handed from list / search to the detail header while the body loads. */
    val summaries: MutableMap<String, MailSummary> = ConcurrentHashMap()

    fun ownerFor(entryId: String): ViewModelStoreOwner = entryStores.getOrPut(entryId) { ScopedStoreOwner() }

    fun clearEntry(entryId: String) {
        entryStores.remove(entryId)?.viewModelStore?.clear()
    }

    fun clear() {
        entryStores.values.forEach { it.viewModelStore.clear() }
        entryStores.clear()
        summaries.clear()
        viewModelStore.clear()
    }
}

class ScopedStoreOwner : ViewModelStoreOwner {
    override val viewModelStore: ViewModelStore = ViewModelStore()
}

sealed interface AppState {
    data object Restoring : AppState
    data object NeedsConnection : AppState
    data object IdentityTransition : AppState
    data object KeyUnavailable : AppState
    data class StartupFailed(val error: UiError) : AppState
    data class Connected(val stamp: SessionStamp, val scope: SessionScope) : AppState
}

@OptIn(ExperimentalCoroutinesApi::class)
class AppViewModel(private val dependencies: AppDependencies) : ViewModel(), SessionController {
    private val stateFlow = MutableStateFlow<AppState>(AppState.Restoring)
    val state: StateFlow<AppState> = stateFlow.asStateFlow()

    private val transitionErrorFlow = MutableStateFlow<UiError?>(null)
    val transitionError: StateFlow<UiError?> = transitionErrorFlow.asStateFlow()

    private var scope: SessionScope? = null
    private var appStartTriggeredFor: IdentityKey? = null
    private var job: Job? = null
    val wizardOwner = ScopedStoreOwner()

    val appearance: StateFlow<Appearance> = stateFlow
        .map { (it as? AppState.Connected)?.scope?.services?.settingsRepository }
        .flatMapLatest { repository ->
            repository?.observe()?.map { it.appearance }?.catch { emit(Appearance()) } ?: flowOf(Appearance())
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, Appearance())

    init {
        start()
    }

    private fun start(before: suspend () -> Unit = {}) {
        job?.cancel()
        job = viewModelScope.launch {
            try {
                before()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                transitionErrorFlow.value = failure.toUiError()
            }
            resolve()
        }
    }

    private suspend fun resolve() {
        val next = try {
            val identityHint = (stateFlow.value as? AppState.Connected)?.stamp?.identity ?: scope?.identity
            val trigger = appStartTriggeredFor == null || appStartTriggeredFor != identityHint
            val stamp = dependencies.startSession(triggerAppStart = trigger)
            if (stamp == null) {
                AppState.NeedsConnection
            } else {
                if (trigger) appStartTriggeredFor = stamp.identity
                val existing = scope?.takeIf { it.identity == stamp.identity }
                val bound = existing ?: SessionScope(stamp.identity, dependencies.identityServices(stamp.identity))
                if (bound !== scope) {
                    scope?.clear()
                    scope = bound
                }
                AppState.Connected(stamp, bound)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: AppFailureException) {
            if (failure.failure == AppFailure.KeyUnavailable) AppState.KeyUnavailable else AppState.StartupFailed(failure.toUiError())
        } catch (failure: Exception) {
            AppState.StartupFailed(failure.toUiError())
        }
        if (next !is AppState.Connected) dropScope()
        if (next !is AppState.NeedsConnection) wizardOwner.viewModelStore.clear()
        stateFlow.value = next
    }

    private fun dropScope() {
        scope?.clear()
        scope = null
    }

    override fun connectionCommitted() {
        start()
    }

    override fun commitIdentityChange(commit: suspend () -> Unit) {
        dropScope()
        appStartTriggeredFor = null
        stateFlow.value = AppState.IdentityTransition
        start(before = commit)
    }

    override fun connectionRemoved() {
        dropScope()
        appStartTriggeredFor = null
        start()
    }

    override fun reload() {
        start()
    }

    fun resetAfterKeyUnavailable() {
        start(before = { dependencies.connectionRepository.resetAfterKeyUnavailable(confirm = true) })
    }

    fun consumeTransitionError() {
        transitionErrorFlow.value = null
    }

    override fun onCleared() {
        dropScope()
        wizardOwner.viewModelStore.clear()
    }
}

/** Creates (or reuses) a ViewModel in an explicit store; no reflection-based default factory. */
@Composable
inline fun <reified VM : ViewModel> scopedViewModel(
    owner: ViewModelStoreOwner,
    key: String? = null,
    noinline create: () -> VM,
): VM = viewModel(
    viewModelStoreOwner = owner,
    key = key,
    factory = viewModelFactory { initializer { create() } },
)

@Composable
fun OAMailApp(dependencies: AppDependencies, modifier: Modifier = Modifier) {
    val appViewModel = scopedViewModel(
        owner = checkNotNull(LocalViewModelStoreOwner.current) { "OAMailApp requires a ViewModelStoreOwner" },
        key = "oa-mail-app",
    ) { AppViewModel(dependencies) }
    val state by appViewModel.state.collectAsStateWithLifecycle()
    val appearance by appViewModel.appearance.collectAsStateWithLifecycle()
    val transitionError by appViewModel.transitionError.collectAsStateWithLifecycle()
    val dark = when (appearance.theme) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }
    OAMailTheme(darkTheme = dark, dynamicColor = appearance.dynamicColor) {
        Surface(modifier = modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            when (val current = state) {
                AppState.Restoring, AppState.IdentityTransition -> ProgressScreen(
                    message = if (current == AppState.IdentityTransition) {
                        R.string.app_identity_transition
                    } else {
                        R.string.app_restoring
                    },
                )
                AppState.NeedsConnection -> ConnectionEditorRoute(
                    dependencies = dependencies,
                    owner = appViewModel.wizardOwner,
                    controller = appViewModel,
                    currentIdentity = null,
                    startWithCertificate = false,
                    onClose = null,
                )
                AppState.KeyUnavailable -> KeyUnavailableScreen(onReset = appViewModel::resetAfterKeyUnavailable)
                is AppState.StartupFailed -> StartupFailedScreen(current.error, onRetry = appViewModel::reload)
                is AppState.Connected -> ConnectedShell(dependencies, current, appViewModel)
            }
            transitionError?.let { error ->
                AlertDialog(
                    onDismissRequest = appViewModel::consumeTransitionError,
                    confirmButton = {
                        TextButton(onClick = appViewModel::consumeTransitionError) { Text(stringResource(R.string.action_ok)) }
                    },
                    title = { Text(stringResource(R.string.connection_commit_failed)) },
                    text = { Text(stringResource(error.messageRes)) },
                )
            }
        }
    }
}

@Composable
private fun ConnectedShell(
    dependencies: AppDependencies,
    connected: AppState.Connected,
    controller: SessionController,
) {
    val scope = connected.scope
    val navigation = rememberSaveable(scope.identity, saver = AppNavigationState.saver(scope.identity)) {
        AppNavigationState()
    }
    val holder = rememberSaveableStateHolder()
    BackHandler(enabled = navigation.canGoBack) { navigation.back() }

    val current = navigation.current
    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        bottomBar = {
            if (current == null) {
                NavigationBar {
                    RootTab.entries.forEach { tab ->
                        val label = stringResource(if (tab == RootTab.MAIL) R.string.nav_mail else R.string.nav_settings)
                        NavigationBarItem(
                            selected = navigation.rootTab == tab,
                            onClick = { navigation.selectTab(tab) },
                            icon = {
                                Icon(
                                    painterResource(if (tab == RootTab.MAIL) R.drawable.ic_mail else R.drawable.ic_settings),
                                    contentDescription = null,
                                )
                            },
                            label = { Text(label) },
                        )
                    }
                }
            }
        },
    ) { padding ->
        Box(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .consumeWindowInsets(padding),
        ) {
            if (current == null) {
                holder.SaveableStateProvider("root-${navigation.rootTab.name}") {
                    CompositionLocalProvider(LocalViewModelStoreOwner provides scope) {
                        when (navigation.rootTab) {
                            RootTab.MAIL -> MailListRoute(dependencies, scope, navigation)
                            RootTab.SETTINGS -> SettingsRoute(dependencies, scope, controller, navigation)
                        }
                    }
                }
            } else {
                EntryHost(current, scope, navigation, holder) { owner ->
                    when (val route = current.route) {
                        is AppRoute.MailDetail -> MailDetailRoute(dependencies, scope, owner, route.key, navigation)
                        AppRoute.MailSearch -> MailSearchRoute(dependencies, scope, owner, navigation)
                        is AppRoute.SettingPage -> SettingCategoryRoute(
                            route.category, dependencies, scope, owner, controller, navigation,
                        )
                        AppRoute.ImagePermissions -> ImagePermissionsRoute(scope, owner, navigation)
                        AppRoute.ConnectionEditor, AppRoute.CertificateImport -> ConnectionEditorRoute(
                            dependencies = dependencies,
                            owner = owner,
                            controller = controller,
                            currentIdentity = scope.identity,
                            startWithCertificate = route == AppRoute.CertificateImport,
                            onClose = { navigation.popEntry(current.id) },
                        )
                        is AppRoute.Root -> Unit
                    }
                }
            }
        }
    }
}

/** Keeps an entry's ViewModels across configuration changes and clears them once popped. */
@Composable
private fun EntryHost(
    entry: BackStackEntry,
    scope: SessionScope,
    navigation: AppNavigationState,
    holder: SaveableStateHolder,
    content: @Composable (ViewModelStoreOwner) -> Unit,
) {
    val owner = remember(entry.id) { scope.ownerFor(entry.id) }
    DisposableEffect(entry.id) {
        onDispose {
            if (!navigation.contains(entry.id)) {
                scope.clearEntry(entry.id)
                holder.removeState(entry.id)
            }
        }
    }
    holder.SaveableStateProvider(entry.id) {
        CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
            content(owner)
        }
    }
}

@Composable
private fun ProgressScreen(message: Int) {
    Column(
        Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            stringResource(R.string.app_name),
            style = MaterialTheme.typography.headlineMedium,
            modifier = Modifier.semantics { heading() },
        )
        Spacer(Modifier.height(24.dp))
        CircularProgressIndicator()
        Spacer(Modifier.height(16.dp))
        Text(stringResource(message), style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
    }
}

@Composable
private fun StartupFailedScreen(error: UiError, onRetry: () -> Unit) {
    Column(
        Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            stringResource(R.string.app_name),
            style = MaterialTheme.typography.headlineMedium,
            modifier = Modifier.semantics { heading() },
        )
        Spacer(Modifier.height(16.dp))
        Text(stringResource(R.string.app_startup_failed), style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(8.dp))
        Text(stringResource(error.messageRes), textAlign = TextAlign.Center)
        Spacer(Modifier.height(24.dp))
        Button(onClick = onRetry) { Text(stringResource(R.string.action_retry)) }
    }
}

@Composable
private fun KeyUnavailableScreen(onReset: () -> Unit) {
    var confirming by remember { mutableStateOf(false) }
    Column(
        Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            stringResource(R.string.app_name),
            style = MaterialTheme.typography.headlineMedium,
            modifier = Modifier.semantics { heading() },
        )
        Spacer(Modifier.height(16.dp))
        Text(stringResource(R.string.key_unavailable_title), style = MaterialTheme.typography.titleLarge)
        Spacer(Modifier.height(8.dp))
        Text(stringResource(R.string.key_unavailable_body))
        Spacer(Modifier.height(24.dp))
        Button(onClick = { confirming = true }, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.key_unavailable_reset))
        }
    }
    if (confirming) {
        AlertDialog(
            onDismissRequest = { confirming = false },
            title = { Text(stringResource(R.string.key_unavailable_confirm_title)) },
            text = { Text(stringResource(R.string.key_unavailable_confirm_body)) },
            confirmButton = {
                TextButton(onClick = {
                    confirming = false
                    onReset()
                }) { Text(stringResource(R.string.key_unavailable_confirm_action)) }
            },
            dismissButton = { TextButton(onClick = { confirming = false }) { Text(stringResource(R.string.action_cancel)) } },
        )
    }
}
