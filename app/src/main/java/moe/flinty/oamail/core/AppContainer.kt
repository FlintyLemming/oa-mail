package moe.flinty.oamail.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.work.WorkManager
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import moe.flinty.oamail.attachment.AttachmentExporter
import moe.flinty.oamail.attachment.AttachmentRepository
import moe.flinty.oamail.attachment.DefaultAttachmentExporter
import moe.flinty.oamail.attachment.DefaultAttachmentRepository
import moe.flinty.oamail.attachment.DefaultShareLeaseStore
import moe.flinty.oamail.attachment.ShareLeaseStore
import moe.flinty.oamail.cache.DatabaseFactory
import moe.flinty.oamail.cache.IdentityStorageHandle
import moe.flinty.oamail.cache.IdentityStorageRuntime
import moe.flinty.oamail.connection.ConnectionCoordinator
import moe.flinty.oamail.connection.ConnectionRepository
import moe.flinty.oamail.connection.ConnectionVerifier
import moe.flinty.oamail.connection.CredentialVault
import moe.flinty.oamail.connection.DefaultConnectionRepository
import moe.flinty.oamail.connection.IdentityLifecycle
import moe.flinty.oamail.connection.SessionNetwork
import moe.flinty.oamail.connection.SessionRuntime
import moe.flinty.oamail.connection.StaleSessionException
import moe.flinty.oamail.connection.VaultRecords
import moe.flinty.oamail.mail.DefaultMailRepository
import moe.flinty.oamail.mail.DefaultOpenArchiverApi
import moe.flinty.oamail.mail.DefaultSearchRepository
import moe.flinty.oamail.mail.DownloadCoordinator
import moe.flinty.oamail.mail.ListQuery
import moe.flinty.oamail.mail.MailRepository
import moe.flinty.oamail.mail.MergedSourcePager
import moe.flinty.oamail.mail.OpenArchiverApi
import moe.flinty.oamail.mail.RemoteContentSource
import moe.flinty.oamail.mail.ResourceAccessPolicy
import moe.flinty.oamail.mail.ResourceWithdrawalExecutor
import moe.flinty.oamail.mail.SearchRepository
import moe.flinty.oamail.prefetch.AndroidDeviceConditionsProvider
import moe.flinty.oamail.prefetch.AndroidNetworkEligibilityProvider
import moe.flinty.oamail.prefetch.DefaultPrefetchScheduler
import moe.flinty.oamail.prefetch.DeviceConditionsProvider
import moe.flinty.oamail.prefetch.NetworkEligibilityProvider
import moe.flinty.oamail.prefetch.OAMailWorkerFactory
import moe.flinty.oamail.prefetch.PrefetchResult
import moe.flinty.oamail.prefetch.PrefetchResultStore
import moe.flinty.oamail.prefetch.PrefetchRunner
import moe.flinty.oamail.prefetch.PrefetchScheduler
import moe.flinty.oamail.prefetch.PrefetchStartupBootstrap
import moe.flinty.oamail.prefetch.PrefetchStatusSnapshot
import moe.flinty.oamail.prefetch.PrefetchWorkerDependencies
import moe.flinty.oamail.prefetch.TriggerReason
import moe.flinty.oamail.reader.BodyRepository
import moe.flinty.oamail.reader.DefaultBodyRepository
import moe.flinty.oamail.reader.ExternalImageLoader
import moe.flinty.oamail.reader.ExternalImagePolicy
import moe.flinty.oamail.reader.HtmlSanitizer
import moe.flinty.oamail.reader.ReadingSession
import moe.flinty.oamail.state.DefaultImagePermissionStore
import moe.flinty.oamail.state.DefaultSettingsRepository
import moe.flinty.oamail.state.PreferencesEntity
import moe.flinty.oamail.state.SettingsRepository
import moe.flinty.oamail.state.SettingsSnapshot
import moe.flinty.oamail.ui.AppDependencies
import moe.flinty.oamail.ui.ColdStartPreload
import moe.flinty.oamail.ui.IdentityServices

@OptIn(ExperimentalCoroutinesApi::class)
class AppContainer(context: Context) : AppDependencies {
    val applicationContext: Context = context.applicationContext
    val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val sessionRuntime = SessionRuntime()

    // Startup Step 1: Create CredentialVault.
    private val credentialVault = CredentialVault(applicationContext)

    // Startup Step 2: Prepare user DB / cache storage & crash recovery runtime.
    val databaseFactory = DatabaseFactory(applicationContext, credentialVault)
    val downloadCoordinator = DownloadCoordinator(maxDownloads = DownloadCoordinator.DEFAULT_MAX_DOWNLOADS)

    val storageRuntime: IdentityStorageRuntime = IdentityStorageRuntime(
        noBackupFilesDir = applicationContext.noBackupFilesDir,
        databaseFactory = databaseFactory,
        vault = credentialVault,
        sessionRuntime = sessionRuntime,
        onCancelWork = { identity ->
            defaultPrefetchScheduler.cancelTransientWork(identity)
            shareLeaseStore.revokeIdentity(identity)
            externalImageLoader.closeIdentitySessions(identity)
            downloadCoordinator.cancelIdentity(identity)
        },
        onCancelRecoveryWork = { identity ->
            defaultPrefetchScheduler.stop(identity)
            shareLeaseStore.revokeIdentity(identity)
            externalImageLoader.closeIdentitySessions(identity)
            downloadCoordinator.cancelIdentity(identity)
        },
        onPrefetchPolicyChanged = { identity, updatedSettings ->
            defaultPrefetchScheduler.cancelTransientWork(identity)
            val activeStamp = sessionRuntime.current.value?.takeIf { it.identity == identity }
            if (activeStamp != null) {
                defaultPrefetchScheduler.reconcile(activeStamp, updatedSettings)
            } else if (!updatedSettings.prefetch.enabled) {
                defaultPrefetchScheduler.cancel(identity)
            }
        },
    )

    override val shareLeaseStore: DefaultShareLeaseStore = DefaultShareLeaseStore(
        context = applicationContext,
        currentStamp = { sessionRuntime.current.value ?: throw StaleSessionException() },
        storageHandleFor = storageRuntime::getOrOpen,
    )
    val attachmentShareLeases: ShareLeaseStore = shareLeaseStore

    private val suppressedImageEpochs = MutableStateFlow<Map<IdentityKey, Long>>(emptyMap())
    private val suppressedAllImageUpToEpoch = MutableStateFlow(0L)

    private val allowedExternalImageSenders: Flow<Set<String>> = combine(
        sessionRuntime.current,
        suppressedImageEpochs,
        suppressedAllImageUpToEpoch,
    ) { stamp, suppressed, suppressedAllEpoch ->
        when {
            stamp == null -> null
            stamp.epoch <= suppressedAllEpoch -> null
            stamp.epoch <= (suppressed[stamp.identity] ?: 0L) -> null
            else -> stamp
        }
    }.distinctUntilChanged().flatMapLatest { stamp ->
        if (stamp == null) {
            flowOf(emptySet())
        } else {
            flow {
                val handle = runCatching { storageRuntime.getOrOpen(stamp.identity) }.getOrNull()
                if (handle == null || sessionRuntime.current.value != stamp) {
                    emit(emptySet())
                } else {
                    emitAll(
                        DefaultImagePermissionStore(stamp.identity, handle.userStateDatabase)
                            .allowed
                            .catch { emit(emptySet()) },
                    )
                }
            }
        }
    }
    override val externalImagePolicy: ExternalImagePolicy = ExternalImagePolicy(
        allowedSendersFlow = allowedExternalImageSenders,
        scope = applicationScope,
    )
    val externalImageLoader: ExternalImageLoader = ExternalImageLoader(
        policy = externalImagePolicy,
        downloadCoordinator = downloadCoordinator,
        stampProvider = { sessionRuntime.current.value ?: throw StaleSessionException() },
        isVpnActive = { isActiveNetworkVpn(applicationContext) },
    )

    private fun isActiveNetworkVpn(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        return try {
            val active = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(active) ?: return false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        } catch (_: SecurityException) {
            false
        } catch (_: RuntimeException) {
            false
        }
    }

    private fun suppressAndCloseExternalImages(identity: IdentityKey) {
        val epoch = sessionRuntime.current.value?.takeIf { it.identity == identity }?.epoch
        if (epoch != null) {
            suppressedImageEpochs.update { map -> map + (identity to maxOf(map[identity] ?: 0L, epoch)) }
        }
        externalImageLoader.closeIdentitySessions(identity)
    }

    private val externalImageLifecycleParticipant = object : IdentityLifecycle.Participant {
        override suspend fun stop(identity: IdentityKey) {
            suppressAndCloseExternalImages(identity)
        }

        override suspend fun stopAndPurge(identity: IdentityKey) {
            stop(identity)
        }

        override suspend fun stopAll() {
            val epoch = sessionRuntime.current.value?.epoch
            if (epoch != null) {
                suppressedAllImageUpToEpoch.update { prev -> maxOf(prev, epoch) }
            }
            externalImageLoader.closeAllSessions()
        }

        override suspend fun stopAndPurgeAll() {
            stopAll()
        }
    }

    private val records = VaultRecords(credentialVault)
    private val connectionCoordinator = ConnectionCoordinator(applicationScope)
    val sessionNetwork = SessionNetwork(sessionRuntime, records, applicationScope)
    val openArchiverApi: OpenArchiverApi = DefaultOpenArchiverApi(sessionNetwork)
    val remoteContentSource = RemoteContentSource(sessionNetwork)
    val resourceAccessPolicy = ResourceAccessPolicy()
    private val defaultMailRepository: DefaultMailRepository = DefaultMailRepository(
        api = openArchiverApi,
        remoteContentSource = remoteContentSource,
        downloadCoordinator = downloadCoordinator,
        currentStamp = { sessionRuntime.current.value ?: throw StaleSessionException() },
        storageHandleFor = storageRuntime::getOrOpen,
        onInvalidateDeletedMails = { identity, deletedIds ->
            for (mailId in deletedIds) {
                val key = MailKey(identity, mailId)
                shareLeaseStore.revokeMail(key)
                externalImageLoader.closeMailSessions(key)
            }
        },
    )
    override val mailRepository: MailRepository = defaultMailRepository
    override val searchRepository: SearchRepository = DefaultSearchRepository(
        api = openArchiverApi,
        currentStamp = { sessionRuntime.current.value ?: throw StaleSessionException() },
        cacheManagerFor = { identity -> storageRuntime.getOrOpen(identity).cacheManager },
    )
    val htmlSanitizer = HtmlSanitizer()
    override val bodyRepository: BodyRepository = DefaultBodyRepository(
        mailRepository = mailRepository,
        currentStamp = { sessionRuntime.current.value ?: throw StaleSessionException() },
        storageHandleFor = storageRuntime::getOrOpen,
        htmlSanitizer = htmlSanitizer,
    )
    override val attachmentRepository: AttachmentRepository = DefaultAttachmentRepository(
        remoteContentSource = remoteContentSource,
        downloadCoordinator = downloadCoordinator,
        currentStamp = { sessionRuntime.current.value ?: throw StaleSessionException() },
        storageHandleFor = storageRuntime::getOrOpen,
    )
    override val attachmentExporter: AttachmentExporter = DefaultAttachmentExporter(
        contentResolver = applicationContext.contentResolver,
        remoteContentSource = remoteContentSource,
        downloadCoordinator = downloadCoordinator,
        currentStamp = { sessionRuntime.current.value ?: throw StaleSessionException() },
        storageHandleFor = storageRuntime::getOrOpen,
    )
    override val networkEligibilityProvider: NetworkEligibilityProvider = AndroidNetworkEligibilityProvider(applicationContext)
    val deviceConditionsProvider: DeviceConditionsProvider = AndroidDeviceConditionsProvider(applicationContext)
    val prefetchRunner: PrefetchRunner = PrefetchRunner(
        api = openArchiverApi,
        bodyRepository = bodyRepository,
        storageHandleFor = storageRuntime::getOrOpen,
        currentStamp = { sessionRuntime.current.value },
        networkProvider = networkEligibilityProvider,
        deviceConditionsProvider = deviceConditionsProvider,
        persistentEpochFor = sessionNetwork::persistentSessionEpoch,
    )
    private val defaultPrefetchScheduler: DefaultPrefetchScheduler = DefaultPrefetchScheduler(
        workManagerProvider = { WorkManager.getInstance(applicationContext) },
        currentStamp = { sessionRuntime.current.value },
        storageHandleFor = storageRuntime::getOrOpen,
        prefetchRunner = prefetchRunner,
        persistentEpochFor = sessionNetwork::persistentSessionEpoch,
    )
    override val prefetchScheduler: PrefetchScheduler = defaultPrefetchScheduler

    private val prefetchRunnerLifecycleParticipant = object : IdentityLifecycle.Participant {
        override suspend fun stop(identity: IdentityKey) = prefetchRunner.cancelIdentity(identity)
        override suspend fun stopAndPurge(identity: IdentityKey) = prefetchRunner.cancelIdentity(identity)
        override suspend fun stopAll() = prefetchRunner.cancelAll()
        override suspend fun stopAndPurgeAll() = prefetchRunner.cancelAll()
    }

    private val postBootstrapLock = Any()
    private var postBootstrapJob: Job? = null

    private val coldStartLock = Any()
    private val coldStartInProgress = AtomicBoolean(false)
    private val coldStartPreload = AtomicReference<ColdStartPreload?>(null)
    private var coldStartBootstrapDeferred: Deferred<SessionStamp?>? = null
    private var coldStartBootstrapConsumed = false

    private fun cancelPostBootstrap() {
        synchronized(postBootstrapLock) {
            postBootstrapJob?.cancel()
            postBootstrapJob = null
        }
    }

    private fun clearColdStartPreload(invalidateDeferred: Boolean) {
        coldStartPreload.set(null)
        defaultMailRepository.clearColdStartPreload()
        if (invalidateDeferred) {
            synchronized(coldStartLock) {
                coldStartBootstrapConsumed = true
            }
        }
    }

    private fun onLifecycleStop() {
        cancelPostBootstrap()
        clearColdStartPreload(invalidateDeferred = !coldStartInProgress.get())
    }

    private val postBootstrapLifecycleParticipant = object : IdentityLifecycle.Participant {
        override suspend fun stop(identity: IdentityKey) = onLifecycleStop()
        override suspend fun stopAndPurge(identity: IdentityKey) = onLifecycleStop()
        override suspend fun stopAll() = onLifecycleStop()
        override suspend fun stopAndPurgeAll() = onLifecycleStop()
    }

    // Startup Step 3: Register ALL IdentityLifecycle participants BEFORE ConnectionRepository / restore().
    private val identityLifecycle = IdentityLifecycle(
        listOf(
            postBootstrapLifecycleParticipant,
            defaultPrefetchScheduler,
            prefetchRunnerLifecycleParticipant,
            shareLeaseStore,
            externalImageLifecycleParticipant,
            downloadCoordinator,
            sessionNetwork,
            storageRuntime,
        ),
    )

    private val trackedConnections = SavedConnectionTracker(
        DefaultConnectionRepository(
            records,
            sessionRuntime,
            identityLifecycle,
            sessionNetwork,
            connectionCoordinator,
            ConnectionVerifier()::verify,
        ),
    )
    override val connectionRepository: ConnectionRepository = trackedConnections
    override val currentSession: StateFlow<SessionStamp?> = sessionRuntime.current

    // Startup Steps 4 & 5: Restore sealed session -> CacheRecovery.reconcile -> PrefetchScheduler.reconcile -> APP_START.
    private val startupBootstrap = PrefetchStartupBootstrap(
        currentStamp = { sessionRuntime.current.value },
        restoreSession = {
            val saved = connectionRepository.restore() ?: return@PrefetchStartupBootstrap null
            sessionRuntime.current.value?.takeIf { it.identity == saved.identity }
        },
        isRecoveryReady = { identity ->
            storageRuntime.getOrOpen(identity).recovery.isReady.value
        },
        reconcileCacheRecovery = { identity ->
            storageRuntime.getOrOpen(identity).recovery.reconcile(identity)
        },
        readSettings = { identity ->
            storageRuntime.getOrOpen(identity).settingsRepository.observe().first()
        },
        reconcileScheduler = { stamp, settings ->
            defaultPrefetchScheduler.reconcile(stamp, settings)
        },
        triggerAppStart = { stamp ->
            defaultPrefetchScheduler.trigger(stamp, TriggerReason.APP_START)
        },
        reconcileCacheRecoveryFast = { identity ->
            storageRuntime.getOrOpen(identity).recovery.reconcileFast(identity)
        },
        verifyCommittedObjectsBackground = { identity ->
            storageRuntime.getOrOpen(identity).recovery.verifyCommittedObjectsBackground(identity)
        },
    )

    private val workerDependencies: PrefetchWorkerDependencies = object : PrefetchWorkerDependencies {
        override suspend fun ensureSessionReadyForWorker(): SessionStamp? =
            startupBootstrap.ensureReadyForWorker()

        override fun currentStamp(): SessionStamp? = sessionRuntime.current.value

        override suspend fun persistentSessionEpoch(stamp: SessionStamp): Long =
            sessionNetwork.persistentSessionEpoch(stamp)

        override suspend fun readSettings(identity: IdentityKey): SettingsSnapshot =
            storageRuntime.getOrOpen(identity).settingsRepository.observe().first()

        override suspend fun readCacheGeneration(identity: IdentityKey): Long {
            val handle = storageRuntime.getOrOpen(identity)
            return withContext(Dispatchers.IO) {
                handle.userStateDatabase.cachePolicyDao().get()?.cacheGeneration ?: 1L
            }
        }

        override suspend fun readPrefetchStatus(identity: IdentityKey): PrefetchStatusSnapshot =
            storageRuntime.getOrOpen(identity).prefetchResultStore.read()

        override suspend fun runPrefetch(stamp: SessionStamp, settingsRevision: Long): PrefetchResult =
            prefetchRunner.run(stamp, settingsRevision)

        override suspend fun scheduleRetry(
            stamp: SessionStamp,
            cacheGeneration: Long,
            settings: SettingsSnapshot,
            notBefore: Instant,
        ) {
            defaultPrefetchScheduler.scheduleRetry(stamp, cacheGeneration, settings, notBefore)
        }
    }

    val workerFactory: OAMailWorkerFactory = OAMailWorkerFactory { workerDependencies }

    /**
     * Launches cold-start session restoration, SQLCipher native library preload, and initial UI
     * cache hydration on [Dispatchers.IO]. [startSession] joins the same in-flight/completed work
     * once so startup recovery never runs twice.
     */
    fun prewarmColdStart() {
        synchronized(coldStartLock) {
            if (coldStartBootstrapDeferred != null || coldStartBootstrapConsumed) return
            coldStartInProgress.set(true)
            coldStartBootstrapDeferred = applicationScope.async(Dispatchers.IO) {
                try {
                    val sqlCipherPreload = launch(Dispatchers.IO) {
                        try {
                            System.loadLibrary("sqlcipher")
                        } catch (_: LinkageError) {
                            // DatabaseFactory enforces native load if a DB actually opens.
                        } catch (_: SecurityException) {
                            // Ignore and let DatabaseFactory handle normally.
                        }
                    }
                    val stamp = startupBootstrap.bootstrapFast()
                    if (stamp == null) {
                        sqlCipherPreload.cancel()
                        coldStartPreload.set(ColdStartPreload(stamp = null))
                        return@async null
                    }
                    val preloaded = preloadForStamp(stamp)
                    if (sessionRuntime.current.value == stamp) {
                        preloaded.initialCachedPage?.let { page ->
                            defaultMailRepository.stageColdStartPreload(
                                stamp = stamp,
                                query = ListQuery(),
                                window = page,
                                lastSyncedAtMillis = preloaded.lastSyncedAtMillis,
                            )
                        }
                        coldStartPreload.set(preloaded)
                    }
                    stamp
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: AppFailureException) {
                    coldStartPreload.set(ColdStartPreload(stamp = null, failure = failure.failure))
                    throw failure
                } finally {
                    coldStartInProgress.set(false)
                }
            }
        }
    }

    private suspend fun preloadForStamp(stamp: SessionStamp): ColdStartPreload = coroutineScope {
        val servicesDeferred = async(Dispatchers.IO) {
            try {
                identityServices(stamp.identity)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        }
        val appearanceDeferred = async(Dispatchers.IO) {
            try {
                val handle = storageRuntime.getOrOpen(stamp.identity)
                val prefs = handle.userStateDatabase.preferencesDao().get() ?: PreferencesEntity()
                DefaultSettingsRepository.run { prefs.toAppearance() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        }
        val lastSyncedDeferred = async(Dispatchers.IO) {
            try {
                defaultMailRepository.lastSyncedAtMillis()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        }
        val cachedPageDeferred = async(Dispatchers.IO) {
            try {
                defaultMailRepository.readAllCachedPage(
                    query = ListQuery(),
                    limit = MergedSourcePager.DEFAULT_PAGE_SIZE,
                    offset = 0,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        }
        ColdStartPreload(
            stamp = stamp,
            appearance = appearanceDeferred.await(),
            initialCachedPage = cachedPageDeferred.await(),
            lastSyncedAtMillis = lastSyncedDeferred.await(),
            failure = null,
            identityServices = servicesDeferred.await(),
        )
    }

    override fun isColdStartInProgress(): Boolean = coldStartInProgress.get()

    override fun peekColdStartPreload(): ColdStartPreload? {
        val snapshot = coldStartPreload.get() ?: return null
        val liveStamp = sessionRuntime.current.value
        if (snapshot.stamp != liveStamp) {
            coldStartPreload.compareAndSet(snapshot, null)
            defaultMailRepository.clearColdStartPreload()
            return null
        }
        return snapshot
    }

    suspend fun bootstrap(triggerAppStart: Boolean = true): SessionStamp? =
        startupBootstrap.bootstrap(triggerAppStart = triggerAppStart)

    override suspend fun startSession(triggerAppStart: Boolean): SessionStamp? {
        val prewarm = synchronized(coldStartLock) {
            val current = coldStartBootstrapDeferred
            if (current != null && !coldStartBootstrapConsumed) {
                coldStartBootstrapConsumed = true
                current
            } else {
                coldStartBootstrapConsumed = true
                null
            }
        }
        val stamp = if (prewarm != null) {
            val prewarmed = prewarm.await()
            if (prewarmed == null && sessionRuntime.current.value != null) {
                clearColdStartPreload(invalidateDeferred = true)
                startupBootstrap.bootstrapFast()
            } else {
                prewarmed
            }
        } else {
            clearColdStartPreload(invalidateDeferred = true)
            startupBootstrap.bootstrapFast()
        } ?: return null
        synchronized(postBootstrapLock) {
            postBootstrapJob?.cancel()
            postBootstrapJob = applicationScope.launch {
                try {
                    startupBootstrap.completePostBootstrap(stamp, triggerAppStart = triggerAppStart)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Best-effort post-bootstrap work (scheduler reconciliation & background integrity verify).
                }
            }
        }
        return stamp
    }

    private val identityServicesMutex = Mutex()
    private var identityServicesCache: Pair<IdentityStorageHandle, ContainerIdentityServices>? = null

    override suspend fun identityServices(identity: IdentityKey): IdentityServices {
        return identityServicesMutex.withLock {
            val saved = trackedConnections.saved.value?.takeIf { it.identity == identity }
                ?: throw StaleSessionException()
            val handle = storageRuntime.getOrOpen(identity)
            identityServicesCache
                ?.takeIf { (cachedHandle, services) ->
                    cachedHandle === handle &&
                        services.identity == identity &&
                        services.baseline == saved.baseline
                }
                ?.second
                ?: ContainerIdentityServices(
                    identity = identity,
                    baseline = saved.baseline,
                    handle = handle,
                    api = openArchiverApi,
                    currentStamp = { sessionRuntime.current.value },
                ).also { identityServicesCache = handle to it }
        }
    }

    override suspend fun openReadingSession(key: MailKey): ReadingSession {
        val services = identityServices(key.identity)
        return ReadingSession.openForeground(
            key = key,
            bodyRepository = bodyRepository,
            readStateStore = services.readStateStore,
            storageHandleFor = storageRuntime::getOrOpen,
            currentStamp = { sessionRuntime.current.value ?: throw StaleSessionException() },
            externalImageLoader = externalImageLoader,
        )
    }

    suspend fun settingsRepositoryFor(identity: IdentityKey): SettingsRepository =
        storageRuntime.getOrOpen(identity).settingsRepository

    suspend fun prefetchResultStoreFor(identity: IdentityKey): PrefetchResultStore =
        storageRuntime.getOrOpen(identity).prefetchResultStore

    suspend fun resourceWithdrawalExecutorFor(identity: IdentityKey): ResourceWithdrawalExecutor {
        val handle = storageRuntime.getOrOpen(identity)
        return ResourceWithdrawalExecutor(
            cacheManager = handle.cacheManager,
            objectStore = handle.objectStore,
            downloadCoordinator = downloadCoordinator,
            policy = resourceAccessPolicy,
            onInvalidatePins = { key ->
                shareLeaseStore.revokeMail(key)
                externalImageLoader.closeMailSessions(key)
            },
            onInvalidateAttachment = { key, _ ->
                shareLeaseStore.revokeMail(key)
            },
        )
    }
}
