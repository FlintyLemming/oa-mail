package moe.flinty.oamail.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import moe.flinty.oamail.R
import moe.flinty.oamail.attachment.AttachmentExporter
import moe.flinty.oamail.attachment.AttachmentRepository
import moe.flinty.oamail.attachment.ShareLeaseStore
import moe.flinty.oamail.cache.CacheMaintenance
import moe.flinty.oamail.cache.CacheUsage
import moe.flinty.oamail.cache.MIB
import moe.flinty.oamail.connection.ConnectionRepository
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.AttachmentPresence
import moe.flinty.oamail.core.FetchPriority
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.core.ReadStatus
import moe.flinty.oamail.core.SessionStamp
import moe.flinty.oamail.mail.ArchivePage
import moe.flinty.oamail.mail.BatchDeleteResult
import moe.flinty.oamail.mail.DefaultMailRepository
import moe.flinty.oamail.mail.FetchedMime
import moe.flinty.oamail.mail.ListQuery
import moe.flinty.oamail.mail.MailDeleteFailureReason
import moe.flinty.oamail.mail.MailRepository
import moe.flinty.oamail.mail.MailSummary
import moe.flinty.oamail.mail.MailWindow
import moe.flinty.oamail.mail.MetadataCompleteness
import moe.flinty.oamail.mail.OpenArchiverApi
import moe.flinty.oamail.mail.PreloadedCachedPage
import moe.flinty.oamail.mail.RemotePullPhase
import moe.flinty.oamail.mail.RemotePullProgress
import moe.flinty.oamail.mail.RemotePullResult
import moe.flinty.oamail.mail.RemotePullStatus
import moe.flinty.oamail.mail.SearchPage
import moe.flinty.oamail.mail.SearchQuery
import moe.flinty.oamail.mail.SearchRepository
import moe.flinty.oamail.mail.SearchResult
import moe.flinty.oamail.mail.SearchScope
import moe.flinty.oamail.mail.SourceSummary
import moe.flinty.oamail.prefetch.NetworkEligibilityProvider
import moe.flinty.oamail.prefetch.NetworkSnapshot
import moe.flinty.oamail.prefetch.PrefetchScheduler
import moe.flinty.oamail.prefetch.PrefetchStatusSnapshot
import moe.flinty.oamail.prefetch.TriggerReason
import moe.flinty.oamail.reader.BodyRepository
import moe.flinty.oamail.reader.ExternalImagePolicy
import moe.flinty.oamail.reader.ReadingSession
import moe.flinty.oamail.state.Appearance
import moe.flinty.oamail.state.BatchUndoReadToken
import moe.flinty.oamail.state.ImagePermissionStore
import moe.flinty.oamail.state.PrefetchPolicy
import moe.flinty.oamail.state.ReadFacts
import moe.flinty.oamail.state.ReadRecordEntity
import moe.flinty.oamail.state.ReadStateStore
import moe.flinty.oamail.state.ReadingDensity
import moe.flinty.oamail.state.SettingsRepository
import moe.flinty.oamail.state.SettingsSnapshot
import moe.flinty.oamail.state.ThemeMode
import moe.flinty.oamail.state.UndoReadToken
import moe.flinty.oamail.state.resolveReadStatus
import moe.flinty.oamail.ui.mail.MailListEvent
import moe.flinty.oamail.ui.mail.MailListTopPrepend
import moe.flinty.oamail.ui.mail.MailListUiState
import moe.flinty.oamail.ui.mail.MailListViewModel
import moe.flinty.oamail.ui.mail.MailSearchViewModel
import moe.flinty.oamail.ui.mail.MailSyncStatus
import moe.flinty.oamail.ui.mail.QuickSearchFallbackReason
import moe.flinty.oamail.ui.mail.SearchForm
import moe.flinty.oamail.ui.mail.SyncTriggerSource
import moe.flinty.oamail.ui.mail.detectPrependedMailIds
import moe.flinty.oamail.ui.mail.isEligibleForNetworkAutoRetry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MailListViewModelTest {
    private val testDispatcher = StandardTestDispatcher()
    private val viewModelStore = ViewModelStore()
    private val identity = IdentityKey("https://archive.example/api/v1/", "user-1")
    private var vmCounter = 0

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        viewModelStore.clear()
        Dispatchers.resetMain()
    }

    private fun createMailListVm(
        mailRepository: FakeUnitMailRepository,
        readStateStore: ReadStateStore = NoOpReadStateStore(),
        prefetchScheduler: RecordingPrefetchScheduler = RecordingPrefetchScheduler(),
        stampProvider: () -> SessionStamp? = { SessionStamp(identity, 1L) },
        loadPreviews: suspend (List<String>) -> Map<String, String> = { emptyMap() },
        searchRepository: SearchRepository? = null,
        networkEligibilityProvider: NetworkEligibilityProvider? = null,
        sessionFlow: MutableStateFlow<SessionStamp?>? = null,
        sharedOnlineDenied: MutableStateFlow<Boolean> = MutableStateFlow(false),
        clockMillis: () -> Long = { 1_700_000_100_000L },
        recentSyncDurationMillis: Long = 2_500L,
        networkRetryDebounceMillis: Long = 800L,
    ): MailListViewModel {
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = MailListViewModel(
                mailRepository = mailRepository,
                readStateStore = readStateStore,
                prefetchScheduler = prefetchScheduler,
                currentStamp = stampProvider,
                loadPreviews = loadPreviews,
                searchRepository = searchRepository,
                networkEligibilityProvider = networkEligibilityProvider,
                sessionFlow = sessionFlow,
                sharedOnlineDenied = sharedOnlineDenied,
                clockMillis = clockMillis,
                recentSyncDurationMillis = recentSyncDurationMillis,
                networkRetryDebounceMillis = networkRetryDebounceMillis,
            ) as T
        }
        return ViewModelProvider.create(viewModelStore, factory)["mail-list-${++vmCounter}", MailListViewModel::class.java]
    }

    private fun createSearchVm(
        searchRepository: SearchRepository,
        readStateStore: ReadStateStore? = NoOpReadStateStore(),
        loadSources: suspend () -> List<SourceSummary> = { emptyList() },
        initialForm: SearchForm = SearchForm(),
        sharedOnlineDenied: MutableStateFlow<Boolean>? = null,
    ): MailSearchViewModel {
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = MailSearchViewModel(
                searchRepository = searchRepository,
                readStateStore = readStateStore,
                loadSources = loadSources,
                initialForm = initialForm,
                sharedOnlineDenied = sharedOnlineDenied,
            ) as T
        }
        return ViewModelProvider.create(viewModelStore, factory)["mail-search-${++vmCounter}", MailSearchViewModel::class.java]
    }

    private fun mail(
        id: String,
        sourceId: String = "11111111-2222-3333-4444-555555555555",
        subject: String = "Subject $id",
        sentSeconds: Long = 1_700_000_000L,
    ): MailSummary = MailSummary(
        key = MailKey(identity, id),
        sourceId = sourceId,
        subject = subject,
        senderAddress = "alice@mail.example",
        senderName = "Alice",
        recipients = listOf("me@mail.example"),
        sentAt = Instant.ofEpochSecond(sentSeconds),
        archivedAt = Instant.ofEpochSecond(sentSeconds),
        sizeBytes = 1_024L,
        storagePath = null,
        attachments = AttachmentPresence.NO,
        completeness = MetadataCompleteness.LIST,
    )

    @Test
    fun coldStartRendersAllCachedRowsImmediatelyBeforeSlowRemoteSyncAndDecaysRecentBadgeAfter2500ms() = runTest(testDispatcher) {
        val gate = CompletableDeferred<Unit>()
        val cached = listOf(mail("cached-ready", sentSeconds = 200), mail("cached-meta", sentSeconds = 100))
        val remote = listOf(mail("remote-new", sentSeconds = 300), mail("cached-ready", sentSeconds = 200))
        val persistedSyncAt = 1_700_000_005_000L
        var nowMillis = 1_700_000_100_000L

        val repo = FakeUnitMailRepository(
            cachedItems = cached,
            onlineItems = remote,
            persistedLastSyncedAtMillis = persistedSyncAt,
            refreshGate = gate,
        )
        val prefetch = RecordingPrefetchScheduler()

        val vm = createMailListVm(
            mailRepository = repo,
            prefetchScheduler = prefetch,
            clockMillis = { nowMillis },
        )

        // Advance current work without completing remote sync gate.
        runCurrent()

        val duringSync = vm.state.value
        assertTrue("Cached rows must mark list initialized immediately", duringSync.initialized)
        assertEquals(listOf("cached-ready", "cached-meta"), duringSync.items.map { it.key.id })
        assertEquals(
            MailSyncStatus.Syncing(SyncTriggerSource.AUTO, lastSyncedAtMillis = persistedSyncAt),
            duringSync.syncStatus,
        )
        assertFalse("Silent cold-start sync with cached rows must not spin pull-to-refresh", duringSync.loading)

        // Complete remote sync and verify Synced(recent = true).
        gate.complete(Unit)
        runCurrent()

        val afterSync = vm.state.value
        assertEquals(listOf("remote-new", "cached-ready"), afterSync.items.map { it.key.id })
        assertEquals(
            MailSyncStatus.Synced(syncedAtMillis = nowMillis, recent = true),
            afterSync.syncStatus,
        )
        assertTrue("Auto cold-start sync must not trigger manual prefetch", prefetch.triggers.isEmpty())

        // Still recent just before 2,500ms.
        advanceTimeBy(2_499L)
        runCurrent()
        assertEquals(
            MailSyncStatus.Synced(syncedAtMillis = nowMillis, recent = true),
            vm.state.value.syncStatus,
        )

        // Decays to recent = false at 2,500ms.
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(
            MailSyncStatus.Synced(syncedAtMillis = nowMillis, recent = false),
            vm.state.value.syncStatus,
        )
    }

    @Test
    fun emptyCacheFirstConnectStaysUninitializedUntilSyncCompletesOrFails() = runTest(testDispatcher) {
        val gate = CompletableDeferred<Unit>()
        val repo = FakeUnitMailRepository(
            cachedItems = emptyList(),
            onlineItems = listOf(mail("first-remote")),
            persistedLastSyncedAtMillis = null,
            refreshGate = gate,
        )
        val vm = createMailListVm(mailRepository = repo)
        runCurrent()

        assertFalse("Empty cache must stay uninitialized while first sync is in flight", vm.state.value.initialized)
        assertTrue(vm.state.value.items.isEmpty())
        assertTrue(vm.state.value.loading)

        gate.complete(Unit)
        runCurrent()

        assertTrue(vm.state.value.initialized)
        assertFalse(vm.state.value.loading)
        assertEquals(listOf("first-remote"), vm.state.value.items.map { it.key.id })
        assertTrue(vm.state.value.syncStatus is MailSyncStatus.Synced)

        // Empty cache + immediate failure settles initialized = true with Offline status.
        val failingRepo = FakeUnitMailRepository(
            cachedItems = emptyList(),
            refreshFailure = AppFailure.Network,
        )
        val failingVm = createMailListVm(mailRepository = failingRepo)
        runCurrent()

        assertTrue(failingVm.state.value.initialized)
        assertFalse(failingVm.state.value.loading)
        assertTrue(failingVm.state.value.items.isEmpty())
        assertTrue(failingVm.state.value.offline)
        assertEquals(MailSyncStatus.Offline(lastSyncedAtMillis = null), failingVm.state.value.syncStatus)
    }

    @Test
    fun offlineColdStartShowsAllCachedRowsAndPaginatesWithoutClearing() = runTest(testDispatcher) {
        val cached = (1..65).map { idx -> mail("c-$idx", sentSeconds = 1_700_000_000L - idx) }
        val lastSync = 1_700_000_005_000L
        val repo = FakeUnitMailRepository(
            cachedItems = cached,
            persistedLastSyncedAtMillis = lastSync,
            refreshFailure = AppFailure.Network,
        )
        val vm = createMailListVm(mailRepository = repo)
        runCurrent()

        val afterInit = vm.state.value
        assertTrue(afterInit.initialized)
        assertTrue(afterInit.offline)
        assertEquals(50, afterInit.items.size)
        assertFalse(afterInit.endReached)
        assertEquals(MailSyncStatus.Offline(lastSyncedAtMillis = lastSync), afterInit.syncStatus)
        assertEquals(listOf(0 to 50), repo.readAllCachedCalls)

        // Paginate offline: must read page 2 from readAllCachedPage(offset = 50), NEVER online loadNext().
        vm.loadNext()
        runCurrent()

        val afterPage2 = vm.state.value
        assertEquals(65, afterPage2.items.size)
        assertTrue(afterPage2.endReached)
        assertEquals(listOf(0 to 50, 50 to 50), repo.readAllCachedCalls)
        assertEquals(0, repo.loadNextCalls.get())
    }

    @Test
    fun allNonNetworkErrorsPreserveCachedListAndMapToExpectedSyncStatus() = runTest(testDispatcher) {
        val cached = listOf(mail("cached-1"), mail("cached-2"))
        val lastSync = 1_700_000_001_000L
        val failures = listOf(
            AppFailure.Server to true,
            AppFailure.Gateway to true,
            AppFailure.RateLimited(null) to true,
            AppFailure.ServerTls to false,
            AppFailure.ClientTlsUncertain to false,
            AppFailure.Authentication to false,
            AppFailure.CapabilityDenied to false,
        )

        for ((failure, expectedRetryEligible) in failures) {
            val repo = FakeUnitMailRepository(
                cachedItems = cached,
                persistedLastSyncedAtMillis = lastSync,
                refreshFailure = failure,
            )
            val vm = createMailListVm(mailRepository = repo)
            runCurrent()

            val state = vm.state.value
            assertEquals("Cached items must never be cleared on $failure", listOf("cached-1", "cached-2"), state.items.map { it.key.id })
            assertTrue(state.initialized)
            assertFalse(state.loading)

            val status = state.syncStatus
            assertEquals("lastSyncedAtMillis must be preserved on $failure", lastSync, status.lastSyncedAtMillis)
            if (failure == AppFailure.Authentication) {
                assertEquals(MailSyncStatus.AuthRequired(lastSync), status)
            } else {
                assertTrue("Expected MailSyncStatus.Error for $failure, was $status", status is MailSyncStatus.Error)
                assertEquals(failure, (status as MailSyncStatus.Error).error.failure)
            }
            assertEquals(
                "Auto-retry eligibility mismatch for $failure",
                expectedRetryEligible,
                status.isEligibleForNetworkAutoRetry(),
            )
        }

        // Verify non-retryable helper statuses explicitly.
        assertFalse(MailSyncStatus.Syncing(SyncTriggerSource.AUTO, null).isEligibleForNetworkAutoRetry())
        assertFalse(MailSyncStatus.Synced(1L, recent = false).isEligibleForNetworkAutoRetry())
        assertFalse(MailSyncStatus.Error(AppFailureException(AppFailure.Redirect).toUiError(), null).isEligibleForNetworkAutoRetry())
        assertFalse(MailSyncStatus.Error(AppFailureException(AppFailure.KeyUnavailable).toUiError(), null).isEligibleForNetworkAutoRetry())
        assertTrue(MailSyncStatus.Offline(null).isEligibleForNetworkAutoRetry())
        assertTrue(MailSyncStatus.PartialFailure(1, null).isEligibleForNetworkAutoRetry())
    }

    @Test
    fun partialFailureRetryUsesRetryFailedNotFullRefreshAndAutoRecoversOnConnectedEdge() = runTest(testDispatcher) {
        val persistedSync = 1_700_000_000_000L
        var nowMillis = 1_700_000_050_000L
        val network = FakeUnitNetworkProvider(
            NetworkSnapshot(connected = false, validated = false, wifi = false, metered = true),
        )
        val repo = FakeUnitMailRepository(
            onlineItems = listOf(mail("m1")),
            failedSources = setOf("src-2"),
            persistedLastSyncedAtMillis = persistedSync,
        )
        val prefetch = RecordingPrefetchScheduler()

        val vm = createMailListVm(
            mailRepository = repo,
            prefetchScheduler = prefetch,
            networkEligibilityProvider = network,
            clockMillis = { nowMillis },
        )
        runCurrent()

        assertEquals(1, repo.refreshCalls.get())
        assertEquals(0, repo.retryFailedCalls.get())
        assertEquals(
            MailSyncStatus.PartialFailure(failedCount = 1, lastSyncedAtMillis = persistedSync),
            vm.state.value.syncStatus,
        )
        assertEquals(setOf("src-2"), vm.state.value.partialSources)

        // Manual retryFailedSources must invoke retryFailed(), NOT refresh().
        repo.failedSources = emptySet()
        repo.onlineItems = listOf(mail("m1"), mail("m2"))
        vm.retryFailedSources()
        runCurrent()

        assertEquals(1, repo.refreshCalls.get())
        assertEquals(1, repo.retryFailedCalls.get())
        assertEquals(MailSyncStatus.Synced(nowMillis, recent = true), vm.state.value.syncStatus)
        assertEquals(listOf("m1", "m2"), vm.state.value.items.map { it.key.id })
        assertTrue(prefetch.triggers.isEmpty())

        // Re-enter PartialFailure via refresh, then verify network connected rising edge uses retryFailed().
        repo.failedSources = setOf("src-2")
        vm.refresh()
        runCurrent()
        assertEquals(2, repo.refreshCalls.get())
        assertTrue(vm.state.value.syncStatus is MailSyncStatus.PartialFailure)
        assertEquals(listOf(TriggerReason.MANUAL_REFRESH), prefetch.triggers)

        repo.failedSources = emptySet()
        nowMillis += 10_000L
        network.state.value = NetworkSnapshot(connected = true, validated = false, wifi = true, metered = false)
        advanceTimeBy(800L)
        runCurrent()

        assertEquals("Network recovery from PartialFailure must NOT call full refresh()", 2, repo.refreshCalls.get())
        assertEquals("Network recovery from PartialFailure must call retryFailed()", 2, repo.retryFailedCalls.get())
        assertEquals(MailSyncStatus.Synced(nowMillis, recent = true), vm.state.value.syncStatus)
        assertEquals(
            "Network recovery must never trigger PrefetchScheduler",
            listOf(TriggerReason.MANUAL_REFRESH),
            prefetch.triggers,
        )
    }

    @Test
    fun authRequiredNeverAutoRetriesOnNetworkRecoveryButRecoversOnSessionEpochRotation() = runTest(testDispatcher) {
        val cached = listOf(mail("cached-1"))
        val network = FakeUnitNetworkProvider(
            NetworkSnapshot(connected = false, validated = false, wifi = false, metered = true),
        )
        val sessionFlow = MutableStateFlow<SessionStamp?>(SessionStamp(identity, epoch = 1L))
        val sharedOnlineDenied = MutableStateFlow(true)
        var nowMillis = 1_700_000_200_000L
        val repo = FakeUnitMailRepository(
            cachedItems = cached,
            onlineItems = listOf(mail("fresh-after-rotation")),
            persistedLastSyncedAtMillis = 1_700_000_000_000L,
            refreshFailure = AppFailure.Authentication,
        )
        val prefetch = RecordingPrefetchScheduler()

        val vm = createMailListVm(
            mailRepository = repo,
            prefetchScheduler = prefetch,
            networkEligibilityProvider = network,
            sessionFlow = sessionFlow,
            sharedOnlineDenied = sharedOnlineDenied,
            clockMillis = { nowMillis },
        )
        runCurrent()

        assertEquals(MailSyncStatus.AuthRequired(1_700_000_000_000L), vm.state.value.syncStatus)
        assertEquals(listOf("cached-1"), vm.state.value.items.map { it.key.id })
        assertTrue(vm.state.value.quickSearch.onlineDenied)
        assertEquals(1, repo.refreshCalls.get())

        // Network recovery must NEVER auto-retry AuthRequired.
        network.state.value = NetworkSnapshot(connected = true, validated = true, wifi = true, metered = false)
        advanceTimeBy(5_000L)
        runCurrent()
        assertEquals("AuthRequired must never auto-retry on network recovery", 1, repo.refreshCalls.get())
        assertTrue(vm.state.value.syncStatus is MailSyncStatus.AuthRequired)

        // Same-identity token rotation increments SessionStamp.epoch -> resets onlineDenied and auto-recovers.
        repo.refreshFailure = null
        sessionFlow.value = SessionStamp(identity, epoch = 2L)
        runCurrent()

        assertFalse("Epoch rotation must clear sharedOnlineDenied", sharedOnlineDenied.value)
        assertFalse(vm.state.value.quickSearch.onlineDenied)
        assertEquals(2, repo.refreshCalls.get())
        assertEquals(MailSyncStatus.Synced(nowMillis, recent = true), vm.state.value.syncStatus)
        assertEquals(listOf("fresh-after-rotation"), vm.state.value.items.map { it.key.id })
        assertTrue("Epoch recovery must stay silent without manual prefetch", prefetch.triggers.isEmpty())
    }

    @Test
    fun networkRecoveryUsesConnectedNotValidatedAndDebounces() = runTest(testDispatcher) {
        val network = FakeUnitNetworkProvider(
            NetworkSnapshot(connected = true, validated = true, wifi = true, metered = false),
        )
        val repo = FakeUnitMailRepository(
            cachedItems = listOf(mail("cached-1")),
            onlineItems = listOf(mail("online-1")),
            refreshFailure = AppFailure.Network,
        )
        val prefetch = RecordingPrefetchScheduler()

        val vm = createMailListVm(
            mailRepository = repo,
            prefetchScheduler = prefetch,
            networkEligibilityProvider = network,
        )
        runCurrent()
        advanceTimeBy(2_000L)
        runCurrent()

        // Initial connected = true emission must NOT cause a second sync.
        assertEquals(1, repo.refreshCalls.get())
        assertTrue(vm.state.value.syncStatus is MailSyncStatus.Offline)

        // Drop to disconnected, then bounce connected = true (validated = false) for < 800ms -> cancelled!
        network.state.value = NetworkSnapshot(connected = false, validated = false, wifi = false, metered = true)
        runCurrent()
        network.state.value = NetworkSnapshot(connected = true, validated = false, wifi = true, metered = false)
        advanceTimeBy(400L)
        runCurrent()
        assertEquals("Must debounce for full 800ms", 1, repo.refreshCalls.get())

        network.state.value = NetworkSnapshot(connected = false, validated = false, wifi = false, metered = true)
        advanceTimeBy(2_000L)
        runCurrent()
        assertEquals("Disconnect during debounce window must cancel retry", 1, repo.refreshCalls.get())

        // Stable connected = true with validated = false triggers after 800ms.
        repo.refreshFailure = null
        network.state.value = NetworkSnapshot(connected = true, validated = false, wifi = true, metered = false)
        advanceTimeBy(799L)
        runCurrent()
        assertEquals(1, repo.refreshCalls.get())

        advanceTimeBy(1L)
        runCurrent()
        assertEquals(2, repo.refreshCalls.get())
        assertTrue(vm.state.value.syncStatus is MailSyncStatus.Synced)
        assertEquals(listOf("online-1"), vm.state.value.items.map { it.key.id })
        assertTrue(prefetch.triggers.isEmpty())
    }

    @Test
    fun inlineQuickSearchNeverSearchesWhileTypingAndExplicitlyLabelsLocalFallback() = runTest(testDispatcher) {
        val searchRepo = FakeUnitSearchRepository(
            onlineItems = listOf(mail("online-hit")),
            localItems = listOf(mail("local-hit")),
        )
        val sharedOnlineDenied = MutableStateFlow(false)
        val repo = FakeUnitMailRepository(
            onlineItems = listOf(mail("inbox-1")),
        )
        val vm = createMailListVm(
            mailRepository = repo,
            searchRepository = searchRepo,
            sharedOnlineDenied = sharedOnlineDenied,
        )
        runCurrent()

        // Typing must NEVER fire search requests.
        vm.updateQuickSearchInput("inv")
        vm.updateQuickSearchInput("invoice")
        runCurrent()
        assertEquals(0, searchRepo.calls.size)
        assertFalse(vm.state.value.quickSearch.active)

        // Blank submit fires 0 requests.
        vm.updateQuickSearchInput("   ")
        vm.submitQuickSearch()
        runCurrent()
        assertEquals(0, searchRepo.calls.size)
        assertFalse(vm.state.value.quickSearch.active)

        // Online submit succeeds with explicit ONLINE scope.
        vm.updateQuickSearchInput("  invoice  ")
        vm.submitQuickSearch()
        runCurrent()
        assertEquals(1, searchRepo.calls.size)
        assertEquals("invoice", searchRepo.calls.last().first.keywords)
        assertEquals(SearchScope.ONLINE, searchRepo.calls.last().second)
        assertTrue(vm.state.value.quickSearch.active)
        assertEquals(SearchScope.ONLINE, vm.state.value.quickSearch.scope)
        assertNull(vm.state.value.quickSearch.fallbackReason)
        assertEquals(listOf("online-hit"), vm.state.value.quickSearch.results.map { it.key.id })

        // 5xx failure must NOT silently fall back to local cache.
        searchRepo.onlineFailure = AppFailure.Server
        vm.retryQuickSearch()
        runCurrent()
        assertEquals(SearchScope.ONLINE, vm.state.value.quickSearch.scope)
        assertNull(vm.state.value.quickSearch.fallbackReason)
        assertEquals(AppFailure.Server, vm.state.value.quickSearch.error?.failure)
        assertTrue(searchRepo.calls.none { it.second == SearchScope.LOCAL_CACHE })

        // 401 failure must NOT silently fall back to local cache.
        searchRepo.onlineFailure = AppFailure.Authentication
        vm.retryQuickSearch()
        runCurrent()
        assertEquals(SearchScope.ONLINE, vm.state.value.quickSearch.scope)
        assertEquals(AppFailure.Authentication, vm.state.value.quickSearch.error?.failure)
        assertTrue(searchRepo.calls.none { it.second == SearchScope.LOCAL_CACHE })

        // User-selected switch to local cache sets USER_SELECTED.
        vm.switchQuickSearchScope(SearchScope.LOCAL_CACHE)
        runCurrent()
        assertEquals(SearchScope.LOCAL_CACHE, vm.state.value.quickSearch.scope)
        assertEquals(QuickSearchFallbackReason.USER_SELECTED, vm.state.value.quickSearch.fallbackReason)
        assertEquals(listOf("local-hit"), vm.state.value.quickSearch.results.map { it.key.id })

        // Online Network failure auto-falls back with explicit OFFLINE reason.
        searchRepo.onlineFailure = AppFailure.Network
        vm.submitQuickSearch()
        runCurrent()
        assertEquals(SearchScope.LOCAL_CACHE, vm.state.value.quickSearch.scope)
        assertEquals(QuickSearchFallbackReason.OFFLINE, vm.state.value.quickSearch.fallbackReason)
        assertEquals(listOf("local-hit"), vm.state.value.quickSearch.results.map { it.key.id })
        assertNull(vm.state.value.quickSearch.error)

        // Online 403 CapabilityDenied sets sharedOnlineDenied and auto-falls back with ONLINE_DENIED.
        searchRepo.onlineFailure = AppFailure.CapabilityDenied
        vm.submitQuickSearch()
        runCurrent()
        assertTrue(sharedOnlineDenied.value)
        assertTrue(vm.state.value.quickSearch.onlineDenied)
        assertEquals(SearchScope.LOCAL_CACHE, vm.state.value.quickSearch.scope)
        assertEquals(QuickSearchFallbackReason.ONLINE_DENIED, vm.state.value.quickSearch.fallbackReason)

        // Subsequent submit while onlineDenied goes directly to LOCAL_CACHE without hitting ONLINE.
        val callsBeforeDeniedSubmit = searchRepo.calls.size
        vm.updateQuickSearchInput("second")
        vm.submitQuickSearch()
        runCurrent()
        val newCalls = searchRepo.calls.drop(callsBeforeDeniedSubmit)
        assertEquals(1, newCalls.size)
        assertEquals(SearchScope.LOCAL_CACHE, newCalls.single().second)
        assertEquals(QuickSearchFallbackReason.ONLINE_DENIED, vm.state.value.quickSearch.fallbackReason)

        // Blank submit while active exits search cleanly.
        vm.updateQuickSearchInput("   ")
        vm.submitQuickSearch()
        runCurrent()
        assertFalse(vm.state.value.quickSearch.active)

        // Offline syncStatus submits straight to LOCAL_CACHE without attempting ONLINE.
        sharedOnlineDenied.value = false
        repo.refreshFailure = AppFailure.Network
        vm.refresh()
        runCurrent()
        assertTrue(vm.state.value.syncStatus is MailSyncStatus.Offline)
        val callsBeforeOfflineSubmit = searchRepo.calls.size
        vm.updateQuickSearchInput("offline-q")
        vm.submitQuickSearch()
        runCurrent()
        val offlineCalls = searchRepo.calls.drop(callsBeforeOfflineSubmit)
        assertEquals(1, offlineCalls.size)
        assertEquals(SearchScope.LOCAL_CACHE, offlineCalls.single().second)
        assertEquals(QuickSearchFallbackReason.OFFLINE, vm.state.value.quickSearch.fallbackReason)
    }

    @Test
    fun clearOrExitCancelsInFlightQuickSearchWithoutResurrectingResults() = runTest(testDispatcher) {
        val searchGate = CompletableDeferred<Unit>()
        val searchRepo = FakeUnitSearchRepository(
            onlineItems = listOf(mail("late-hit")),
            gate = searchGate,
            ignoreCancellationOnGate = true,
        )
        val repo = FakeUnitMailRepository(onlineItems = listOf(mail("inbox-1")))
        val vm = createMailListVm(mailRepository = repo, searchRepository = searchRepo)
        runCurrent()

        vm.updateQuickSearchInput("slow-query")
        vm.submitQuickSearch()
        runCurrent()
        assertTrue(vm.state.value.quickSearch.active)
        assertTrue(vm.state.value.quickSearch.loading)

        // Exit quick search while remote call is suspended.
        vm.exitQuickSearch()
        runCurrent()
        assertFalse(vm.state.value.quickSearch.active)
        assertEquals("", vm.state.value.quickSearch.inputText)
        assertTrue(vm.state.value.quickSearch.results.isEmpty())

        // Even if the in-flight response finishes late, it must NEVER resurrect quick search results.
        searchGate.complete(Unit)
        runCurrent()
        assertFalse(vm.state.value.quickSearch.active)
        assertTrue(vm.state.value.quickSearch.results.isEmpty())
        assertFalse(vm.state.value.quickSearch.loading)
        assertEquals(listOf("inbox-1"), vm.state.value.items.map { it.key.id })
    }

    @Test
    fun filterChangeDuringQuickSearchRequeriesInCurrentScopeWithoutEscalatingLocalToOnline() = runTest(testDispatcher) {
        val searchRepo = FakeUnitSearchRepository(
            onlineItems = listOf(mail("online-hit")),
            localItems = listOf(mail("local-filtered-hit")),
        )
        val repo = FakeUnitMailRepository(
            onlineItems = listOf(mail("inbox-all")),
            cachedItems = listOf(mail("cached-filtered", sourceId = "22222222-2222-3333-4444-555555555555")),
        )
        val vm = createMailListVm(mailRepository = repo, searchRepository = searchRepo)
        runCurrent()
        val refreshCountBeforeSearch = repo.refreshCalls.get()

        vm.updateQuickSearchInput("report")
        vm.submitQuickSearch()
        runCurrent()
        vm.switchQuickSearchScope(SearchScope.LOCAL_CACHE)
        runCurrent()
        assertEquals(SearchScope.LOCAL_CACHE, vm.state.value.quickSearch.scope)

        val callsBeforeFilter = searchRepo.calls.size
        val filteredQuery = ListQuery(
            sourceIds = setOf("22222222-2222-3333-4444-555555555555"),
            mailbox = "Alice@Mail.Example",
        )
        vm.setQuery(filteredQuery)
        runCurrent()

        val filterCalls = searchRepo.calls.drop(callsBeforeFilter)
        assertEquals(1, filterCalls.size)
        assertEquals(SearchScope.LOCAL_CACHE, filterCalls.single().second)
        assertEquals(setOf("22222222-2222-3333-4444-555555555555"), filterCalls.single().first.sources)
        assertEquals(setOf("Alice@mail.example"), filterCalls.single().first.mailboxes)
        assertEquals(SearchScope.LOCAL_CACHE, vm.state.value.quickSearch.scope)
        assertEquals(QuickSearchFallbackReason.USER_SELECTED, vm.state.value.quickSearch.fallbackReason)
        assertEquals(
            "Changing filter during quick search must not refresh inbox immediately",
            refreshCountBeforeSearch,
            repo.refreshCalls.get(),
        )

        // Exiting quick search must refresh the dirty browse list for the updated filter query.
        vm.exitQuickSearch()
        runCurrent()
        assertFalse(vm.state.value.quickSearch.active)
        assertEquals(filteredQuery, vm.state.value.query)
        assertEquals(refreshCountBeforeSearch + 1, repo.refreshCalls.get())
        assertEquals(filteredQuery, repo.lastListedQuery)
    }

    @Test
    fun refreshQuickSearchDoesNotTriggerPrefetchScheduler() = runTest(testDispatcher) {
        val searchRepo = FakeUnitSearchRepository(
            onlineItems = listOf(mail("online-hit-1")),
            localItems = listOf(mail("local-hit-1")),
        )
        val repo = FakeUnitMailRepository(onlineItems = listOf(mail("inbox-1")))
        val prefetch = RecordingPrefetchScheduler()
        val vm = createMailListVm(
            mailRepository = repo,
            prefetchScheduler = prefetch,
            searchRepository = searchRepo,
        )
        runCurrent()

        vm.updateQuickSearchInput("invoice")
        vm.submitQuickSearch()
        runCurrent()
        val refreshBefore = repo.refreshCalls.get()
        val searchCallsBefore = searchRepo.calls.size

        searchRepo.onlineItems = listOf(mail("online-hit-2"))
        vm.refreshQuickSearch()
        runCurrent()

        assertEquals(searchCallsBefore + 1, searchRepo.calls.size)
        assertEquals(listOf("online-hit-2"), vm.state.value.quickSearch.results.map { it.key.id })
        assertEquals("refreshQuickSearch must not refresh inbox", refreshBefore, repo.refreshCalls.get())
        assertTrue("refreshQuickSearch must never trigger PrefetchScheduler", prefetch.triggers.isEmpty())
    }

    @Test
    fun mailSearchViewModelConsumesInitialFormAndSharesOnlineDeniedState() = runTest(testDispatcher) {
        val searchRepo = FakeUnitSearchRepository(onlineFailure = AppFailure.CapabilityDenied)
        val sharedDenied = MutableStateFlow(false)
        val prefill = SearchForm(
            keywords = "quarterly",
            sources = setOf("11111111-2222-3333-4444-555555555555"),
            mailbox = "me@mail.example",
        )

        val vm1 = createSearchVm(
            searchRepository = searchRepo,
            initialForm = prefill,
            sharedOnlineDenied = sharedDenied,
        )
        runCurrent()

        assertEquals(prefill, vm1.state.value.query)
        assertFalse(vm1.state.value.onlineDenied)
        assertEquals(0, searchRepo.calls.size)

        vm1.search()
        runCurrent()

        assertTrue(vm1.state.value.onlineDenied)
        assertTrue("403 in MailSearchViewModel must update sharedOnlineDenied", sharedDenied.value)

        // A second MailSearchViewModel sees shared onlineDenied immediately.
        val vm2 = createSearchVm(
            searchRepository = searchRepo,
            sharedOnlineDenied = sharedDenied,
        )
        runCurrent()
        assertTrue(vm2.state.value.onlineDenied)

        // Resetting sharedOnlineDenied (e.g. token rotation) propagates back to active search ViewModels.
        sharedDenied.value = false
        runCurrent()
        assertFalse(vm1.state.value.onlineDenied)
        assertFalse(vm2.state.value.onlineDenied)
    }

    @Test
    fun loadMoreErrorDoesNotOverwriteSyncStatusAndDismissClearsIt() = runTest(testDispatcher) {
        val repo = FakeUnitMailRepository(
            onlineItems = listOf(mail("m1"), mail("m2")),
            endReached = false,
            loadNextFailure = AppFailure.Network,
        )
        val vm = createMailListVm(mailRepository = repo)
        runCurrent()

        assertTrue(vm.state.value.syncStatus is MailSyncStatus.Synced)
        assertNull(vm.state.value.loadMoreError)

        vm.loadNext()
        runCurrent()

        assertEquals(AppFailure.Network, vm.state.value.loadMoreError?.failure)
        assertTrue("Pagination error must not clobber top-level syncStatus", vm.state.value.syncStatus is MailSyncStatus.Synced)
        assertEquals(listOf("m1", "m2"), vm.state.value.items.map { it.key.id })

        vm.dismissLoadMoreError()
        assertNull(vm.state.value.loadMoreError)
    }

    @Test
    fun loadMoreQuickSearchPaginatesAndDeduplicates() = runTest(testDispatcher) {
        val page1 = (1..50).map { mail("q-$it") }
        val page2 = listOf(mail("q-50"), mail("q-51"), mail("q-52"))
        val searchRepo = FakeUnitSearchRepository(
            onlinePages = mapOf(1 to page1, 2 to page2),
            estimatedTotal = 52L,
        )
        val repo = FakeUnitMailRepository(onlineItems = listOf(mail("inbox-1")))
        val vm = createMailListVm(mailRepository = repo, searchRepository = searchRepo)
        runCurrent()

        vm.updateQuickSearchInput("invoice")
        vm.submitQuickSearch()
        runCurrent()

        assertEquals(50, vm.state.value.quickSearch.results.size)
        assertFalse(vm.state.value.quickSearch.endReached)

        vm.loadMoreQuickSearch()
        runCurrent()

        assertEquals(52, vm.state.value.quickSearch.results.size)
        assertTrue(vm.state.value.quickSearch.endReached)
        assertEquals(listOf(1, 2), searchRepo.calls.map { it.first.page })
    }

    @Test
    fun coldStartPreloadHydratesMailListSynchronouslyOnFrameOneWithoutSpinner() = runTest(testDispatcher) {
        val gate = CompletableDeferred<Unit>()
        val cached = listOf(mail("preloaded-1", sentSeconds = 200), mail("preloaded-2", sentSeconds = 100))
        val remote = listOf(mail("remote-fresh", sentSeconds = 300), mail("preloaded-1", sentSeconds = 200))
        val persistedSyncAt = 1_700_000_005_000L
        val nowMillis = 1_700_000_100_000L

        val repo = FakeUnitMailRepository(
            cachedItems = cached,
            onlineItems = remote,
            persistedLastSyncedAtMillis = persistedSyncAt,
            refreshGate = gate,
            preloadedInitialPage = PreloadedCachedPage(
                query = ListQuery(),
                window = MailWindow(
                    items = cached,
                    failedSources = emptySet(),
                    endReached = false,
                    orderingComplete = true,
                ),
                lastSyncedAtMillis = persistedSyncAt,
            ),
        )

        val vm = createMailListVm(mailRepository = repo, clockMillis = { nowMillis })

        // Verify synchronous Frame-1 state BEFORE any coroutine runs (zero loading-spinner frame!).
        val frameOne = vm.state.value
        assertTrue("Preloaded cache must mark list initialized synchronously on Frame 1", frameOne.initialized)
        assertFalse("Preloaded cache must never show loading spinner on Frame 1", frameOne.loading)
        assertEquals(listOf("preloaded-1", "preloaded-2"), frameOne.items.map { it.key.id })
        assertFalse(frameOne.endReached)
        assertEquals(
            MailSyncStatus.Syncing(SyncTriggerSource.AUTO, lastSyncedAtMillis = persistedSyncAt),
            frameOne.syncStatus,
        )
        assertTrue("Preload must skip redundant initial readAllCachedPage", repo.readAllCachedCalls.isEmpty())
        assertEquals("Preload must skip redundant initial lastSyncedAtMillis", 0, repo.lastSyncedAtCalls.get())

        // Start background online sync without completing remote gate.
        runCurrent()
        assertTrue(vm.state.value.initialized)
        assertFalse(vm.state.value.loading)
        assertEquals(listOf("preloaded-1", "preloaded-2"), vm.state.value.items.map { it.key.id })
        assertTrue(repo.readAllCachedCalls.isEmpty())
        assertEquals(0, repo.lastSyncedAtCalls.get())
        assertEquals(1, repo.refreshCalls.get())

        // Complete remote sync and verify smooth transition to online window.
        gate.complete(Unit)
        runCurrent()
        assertEquals(listOf("remote-fresh", "preloaded-1"), vm.state.value.items.map { it.key.id })
        assertEquals(MailSyncStatus.Synced(nowMillis, recent = true), vm.state.value.syncStatus)
    }

    @Test
    fun coldStartPreloadSupportsOfflinePaginationFromPreloadedOffset() = runTest(testDispatcher) {
        val page1 = listOf(mail("c-1", sentSeconds = 300), mail("c-2", sentSeconds = 200))
        val page2 = listOf(mail("c-3", sentSeconds = 100))
        val lastSync = 1_700_000_005_000L
        val repo = FakeUnitMailRepository(
            cachedItems = page1 + page2,
            persistedLastSyncedAtMillis = lastSync,
            refreshFailure = AppFailure.Network,
            preloadedInitialPage = PreloadedCachedPage(
                query = ListQuery(),
                window = MailWindow(
                    items = page1,
                    failedSources = emptySet(),
                    endReached = false,
                    orderingComplete = true,
                ),
                lastSyncedAtMillis = lastSync,
            ),
        )

        val vm = createMailListVm(mailRepository = repo)

        // Frame 1 immediately displays preloaded page 1.
        assertTrue(vm.state.value.initialized)
        assertFalse(vm.state.value.loading)
        assertEquals(listOf("c-1", "c-2"), vm.state.value.items.map { it.key.id })

        runCurrent()
        assertTrue(vm.state.value.offline)
        assertEquals(MailSyncStatus.Offline(lastSyncedAtMillis = lastSync), vm.state.value.syncStatus)
        assertTrue(repo.readAllCachedCalls.isEmpty())

        // Scrolling offline must fetch page 2 starting from preloaded offset = 2.
        vm.loadNext()
        runCurrent()
        assertEquals(listOf("c-1", "c-2", "c-3"), vm.state.value.items.map { it.key.id })
        assertTrue(vm.state.value.endReached)
        assertEquals(listOf(2 to 50), repo.readAllCachedCalls)
        assertEquals(0, repo.loadNextCalls.get())
    }

    @Test
    fun defaultMailRepositoryColdStartPreloadIsOneShotAndRejectsStaleStamps() {
        val stamp1 = SessionStamp(identity, epoch = 1L)
        val stamp2 = SessionStamp(identity, epoch = 2L)
        val noopApi = object : OpenArchiverApi {
            override suspend fun sources(stamp: SessionStamp): List<SourceSummary> = emptyList()
            override suspend fun page(stamp: SessionStamp, sourceId: String, page: Int, limit: Int): ArchivePage =
                ArchivePage(emptyList(), 0L, page, limit)
            override suspend fun search(stamp: SessionStamp, query: SearchQuery): SearchPage =
                SearchPage(emptyList(), 0L, query.page, query.limit)
            override suspend fun facets(stamp: SessionStamp, field: String, query: String): List<String> = emptyList()
        }
        val repo = DefaultMailRepository(
            api = noopApi,
            currentStamp = { stamp1 },
            persistSources = { _, _ -> },
            persistMetadata = { _, _, _ -> },
            readCachedWindow = { _, _, _, _ -> emptyList() },
        )
        val window = MailWindow(
            items = listOf(mail("m-1")),
            failedSources = emptySet(),
            endReached = true,
            orderingComplete = true,
        )

        // Query mismatch does not consume staged preload; matching stamp & query consumes once.
        repo.stageColdStartPreload(stamp1, ListQuery(), window, lastSyncedAtMillis = 42L)
        assertNull(repo.consumePreloadedCachedPage(stamp1, ListQuery(mailbox = "alice@mail.example")))
        val consumed = repo.consumePreloadedCachedPage(stamp1, ListQuery())
        assertNotNull(consumed)
        assertEquals(window, consumed!!.window)
        assertEquals(42L, consumed.lastSyncedAtMillis)
        assertNull("Preload consumption must be strictly one-shot", repo.consumePreloadedCachedPage(stamp1, ListQuery()))

        // Stale stamp rejects and clears staged preload so a previous session can never leak.
        repo.stageColdStartPreload(stamp1, ListQuery(), window, lastSyncedAtMillis = 99L)
        assertNull(repo.consumePreloadedCachedPage(stamp2, ListQuery()))
        assertNull(repo.consumePreloadedCachedPage(stamp1, ListQuery()))
    }

    @Test
    fun appViewModelHydratesConnectedAppearanceAndFailuresSynchronouslyFromColdStartPreload() = runTest(testDispatcher) {
        val stamp = SessionStamp(identity, epoch = 1L)
        val preloadedAppearance = Appearance(
            theme = ThemeMode.DARK,
            dynamicColor = false,
            density = ReadingDensity.COMFORTABLE,
        )
        val settingsUpdates = MutableSharedFlow<SettingsSnapshot>(replay = 0)
        val services = FakeUnitIdentityServices(identity, settingsUpdates)
        val preload = ColdStartPreload(
            stamp = stamp,
            appearance = preloadedAppearance,
            initialCachedPage = MailWindow(listOf(mail("m-1")), emptySet(), endReached = true, orderingComplete = true),
            lastSyncedAtMillis = 1_700_000_000_000L,
            failure = null,
            identityServices = services,
        )
        val deps = FakeUnitAppDependencies(
            initialSession = stamp,
            preload = preload,
            services = services,
        )

        val appVm = createAppVm(deps)

        // Frame-1 check BEFORE runCurrent(): directly in Connected with preloaded Appearance!
        val initialConnected = appVm.state.value as? AppState.Connected
        assertNotNull("Expected synchronous Connected state from ColdStartPreload", initialConnected)
        assertEquals(stamp, initialConnected!!.stamp)
        assertEquals(preloadedAppearance, appVm.appearance.value)

        // Running startup joins startSession(triggerAppStart = true) and keeps the exact same SessionScope.
        runCurrent()
        assertEquals(1, deps.startSessionCalls.get())
        assertEquals(true, deps.lastTriggerAppStart)
        val resolvedConnected = appVm.state.value as AppState.Connected
        assertSame("SessionScope must be preserved across resolve() so MailListViewModel is not recreated", initialConnected.scope, resolvedConnected.scope)
        assertEquals(preloadedAppearance, appVm.appearance.value)

        // Subsequent live settings emission updates appearance cleanly.
        val updatedAppearance = Appearance(theme = ThemeMode.LIGHT, dynamicColor = true, density = ReadingDensity.COMPACT)
        settingsUpdates.emit(SettingsSnapshot(PrefetchPolicy(), updatedAppearance, 512L * MIB, revision = 2L))
        runCurrent()
        assertEquals(updatedAppearance, appVm.appearance.value)

        // Preloaded null stamp starts synchronously in NeedsConnection (never Restoring).
        val disconnectedDeps = FakeUnitAppDependencies(
            initialSession = null,
            preload = ColdStartPreload(stamp = null),
            services = services,
        )
        val disconnectedVm = createAppVm(disconnectedDeps)
        assertEquals(AppState.NeedsConnection, disconnectedVm.state.value)

        // Preloaded KeyUnavailable starts synchronously in KeyUnavailable (never Restoring).
        val keyLostDeps = FakeUnitAppDependencies(
            initialSession = null,
            preload = ColdStartPreload(stamp = null, failure = AppFailure.KeyUnavailable),
            services = services,
            startFailure = AppFailure.KeyUnavailable,
        )
        val keyLostVm = createAppVm(keyLostDeps)
        assertEquals(AppState.KeyUnavailable, keyLostVm.state.value)

        // Late preload arrival (still running at VM creation) transitions cleanly and seeds appearance immediately.
        val lateSettingsFlow = MutableSharedFlow<SettingsSnapshot>(replay = 0)
        val lateServices = FakeUnitIdentityServices(identity, lateSettingsFlow)
        val lateGate = CompletableDeferred<Unit>()
        val lateDeps = FakeUnitAppDependencies(
            initialSession = null,
            preload = null,
            services = lateServices,
            startGate = lateGate,
            onStartComplete = {
                it.preload = ColdStartPreload(
                    stamp = stamp,
                    appearance = preloadedAppearance,
                    identityServices = lateServices,
                )
                stamp
            },
        )
        val lateVm = createAppVm(lateDeps)
        runCurrent()
        assertEquals(AppState.Restoring, lateVm.state.value)
        assertEquals(Appearance(), lateVm.appearance.value)
        lateGate.complete(Unit)
        runCurrent()
        assertTrue(lateVm.state.value is AppState.Connected)
        assertEquals(preloadedAppearance, lateVm.appearance.value)
    }

    @Test
    fun detectPrependedMailIdsSeparatesPrependsFromEmptyPaginationDeletionsAndMiddleMerges() {
        val old1 = mail("old-1", sentSeconds = 300)
        val old2 = mail("old-2", sentSeconds = 200)
        val old3 = mail("old-3", sentSeconds = 100)
        val new1 = mail("new-1", sentSeconds = 500)
        val new2 = mail("new-2", sentSeconds = 400)
        val mid = mail("mid-1", sentSeconds = 250)
        val older = mail("older-1", sentSeconds = 50)

        assertEquals(emptyList<String>(), detectPrependedMailIds(emptyList(), listOf(new1, old1)))
        assertEquals(emptyList<String>(), detectPrependedMailIds(listOf(old1, old2), emptyList()))
        assertEquals(
            listOf("new-1", "new-2"),
            detectPrependedMailIds(listOf(old1, old2), listOf(new1, new2, old1, old2)),
        )
        // Top deletion + prepend still detects only the newly prepended prefix.
        assertEquals(
            listOf("new-1", "new-2"),
            detectPrependedMailIds(listOf(old1, old2, old3), listOf(new1, new2, old2, old3)),
        )
        // Disjoint >50 replacement returns the entire updated prefix.
        assertEquals(
            listOf("new-1", "new-2"),
            detectPrependedMailIds(listOf(old1, old2), listOf(new1, new2)),
        )
        // Unchanged refresh, deletion-only, bottom pagination, and mid-list merges return empty.
        assertEquals(emptyList<String>(), detectPrependedMailIds(listOf(old1, old2), listOf(old1, old2)))
        assertEquals(emptyList<String>(), detectPrependedMailIds(listOf(old1, old2, old3), listOf(old2, old3)))
        assertEquals(emptyList<String>(), detectPrependedMailIds(listOf(old1, old2), listOf(old1, old2, older)))
        assertEquals(emptyList<String>(), detectPrependedMailIds(listOf(old1, old2), listOf(old1, mid, old2)))
        // Prepend combined with mid-list merge captures only the top prefix before old-1.
        assertEquals(
            listOf("new-1"),
            detectPrependedMailIds(listOf(old1, old2), listOf(new1, old1, mid, old2)),
        )
    }

    @Test
    fun coldStartPrewarmAndFallbackSyncEmitTopPrependAtomicallyWithSyncedStatus() = runTest(testDispatcher) {
        val prewarmGate = CompletableDeferred<Unit>()
        val cached = listOf(mail("old-1", sentSeconds = 200), mail("old-2", sentSeconds = 100))
        val remote = listOf(
            mail("new-1", sentSeconds = 400),
            mail("new-2", sentSeconds = 300),
            mail("old-1", sentSeconds = 200),
            mail("old-2", sentSeconds = 100),
        )
        val persistedSyncAt = 1_700_000_005_000L
        var nowMillis = 1_700_000_100_000L

        // 1) Prewarmed cold start path.
        val prewarmRepo = FakeUnitMailRepository(
            cachedItems = cached,
            onlineItems = remote,
            persistedLastSyncedAtMillis = persistedSyncAt,
            refreshGate = prewarmGate,
            preloadedInitialPage = PreloadedCachedPage(
                query = ListQuery(),
                window = MailWindow(cached, emptySet(), endReached = false, orderingComplete = true),
                lastSyncedAtMillis = persistedSyncAt,
            ),
        )
        val prewarmVm = createMailListVm(mailRepository = prewarmRepo, clockMillis = { nowMillis })
        val prewarmEmissions = mutableListOf<MailListUiState>()
        val prewarmCollectJob = launch { prewarmVm.state.collect { prewarmEmissions += it } }
        runCurrent()

        assertNull(prewarmVm.state.value.topPrepend)
        prewarmEmissions.clear()
        prewarmGate.complete(Unit)
        runCurrent()

        assertTrue(
            "Refresh must not emit an intermediate state with new items while still Syncing",
            prewarmEmissions.none { it.items.firstOrNull()?.key?.id == "new-1" && it.syncStatus is MailSyncStatus.Syncing },
        )
        assertEquals(
            MailListTopPrepend(
                revision = 1L,
                prependedIds = listOf("new-1", "new-2"),
                previousFirstItemId = "old-1",
                previousFirstItemNewIndex = 2,
                triggerSource = SyncTriggerSource.AUTO,
            ),
            prewarmVm.state.value.topPrepend,
        )
        assertEquals(MailSyncStatus.Synced(nowMillis, recent = true), prewarmVm.state.value.syncStatus)

        // Subsequent manual refresh with another prepend emits atomically with revision = 2 and MANUAL source.
        prewarmRepo.refreshGate = null
        prewarmRepo.onlineItems = listOf(mail("new-0", sentSeconds = 500)) + remote
        nowMillis += 10_000L
        prewarmEmissions.clear()
        prewarmVm.refresh()
        runCurrent()

        assertTrue(
            "Manual refresh must not emit new items before clearing loading and setting Synced",
            prewarmEmissions.none { it.items.firstOrNull()?.key?.id == "new-0" && (it.loading || it.syncStatus is MailSyncStatus.Syncing) },
        )
        assertEquals(
            MailListTopPrepend(
                revision = 2L,
                prependedIds = listOf("new-0"),
                previousFirstItemId = "new-1",
                previousFirstItemNewIndex = 1,
                triggerSource = SyncTriggerSource.MANUAL,
            ),
            prewarmVm.state.value.topPrepend,
        )

        // Unchanged refresh preserves the existing topPrepend revision without bumping it.
        val beforeUnchanged = prewarmVm.state.value.topPrepend
        prewarmVm.refresh()
        runCurrent()
        assertEquals(beforeUnchanged, prewarmVm.state.value.topPrepend)
        prewarmCollectJob.cancel()

        // 2) Non-prewarm fallback cold-start path.
        val fallbackGate = CompletableDeferred<Unit>()
        val fallbackRepo = FakeUnitMailRepository(
            cachedItems = cached,
            onlineItems = remote,
            persistedLastSyncedAtMillis = persistedSyncAt,
            refreshGate = fallbackGate,
        )
        val fallbackVm = createMailListVm(mailRepository = fallbackRepo, clockMillis = { nowMillis })
        val fallbackEmissions = mutableListOf<MailListUiState>()
        val fallbackCollectJob = launch { fallbackVm.state.collect { fallbackEmissions += it } }
        runCurrent()

        assertEquals(listOf("old-1", "old-2"), fallbackVm.state.value.items.map { it.key.id })
        assertNull(fallbackVm.state.value.topPrepend)
        fallbackEmissions.clear()
        fallbackGate.complete(Unit)
        runCurrent()

        assertTrue(
            "Fallback cold-start sync must update items and syncStatus atomically",
            fallbackEmissions.none { it.items.firstOrNull()?.key?.id == "new-1" && it.syncStatus is MailSyncStatus.Syncing },
        )
        assertEquals(
            MailListTopPrepend(
                revision = 1L,
                prependedIds = listOf("new-1", "new-2"),
                previousFirstItemId = "old-1",
                previousFirstItemNewIndex = 2,
                triggerSource = SyncTriggerSource.AUTO,
            ),
            fallbackVm.state.value.topPrepend,
        )
        fallbackCollectJob.cancel()
    }

    @Test
    fun emptyCacheLoadNextSetQueryAndRetryFailedHandleTopPrependCorrectly() = runTest(testDispatcher) {
        val gate = CompletableDeferred<Unit>()
        val repo = FakeUnitMailRepository(
            cachedItems = emptyList(),
            onlineItems = listOf(mail("m-2", sentSeconds = 200), mail("m-3", sentSeconds = 100)),
            failedSources = setOf("src-2"),
            endReached = false,
            refreshGate = gate,
        )
        val vm = createMailListVm(mailRepository = repo)
        val emissions = mutableListOf<MailListUiState>()
        val collectJob = launch { vm.state.collect { emissions += it } }
        runCurrent()

        // Empty-cache first connect must NOT emit a topPrepend.
        gate.complete(Unit)
        runCurrent()
        assertEquals(listOf("m-2", "m-3"), vm.state.value.items.map { it.key.id })
        assertNull("First connect from empty cache must never set topPrepend", vm.state.value.topPrepend)

        // Online loadNext appending at bottom must NOT set topPrepend.
        repo.loadNextAppendedItems = listOf(mail("m-4", sentSeconds = 50))
        vm.loadNext()
        runCurrent()
        assertEquals(listOf("m-2", "m-3", "m-4"), vm.state.value.items.map { it.key.id })
        assertNull("Bottom pagination must never set topPrepend", vm.state.value.topPrepend)

        // retryFailedSources() prepending newer top mail updates atomically with topPrepend.
        repo.failedSources = emptySet()
        repo.onlineItems = listOf(
            mail("m-1", sentSeconds = 300),
            mail("m-2", sentSeconds = 200),
            mail("m-3", sentSeconds = 100),
            mail("m-4", sentSeconds = 50),
        )
        emissions.clear()
        vm.retryFailedSources()
        runCurrent()

        assertTrue(
            "retryFailedSources must update items and syncStatus atomically",
            emissions.none { it.items.firstOrNull()?.key?.id == "m-1" && it.syncStatus is MailSyncStatus.Syncing },
        )
        assertEquals(
            MailListTopPrepend(
                revision = 1L,
                prependedIds = listOf("m-1"),
                previousFirstItemId = "m-2",
                previousFirstItemNewIndex = 1,
                triggerSource = SyncTriggerSource.MANUAL,
            ),
            vm.state.value.topPrepend,
        )
        assertTrue(vm.state.value.syncStatus is MailSyncStatus.Synced)

        // setQuery() must clear topPrepend and must not emit one for initial filtered load.
        repo.refreshGate = null
        repo.cachedItems = emptyList()
        repo.onlineItems = listOf(mail("filtered-1", sourceId = "src-9", sentSeconds = 200))
        vm.setQuery(ListQuery(sourceIds = setOf("src-9")))
        runCurrent()
        assertNull("Filter switch must clear topPrepend", vm.state.value.topPrepend)
        assertEquals(listOf("filtered-1"), vm.state.value.items.map { it.key.id })

        // Prepending on the filtered query bumps monotonic revision to 2.
        repo.onlineItems = listOf(
            mail("filtered-0", sourceId = "src-9", sentSeconds = 300),
            mail("filtered-1", sourceId = "src-9", sentSeconds = 200),
        )
        vm.refresh()
        runCurrent()
        assertEquals(2L, vm.state.value.topPrepend?.revision)
        assertEquals(listOf("filtered-0"), vm.state.value.topPrepend?.prependedIds)
        assertEquals(1, vm.state.value.topPrepend?.previousFirstItemNewIndex)
        collectJob.cancel()
    }

    @Test
    fun multiSelectTracksReactiveReadSummarySelectAllAndClearsOnFilterOrQuickSearch() = runTest(testDispatcher) {
        val baseline = Instant.ofEpochSecond(1_700_000_000L)
        val unread1 = mail("u1", sentSeconds = 1_700_000_100L)
        val read1 = mail("r1", sentSeconds = 1_699_999_900L)
        val unknown1 = mail("k1", sentSeconds = 1_700_000_200L).copy(archivedAt = null)
        val readStore = FakeUnitReadStateStore(baseline)
        val repo = FakeUnitMailRepository(onlineItems = listOf(unread1, read1, unknown1))
        val searchRepo = FakeUnitSearchRepository(onlineItems = listOf(unread1))

        val vm = createMailListVm(
            mailRepository = repo,
            readStateStore = readStore,
            searchRepository = searchRepo,
        )
        runCurrent()

        assertFalse(vm.state.value.isSelectionMode)

        // Selecting an unread mail makes primary action "mark as read" with non-mixed state.
        vm.enterSelection("u1")
        assertTrue(vm.state.value.isSelectionMode)
        assertEquals(setOf("u1"), vm.state.value.selectedIds)
        assertTrue(vm.state.value.primaryBatchMarkAsRead)
        assertFalse(vm.state.value.isMixedReadSelection)
        assertFalse(vm.state.value.allLoadedSelected)

        // Adding a read mail switches to mixed selection (primary mark read + overflow mark unread).
        vm.toggleSelection("r1")
        assertEquals(setOf("u1", "r1"), vm.state.value.selectedIds)
        assertTrue(vm.state.value.primaryBatchMarkAsRead)
        assertTrue(vm.state.value.isMixedReadSelection)

        // Deselecting u1 leaves only r1 (all read) -> primary flips to mark unread!
        vm.toggleSelection("u1")
        assertEquals(setOf("r1"), vm.state.value.selectedIds)
        assertFalse(vm.state.value.primaryBatchMarkAsRead)
        assertFalse(vm.state.value.isMixedReadSelection)

        // Reactive read-state override (e.g., external markOpened/override) updates summary immediately.
        readStore.setOverride("r1", read = false)
        runCurrent()
        assertTrue("Overriding r1 to unread should flip primary action to mark read", vm.state.value.primaryBatchMarkAsRead)
        readStore.setOverride("r1", read = true)
        runCurrent()
        assertFalse(vm.state.value.primaryBatchMarkAsRead)

        // UNKNOWN mail counts as unread/unknown for smart primary mark read.
        vm.toggleSelection("k1")
        assertTrue(vm.state.value.primaryBatchMarkAsRead)
        assertTrue(vm.state.value.isMixedReadSelection)

        // toggleSelectAll selects all loaded items; calling again clears selection and exits selection mode.
        vm.toggleSelectAll()
        assertEquals(setOf("u1", "r1", "k1"), vm.state.value.selectedIds)
        assertTrue(vm.state.value.allLoadedSelected)
        vm.toggleSelectAll()
        assertTrue(vm.state.value.selectedIds.isEmpty())
        assertFalse(vm.state.value.isSelectionMode)

        // Background sync prunes vanished IDs while keeping still-present selected IDs.
        vm.enterSelection("u1")
        vm.toggleSelection("r1")
        repo.onlineItems = listOf(unread1, mail("new-top", sentSeconds = 1_700_000_500L))
        vm.refresh()
        runCurrent()
        assertEquals(setOf("u1"), vm.state.value.selectedIds)

        // Changing query filter clears selection.
        vm.setQuery(ListQuery(sourceIds = setOf("src-2")))
        runCurrent()
        assertTrue(vm.state.value.selectedIds.isEmpty())
        assertFalse(vm.state.value.isSelectionMode)

        // Entering and exiting quick search clears selection cleanly.
        repo.onlineItems = listOf(unread1, read1)
        vm.setQuery(ListQuery())
        runCurrent()
        vm.enterSelection("u1")
        vm.updateQuickSearchInput("subject")
        vm.submitQuickSearch()
        runCurrent()
        assertTrue(vm.state.value.quickSearch.active)
        assertTrue(vm.state.value.selectedIds.isEmpty())
        vm.enterSelection("u1")
        assertEquals(setOf("u1"), vm.state.value.selectedIds)
        vm.exitQuickSearch()
        runCurrent()
        assertTrue(vm.state.value.selectedIds.isEmpty())
    }

    @Test
    fun batchMarkReadUnreadAndUndoHandleFullPartialAndExpiredRestores() = runTest(testDispatcher) {
        val baseline = Instant.ofEpochSecond(1_700_000_000L)
        val u1 = mail("u1", sentSeconds = 1_700_000_100L)
        val u2 = mail("u2", sentSeconds = 1_700_000_200L)
        val r1 = mail("r1", sentSeconds = 1_699_999_900L)
        val readStore = FakeUnitReadStateStore(baseline)
        val repo = FakeUnitMailRepository(onlineItems = listOf(u1, u2, r1))
        val vm = createMailListVm(mailRepository = repo, readStateStore = readStore)
        val events = mutableListOf<MailListEvent>()
        val collectJob = launch { vm.events.collect { events += it } }
        runCurrent()

        // Select u1, u2, r1 and batch mark read -> skips already-read r1, marks u1 & u2, exits selection.
        vm.toggleSelectAll()
        vm.batchMarkRead(read = true)
        runCurrent()

        assertFalse(vm.state.value.isSelectionMode)
        assertFalse(vm.state.value.selectionBusy)
        val markedEvent = events.last() as MailListEvent.BatchMarkedRead
        assertEquals(ReadStatus.READ, markedEvent.token.targetStatus)
        assertEquals(2, markedEvent.token.count)
        assertEquals(ReadStatus.READ, readStore.currentStatus(u1))
        assertEquals(ReadStatus.READ, readStore.currentStatus(u2))

        // Opening u1 bumps its version, so batch undo partially restores only u2.
        readStore.markOpened(u1.key)
        vm.undoBatch(markedEvent.token)
        runCurrent()
        assertEquals(MailListEvent.BatchUndoPartial(restoredCount = 1), events.last())
        assertEquals(ReadStatus.READ, readStore.currentStatus(u1))
        assertEquals(ReadStatus.UNREAD, readStore.currentStatus(u2))

        // Re-running undo on the same token now reports BatchUndoExpired.
        vm.undoBatch(markedEvent.token)
        runCurrent()
        assertEquals(MailListEvent.BatchUndoExpired, events.last())

        // Mark all as unread -> overrides u1 and r1 (u2 already unread), then full undo succeeds cleanly.
        vm.toggleSelectAll()
        vm.batchMarkRead(read = false)
        runCurrent()
        val unreadEvent = events.last() as MailListEvent.BatchMarkedRead
        assertEquals(ReadStatus.UNREAD, unreadEvent.token.targetStatus)
        assertEquals(2, unreadEvent.token.count)
        assertEquals(ReadStatus.UNREAD, readStore.currentStatus(u1))
        assertEquals(ReadStatus.UNREAD, readStore.currentStatus(r1))

        vm.undoBatch(unreadEvent.token)
        runCurrent()
        assertEquals(MailListEvent.UndoApplied, events.last())
        assertEquals(ReadStatus.READ, readStore.currentStatus(u1))
        assertEquals(ReadStatus.READ, readStore.currentStatus(r1))

        collectJob.cancel()
    }

    @Test
    fun batchDeleteHandlesFullSuccessPartialFailureAllFailureAndQuickSearchSync() = runTest(testDispatcher) {
        val m1 = mail("m1", sentSeconds = 1_700_000_300L)
        val m2 = mail("m2", sentSeconds = 1_700_000_200L)
        val m3 = mail("m3", sentSeconds = 1_700_000_100L)
        val deleteGate = CompletableDeferred<Unit>()
        val repo = FakeUnitMailRepository(
            onlineItems = listOf(m1, m2, m3),
            deleteGate = deleteGate,
            deleteFailuresById = mapOf("m2" to MailDeleteFailureReason.PERMISSION_DENIED_OR_LEGAL_HOLD),
        )
        val searchRepo = FakeUnitSearchRepository(onlineItems = listOf(m2, m3))
        val vm = createMailListVm(
            mailRepository = repo,
            searchRepository = searchRepo,
            loadPreviews = { mapOf("m1" to "p1", "m2" to "p2", "m3" to "p3") },
        )
        val events = mutableListOf<MailListEvent>()
        val collectJob = launch { vm.events.collect { events += it } }
        vm.setPreviewsWanted(true)
        runCurrent()

        // Partial delete: m1 deleted, m2 fails Legal Hold.
        vm.enterSelection("m1")
        vm.toggleSelection("m2")
        vm.batchDeleteSelected()
        runCurrent()

        // While in flight, selectionBusy is true and duplicate calls are ignored.
        assertTrue(vm.state.value.selectionBusy)
        vm.clearSelection()
        vm.batchDeleteSelected()
        assertEquals(1, repo.deleteCalls.size)

        deleteGate.complete(Unit)
        runCurrent()

        assertFalse(vm.state.value.selectionBusy)
        assertEquals(listOf("m2", "m3"), vm.state.value.items.map { it.key.id })
        assertFalse("m1" in vm.state.value.previews)
        assertEquals(setOf("m2"), vm.state.value.selectedIds)
        assertEquals(
            MailListEvent.BatchDeletePartial(
                deletedCount = 1,
                failedCount = 1,
                reason = MailDeleteFailureReason.PERMISSION_DENIED_OR_LEGAL_HOLD,
            ),
            events.last(),
        )

        // All failure (400 deletion disabled): keeps selection intact and emits BatchDeleteFailed.
        repo.deleteGate = null
        repo.deleteFailuresById = emptyMap()
        repo.defaultDeleteFailure = MailDeleteFailureReason.DELETION_DISABLED_OR_BLOCKED
        vm.batchDeleteSelected()
        runCurrent()
        assertEquals(setOf("m2"), vm.state.value.selectedIds)
        assertEquals(
            MailListEvent.BatchDeleteFailed(MailDeleteFailureReason.DELETION_DISABLED_OR_BLOCKED),
            events.last(),
        )

        // Full delete inside quick search removes from both quickSearch.results and items, exits selection.
        repo.defaultDeleteFailure = null
        vm.updateQuickSearchInput("Subject")
        vm.submitQuickSearch()
        runCurrent()
        assertEquals(listOf("m2", "m3"), vm.state.value.quickSearch.results.map { it.key.id })
        vm.enterSelection("m3")
        vm.batchDeleteSelected()
        runCurrent()
        assertFalse(vm.state.value.isSelectionMode)
        assertEquals(listOf("m2"), vm.state.value.quickSearch.results.map { it.key.id })
        assertEquals(1L, vm.state.value.quickSearch.estimatedTotal)
        assertEquals(listOf("m2"), vm.state.value.items.map { it.key.id })
        assertEquals(MailListEvent.BatchDeleted(1), events.last())

        collectJob.cancel()
    }

    @Test
    fun pullNewEmailsEmitsLivePhasesPrependsNewMailDecaysRecentBadgeAndTriggersPrefetch() = runTest(testDispatcher) {
        val initialMail = mail("m-old", sentSeconds = 100)
        val otpMail = mail("m-otp", subject = "Code: 482916", sentSeconds = 200)
        var nowMillis = 1_700_000_100_000L
        val gateTrigger = CompletableDeferred<Unit>()
        val gateFinish = CompletableDeferred<Unit>()

        lateinit var repo: FakeUnitMailRepository
        repo = FakeUnitMailRepository(
            onlineItems = listOf(initialMail),
            pullNewEmailsHandler = { query, onProgress ->
                onProgress(RemotePullProgress(RemotePullPhase.LOADING_SOURCES))
                onProgress(RemotePullProgress(RemotePullPhase.TRIGGERING_SOURCES, targetCount = 2))
                gateTrigger.await()
                onProgress(
                    RemotePullProgress(
                        phase = RemotePullPhase.WAITING_REMOTE_SYNC,
                        targetCount = 2,
                        triggeredCount = 2,
                        completedCount = 1,
                    ),
                )
                gateFinish.await()
                onProgress(
                    RemotePullProgress(
                        phase = RemotePullPhase.REFRESHING_MAILS,
                        targetCount = 2,
                        triggeredCount = 2,
                        completedCount = 2,
                    ),
                )
                repo.onlineItems = listOf(otpMail, initialMail)
                repo.publishWindow(query, listOf(otpMail, initialMail))
                RemotePullResult(
                    status = RemotePullStatus.COMPLETED,
                    triggeredCount = 2,
                    completedCount = 2,
                    localRefreshSucceeded = true,
                )
            },
        )
        val prefetch = RecordingPrefetchScheduler()
        val vm = createMailListVm(
            mailRepository = repo,
            prefetchScheduler = prefetch,
            clockMillis = { nowMillis },
        )
        val events = mutableListOf<MailListEvent>()
        val collectJob = launch { vm.events.collect { events += it } }
        runCurrent()
        assertEquals(listOf("m-old"), vm.state.value.items.map { it.key.id })
        assertTrue(prefetch.triggers.isEmpty())

        nowMillis = 1_700_000_200_000L
        vm.pullNewEmails()
        runCurrent()

        val duringTrigger = vm.state.value
        assertEquals(
            MailSyncStatus.Syncing(
                source = SyncTriggerSource.MANUAL,
                lastSyncedAtMillis = 1_700_000_100_000L,
                remotePull = RemotePullProgress(RemotePullPhase.TRIGGERING_SOURCES, targetCount = 2),
            ),
            duringTrigger.syncStatus,
        )
        assertFalse("Remote pull on initialized list should not spin pull-to-refresh overlay", duringTrigger.loading)

        gateTrigger.complete(Unit)
        runCurrent()
        assertEquals(
            MailSyncStatus.Syncing(
                source = SyncTriggerSource.MANUAL,
                lastSyncedAtMillis = 1_700_000_100_000L,
                remotePull = RemotePullProgress(
                    phase = RemotePullPhase.WAITING_REMOTE_SYNC,
                    targetCount = 2,
                    triggeredCount = 2,
                    completedCount = 1,
                ),
            ),
            vm.state.value.syncStatus,
        )

        gateFinish.complete(Unit)
        runCurrent()

        val afterPull = vm.state.value
        assertEquals(listOf("m-otp", "m-old"), afterPull.items.map { it.key.id })
        assertEquals(listOf("m-otp"), afterPull.topPrepend?.prependedIds)
        assertEquals(
            MailSyncStatus.Synced(syncedAtMillis = nowMillis, recent = true),
            afterPull.syncStatus,
        )
        assertEquals(listOf(TriggerReason.MANUAL_REFRESH), prefetch.triggers)
        assertEquals(
            MailListEvent.RemotePullCompleted(syncedSourcesCount = 2, localRefreshSucceeded = true),
            events.last(),
        )

        advanceTimeBy(2_500L)
        runCurrent()
        assertEquals(
            MailSyncStatus.Synced(syncedAtMillis = nowMillis, recent = false),
            vm.state.value.syncStatus,
        )

        collectJob.cancel()
    }

    @Test
    fun pullNewEmailsHandlesAllTerminalAndNonFatalOutcomesCleanly() = runTest(testDispatcher) {
        val baseMail = mail("m1", sentSeconds = 100)
        var nowMillis = 1_700_000_100_000L
        var nextResult = RemotePullResult(status = RemotePullStatus.PERMISSION_DENIED, failure = AppFailure.CapabilityDenied)

        lateinit var repo: FakeUnitMailRepository
        repo = FakeUnitMailRepository(
            onlineItems = listOf(baseMail),
            pullNewEmailsHandler = { query, _ ->
                if (nextResult.localRefreshSucceeded) {
                    val failed = if (nextResult.localPartialSources > 0) setOf("src-failed") else emptySet()
                    repo.publishWindow(query, listOf(baseMail), failedSources = failed)
                }
                nextResult
            },
        )
        val vm = createMailListVm(mailRepository = repo, clockMillis = { nowMillis })
        val events = mutableListOf<MailListEvent>()
        val collectJob = launch { vm.events.collect { events += it } }
        runCurrent()

        val initialSyncedAt = nowMillis
        assertEquals(MailSyncStatus.Synced(initialSyncedAt, recent = true), vm.state.value.syncStatus)

        // 1. PERMISSION_DENIED restores prior Synced (decayed) and emits permission Snackbar.
        nextResult = RemotePullResult(
            status = RemotePullStatus.PERMISSION_DENIED,
            failedTriggerCount = 1,
            failure = AppFailure.CapabilityDenied,
        )
        vm.pullNewEmails()
        runCurrent()
        assertEquals(MailSyncStatus.Synced(initialSyncedAt, recent = false), vm.state.value.syncStatus)
        assertEquals(MailListEvent.RemotePullPermissionDenied, events.removeLast())
        assertEquals(listOf("m1"), vm.state.value.items.map { it.key.id })

        // 2. RATE_LIMITED restores prior status and emits rate-limited Snackbar.
        nextResult = RemotePullResult(
            status = RemotePullStatus.RATE_LIMITED,
            failedTriggerCount = 1,
            failure = AppFailure.RateLimited(null),
        )
        vm.pullNewEmails()
        runCurrent()
        assertEquals(MailSyncStatus.Synced(initialSyncedAt, recent = false), vm.state.value.syncStatus)
        assertEquals(MailListEvent.RemotePullRateLimited, events.removeLast())

        // 3. NO_ELIGIBLE_SOURCES with localRefreshSucceeded updates timestamp & emits Snackbar.
        nowMillis += 10_000L
        nextResult = RemotePullResult(
            status = RemotePullStatus.NO_ELIGIBLE_SOURCES,
            skippedCount = 2,
            localRefreshSucceeded = true,
        )
        vm.pullNewEmails()
        runCurrent()
        assertEquals(MailSyncStatus.Synced(nowMillis, recent = true), vm.state.value.syncStatus)
        assertEquals(MailListEvent.RemotePullNoEligibleSources(localRefreshSucceeded = true), events.removeLast())

        // 4. COMPLETED_PARTIAL with localPartialSources marks PartialFailure & emits partial Snackbar.
        nextResult = RemotePullResult(
            status = RemotePullStatus.COMPLETED_PARTIAL,
            triggeredCount = 1,
            completedCount = 1,
            failedTriggerCount = 1,
            localRefreshSucceeded = true,
            localPartialSources = 1,
        )
        vm.pullNewEmails()
        runCurrent()
        assertEquals(MailSyncStatus.PartialFailure(1, nowMillis), vm.state.value.syncStatus)
        assertEquals(MailListEvent.RemotePullPartial(completedCount = 1, failedCount = 1), events.removeLast())

        // 5. TIMED_OUT_REFRESHED with localRefreshSucceeded marks Synced & emits reassuring Snackbar.
        nowMillis += 10_000L
        nextResult = RemotePullResult(
            status = RemotePullStatus.TIMED_OUT_REFRESHED,
            triggeredCount = 2,
            completedCount = 1,
            localRefreshSucceeded = true,
        )
        vm.pullNewEmails()
        runCurrent()
        assertEquals(MailSyncStatus.Synced(nowMillis, recent = true), vm.state.value.syncStatus)
        assertEquals(MailListEvent.RemotePullTimedOutRefreshed(localRefreshSucceeded = true), events.removeLast())

        // 6. TIMED_OUT_REFRESHED with !localRefreshSucceeded sets Error & emits fallback Snackbar.
        nextResult = RemotePullResult(
            status = RemotePullStatus.TIMED_OUT_REFRESHED,
            triggeredCount = 2,
            completedCount = 1,
            localRefreshSucceeded = false,
            failure = AppFailure.Server,
        )
        vm.pullNewEmails()
        runCurrent()
        assertTrue(vm.state.value.syncStatus is MailSyncStatus.Error)
        assertEquals(MailListEvent.RemotePullTimedOutRefreshed(localRefreshSucceeded = false), events.removeLast())

        // 7. OFFLINE sets Offline preserving items and emits offline Snackbar.
        nextResult = RemotePullResult(
            status = RemotePullStatus.OFFLINE,
            failure = AppFailure.Network,
        )
        vm.pullNewEmails()
        runCurrent()
        assertEquals(MailSyncStatus.Offline(nowMillis), vm.state.value.syncStatus)
        assertTrue(vm.state.value.offline)
        assertEquals(listOf("m1"), vm.state.value.items.map { it.key.id })
        assertEquals(
            MailListEvent.Failed(UiError(R.string.sync_pull_error_offline, AppFailure.Network)),
            events.removeLast(),
        )

        // 8. AUTH_REQUIRED sets AuthRequired preserving items.
        nextResult = RemotePullResult(
            status = RemotePullStatus.AUTH_REQUIRED,
            failure = AppFailure.Authentication,
        )
        vm.pullNewEmails()
        runCurrent()
        assertEquals(MailSyncStatus.AuthRequired(nowMillis), vm.state.value.syncStatus)
        assertEquals(listOf("m1"), vm.state.value.items.map { it.key.id })
        assertEquals(
            MailListEvent.Failed(UiError(R.string.error_authentication, AppFailure.Authentication)),
            events.removeLast(),
        )

        // 9. FAILED sets Error with redacted message preserving items.
        nextResult = RemotePullResult(
            status = RemotePullStatus.FAILED,
            failure = AppFailure.Gateway,
        )
        vm.pullNewEmails()
        runCurrent()
        assertTrue(vm.state.value.syncStatus is MailSyncStatus.Error)
        assertEquals(AppFailure.Gateway, (vm.state.value.syncStatus as MailSyncStatus.Error).error.failure)
        assertEquals(
            MailListEvent.Failed(UiError(R.string.error_gateway, AppFailure.Gateway)),
            events.removeLast(),
        )

        collectJob.cancel()
    }

    @Test
    fun pullNewEmailsFromOfflineColdStartAttachesOnlineFlowAndCancelsCleanlyOnQueryChange() = runTest(testDispatcher) {
        val cachedMail = mail("c1", sentSeconds = 100)
        val freshMail = mail("m-fresh", sentSeconds = 200)
        val pullGate = CompletableDeferred<Unit>()
        var pullCount = 0

        lateinit var repo: FakeUnitMailRepository
        repo = FakeUnitMailRepository(
            cachedItems = listOf(cachedMail),
            onlineItems = listOf(freshMail, cachedMail),
            refreshFailure = AppFailure.Network,
            pullNewEmailsHandler = { query, onProgress ->
                pullCount++
                onProgress(RemotePullProgress(RemotePullPhase.WAITING_REMOTE_SYNC, targetCount = 1))
                if (pullCount == 1) {
                    repo.publishWindow(query, listOf(freshMail, cachedMail))
                    RemotePullResult(
                        status = RemotePullStatus.COMPLETED,
                        triggeredCount = 1,
                        completedCount = 1,
                        localRefreshSucceeded = true,
                    )
                } else {
                    pullGate.await()
                    RemotePullResult(
                        status = RemotePullStatus.COMPLETED,
                        triggeredCount = 1,
                        completedCount = 1,
                        localRefreshSucceeded = true,
                    )
                }
            },
        )
        val vm = createMailListVm(mailRepository = repo)
        runCurrent()

        // Cold start failed offline -> showing cached mail.
        assertEquals(MailSyncStatus.Offline(null), vm.state.value.syncStatus)
        assertEquals(listOf("c1"), vm.state.value.items.map { it.key.id })

        // Pull new emails succeeds -> transitions off cached paging and prepends fresh mail!
        vm.pullNewEmails()
        runCurrent()
        assertEquals(listOf("m-fresh", "c1"), vm.state.value.items.map { it.key.id })
        assertEquals(listOf("m-fresh"), vm.state.value.topPrepend?.prependedIds)
        assertTrue(vm.state.value.syncStatus is MailSyncStatus.Synced)

        // Start a second pull and switch query mid-flight -> stale pull is cancelled and never overwrites.
        repo.refreshFailure = null
        vm.pullNewEmails()
        runCurrent()
        assertTrue((vm.state.value.syncStatus as? MailSyncStatus.Syncing)?.remotePull != null)

        val filteredQuery = ListQuery(sourceIds = setOf("src-other"))
        vm.setQuery(filteredQuery)
        pullGate.complete(Unit)
        runCurrent()
        assertEquals(filteredQuery, vm.state.value.query)
        assertTrue(vm.state.value.syncStatus is MailSyncStatus.Synced)
    }

    private fun createAppVm(dependencies: AppDependencies): AppViewModel {
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = AppViewModel(dependencies) as T
        }
        return ViewModelProvider.create(viewModelStore, factory)["app-${++vmCounter}", AppViewModel::class.java]
    }

    private class FakeUnitMailRepository(
        var onlineItems: List<MailSummary> = emptyList(),
        var cachedItems: List<MailSummary> = emptyList(),
        var failedSources: Set<String> = emptySet(),
        var persistedLastSyncedAtMillis: Long? = null,
        var refreshFailure: AppFailure? = null,
        var loadNextFailure: AppFailure? = null,
        var endReached: Boolean = true,
        var refreshGate: CompletableDeferred<Unit>? = null,
        var deleteGate: CompletableDeferred<Unit>? = null,
        var defaultDeleteFailure: MailDeleteFailureReason? = null,
        var deleteFailuresById: Map<String, MailDeleteFailureReason> = emptyMap(),
        var preloadedInitialPage: PreloadedCachedPage? = null,
        var loadNextAppendedItems: List<MailSummary> = emptyList(),
        var pullNewEmailsHandler: (suspend (ListQuery, suspend (RemotePullProgress) -> Unit) -> RemotePullResult)? = null,
    ) : MailRepository {
        val refreshCalls = AtomicInteger()
        val retryFailedCalls = AtomicInteger()
        val loadNextCalls = AtomicInteger()
        val lastSyncedAtCalls = AtomicInteger()
        val pullNewEmailsCalls = AtomicInteger()
        val readAllCachedCalls = mutableListOf<Pair<Int, Int>>()
        val deleteCalls = mutableListOf<List<String>>()
        var lastListedQuery: ListQuery? = null
        private val flows = mutableMapOf<ListQuery, MutableStateFlow<MailWindow>>()
        private var activeQuery = ListQuery()

        fun publishWindow(
            query: ListQuery,
            items: List<MailSummary>,
            failedSources: Set<String> = emptySet(),
            endReached: Boolean = true,
        ) {
            flows.getOrPut(query) {
                MutableStateFlow(MailWindow(emptyList(), emptySet(), endReached = false, orderingComplete = true))
            }.value = MailWindow(
                items = items,
                failedSources = failedSources,
                endReached = endReached,
                orderingComplete = failedSources.isEmpty(),
            )
        }

        override fun list(query: ListQuery): Flow<MailWindow> {
            activeQuery = query
            lastListedQuery = query
            return flows.getOrPut(query) {
                MutableStateFlow(MailWindow(emptyList(), emptySet(), endReached = false, orderingComplete = true))
            }
        }

        override suspend fun loadNext() {
            loadNextCalls.incrementAndGet()
            loadNextFailure?.let { throw AppFailureException(it) }
            if (loadNextAppendedItems.isNotEmpty()) {
                val query = activeQuery
                val flow = flows.getOrPut(query) {
                    MutableStateFlow(MailWindow(emptyList(), emptySet(), endReached = false, orderingComplete = true))
                }
                val current = flow.value
                val appended = loadNextAppendedItems
                loadNextAppendedItems = emptyList()
                flow.value = current.copy(
                    items = current.items + appended,
                    endReached = true,
                )
            }
        }

        override suspend fun refresh() {
            refreshCalls.incrementAndGet()
            refreshGate?.await()
            refreshFailure?.let { throw AppFailureException(it) }
            val query = activeQuery
            flows.getOrPut(query) {
                MutableStateFlow(MailWindow(emptyList(), emptySet(), endReached = false, orderingComplete = true))
            }.value = MailWindow(
                items = onlineItems,
                failedSources = failedSources,
                endReached = endReached,
                orderingComplete = failedSources.isEmpty(),
            )
        }

        override suspend fun retryFailed() {
            retryFailedCalls.incrementAndGet()
            refreshFailure?.let { throw AppFailureException(it) }
            val query = activeQuery
            flows.getOrPut(query) {
                MutableStateFlow(MailWindow(emptyList(), emptySet(), endReached = false, orderingComplete = true))
            }.value = MailWindow(
                items = onlineItems,
                failedSources = failedSources,
                endReached = endReached,
                orderingComplete = failedSources.isEmpty(),
            )
        }

        override suspend fun readAllCachedPage(query: ListQuery, limit: Int, offset: Int): MailWindow {
            readAllCachedCalls += offset to limit
            val filtered = cachedItems.filter { mail ->
                query.sourceIds.isEmpty() || mail.sourceId in query.sourceIds
            }
            val page = filtered.drop(offset).take(limit)
            return MailWindow(
                items = page,
                failedSources = emptySet(),
                endReached = offset + page.size >= filtered.size,
                orderingComplete = true,
            )
        }

        override suspend fun lastSyncedAtMillis(): Long? {
            lastSyncedAtCalls.incrementAndGet()
            return persistedLastSyncedAtMillis
        }

        override fun consumePreloadedCachedPage(
            stamp: SessionStamp?,
            query: ListQuery,
        ): PreloadedCachedPage? {
            if (stamp == null) return null
            val staged = preloadedInitialPage ?: return null
            if (staged.query != query) return null
            preloadedInitialPage = null
            return staged
        }

        override suspend fun deleteMails(mailIds: List<String>): BatchDeleteResult {
            val unique = mailIds.distinct()
            deleteCalls += unique
            deleteGate?.await()
            val deleted = LinkedHashSet<String>()
            val failed = LinkedHashMap<String, MailDeleteFailureReason>()
            for (id in unique) {
                val reason = deleteFailuresById[id] ?: defaultDeleteFailure
                if (reason != null) {
                    failed[id] = reason
                } else {
                    deleted += id
                }
            }
            if (deleted.isNotEmpty()) {
                onlineItems = onlineItems.filterNot { it.key.id in deleted }
                cachedItems = cachedItems.filterNot { it.key.id in deleted }
                flows.forEach { (_, flow) ->
                    val current = flow.value
                    flow.value = current.copy(items = current.items.filterNot { it.key.id in deleted })
                }
            }
            return BatchDeleteResult(deletedIds = deleted, failedById = failed)
        }

        override suspend fun pullNewEmails(
            query: ListQuery,
            onProgress: suspend (RemotePullProgress) -> Unit,
        ): RemotePullResult {
            pullNewEmailsCalls.incrementAndGet()
            val handler = pullNewEmailsHandler
            if (handler != null) {
                return handler(query, onProgress)
            }
            publishWindow(query, onlineItems, failedSources = failedSources, endReached = endReached)
            return RemotePullResult(
                status = RemotePullStatus.COMPLETED,
                triggeredCount = 1,
                completedCount = 1,
                localRefreshSucceeded = true,
                localPartialSources = failedSources.size,
            )
        }

        override suspend fun fetchMime(key: MailKey, priority: FetchPriority): FetchedMime =
            throw AppFailureException(AppFailure.Network)
    }

    private class FakeUnitIdentityServices(
        override val identity: IdentityKey,
        settingsFlow: Flow<SettingsSnapshot>,
    ) : IdentityServices {
        override val settingsRepository: SettingsRepository = object : SettingsRepository {
            override fun observe(): Flow<SettingsSnapshot> = settingsFlow
            override suspend fun updatePrefetch(policy: PrefetchPolicy) = Unit
            override suspend fun updateAppearance(appearance: Appearance) = Unit
        }
        override val readStateStore: ReadStateStore = NoOpReadStateStore()
        override val imagePermissionStore: ImagePermissionStore get() = throw UnsupportedOperationException()
        override val cacheMaintenance: CacheMaintenance get() = throw UnsupportedOperationException()
        override val prefetchStatus: Flow<PrefetchStatusSnapshot> = emptyFlow()
        override suspend fun cacheUsage(): CacheUsage = throw UnsupportedOperationException()
        override suspend fun sources(): List<SourceSummary> = emptyList()
        override suspend fun previews(ids: List<String>): Map<String, String> = emptyMap()
    }

    private class FakeUnitAppDependencies(
        initialSession: SessionStamp?,
        var preload: ColdStartPreload?,
        private val services: IdentityServices,
        private val startFailure: AppFailure? = null,
        private val startGate: CompletableDeferred<Unit>? = null,
        private val onStartComplete: ((FakeUnitAppDependencies) -> SessionStamp?)? = null,
    ) : AppDependencies {
        private val sessionFlow = MutableStateFlow(initialSession)
        val startSessionCalls = AtomicInteger()
        var lastTriggerAppStart: Boolean? = null

        override val connectionRepository: ConnectionRepository get() = throw UnsupportedOperationException()
        override val currentSession: StateFlow<SessionStamp?> = sessionFlow
        override val mailRepository: MailRepository get() = throw UnsupportedOperationException()
        override val searchRepository: SearchRepository get() = throw UnsupportedOperationException()
        override val bodyRepository: BodyRepository get() = throw UnsupportedOperationException()
        override val attachmentRepository: AttachmentRepository get() = throw UnsupportedOperationException()
        override val attachmentExporter: AttachmentExporter get() = throw UnsupportedOperationException()
        override val shareLeaseStore: ShareLeaseStore get() = throw UnsupportedOperationException()
        override val prefetchScheduler: PrefetchScheduler get() = throw UnsupportedOperationException()
        override val networkEligibilityProvider: NetworkEligibilityProvider get() = throw UnsupportedOperationException()
        override val externalImagePolicy: ExternalImagePolicy get() = throw UnsupportedOperationException()

        override fun peekColdStartPreload(): ColdStartPreload? = preload

        override suspend fun startSession(triggerAppStart: Boolean): SessionStamp? {
            startSessionCalls.incrementAndGet()
            lastTriggerAppStart = triggerAppStart
            startGate?.await()
            startFailure?.let { throw AppFailureException(it) }
            val resolved = if (onStartComplete != null) onStartComplete.invoke(this) else sessionFlow.value
            sessionFlow.value = resolved
            return resolved
        }

        override suspend fun identityServices(identity: IdentityKey): IdentityServices = services

        override suspend fun openReadingSession(key: MailKey): ReadingSession =
            throw UnsupportedOperationException()
    }

    private class FakeUnitSearchRepository(
        var onlineItems: List<MailSummary> = emptyList(),
        var localItems: List<MailSummary> = emptyList(),
        var onlinePages: Map<Int, List<MailSummary>>? = null,
        var estimatedTotal: Long? = null,
        var onlineFailure: AppFailure? = null,
        var gate: CompletableDeferred<Unit>? = null,
        var ignoreCancellationOnGate: Boolean = false,
    ) : SearchRepository {
        val calls = mutableListOf<Pair<SearchQuery, SearchScope>>()

        override suspend fun search(query: SearchQuery, scope: SearchScope): SearchResult {
            calls += query to scope
            if (gate != null) {
                if (ignoreCancellationOnGate) {
                    withContext(NonCancellable) { gate!!.await() }
                } else {
                    gate!!.await()
                }
            }
            if (scope == SearchScope.ONLINE) {
                onlineFailure?.let { throw AppFailureException(it) }
            }
            val items = if (scope == SearchScope.ONLINE) {
                onlinePages?.get(query.page) ?: onlineItems
            } else {
                localItems
            }
            val total = estimatedTotal ?: items.size.toLong()
            return SearchResult(
                page = SearchPage(items = items, estimatedTotal = total, page = query.page, limit = query.limit),
                scope = scope,
            )
        }

        override suspend fun facets(field: String, query: String): List<String> = emptyList()
    }

    private class FakeUnitNetworkProvider(initial: NetworkSnapshot) : NetworkEligibilityProvider {
        val state = MutableStateFlow(initial)
        override fun currentSnapshot(): NetworkSnapshot = state.value
        override fun observe(): Flow<NetworkSnapshot> = state
    }

    private class RecordingPrefetchScheduler : PrefetchScheduler {
        val triggers = mutableListOf<TriggerReason>()
        override suspend fun reconcile(stamp: SessionStamp, settings: SettingsSnapshot) = Unit
        override suspend fun trigger(stamp: SessionStamp, reason: TriggerReason) {
            triggers += reason
        }
        override suspend fun cancel(identity: IdentityKey) = Unit
    }

    private class FakeUnitReadStateStore(
        private val baseline: Instant = Instant.ofEpochSecond(1_700_000_000L),
    ) : ReadStateStore {
        private val records = MutableStateFlow<Map<String, ReadRecordEntity>>(emptyMap())
        private var counter = 0L

        fun setOverride(mailId: String, read: Boolean) {
            val version = ++counter
            records.update { it + (mailId to ReadRecordEntity(mailId, version, read = read)) }
        }

        fun currentStatus(mail: MailSummary): ReadStatus =
            resolveReadStatus(ReadFacts(mail.sentAt, mail.archivedAt), baseline, records.value[mail.key.id]?.read)

        override suspend fun markSwipe(key: MailKey, facts: ReadFacts): UndoReadToken? {
            val existing = records.value[key.id]
            if (resolveReadStatus(facts, baseline, existing?.read) != ReadStatus.UNREAD) return null
            val version = ++counter
            records.update { it + (key.id to ReadRecordEntity(key.id, version, read = true)) }
            return UndoReadToken(key, version, existing, ReadStatus.READ)
        }

        override suspend fun toggleSwipe(key: MailKey, facts: ReadFacts): UndoReadToken? {
            val existing = records.value[key.id]
            val targetRead = resolveReadStatus(facts, baseline, existing?.read) == ReadStatus.UNREAD
            val targetStatus = if (targetRead) ReadStatus.READ else ReadStatus.UNREAD
            val version = ++counter
            records.update { it + (key.id to ReadRecordEntity(key.id, version, read = targetRead)) }
            return UndoReadToken(key, version, existing, targetStatus)
        }

        override suspend fun markOpened(key: MailKey) {
            val version = ++counter
            records.update { it + (key.id to ReadRecordEntity(key.id, version, read = true)) }
        }

        override suspend fun undo(token: UndoReadToken): Boolean {
            val current = records.value[token.key.id] ?: return false
            if (current.version != token.appliedVersion) return false
            records.update { map ->
                val previous = token.previous
                if (previous == null) map - token.key.id else map + (token.key.id to previous)
            }
            return true
        }

        override fun observe(key: MailKey, facts: ReadFacts): Flow<ReadStatus> =
            records.map { resolveReadStatus(facts, baseline, it[key.id]?.read) }

        override suspend fun setReadBatch(
            items: List<Pair<MailKey, ReadFacts>>,
            read: Boolean,
        ): BatchUndoReadToken? {
            val deduped = LinkedHashMap<String, Pair<MailKey, ReadFacts>>()
            items.forEach { (key, facts) -> deduped.putIfAbsent(key.id, key to facts) }
            val targetStatus = if (read) ReadStatus.READ else ReadStatus.UNREAD
            val current = records.value
            val pending = deduped.values.filter { (key, facts) ->
                resolveReadStatus(facts, baseline, current[key.id]?.read) != targetStatus
            }
            if (pending.isEmpty()) return null
            val version = ++counter
            val entries = ArrayList<UndoReadToken>(pending.size)
            val updates = HashMap<String, ReadRecordEntity>(pending.size)
            for ((key, _) in pending) {
                val previous = current[key.id]
                updates[key.id] = ReadRecordEntity(key.id, version, read = read)
                entries += UndoReadToken(key, version, previous, targetStatus)
            }
            records.update { it + updates }
            return BatchUndoReadToken(entries, targetStatus)
        }

        override suspend fun undoBatch(token: BatchUndoReadToken): Int {
            var restored = 0
            records.update { map ->
                val mutable = map.toMutableMap()
                for (entry in token.entries) {
                    val existing = mutable[entry.key.id] ?: continue
                    if (existing.version != entry.appliedVersion) continue
                    val previous = entry.previous
                    if (previous == null) mutable.remove(entry.key.id) else mutable[entry.key.id] = previous
                    restored++
                }
                mutable
            }
            return restored
        }

        override fun observeOverrides(): Flow<Map<String, Boolean>> =
            records.map { map -> map.mapValues { it.value.read } }

        override fun resolveStatus(facts: ReadFacts, overrideRead: Boolean?): ReadStatus =
            resolveReadStatus(facts, baseline, overrideRead)

        override suspend fun deleteByMailIds(mailIds: Collection<String>) {
            if (mailIds.isEmpty()) return
            records.update { it - mailIds.toSet() }
        }
    }

    private class NoOpReadStateStore : ReadStateStore {
        override suspend fun markSwipe(key: MailKey, facts: ReadFacts): UndoReadToken? = null
        override suspend fun toggleSwipe(key: MailKey, facts: ReadFacts): UndoReadToken? = null
        override suspend fun markOpened(key: MailKey) = Unit
        override suspend fun undo(token: UndoReadToken): Boolean = false
        override fun observe(key: MailKey, facts: ReadFacts): Flow<ReadStatus> = flowOf(ReadStatus.UNKNOWN)
        override fun observeOverrides(): Flow<Map<String, Boolean>> = flowOf(emptyMap())
        override fun resolveStatus(facts: ReadFacts, overrideRead: Boolean?): ReadStatus = ReadStatus.UNKNOWN
    }
}
