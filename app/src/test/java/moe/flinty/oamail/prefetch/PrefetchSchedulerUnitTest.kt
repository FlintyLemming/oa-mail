package moe.flinty.oamail.prefetch

import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import moe.flinty.oamail.cache.DatabaseFactory
import moe.flinty.oamail.cache.MIB
import moe.flinty.oamail.connection.derivePersistentSessionEpoch
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.SessionStamp
import moe.flinty.oamail.state.Appearance
import moe.flinty.oamail.state.PrefetchPolicy
import moe.flinty.oamail.state.SettingsRepository
import moe.flinty.oamail.state.SettingsSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class PrefetchSchedulerUnitTest {
    private val identity1 = IdentityKey("https://mail.corp.example/team/api/v1/", "alice@corp.example")
    private val identity1Equivalent = IdentityKey("https://MAIL.CORP.EXAMPLE/team/api/v1", "alice@corp.example")
    private val identity2 = IdentityKey("https://mail.corp.example/team/api/v1/", "bob@corp.example")
    private val identityOtherSubpath = IdentityKey("https://mail.corp.example/other/api/v1/", "alice@corp.example")
    private val stamp1 = SessionStamp(identity1, 1L)
    private val baseNow = Instant.parse("2026-12-08T12:00:00Z")

    @Test
    fun workNamesTagsAndDataAreIdentityScopedStableAndContainZeroSecrets() {
        val p1 = periodicWorkName(identity1)
        assertEquals(p1, periodicWorkName(identity1Equivalent))
        assertNotEquals(p1, periodicWorkName(identity2))
        assertNotEquals(p1, periodicWorkName(identityOtherSubpath))

        val o1 = oneTimeWorkName(identity1)
        val r1 = retryWorkName(identity1)
        val t1 = identityWorkTag(identity1)
        assertEquals(4, setOf(p1, o1, r1, t1).size)

        listOf(p1, o1, r1, t1).forEach { value ->
            assertFalse("Leaked host: $value", value.contains("corp.example", ignoreCase = true))
            assertFalse("Leaked user: $value", value.contains("alice", ignoreCase = true))
            assertFalse("Leaked subpath: $value", value.contains("team", ignoreCase = true))
        }

        val hash = DatabaseFactory.identityStorageHash(identity1)
        val data = buildPrefetchWorkData(
            identityHash = hash,
            epoch = 3L,
            cacheGeneration = 7L,
            settingsRevision = 5L,
            workKind = WORK_KIND_PERIODIC,
        )
        assertEquals(
            setOf(KEY_IDENTITY_HASH, KEY_EPOCH, KEY_CACHE_GENERATION, KEY_SETTINGS_REVISION, KEY_WORK_KIND),
            data.keyValueMap.keys,
        )
        assertEquals(hash, data.getString(KEY_IDENTITY_HASH))
        assertEquals(3L, data.getLong(KEY_EPOCH, -1L))
        assertEquals(7L, data.getLong(KEY_CACHE_GENERATION, -1L))
        assertEquals(5L, data.getLong(KEY_SETTINGS_REVISION, -1L))
        assertEquals(WORK_KIND_PERIODIC, data.getString(KEY_WORK_KIND))

        val wifiConstraints = buildPrefetchConstraints(PrefetchPolicy(wifiOnly = true))
        assertEquals(NetworkType.UNMETERED, wifiConstraints.requiredNetworkType)
        assertTrue(wifiConstraints.requiresBatteryNotLow())
        assertTrue(wifiConstraints.requiresStorageNotLow())

        val cellularConstraints = buildPrefetchConstraints(PrefetchPolicy(wifiOnly = false))
        assertEquals(NetworkType.CONNECTED, cellularConstraints.requiredNetworkType)
        assertTrue(cellularConstraints.requiresBatteryNotLow())
        assertTrue(cellularConstraints.requiresStorageNotLow())
    }

    @Test
    fun reconcileUpdatesSinglePeriodicAndDisableOrClearMailCacheCancelsProperly() = runBlocking {
        val gateway = RecordingWorkManagerGateway()
        val cancelledIdentities = CopyOnWriteArrayList<IdentityKey>()
        val settingsRepo = FakeSettingsRepo(SettingsSnapshot(PrefetchPolicy(), Appearance(), 512L * MIB, 1L))
        val resultStore = FakeResultStore()
        val generation = AtomicLong(1L)

        val scheduler = DefaultPrefetchScheduler(
            gateway = gateway,
            currentStamp = { stamp1 },
            settingsRepositoryFor = { settingsRepo },
            resultStoreFor = { resultStore },
            readCacheGeneration = { generation.get() },
            cancelRunnerIdentity = { cancelledIdentities += it },
            cancelRunnerAll = {},
            clock = FixedClock(baseNow),
        )

        // 3x reconcile + interval change -> strictly 1 unique periodic name with UPDATE policy.
        val s1 = settingsRepo.current
        scheduler.reconcile(stamp1, s1)
        scheduler.reconcile(stamp1, s1)
        val s2 = s1.copy(prefetch = s1.prefetch.copy(intervalMinutes = 45L, wifiOnly = false), revision = 2L)
        scheduler.reconcile(stamp1, s2)

        assertEquals(1, gateway.activePeriodic.size)
        val periodic = gateway.activePeriodic.getValue(periodicWorkName(identity1))
        assertEquals(ExistingPeriodicWorkPolicy.UPDATE, periodic.existingPolicy)
        assertEquals(NetworkType.CONNECTED, periodic.constraints.requiredNetworkType)
        assertEquals(45L, periodic.intervalMinutes)
        assertEquals(2L, periodic.inputData.getLong(KEY_SETTINGS_REVISION, -1L))

        // Trigger APP_START twice + MANUAL_REFRESH -> at most 1 immediate work (KEEP) and APP_START is at-most-once.
        scheduler.trigger(stamp1, TriggerReason.APP_START)
        scheduler.trigger(stamp1, TriggerReason.APP_START)
        scheduler.trigger(stamp1, TriggerReason.MANUAL_REFRESH)
        assertEquals(1, gateway.activeOneTime.size)
        assertEquals(ExistingWorkPolicy.KEEP, gateway.activeOneTime.getValue(oneTimeWorkName(identity1)).existingPolicy)
        assertEquals("APP_START must fire at most once per (identity, epoch)", 2, gateway.enqueuedOneTimeCount.get())

        // Schedule delayed retry for 2h notBefore -> uses unique retryWorkName with exact 7200s initialDelay, never duplicates periodic.
        scheduler.scheduleRetry(stamp1, 1L, s2, baseNow.plusSeconds(7200))
        val retry = gateway.activeOneTime.getValue(retryWorkName(identity1))
        assertEquals(ExistingWorkPolicy.REPLACE, retry.existingPolicy)
        assertEquals(7_200_000L, retry.initialDelayMillis)
        assertEquals(1, gateway.activePeriodic.size)

        // clearMailCache -> cancelTransientWork cancels runner + one-time + retry, keeps periodic intact, NEVER triggers!
        val beforeClearEnqueues = gateway.enqueuedOneTimeCount.get()
        scheduler.cancelTransientWork(identity1)
        assertTrue(cancelledIdentities.contains(identity1))
        assertFalse(gateway.activeOneTime.containsKey(oneTimeWorkName(identity1)))
        assertFalse(gateway.activeOneTime.containsKey(retryWorkName(identity1)))
        assertTrue("Periodic schedule must remain eligible after clearMailCache", gateway.activePeriodic.containsKey(periodicWorkName(identity1)))
        assertEquals("clearMailCache must never trigger immediate refetch", beforeClearEnqueues, gateway.enqueuedOneTimeCount.get())

        // Disabling prefetch cancels ALL work (periodic + one-time + retry + tag).
        val disabled = s2.copy(prefetch = s2.prefetch.copy(enabled = false), revision = 3L)
        scheduler.reconcile(stamp1, disabled)
        assertTrue(gateway.activePeriodic.isEmpty())
        assertTrue(gateway.activeOneTime.isEmpty())
        assertTrue(gateway.cancelledTags.contains(identityWorkTag(identity1)))
    }

    @Test
    fun identityLifecycleStopAndPurgeCancelsIdentityAndStopAllCancelsAllTag() = runBlocking {
        val gateway = RecordingWorkManagerGateway()
        val cancelledIdentities = CopyOnWriteArrayList<IdentityKey>()
        val cancelledAll = AtomicInteger(0)
        val settingsRepo = FakeSettingsRepo(SettingsSnapshot(PrefetchPolicy(), Appearance(), 512L * MIB, 1L))
        val scheduler = DefaultPrefetchScheduler(
            gateway = gateway,
            currentStamp = { stamp1 },
            settingsRepositoryFor = { settingsRepo },
            resultStoreFor = { FakeResultStore() },
            readCacheGeneration = { 1L },
            cancelRunnerIdentity = { cancelledIdentities += it },
            cancelRunnerAll = { cancelledAll.incrementAndGet() },
            clock = FixedClock(baseNow),
        )

        scheduler.reconcile(stamp1, settingsRepo.current)
        scheduler.trigger(stamp1, TriggerReason.MANUAL_REFRESH)
        assertEquals(1, gateway.activePeriodic.size)
        assertEquals(1, gateway.activeOneTime.size)

        scheduler.stopAndPurge(identity1)
        assertTrue(gateway.activePeriodic.isEmpty())
        assertTrue(gateway.activeOneTime.isEmpty())
        assertTrue(cancelledIdentities.contains(identity1))

        scheduler.stopAndPurgeAll()
        assertEquals(1, cancelledAll.get())
        assertTrue(gateway.cancelledTags.contains(ALL_PREFETCH_WORK_TAG))
    }

    @Test
    fun workerRejectsStaleInputsSchedulesRetryForNotBeforeStopsOnAuthAndPropagatesCancellation() = runBlocking {
        val hash1 = DatabaseFactory.identityStorageHash(identity1)
        val wrongHash = DatabaseFactory.identityStorageHash(identity2)
        val currentGeneration = AtomicLong(2L)
        val settingsSnapshot = MutableStateFlow(SettingsSnapshot(PrefetchPolicy(), Appearance(), 512L * MIB, 3L))
        val currentStatus = MutableStateFlow(PrefetchStatusSnapshot(PrefetchResult(0, 0, 0, PauseReason.NONE, null)))
        val runnerCalls = AtomicInteger(0)
        val scheduledRetries = CopyOnWriteArrayList<Instant>()
        var runnerAction: suspend (SessionStamp, Long) -> PrefetchResult = { _, _ ->
            runnerCalls.incrementAndGet()
            PrefetchResult(1, 0, 0, PauseReason.NONE, baseNow)
        }

        val deps = object : PrefetchWorkerDependencies {
            override suspend fun ensureSessionReadyForWorker(): SessionStamp? = stamp1
            override fun currentStamp(): SessionStamp? = stamp1
            override suspend fun readSettings(identity: IdentityKey): SettingsSnapshot = settingsSnapshot.value
            override suspend fun readCacheGeneration(identity: IdentityKey): Long = currentGeneration.get()
            override suspend fun readPrefetchStatus(identity: IdentityKey): PrefetchStatusSnapshot = currentStatus.value
            override suspend fun runPrefetch(stamp: SessionStamp, settingsRevision: Long): PrefetchResult =
                runnerAction(stamp, settingsRevision)
            override suspend fun scheduleRetry(
                stamp: SessionStamp,
                cacheGeneration: Long,
                settings: SettingsSnapshot,
                notBefore: Instant,
            ) {
                scheduledRetries += notBefore
            }
        }

        // 1. Stale identityHash -> Result.success(), 0 runner calls.
        assertEquals(
            ListenableWorker.Result.success(),
            executePrefetchWork(buildPrefetchWorkData(wrongHash, 1L, 2L, 3L, WORK_KIND_PERIODIC), deps),
        )
        // 2. Stale epoch -> Result.success(), 0 runner calls.
        assertEquals(
            ListenableWorker.Result.success(),
            executePrefetchWork(buildPrefetchWorkData(hash1, 99L, 2L, 3L, WORK_KIND_PERIODIC), deps),
        )
        // 3. Stale settingsRevision -> Result.success(), 0 runner calls.
        assertEquals(
            ListenableWorker.Result.success(),
            executePrefetchWork(buildPrefetchWorkData(hash1, 1L, 2L, 2L, WORK_KIND_PERIODIC), deps),
        )
        // 4. Stale cacheGeneration on ONE-TIME work (e.g., queued before clearMailCache) -> Result.success(), 0 runner calls.
        assertEquals(
            ListenableWorker.Result.success(),
            executePrefetchWork(buildPrefetchWorkData(hash1, 1L, 1L, 3L, WORK_KIND_MANUAL_REFRESH), deps),
        )
        assertEquals(0, runnerCalls.get())

        // 5. PERIODIC work after an earlier clearMailCache (currentGeneration=2 > inputGeneration=1) STILL runs!
        assertEquals(
            ListenableWorker.Result.success(),
            executePrefetchWork(buildPrefetchWorkData(hash1, 1L, 1L, 3L, WORK_KIND_PERIODIC), deps),
        )
        assertEquals(1, runnerCalls.get())
        assertTrue(scheduledRetries.isEmpty())

        // 6. Transient failure with notBefore & shouldScheduleRetry=true -> schedules unique retry with exact notBefore!
        val retryAt = baseNow.plusSeconds(7200)
        runnerAction = { _, _ ->
            runnerCalls.incrementAndGet()
            val res = PrefetchResult(0, 0, 1, PauseReason.NETWORK, null)
            currentStatus.value = PrefetchStatusSnapshot(
                result = res,
                notBefore = retryAt,
                consecutiveTransientFailures = 1,
            )
            res
        }
        assertEquals(
            ListenableWorker.Result.success(),
            executePrefetchWork(buildPrefetchWorkData(hash1, 1L, 2L, 3L, WORK_KIND_PERIODIC), deps),
        )
        assertEquals(listOf(retryAt), scheduledRetries)

        // 7. 401 Authentication failure -> NEVER schedules retry work!
        scheduledRetries.clear()
        runnerAction = { _, _ ->
            runnerCalls.incrementAndGet()
            val res = PrefetchResult(0, 0, 1, PauseReason.AUTHENTICATION, null)
            currentStatus.value = PrefetchStatusSnapshot(
                result = res,
                notBefore = null,
                consecutiveTransientFailures = 0,
                authFailedEpoch = 1L,
            )
            res
        }
        assertEquals(
            ListenableWorker.Result.success(),
            executePrefetchWork(buildPrefetchWorkData(hash1, 1L, 2L, 3L, WORK_KIND_PERIODIC), deps),
        )
        assertTrue("Auth failure must never schedule retry", scheduledRetries.isEmpty())

        // 8. CancellationException MUST propagate out cleanly during runner OR post-run verification.
        runnerAction = { _, _ -> throw CancellationException("WorkManager stopped worker") }
        try {
            executePrefetchWork(buildPrefetchWorkData(hash1, 1L, 2L, 3L, WORK_KIND_PERIODIC), deps)
            fail("Expected CancellationException to propagate")
        } catch (_: CancellationException) {
            // expected
        }

        val cancelOnSecondGenerationRead = AtomicInteger(0)
        val postVerifyCancelDeps = object : PrefetchWorkerDependencies by deps {
            override suspend fun readCacheGeneration(identity: IdentityKey): Long {
                if (cancelOnSecondGenerationRead.incrementAndGet() == 2) {
                    throw CancellationException("Cancelled during post-run verification")
                }
                return currentGeneration.get()
            }
            override suspend fun runPrefetch(stamp: SessionStamp, settingsRevision: Long): PrefetchResult =
                PrefetchResult(1, 0, 0, PauseReason.NONE, baseNow)
        }
        try {
            executePrefetchWork(buildPrefetchWorkData(hash1, 1L, 2L, 3L, WORK_KIND_PERIODIC), postVerifyCancelDeps)
            fail("Expected CancellationException during post-run verification to propagate")
        } catch (_: CancellationException) {
            // expected
        }
    }

    @Test
    fun startupBootstrapEnforcesExactOrderWarmWorkerFastPathAndColdStartRecovery() = runBlocking {
        val events = CopyOnWriteArrayList<String>()
        val recovered = AtomicBoolean(false)
        var liveStamp: SessionStamp? = null
        val settings = SettingsSnapshot(PrefetchPolicy(), Appearance(), 512L * MIB, 1L)

        val bootstrap = PrefetchStartupBootstrap(
            currentStamp = { liveStamp },
            restoreSession = {
                events += "restore"
                liveStamp = stamp1
                stamp1
            },
            isRecoveryReady = { recovered.get() },
            reconcileCacheRecovery = {
                events += "cache_recovery"
                recovered.set(true)
            },
            readSettings = {
                events += "read_settings"
                settings
            },
            reconcileScheduler = { _, _ -> events += "reconcile_scheduler" },
            triggerAppStart = { _ -> events += "trigger_app_start" },
        )

        val first = bootstrap.bootstrap(triggerAppStart = true)
        assertEquals(stamp1, first)
        assertEquals(
            listOf("restore", "cache_recovery", "read_settings", "reconcile_scheduler", "trigger_app_start"),
            events,
        )

        // Warm worker fast-path: session + recovery already live -> zero redundant restore or WorkManager self-UPDATE.
        events.clear()
        assertEquals(stamp1, bootstrap.ensureReadyForWorker())
        assertTrue("Warm worker should take fast path without mutating scheduler", events.isEmpty())

        // Cold-start worker: process restarted -> restore -> cache_recovery -> read_settings -> reconcile_scheduler (NO APP_START).
        events.clear()
        liveStamp = null
        recovered.set(false)
        assertEquals(stamp1, bootstrap.ensureReadyForWorker())
        assertEquals(
            listOf("restore", "cache_recovery", "read_settings", "reconcile_scheduler"),
            events,
        )
    }

    @Test
    fun bootstrapFastReturnsBeforeSchedulerAndCompletePostBootstrapSerializesWithWorker() = runBlocking {
        val events = CopyOnWriteArrayList<String>()
        val recovered = AtomicBoolean(false)
        var liveStamp: SessionStamp? = null
        val settings = SettingsSnapshot(PrefetchPolicy(), Appearance(), 512L * MIB, 1L)
        var reconcileStarted: CompletableDeferred<Unit>? = null
        var releaseReconcile: CompletableDeferred<Unit>? = null
        var deepVerifyStarted: CompletableDeferred<Unit>? = null
        var releaseDeepVerify: CompletableDeferred<Unit>? = null

        val bootstrap = PrefetchStartupBootstrap(
            currentStamp = { liveStamp },
            restoreSession = {
                events += "restore"
                liveStamp = stamp1
                stamp1
            },
            isRecoveryReady = { recovered.get() },
            reconcileCacheRecovery = {
                events += "cache_recovery_full"
                recovered.set(true)
            },
            readSettings = {
                events += "read_settings"
                settings
            },
            reconcileScheduler = { _, _ ->
                events += "reconcile_scheduler"
                reconcileStarted?.complete(Unit)
                releaseReconcile?.await()
            },
            triggerAppStart = { _ -> events += "trigger_app_start" },
            reconcileCacheRecoveryFast = {
                events += "cache_recovery_fast"
                recovered.set(true)
            },
            verifyCommittedObjectsBackground = { _ ->
                events += "deep_verify"
                deepVerifyStarted?.complete(Unit)
                releaseDeepVerify?.await()
            },
        )

        // 1. bootstrapFast executes ONLY restore + fast cache recovery and returns stamp1 immediately.
        assertEquals(stamp1, bootstrap.bootstrapFast())
        assertEquals(listOf("restore", "cache_recovery_fast"), events)

        // 2. completePostBootstrap runs settings -> reconcile_scheduler -> trigger_app_start -> deep_verify
        //    and serializes scheduler reconciliation with ensureReadyForWorker() via mutex, while running
        //    deep_verify outside the mutex so workers are not blocked by background integrity scanning.
        events.clear()
        val started = CompletableDeferred<Unit>().also { reconcileStarted = it }
        val release = CompletableDeferred<Unit>().also { releaseReconcile = it }
        val verifyStarted = CompletableDeferred<Unit>().also { deepVerifyStarted = it }
        val verifyRelease = CompletableDeferred<Unit>().also { releaseDeepVerify = it }

        val postJob = async { bootstrap.completePostBootstrap(stamp1, triggerAppStart = true) }
        started.await()

        val workerJob = async { bootstrap.ensureReadyForWorker() }
        repeat(5) { yield() }
        assertFalse(
            "ensureReadyForWorker must serialize behind completePostBootstrap scheduler reconciliation",
            workerJob.isCompleted,
        )

        release.complete(Unit)
        verifyStarted.await()
        assertEquals(stamp1, workerJob.await())
        assertFalse("deep_verify should still be running outside mutex", postJob.isCompleted)

        verifyRelease.complete(Unit)
        postJob.await()
        assertEquals(
            listOf("read_settings", "reconcile_scheduler", "trigger_app_start", "deep_verify"),
            events,
        )

        // 3. Stale stamp skips all post-bootstrap work when currentStamp() changed before execution.
        events.clear()
        reconcileStarted = null
        releaseReconcile = null
        deepVerifyStarted = null
        releaseDeepVerify = null
        liveStamp = SessionStamp(identity1, 2L)
        bootstrap.completePostBootstrap(stamp1, triggerAppStart = true)
        assertTrue("Stale stamp must skip post-bootstrap work, got $events", events.isEmpty())
    }

    @Test
    fun persistentSessionEpochSurvivesColdStartAndTracksCredentialRotation() = runBlocking {
        val epochA = derivePersistentSessionEpoch("conn_credential_aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", null)
        val epochB = derivePersistentSessionEpoch("conn_credential_bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", null)
        val epochBWithCert = derivePersistentSessionEpoch(
            "conn_credential_bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
            "conn_certificate_bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
        )
        assertTrue(epochA > 0L)
        assertTrue(epochB > 0L)
        assertTrue(epochBWithCert > 0L)
        assertEquals(epochA, derivePersistentSessionEpoch("conn_credential_aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", null))
        assertNotEquals(epochA, epochB)
        assertNotEquals(epochB, epochBWithCert)

        // Process 1: user rotated token (in-memory epoch=2, credential B -> persistent epochB).
        val gateway = RecordingWorkManagerGateway()
        val settingsRepo = FakeSettingsRepo(SettingsSnapshot(PrefetchPolicy(), Appearance(), 512L * MIB, 1L))
        val resultStore = FakeResultStore()
        var activeStamp = SessionStamp(identity1, 2L)
        var activePersistentEpoch = epochB

        val scheduler = DefaultPrefetchScheduler(
            gateway = gateway,
            currentStamp = { activeStamp },
            settingsRepositoryFor = { settingsRepo },
            resultStoreFor = { resultStore },
            readCacheGeneration = { 1L },
            cancelRunnerIdentity = {},
            cancelRunnerAll = {},
            clock = FixedClock(baseNow),
            persistentEpochFor = { activePersistentEpoch },
        )
        scheduler.reconcile(activeStamp, settingsRepo.current)
        val persistedInput = gateway.activePeriodic.getValue(periodicWorkName(identity1)).inputData
        assertEquals(epochB, persistedInput.getLong(KEY_EPOCH, -1L))

        // Process 2 cold start: SessionRuntime resets in-memory epoch back to 1, still on credential B!
        activeStamp = SessionStamp(identity1, 1L)
        val runnerCalls = AtomicInteger(0)
        val deps = object : PrefetchWorkerDependencies {
            override suspend fun ensureSessionReadyForWorker(): SessionStamp? = activeStamp
            override fun currentStamp(): SessionStamp? = activeStamp
            override suspend fun persistentSessionEpoch(stamp: SessionStamp): Long = activePersistentEpoch
            override suspend fun readSettings(identity: IdentityKey): SettingsSnapshot = settingsRepo.current
            override suspend fun readCacheGeneration(identity: IdentityKey): Long = 2L
            override suspend fun readPrefetchStatus(identity: IdentityKey): PrefetchStatusSnapshot = resultStore.read()
            override suspend fun runPrefetch(stamp: SessionStamp, settingsRevision: Long): PrefetchResult {
                runnerCalls.incrementAndGet()
                return PrefetchResult(1, 0, 0, PauseReason.NONE, baseNow)
            }
            override suspend fun scheduleRetry(
                stamp: SessionStamp,
                cacheGeneration: Long,
                settings: SettingsSnapshot,
                notBefore: Instant,
            ) = Unit
        }
        assertEquals(ListenableWorker.Result.success(), executePrefetchWork(persistedInput, deps))
        assertEquals("Cold-start worker on same credential must execute despite in-memory epoch reset", 1, runnerCalls.get())

        // 401 on credential B persists authFailedEpoch=epochB -> trigger stays suppressed after restart on credential B,
        // and resumes once credentials rotate to epochBWithCert!
        resultStore.save(
            PrefetchStatusSnapshot(
                result = PrefetchResult(0, 0, 1, PauseReason.AUTHENTICATION, null),
                authFailedEpoch = epochB,
            ),
        )
        scheduler.trigger(activeStamp, TriggerReason.MANUAL_REFRESH)
        assertTrue("Trigger must stay suppressed on revoked credential B after restart", gateway.activeOneTime.isEmpty())

        activePersistentEpoch = epochBWithCert
        // Old periodic inputData (carrying epochB) is now stale and must exit cleanly with 0 runner calls.
        assertEquals(ListenableWorker.Result.success(), executePrefetchWork(persistedInput, deps))
        assertEquals(1, runnerCalls.get())

        // Fresh trigger under rotated credential epochBWithCert is allowed immediately.
        scheduler.trigger(activeStamp, TriggerReason.MANUAL_REFRESH)
        assertEquals(1, gateway.activeOneTime.size)
        assertEquals(epochBWithCert, gateway.activeOneTime.getValue(oneTimeWorkName(identity1)).inputData.getLong(KEY_EPOCH, -1L))
    }

    @Test
    fun workerHandlesAppFailureAndClosedDbCleanlyWhilePropagatingCancellation() = runBlocking {
        val hash1 = DatabaseFactory.identityStorageHash(identity1)
        val input = buildPrefetchWorkData(hash1, 1L, 1L, 1L, WORK_KIND_PERIODIC)
        val settings = SettingsSnapshot(PrefetchPolicy(), Appearance(), 512L * MIB, 1L)
        val retryStatus = PrefetchStatusSnapshot(
            result = PrefetchResult(0, 0, 1, PauseReason.NETWORK, null),
            notBefore = baseNow.plusSeconds(60),
            consecutiveTransientFailures = 1,
        )

        val failures = listOf<Throwable>(
            AppFailureException(AppFailure.KeyUnavailable),
            AppFailureException(AppFailure.Storage),
            IllegalStateException("database is closed"),
        )
        for (failure in failures) {
            // Failure during readSettings
            assertEquals(
                ListenableWorker.Result.success(),
                executePrefetchWork(
                    input,
                    object : PrefetchWorkerDependencies {
                        override suspend fun ensureSessionReadyForWorker(): SessionStamp? = stamp1
                        override fun currentStamp(): SessionStamp? = stamp1
                        override suspend fun readSettings(identity: IdentityKey): SettingsSnapshot = throw failure
                        override suspend fun readCacheGeneration(identity: IdentityKey): Long = 1L
                        override suspend fun readPrefetchStatus(identity: IdentityKey): PrefetchStatusSnapshot = retryStatus
                        override suspend fun runPrefetch(stamp: SessionStamp, settingsRevision: Long): PrefetchResult =
                            PrefetchResult(0, 0, 0, PauseReason.NONE, null)
                        override suspend fun scheduleRetry(stamp: SessionStamp, cacheGeneration: Long, settings: SettingsSnapshot, notBefore: Instant) = Unit
                    },
                ),
            )
            // Failure during readCacheGeneration
            assertEquals(
                ListenableWorker.Result.success(),
                executePrefetchWork(
                    input,
                    object : PrefetchWorkerDependencies {
                        override suspend fun ensureSessionReadyForWorker(): SessionStamp? = stamp1
                        override fun currentStamp(): SessionStamp? = stamp1
                        override suspend fun readSettings(identity: IdentityKey): SettingsSnapshot = settings
                        override suspend fun readCacheGeneration(identity: IdentityKey): Long = throw failure
                        override suspend fun readPrefetchStatus(identity: IdentityKey): PrefetchStatusSnapshot = retryStatus
                        override suspend fun runPrefetch(stamp: SessionStamp, settingsRevision: Long): PrefetchResult =
                            PrefetchResult(0, 0, 0, PauseReason.NONE, null)
                        override suspend fun scheduleRetry(stamp: SessionStamp, cacheGeneration: Long, settings: SettingsSnapshot, notBefore: Instant) = Unit
                    },
                ),
            )
            // Failure during runPrefetch
            assertEquals(
                ListenableWorker.Result.success(),
                executePrefetchWork(
                    input,
                    object : PrefetchWorkerDependencies {
                        override suspend fun ensureSessionReadyForWorker(): SessionStamp? = stamp1
                        override fun currentStamp(): SessionStamp? = stamp1
                        override suspend fun readSettings(identity: IdentityKey): SettingsSnapshot = settings
                        override suspend fun readCacheGeneration(identity: IdentityKey): Long = 1L
                        override suspend fun readPrefetchStatus(identity: IdentityKey): PrefetchStatusSnapshot = retryStatus
                        override suspend fun runPrefetch(stamp: SessionStamp, settingsRevision: Long): PrefetchResult = throw failure
                        override suspend fun scheduleRetry(stamp: SessionStamp, cacheGeneration: Long, settings: SettingsSnapshot, notBefore: Instant) = Unit
                    },
                ),
            )
            // Failure during scheduleRetry
            assertEquals(
                ListenableWorker.Result.success(),
                executePrefetchWork(
                    input,
                    object : PrefetchWorkerDependencies {
                        override suspend fun ensureSessionReadyForWorker(): SessionStamp? = stamp1
                        override fun currentStamp(): SessionStamp? = stamp1
                        override suspend fun readSettings(identity: IdentityKey): SettingsSnapshot = settings
                        override suspend fun readCacheGeneration(identity: IdentityKey): Long = 1L
                        override suspend fun readPrefetchStatus(identity: IdentityKey): PrefetchStatusSnapshot = retryStatus
                        override suspend fun runPrefetch(stamp: SessionStamp, settingsRevision: Long): PrefetchResult =
                            PrefetchResult(0, 0, 1, PauseReason.NETWORK, null)
                        override suspend fun scheduleRetry(stamp: SessionStamp, cacheGeneration: Long, settings: SettingsSnapshot, notBefore: Instant) {
                            throw failure
                        }
                    },
                ),
            )
        }

        // CancellationException during scheduleRetry must still propagate cleanly!
        try {
            executePrefetchWork(
                input,
                object : PrefetchWorkerDependencies {
                    override suspend fun ensureSessionReadyForWorker(): SessionStamp? = stamp1
                    override fun currentStamp(): SessionStamp? = stamp1
                    override suspend fun readSettings(identity: IdentityKey): SettingsSnapshot = settings
                    override suspend fun readCacheGeneration(identity: IdentityKey): Long = 1L
                    override suspend fun readPrefetchStatus(identity: IdentityKey): PrefetchStatusSnapshot = retryStatus
                    override suspend fun runPrefetch(stamp: SessionStamp, settingsRevision: Long): PrefetchResult =
                        PrefetchResult(0, 0, 1, PauseReason.NETWORK, null)
                    override suspend fun scheduleRetry(stamp: SessionStamp, cacheGeneration: Long, settings: SettingsSnapshot, notBefore: Instant) {
                        throw CancellationException("Cancelled during scheduleRetry")
                    }
                },
            )
            fail("Expected CancellationException during scheduleRetry to propagate")
        } catch (_: CancellationException) {
            // expected
        }
    }

    private class RecordingWorkManagerGateway : WorkManagerGateway {
        val activePeriodic = LinkedHashMap<String, ScheduledPeriodicWork>()
        val activeOneTime = LinkedHashMap<String, ScheduledOneTimeWork>()
        val cancelledTags = CopyOnWriteArrayList<String>()
        val enqueuedOneTimeCount = AtomicInteger(0)

        override suspend fun enqueueUniquePeriodicWork(spec: ScheduledPeriodicWork) {
            activePeriodic[spec.uniqueWorkName] = spec
        }

        override suspend fun enqueueUniqueWork(spec: ScheduledOneTimeWork) {
            enqueuedOneTimeCount.incrementAndGet()
            if (spec.existingPolicy == ExistingWorkPolicy.KEEP && spec.uniqueWorkName in activeOneTime) {
                return
            }
            activeOneTime[spec.uniqueWorkName] = spec
        }

        override suspend fun cancelUniqueWork(uniqueWorkName: String) {
            activePeriodic.remove(uniqueWorkName)
            activeOneTime.remove(uniqueWorkName)
        }

        override suspend fun cancelAllWorkByTag(tag: String) {
            cancelledTags += tag
            activePeriodic.entries.removeIf { tag in it.value.tags }
            activeOneTime.entries.removeIf { tag in it.value.tags }
        }
    }

    private class FakeSettingsRepo(initial: SettingsSnapshot) : SettingsRepository {
        private val flow = MutableStateFlow(initial)
        val current: SettingsSnapshot get() = flow.value
        override fun observe(): Flow<SettingsSnapshot> = flow.asStateFlow()
        override suspend fun updatePrefetch(policy: PrefetchPolicy) {
            flow.value = flow.value.copy(prefetch = policy, revision = flow.value.revision + 1L)
        }
        override suspend fun updateAppearance(appearance: Appearance) {
            flow.value = flow.value.copy(appearance = appearance)
        }
    }

    private class FakeResultStore(
        initial: PrefetchStatusSnapshot = PrefetchStatusSnapshot(PrefetchResult(0, 0, 0, PauseReason.NONE, null)),
    ) : PrefetchResultStore {
        private val flow = MutableStateFlow(initial)
        override fun observe(): Flow<PrefetchStatusSnapshot> = flow.asStateFlow()
        override suspend fun read(): PrefetchStatusSnapshot = flow.value
        override suspend fun save(snapshot: PrefetchStatusSnapshot) {
            flow.value = snapshot
        }
    }

    private class FixedClock(private val instant: Instant) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = this
        override fun instant(): Instant = instant
    }
}
