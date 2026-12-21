package moe.flinty.oamail.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.core.os.ConfigurationCompat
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
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import moe.flinty.oamail.R
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.SessionStamp
import moe.flinty.oamail.demo.DemoAppDependencies
import moe.flinty.oamail.demo.DemoLocale
import moe.flinty.oamail.mail.MailSummary
import moe.flinty.oamail.reader.SafeBodyWebView
import moe.flinty.oamail.state.Appearance
import moe.flinty.oamail.state.ThemeMode
import moe.flinty.oamail.ui.connection.ConnectionEditorRoute
import moe.flinty.oamail.ui.mail.MailListRoute
import moe.flinty.oamail.ui.mail.MailSearchRoute
import moe.flinty.oamail.ui.mail.SearchForm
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

    /** Enters strictly offline, in-memory Demo Mode without writing credentials or touching disk. */
    fun enterDemoMode(locale: Locale = Locale.getDefault()) {}

    /** Exits Demo Mode, clears all in-memory demo state, and returns to the connection setup screen. */
    fun exitDemoMode() {}
}

/** Owns ViewModels of one identity; cleared on identity change so old content never leaks. */
class SessionScope(
    val identity: IdentityKey,
    val services: IdentityServices,
    val isDemo: Boolean = false,
) : ViewModelStoreOwner {
    override val viewModelStore: ViewModelStore = ViewModelStore()
    private val entryStores = ConcurrentHashMap<String, ScopedStoreOwner>()

    /** Non-sensitive metadata handed from list / search to the detail header while the body loads. */
    val summaries: MutableMap<String, MailSummary> = ConcurrentHashMap()

    /** In-memory 403 search:archive state shared across inline quick search and advanced search. */
    val onlineSearchDenied: MutableStateFlow<Boolean> = MutableStateFlow(false)

    /** Whether MailListScreen is currently in multi-select mode (hides floating bottom nav bar). */
    val mailSelectionActive: MutableStateFlow<Boolean> = MutableStateFlow(false)

    private val stagedSearchPrefill = AtomicReference<SearchForm?>(null)

    /** Stages a one-shot advanced-search form handoff strictly in memory (never written to SavedState). */
    fun stageSearchPrefill(form: SearchForm) {
        stagedSearchPrefill.set(form)
    }

    /** Consumes and clears any staged advanced-search prefill. */
    fun consumeSearchPrefill(): SearchForm? = stagedSearchPrefill.getAndSet(null)

    fun ownerFor(entryId: String): ViewModelStoreOwner = entryStores.getOrPut(entryId) { ScopedStoreOwner() }

    fun clearEntry(entryId: String) {
        entryStores.remove(entryId)?.viewModelStore?.clear()
    }

    fun clear() {
        entryStores.values.forEach { it.viewModelStore.clear() }
        entryStores.clear()
        summaries.clear()
        stagedSearchPrefill.set(null)
        onlineSearchDenied.value = false
        mailSelectionActive.value = false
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
    data class Connected(
        val stamp: SessionStamp,
        val scope: SessionScope,
        val activeDependencies: AppDependencies? = null,
    ) : AppState {
        val isDemo: Boolean get() = scope.isDemo
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class AppViewModel(
    private val dependencies: AppDependencies,
    private val demoDependenciesFactory: (Locale) -> DemoAppDependencies = { locale ->
        DemoAppDependencies(DemoLocale.fromLocale(locale))
    },
) : ViewModel(), SessionController {
    private val initialPreload: ColdStartPreload? = dependencies.peekColdStartPreload()
    private val preloadedAppearance = MutableStateFlow(initialPreload?.appearance)

    private var demoDependencies: DemoAppDependencies? = null
    private var scope: SessionScope? = initialPreload
        ?.takeIf { it.stamp != null && it.failure == null && it.identityServices != null }
        ?.let { SessionScope(it.stamp!!.identity, it.identityServices!!, isDemo = dependencies.isDemoMode) }

    private val stateFlow = MutableStateFlow<AppState>(resolveInitialState(initialPreload, scope))
    val state: StateFlow<AppState> = stateFlow.asStateFlow()

    private val transitionErrorFlow = MutableStateFlow<UiError?>(null)
    val transitionError: StateFlow<UiError?> = transitionErrorFlow.asStateFlow()

    private var appStartTriggeredFor: IdentityKey? = null
    private var job: Job? = null
    val wizardOwner = ScopedStoreOwner()

    val appearance: StateFlow<Appearance> = stateFlow
        .map { (it as? AppState.Connected)?.scope?.services?.settingsRepository }
        .distinctUntilChanged()
        .flatMapLatest { repository ->
            if (repository == null) {
                flowOf(preloadedAppearance.value ?: Appearance())
            } else {
                val seeded = preloadedAppearance.value
                val live = repository.observe()
                    .map { it.appearance }
                    .onEach { preloadedAppearance.value = null }
                if (seeded != null) {
                    live.onStart { emit(seeded) }.catch { emit(seeded) }
                } else {
                    live.catch { emit(Appearance()) }
                }
            }
        }
        .stateIn(
            viewModelScope,
            SharingStarted.Eagerly,
            initialPreload?.appearance ?: Appearance(),
        )

    init {
        start()
    }

    private fun resolveInitialState(
        preloaded: ColdStartPreload?,
        initialScope: SessionScope?,
    ): AppState {
        if (preloaded == null) return AppState.Restoring
        val failure = preloaded.failure
        if (failure != null) {
            return if (failure == AppFailure.KeyUnavailable) {
                AppState.KeyUnavailable
            } else {
                AppState.StartupFailed(AppFailureException(failure).toUiError())
            }
        }
        val stamp = preloaded.stamp ?: return AppState.NeedsConnection
        return if (initialScope != null) {
            AppState.Connected(stamp, initialScope)
        } else {
            AppState.Restoring
        }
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
                preloadedAppearance.value = null
                AppState.NeedsConnection
            } else {
                if (trigger) appStartTriggeredFor = stamp.identity
                val preload = dependencies.peekColdStartPreload()
                    ?.takeIf { it.stamp == stamp && it.failure == null }
                if (preload?.appearance != null && preloadedAppearance.value == null) {
                    preloadedAppearance.value = preload.appearance
                }
                val existing = scope?.takeIf { it.identity == stamp.identity && it.isDemo == dependencies.isDemoMode }
                val bound = existing ?: SessionScope(
                    stamp.identity,
                    preload?.identityServices ?: dependencies.identityServices(stamp.identity),
                    isDemo = dependencies.isDemoMode,
                )
                if (bound !== scope) {
                    scope?.clear()
                    scope = bound
                }
                AppState.Connected(stamp, bound)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: AppFailureException) {
            preloadedAppearance.value = null
            if (failure.failure == AppFailure.KeyUnavailable) AppState.KeyUnavailable else AppState.StartupFailed(failure.toUiError())
        } catch (failure: Exception) {
            preloadedAppearance.value = null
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

    private fun dropDemoDependencies() {
        demoDependencies?.close()
        demoDependencies = null
    }

    override fun connectionCommitted() {
        dropDemoDependencies()
        start()
    }

    override fun commitIdentityChange(commit: suspend () -> Unit) {
        dropScope()
        dropDemoDependencies()
        appStartTriggeredFor = null
        preloadedAppearance.value = null
        stateFlow.value = AppState.IdentityTransition
        start(before = commit)
    }

    override fun connectionRemoved() {
        dropScope()
        dropDemoDependencies()
        appStartTriggeredFor = null
        preloadedAppearance.value = null
        start()
    }

    override fun reload() {
        dropDemoDependencies()
        start()
    }

    override fun enterDemoMode(locale: Locale) {
        job?.cancel()
        job = viewModelScope.launch {
            dropScope()
            dropDemoDependencies()
            preloadedAppearance.value = null
            wizardOwner.viewModelStore.clear()
            val demo = demoDependenciesFactory(locale)
            demoDependencies = demo
            val stamp = demo.startSession(triggerAppStart = false)
            val demoScope = SessionScope(
                identity = stamp.identity,
                services = demo.identityServices(stamp.identity),
                isDemo = true,
            )
            scope = demoScope
            stateFlow.value = AppState.Connected(stamp, demoScope, activeDependencies = demo)
        }
    }

    override fun exitDemoMode() {
        job?.cancel()
        job = null
        dropScope()
        dropDemoDependencies()
        preloadedAppearance.value = null
        wizardOwner.viewModelStore.clear()
        stateFlow.value = AppState.NeedsConnection
    }

    fun resetAfterKeyUnavailable() {
        dropDemoDependencies()
        preloadedAppearance.value = null
        start(before = { dependencies.connectionRepository.resetAfterKeyUnavailable(confirm = true) })
    }

    fun consumeTransitionError() {
        transitionErrorFlow.value = null
    }

    override fun onCleared() {
        dropScope()
        dropDemoDependencies()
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
fun OAMailApp(
    dependencies: AppDependencies,
    modifier: Modifier = Modifier,
    onStartupResolved: () -> Unit = {},
) {
    val appViewModel = scopedViewModel(
        owner = checkNotNull(LocalViewModelStoreOwner.current) { "OAMailApp requires a ViewModelStoreOwner" },
        key = "oa-mail-app",
    ) { AppViewModel(dependencies) }
    val state by appViewModel.state.collectAsStateWithLifecycle()
    if (state !is AppState.Restoring) {
        SideEffect { onStartupResolved() }
    }
    val appearance by appViewModel.appearance.collectAsStateWithLifecycle()
    val transitionError by appViewModel.transitionError.collectAsStateWithLifecycle()
    val configuration = LocalConfiguration.current
    val activeLocale = remember(configuration) {
        ConfigurationCompat.getLocales(configuration).get(0) ?: Locale.getDefault()
    }
    val dark = when (appearance.theme) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }
    OAMailTheme(darkTheme = dark, dynamicColor = appearance.dynamicColor) {
        Surface(modifier = modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            val motionScheme = MaterialTheme.motionScheme
            AnimatedContent(
                targetState = state,
                modifier = Modifier.fillMaxSize(),
                contentKey = { appState ->
                    when (appState) {
                        AppState.Restoring -> "restoring"
                        AppState.IdentityTransition -> "identity-transition"
                        AppState.NeedsConnection -> "needs-connection"
                        AppState.KeyUnavailable -> "key-unavailable"
                        is AppState.StartupFailed -> "startup-failed"
                        is AppState.Connected -> if (appState.isDemo) {
                            "demo-${appState.stamp.identity}"
                        } else {
                            "connected-${appState.stamp.identity}"
                        }
                    }
                },
                transitionSpec = {
                    if (initialState is AppState.Restoring) {
                        EnterTransition.None togetherWith ExitTransition.None
                    } else {
                        (fadeIn(animationSpec = motionScheme.defaultEffectsSpec()) +
                            scaleIn(animationSpec = motionScheme.defaultSpatialSpec(), initialScale = 0.98f))
                            .togetherWith(fadeOut(animationSpec = motionScheme.fastEffectsSpec()))
                            .using(SizeTransform(clip = false))
                    }
                },
                label = "app-state-transition",
            ) { current ->
                when (current) {
                    AppState.Restoring -> DelayedRestoringScreen()
                    AppState.IdentityTransition -> ProgressScreen(message = R.string.app_identity_transition)
                    AppState.NeedsConnection -> ConnectionEditorRoute(
                        dependencies = dependencies,
                        owner = appViewModel.wizardOwner,
                        controller = appViewModel,
                        currentIdentity = null,
                        startWithCertificate = false,
                        onClose = null,
                        onEnterDemoMode = { appViewModel.enterDemoMode(activeLocale) },
                    )
                    AppState.KeyUnavailable -> KeyUnavailableScreen(onReset = appViewModel::resetAfterKeyUnavailable)
                    is AppState.StartupFailed -> StartupFailedScreen(current.error, onRetry = appViewModel::reload)
                    is AppState.Connected -> ConnectedShell(
                        dependencies = current.activeDependencies ?: dependencies,
                        connected = current,
                        controller = appViewModel,
                    )
                }
            }
            transitionError?.let { error ->
                AlertDialog(
                    onDismissRequest = appViewModel::consumeTransitionError,
                    confirmButton = {
                        TextButton(
                            onClick = appViewModel::consumeTransitionError,
                            shapes = ButtonDefaults.shapes(),
                        ) { Text(stringResource(R.string.action_ok)) }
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
    val context = LocalContext.current
    LaunchedEffect(Unit) {
        SafeBodyWebView.warmUp(context)
    }

    val navigation = rememberSaveable(scope.identity, saver = AppNavigationState.saver(scope.identity)) {
        AppNavigationState()
    }
    val holder = rememberSaveableStateHolder()

    val snapshot = navigation.snapshot
    val mailSelectionActive by scope.mailSelectionActive.collectAsStateWithLifecycle()
    val motionScheme = MaterialTheme.motionScheme
    val colorScheme = MaterialTheme.colorScheme
    val rootCanvasBackdrop = if (colorScheme.surface.luminance() < 0.5f) {
        colorScheme.surfaceContainerLowest
    } else {
        colorScheme.surfaceContainer
    }
    val mailLabel = stringResource(R.string.nav_mail)
    val settingsLabel = stringResource(R.string.nav_settings)
    val navItems = remember(mailLabel, settingsLabel) {
        RootTab.entries.map { tab ->
            when (tab) {
                RootTab.MAIL -> GoogleNavBarItem(
                    iconRes = R.drawable.ic_mail,
                    label = mailLabel,
                )
                RootTab.SETTINGS -> GoogleNavBarItem(
                    iconRes = R.drawable.ic_settings,
                    label = settingsLabel,
                )
            }
        }
    }

    PredictiveBackHost(
        targetState = snapshot,
        contentKey = { it.contentKey },
        enabled = navigation.canGoBack,
        peekTarget = navigation::peekBack,
        onCommitBack = {
            navigation.back()
            navigation.snapshot
        },
        standardDirection = { from, to ->
            when (to.transition) {
                NavTransition.PUSH -> StandardTransitionDirection.PUSH
                NavTransition.POP -> StandardTransitionDirection.POP
                NavTransition.TAB_SWITCH ->
                    if (to.tab.ordinal >= from.tab.ordinal) {
                        StandardTransitionDirection.TAB_FORWARD
                    } else {
                        StandardTransitionDirection.TAB_BACKWARD
                    }
            }
        },
        key = scope.identity,
        modifier = Modifier.fillMaxSize(),
        incomingBackdropColor = rootCanvasBackdrop,
        cardBackgroundColor = colorScheme.background,
        betweenLayersOverlay = { hostState ->
            val bottomBarState = if (hostState.isPredictiveBack && hostState.incomingState != null) {
                hostState.incomingState
            } else {
                hostState.currentState
            }
            val suppressAnimation = hostState.isPredictiveBack || hostState.justFinishedPredictiveBack
            val hideBottomBarForSelection = bottomBarState.tab == RootTab.MAIL && mailSelectionActive
            AnimatedVisibility(
                visible = bottomBarState.entry == null && !hideBottomBarForSelection,
                modifier = Modifier.align(Alignment.BottomCenter),
                enter = if (suppressAnimation) {
                    EnterTransition.None
                } else {
                    slideInVertically(animationSpec = motionScheme.fastSpatialSpec()) { it } +
                        fadeIn(animationSpec = motionScheme.fastEffectsSpec())
                },
                exit = if (suppressAnimation) {
                    ExitTransition.None
                } else {
                    slideOutVertically(animationSpec = motionScheme.fastSpatialSpec()) { it } +
                        fadeOut(animationSpec = motionScheme.fastEffectsSpec())
                },
            ) {
                GoogleBottomNavBar(
                    items = navItems,
                    selectedIndex = RootTab.entries.indexOf(bottomBarState.tab),
                    onTabChange = { index ->
                        RootTab.entries.getOrNull(index)?.let(navigation::selectTab)
                    },
                )
            }
        },
    ) { target ->
        val entry = target.entry
        if (entry == null) {
            holder.SaveableStateProvider("root-${target.tab.name}") {
                CompositionLocalProvider(LocalViewModelStoreOwner provides scope) {
                    when (target.tab) {
                        RootTab.MAIL -> MailListRoute(dependencies, scope, navigation, controller)
                        RootTab.SETTINGS -> SettingsRoute(dependencies, scope, controller, navigation)
                    }
                }
            }
        } else {
            EntryHost(entry, scope, navigation, holder) { owner ->
                when (val route = entry.route) {
                    is AppRoute.MailDetail -> MailDetailRoute(dependencies, scope, owner, route.key, navigation)
                    AppRoute.MailSearch -> MailSearchRoute(dependencies, scope, owner, navigation)
                    is AppRoute.SettingPage -> SettingCategoryRoute(
                        route.category, dependencies, scope, owner, controller, navigation,
                    )
                    AppRoute.ImagePermissions -> ImagePermissionsRoute(scope, owner, navigation)
                    AppRoute.ConnectionEditor, AppRoute.CertificateImport -> if (scope.isDemo) {
                        LaunchedEffect(entry.id) { controller.exitDemoMode() }
                    } else {
                        ConnectionEditorRoute(
                            dependencies = dependencies,
                            owner = owner,
                            controller = controller,
                            currentIdentity = scope.identity,
                            startWithCertificate = route == AppRoute.CertificateImport,
                            onClose = { navigation.popEntry(entry.id) },
                        )
                    }
                    is AppRoute.Root -> Unit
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

private const val RESTORING_PROGRESS_DELAY_MILLIS = 1_500L

@Composable
private fun DelayedRestoringScreen() {
    var showProgress by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(RESTORING_PROGRESS_DELAY_MILLIS)
        showProgress = true
    }
    if (showProgress) {
        ProgressScreen(message = R.string.app_restoring)
    } else {
        Box(Modifier.fillMaxSize())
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
        Button(onClick = onRetry, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.action_retry)) }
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
        Button(
            onClick = { confirming = true },
            shapes = ButtonDefaults.shapes(),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.key_unavailable_reset))
        }
    }
    if (confirming) {
        AlertDialog(
            onDismissRequest = { confirming = false },
            title = { Text(stringResource(R.string.key_unavailable_confirm_title)) },
            text = { Text(stringResource(R.string.key_unavailable_confirm_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirming = false
                        onReset()
                    },
                    shapes = ButtonDefaults.shapes(),
                ) { Text(stringResource(R.string.key_unavailable_confirm_action)) }
            },
            dismissButton = {
                TextButton(
                    onClick = { confirming = false },
                    shapes = ButtonDefaults.shapes(),
                ) { Text(stringResource(R.string.action_cancel)) }
            },
        )
    }
}
