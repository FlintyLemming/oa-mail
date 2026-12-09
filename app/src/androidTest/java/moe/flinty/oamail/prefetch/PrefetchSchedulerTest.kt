package moe.flinty.oamail.prefetch

import android.content.Context
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.Configuration
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestDriver
import androidx.work.testing.WorkManagerTestInitHelper
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import moe.flinty.oamail.cache.MIB
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.SessionStamp
import moe.flinty.oamail.state.Appearance
import moe.flinty.oamail.state.PrefetchPolicy
import moe.flinty.oamail.state.SettingsRepository
import moe.flinty.oamail.state.SettingsSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PrefetchSchedulerTest {
    private lateinit var context: Context
    private lateinit var workManager: WorkManager
    private lateinit var testDriver: TestDriver

    private val identity1 = IdentityKey("https://archive.example/api/v1/", "u1")
    private val identity2 = IdentityKey("https://archive.example/api/v1/", "u2")
    private val baseNow = Instant.parse("2026-12-08T12:00:00Z")

    private val activeStampRef = AtomicReference<SessionStamp?>(SessionStamp(identity1, 1L))
    private val cacheGenerationRef = AtomicLong(1L)
    private val settingsFlow = MutableStateFlow(SettingsSnapshot(PrefetchPolicy(), Appearance(), 512L * MIB, 1L))
    private val statusFlow = MutableStateFlow(PrefetchStatusSnapshot(PrefetchResult(0, 0, 0, PauseReason.NONE, null)))
    private val runnerInvocations = CopyOnWriteArrayList<Pair<SessionStamp, Long>>()
    private val cancelledRunnerIdentities = CopyOnWriteArrayList<IdentityKey>()
    private val runnerOutcome = AtomicReference<(SessionStamp, Long) -> PrefetchResult>({ _, _ ->
        PrefetchResult(completed = 1, skipped = 0, failed = 0, pauseReason = PauseReason.NONE, lastSuccess = baseNow)
    })

    private lateinit var scheduler: DefaultPrefetchScheduler

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        activeStampRef.set(SessionStamp(identity1, 1L))
        cacheGenerationRef.set(1L)
        settingsFlow.value = SettingsSnapshot(PrefetchPolicy(), Appearance(), 512L * MIB, 1L)
        statusFlow.value = PrefetchStatusSnapshot(PrefetchResult(0, 0, 0, PauseReason.NONE, null))
        runnerInvocations.clear()
        cancelledRunnerIdentities.clear()
        runnerOutcome.set { _, _ ->
            PrefetchResult(completed = 1, skipped = 0, failed = 0, pauseReason = PauseReason.NONE, lastSuccess = baseNow)
        }

        val workerDeps = object : PrefetchWorkerDependencies {
            override suspend fun ensureSessionReadyForWorker(): SessionStamp? = activeStampRef.get()
            override fun currentStamp(): SessionStamp? = activeStampRef.get()
            override suspend fun readSettings(identity: IdentityKey): SettingsSnapshot = settingsFlow.value
            override suspend fun readCacheGeneration(identity: IdentityKey): Long = cacheGenerationRef.get()
            override suspend fun readPrefetchStatus(identity: IdentityKey): PrefetchStatusSnapshot = statusFlow.value
            override suspend fun runPrefetch(stamp: SessionStamp, settingsRevision: Long): PrefetchResult {
                runnerInvocations += stamp to settingsRevision
                return runnerOutcome.get().invoke(stamp, settingsRevision)
            }
            override suspend fun scheduleRetry(
                stamp: SessionStamp,
                cacheGeneration: Long,
                settings: SettingsSnapshot,
                notBefore: Instant,
            ) {
                scheduler.scheduleRetry(stamp, cacheGeneration, settings, notBefore)
            }
        }

        val config = Configuration.Builder()
            .setMinimumLoggingLevel(Log.DEBUG)
            .setExecutor(SynchronousExecutor())
            .setWorkerFactory(OAMailWorkerFactory { workerDeps })
            .build()
        WorkManagerTestInitHelper.initializeTestWorkManager(context, config)
        workManager = WorkManager.getInstance(context)
        testDriver = requireNotNull(WorkManagerTestInitHelper.getTestDriver(context))

        val settingsRepo = object : SettingsRepository {
            override fun observe(): Flow<SettingsSnapshot> = settingsFlow.asStateFlow()
            override suspend fun updatePrefetch(policy: PrefetchPolicy) {
                val prev = settingsFlow.value
                settingsFlow.value = prev.copy(prefetch = policy, revision = prev.revision + 1L)
            }
            override suspend fun updateAppearance(appearance: Appearance) {
                settingsFlow.value = settingsFlow.value.copy(appearance = appearance)
            }
        }
        val resultStore = object : PrefetchResultStore {
            override fun observe(): Flow<PrefetchStatusSnapshot> = statusFlow.asStateFlow()
            override suspend fun read(): PrefetchStatusSnapshot = statusFlow.value
            override suspend fun save(snapshot: PrefetchStatusSnapshot) {
                statusFlow.value = snapshot
            }
        }

        scheduler = DefaultPrefetchScheduler(
            gateway = RealWorkManagerGateway { workManager },
            currentStamp = { activeStampRef.get() },
            settingsRepositoryFor = { settingsRepo },
            resultStoreFor = { resultStore },
            readCacheGeneration = { cacheGenerationRef.get() },
            cancelRunnerIdentity = { cancelledRunnerIdentities += it },
            cancelRunnerAll = {},
            clock = FixedClock(baseNow),
        )
    }

    @Test
    fun periodicNameIsIdentityScopedAndStable() {
        assertEquals(periodicWorkName(identity1), periodicWorkName(identity1))
        assertNotEquals(periodicWorkName(identity1), periodicWorkName(identity2))
        assertNotEquals(
            periodicWorkName(identity1),
            periodicWorkName(IdentityKey("https://archive.example/sub/api/v1/", "u1")),
        )
        assertFalse(periodicWorkName(identity1).contains("archive.example"))
        assertFalse(periodicWorkName(identity1).contains("u1"))
    }

    @Test
    fun repeatedReconcileIntervalChangeAndTriggersKeepOnePeriodicAndAtMostOneImmediateWork() = runBlocking {
        val stamp = SessionStamp(identity1, 1L)
        val initial = settingsFlow.value

        // Reconcile 3 times and update interval + wifiOnly constraint.
        scheduler.reconcile(stamp, initial)
        scheduler.reconcile(stamp, initial)
        val updated = initial.copy(
            prefetch = initial.prefetch.copy(intervalMinutes = 45L, wifiOnly = false),
            revision = 2L,
        )
        settingsFlow.value = updated
        scheduler.reconcile(stamp, updated)

        // Trigger APP_START (twice) and MANUAL_REFRESH.
        scheduler.trigger(stamp, TriggerReason.APP_START)
        scheduler.trigger(stamp, TriggerReason.APP_START)
        scheduler.trigger(stamp, TriggerReason.MANUAL_REFRESH)

        val periodicInfos = workManager.getWorkInfosForUniqueWork(periodicWorkName(identity1)).get()
        val activePeriodic = periodicInfos.filter { !it.state.isFinished }
        assertEquals(1, activePeriodic.size)
        assertEquals(WorkInfo.State.ENQUEUED, activePeriodic.single().state)
        assertEquals(NetworkType.CONNECTED, activePeriodic.single().constraints.requiredNetworkType)
        assertTrue(activePeriodic.single().constraints.requiresBatteryNotLow())
        assertTrue(activePeriodic.single().constraints.requiresStorageNotLow())

        val immediateInfos = workManager.getWorkInfosForUniqueWork(oneTimeWorkName(identity1)).get()
        val activeImmediate = immediateInfos.filter { !it.state.isFinished }
        assertEquals(1, activeImmediate.size)
        assertEquals(WorkInfo.State.ENQUEUED, activeImmediate.single().state)

        // Ensure zero raw URLs or user IDs in tags.
        (activePeriodic + activeImmediate).flatMap { it.tags }.forEach { tag ->
            assertFalse("Tag leaked host: $tag", tag.contains("archive.example"))
            assertFalse("Tag leaked userId: $tag", tag.contains("u1"))
        }
    }

    @Test
    fun disableIdentitySwapAndCacheClearCancelCorrectlyWithoutRefetch() = runBlocking {
        val stamp1 = SessionStamp(identity1, 1L)
        scheduler.reconcile(stamp1, settingsFlow.value)
        scheduler.trigger(stamp1, TriggerReason.MANUAL_REFRESH)

        // 1. Cache clear cancels immediate/retry work, preserves periodic work, and does NOT enqueue a new immediate work.
        scheduler.cancelTransientWork(identity1)
        assertTrue(cancelledRunnerIdentities.contains(identity1))
        val afterClearImmediate = workManager.getWorkInfosForUniqueWork(oneTimeWorkName(identity1)).get()
        assertTrue(afterClearImmediate.all { it.state == WorkInfo.State.CANCELLED })
        val afterClearPeriodic = workManager.getWorkInfosForUniqueWork(periodicWorkName(identity1)).get()
        assertEquals(1, afterClearPeriodic.count { !it.state.isFinished })

        // 2. Disabling prefetch cancels ALL work (including periodic).
        val disabled = settingsFlow.value.copy(
            prefetch = settingsFlow.value.prefetch.copy(enabled = false),
            revision = 2L,
        )
        settingsFlow.value = disabled
        scheduler.reconcile(stamp1, disabled)
        val afterDisable = workManager.getWorkInfosByTag(identityWorkTag(identity1)).get()
        assertTrue(afterDisable.all { it.state == WorkInfo.State.CANCELLED })

        // 3. Re-enable for identity1, then swap identity1 -> identity2 via stopAndPurge(identity1).
        val reenabled = disabled.copy(
            prefetch = disabled.prefetch.copy(enabled = true),
            revision = 3L,
        )
        settingsFlow.value = reenabled
        scheduler.reconcile(stamp1, reenabled)
        assertEquals(1, workManager.getWorkInfosForUniqueWork(periodicWorkName(identity1)).get().count { !it.state.isFinished })

        scheduler.stopAndPurge(identity1)
        val stamp2 = SessionStamp(identity2, 2L)
        activeStampRef.set(stamp2)
        scheduler.reconcile(stamp2, reenabled)

        assertTrue(workManager.getWorkInfosByTag(identityWorkTag(identity1)).get().all { it.state == WorkInfo.State.CANCELLED })
        assertEquals(1, workManager.getWorkInfosForUniqueWork(periodicWorkName(identity2)).get().count { !it.state.isFinished })
    }

    @Test
    fun testDriverExecutesWorkerEnforcesNotBeforeRetryRejectsStaleEpochStopsAuthLoopAndRecoversOnRestart() = runBlocking {
        val stamp1 = SessionStamp(identity1, 1L)
        scheduler.reconcile(stamp1, settingsFlow.value)

        // 1. Execute periodic work with transient failure + notBefore -> schedules 1 unique retry without duplicating periodic.
        val retryAt = baseNow.plusSeconds(3600)
        runnerOutcome.set { _, _ ->
            val res = PrefetchResult(0, 0, 1, PauseReason.NETWORK, null)
            statusFlow.value = PrefetchStatusSnapshot(
                result = res,
                notBefore = retryAt,
                consecutiveTransientFailures = 1,
            )
            res
        }

        val periodicInfo = workManager.getWorkInfosForUniqueWork(periodicWorkName(identity1)).get().single()
        testDriver.setPeriodDelayMet(periodicInfo.id)
        testDriver.setAllConstraintsMet(periodicInfo.id)

        assertEquals(1, runnerInvocations.size)
        val retryInfos = workManager.getWorkInfosForUniqueWork(retryWorkName(identity1)).get()
        val activeRetry = retryInfos.filter { !it.state.isFinished }
        assertEquals("Expected 1 unique retry work scheduled for notBefore", 1, activeRetry.size)
        assertEquals(
            "Periodic work must remain strictly singular",
            1,
            workManager.getWorkInfosForUniqueWork(periodicWorkName(identity1)).get().count { !it.state.isFinished },
        )

        // 2. Drive the retry work when 401 AUTHENTICATION happens -> must NOT schedule another retry loop!
        runnerOutcome.set { _, _ ->
            val res = PrefetchResult(0, 0, 1, PauseReason.AUTHENTICATION, null)
            statusFlow.value = PrefetchStatusSnapshot(
                result = res,
                notBefore = null,
                consecutiveTransientFailures = 0,
                authFailedEpoch = 1L,
            )
            res
        }
        val retryId = activeRetry.single().id
        testDriver.setInitialDelayMet(retryId)
        testDriver.setAllConstraintsMet(retryId)

        assertEquals(2, runnerInvocations.size)
        val retryAfterAuth = workManager.getWorkInfosForUniqueWork(retryWorkName(identity1)).get()
        assertEquals(WorkInfo.State.SUCCEEDED, retryAfterAuth.single().state)
        assertEquals(0, retryAfterAuth.count { !it.state.isFinished })

        // 3. Stale epoch work: advance active epoch to 2 without updating the old epoch-1 periodic work -> 0 runner invocations!
        activeStampRef.set(SessionStamp(identity1, 2L))
        testDriver.setPeriodDelayMet(periodicInfo.id)
        testDriver.setAllConstraintsMet(periodicInfo.id)
        assertEquals("Stale epoch worker must exit cleanly without invoking runner", 2, runnerInvocations.size)

        // 4. Restart recovery bootstrap: reconciles periodic work for active epoch 2 and fires APP_START at most once.
        val recovered = AtomicBoolean(false)
        val bootstrap = PrefetchStartupBootstrap(
            restoreSession = { activeStampRef.get() },
            isRecoveryReady = { recovered.get() },
            reconcileCacheRecovery = { recovered.set(true) },
            readSettings = { settingsFlow.value },
            reconcileScheduler = { s, cfg -> scheduler.reconcile(s, cfg) },
            triggerAppStart = { s -> scheduler.trigger(s, TriggerReason.APP_START) },
        )
        statusFlow.value = PrefetchStatusSnapshot(PrefetchResult(0, 0, 0, PauseReason.NONE, null))
        assertNotNull(bootstrap.bootstrap(triggerAppStart = true))
        assertTrue(recovered.get())
        assertEquals(1, workManager.getWorkInfosForUniqueWork(periodicWorkName(identity1)).get().count { !it.state.isFinished })
        assertEquals(1, workManager.getWorkInfosForUniqueWork(oneTimeWorkName(identity1)).get().count { !it.state.isFinished })
    }

    private class FixedClock(private val instant: Instant) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = this
        override fun instant(): Instant = instant
    }
}
