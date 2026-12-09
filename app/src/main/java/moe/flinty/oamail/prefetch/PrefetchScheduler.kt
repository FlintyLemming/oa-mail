package moe.flinty.oamail.prefetch

import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.await
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import moe.flinty.oamail.cache.DatabaseFactory
import moe.flinty.oamail.cache.IdentityStorageHandle
import moe.flinty.oamail.connection.IdentityLifecycle
import moe.flinty.oamail.connection.StaleSessionException
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.SessionStamp
import moe.flinty.oamail.state.PrefetchPolicy
import moe.flinty.oamail.state.SettingsRepository
import moe.flinty.oamail.state.SettingsSnapshot
import moe.flinty.oamail.state.validatePolicy

const val ALL_PREFETCH_WORK_TAG: String = "oa_prefetch_all"
const val PERIODIC_WORK_TAG: String = "oa_prefetch_periodic"
const val IMMEDIATE_WORK_TAG: String = "oa_prefetch_immediate"
const val RETRY_WORK_TAG: String = "oa_prefetch_retry"

const val KEY_IDENTITY_HASH: String = "identityHash"
const val KEY_EPOCH: String = "epoch"
const val KEY_CACHE_GENERATION: String = "cacheGeneration"
const val KEY_SETTINGS_REVISION: String = "settingsRevision"
const val KEY_WORK_KIND: String = "workKind"

const val WORK_KIND_PERIODIC: String = "PERIODIC"
const val WORK_KIND_APP_START: String = "APP_START"
const val WORK_KIND_MANUAL_REFRESH: String = "MANUAL_REFRESH"
const val WORK_KIND_RETRY: String = "RETRY"

enum class TriggerReason {
    APP_START,
    MANUAL_REFRESH,
    RETRY,
}

fun periodicWorkName(identity: IdentityKey): String =
    "oa_prefetch_periodic_${DatabaseFactory.identityStorageHash(identity)}"

fun oneTimeWorkName(identity: IdentityKey): String =
    "oa_prefetch_immediate_${DatabaseFactory.identityStorageHash(identity)}"

fun retryWorkName(identity: IdentityKey): String =
    "oa_prefetch_retry_${DatabaseFactory.identityStorageHash(identity)}"

fun identityWorkTag(identity: IdentityKey): String =
    "oa_prefetch_id_${DatabaseFactory.identityStorageHash(identity)}"

fun buildPrefetchConstraints(policy: PrefetchPolicy): Constraints = Constraints.Builder()
    .setRequiredNetworkType(if (policy.wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
    .setRequiresBatteryNotLow(true)
    .setRequiresStorageNotLow(true)
    .build()

fun buildPrefetchWorkData(
    identityHash: String,
    epoch: Long,
    cacheGeneration: Long,
    settingsRevision: Long,
    workKind: String,
): Data = Data.Builder()
    .putString(KEY_IDENTITY_HASH, identityHash)
    .putLong(KEY_EPOCH, epoch)
    .putLong(KEY_CACHE_GENERATION, cacheGeneration)
    .putLong(KEY_SETTINGS_REVISION, settingsRevision)
    .putString(KEY_WORK_KIND, workKind)
    .build()

interface PrefetchScheduler {
    suspend fun reconcile(stamp: SessionStamp, settings: SettingsSnapshot)
    suspend fun trigger(stamp: SessionStamp, reason: TriggerReason)
    suspend fun cancel(identity: IdentityKey)
}

internal data class ScheduledPeriodicWork(
    val uniqueWorkName: String,
    val existingPolicy: ExistingPeriodicWorkPolicy,
    val intervalMinutes: Long,
    val constraints: Constraints,
    val inputData: Data,
    val tags: Set<String>,
)

internal data class ScheduledOneTimeWork(
    val uniqueWorkName: String,
    val existingPolicy: ExistingWorkPolicy,
    val initialDelayMillis: Long,
    val constraints: Constraints,
    val inputData: Data,
    val tags: Set<String>,
)

internal interface WorkManagerGateway {
    suspend fun enqueueUniquePeriodicWork(spec: ScheduledPeriodicWork)

    suspend fun enqueueUniqueWork(spec: ScheduledOneTimeWork)

    suspend fun cancelUniqueWork(uniqueWorkName: String)

    suspend fun cancelAllWorkByTag(tag: String)
}

internal class RealWorkManagerGateway(
    private val workManagerProvider: () -> WorkManager,
) : WorkManagerGateway {
    override suspend fun enqueueUniquePeriodicWork(spec: ScheduledPeriodicWork) {
        withContext(Dispatchers.IO) {
            val builder = PeriodicWorkRequestBuilder<PrefetchWorker>(
                spec.intervalMinutes,
                TimeUnit.MINUTES,
            )
                .setConstraints(spec.constraints)
                .setInputData(spec.inputData)
            spec.tags.forEach { builder.addTag(it) }
            workManagerProvider()
                .enqueueUniquePeriodicWork(spec.uniqueWorkName, spec.existingPolicy, builder.build())
                .await()
        }
    }

    override suspend fun enqueueUniqueWork(spec: ScheduledOneTimeWork) {
        withContext(Dispatchers.IO) {
            val builder = OneTimeWorkRequestBuilder<PrefetchWorker>()
                .setConstraints(spec.constraints)
                .setInputData(spec.inputData)
            if (spec.initialDelayMillis > 0L) {
                builder.setInitialDelay(spec.initialDelayMillis, TimeUnit.MILLISECONDS)
            }
            spec.tags.forEach { builder.addTag(it) }
            workManagerProvider()
                .enqueueUniqueWork(spec.uniqueWorkName, spec.existingPolicy, builder.build())
                .await()
        }
    }

    override suspend fun cancelUniqueWork(uniqueWorkName: String) {
        withContext(Dispatchers.IO) {
            workManagerProvider()
                .cancelUniqueWork(uniqueWorkName)
                .await()
        }
    }

    override suspend fun cancelAllWorkByTag(tag: String) {
        withContext(Dispatchers.IO) {
            workManagerProvider()
                .cancelAllWorkByTag(tag)
                .await()
        }
    }
}

class DefaultPrefetchScheduler internal constructor(
    private val gateway: WorkManagerGateway,
    private val currentStamp: () -> SessionStamp?,
    private val settingsRepositoryFor: suspend (IdentityKey) -> SettingsRepository,
    private val resultStoreFor: suspend (IdentityKey) -> PrefetchResultStore,
    private val readCacheGeneration: suspend (IdentityKey) -> Long,
    private val cancelRunnerIdentity: suspend (IdentityKey) -> Unit,
    private val cancelRunnerAll: suspend () -> Unit,
    private val clock: Clock = Clock.systemUTC(),
    private val persistentEpochFor: suspend (SessionStamp) -> Long = { it.epoch },
) : PrefetchScheduler, IdentityLifecycle.Participant {

    constructor(
        workManagerProvider: () -> WorkManager,
        currentStamp: () -> SessionStamp?,
        storageHandleFor: suspend (IdentityKey) -> IdentityStorageHandle,
        prefetchRunner: PrefetchRunner,
        clock: Clock = Clock.systemUTC(),
        persistentEpochFor: suspend (SessionStamp) -> Long = { it.epoch },
    ) : this(
        gateway = RealWorkManagerGateway(workManagerProvider),
        currentStamp = currentStamp,
        settingsRepositoryFor = { identity -> storageHandleFor(identity).settingsRepository },
        resultStoreFor = { identity -> storageHandleFor(identity).prefetchResultStore },
        readCacheGeneration = { identity ->
            val handle = storageHandleFor(identity)
            withContext(Dispatchers.IO) {
                handle.userStateDatabase.cachePolicyDao().get()?.cacheGeneration ?: 1L
            }
        },
        cancelRunnerIdentity = prefetchRunner::cancelIdentity,
        cancelRunnerAll = prefetchRunner::cancelAll,
        clock = clock,
        persistentEpochFor = persistentEpochFor,
    )

    private val mutex = Mutex()
    private val appStartTriggeredEpochs = HashMap<IdentityKey, Long>()

    override suspend fun reconcile(stamp: SessionStamp, settings: SettingsSnapshot) = mutex.withLock {
        if (currentStamp() != stamp) return@withLock
        if (!settings.prefetch.enabled) {
            cancelLocked(stamp.identity)
            return@withLock
        }
        validatePolicy(settings.prefetch, settings.cacheLimitBytes)
        val persistentEpoch = try {
            persistentEpochFor(stamp)
        } catch (_: StaleSessionException) {
            return@withLock
        }
        val cacheGeneration = readCacheGeneration(stamp.identity)
        if (currentStamp() != stamp) return@withLock

        val identityHash = DatabaseFactory.identityStorageHash(stamp.identity)
        gateway.enqueueUniquePeriodicWork(
            ScheduledPeriodicWork(
                uniqueWorkName = periodicWorkName(stamp.identity),
                existingPolicy = ExistingPeriodicWorkPolicy.UPDATE,
                intervalMinutes = settings.prefetch.intervalMinutes,
                constraints = buildPrefetchConstraints(settings.prefetch),
                inputData = buildPrefetchWorkData(
                    identityHash = identityHash,
                    epoch = persistentEpoch,
                    cacheGeneration = cacheGeneration,
                    settingsRevision = settings.revision,
                    workKind = WORK_KIND_PERIODIC,
                ),
                tags = setOf(
                    ALL_PREFETCH_WORK_TAG,
                    identityWorkTag(stamp.identity),
                    PERIODIC_WORK_TAG,
                ),
            ),
        )
    }

    override suspend fun trigger(stamp: SessionStamp, reason: TriggerReason) = mutex.withLock {
        if (currentStamp() != stamp) return@withLock
        val persistentEpoch = try {
            persistentEpochFor(stamp)
        } catch (_: StaleSessionException) {
            return@withLock
        }
        val settings = settingsRepositoryFor(stamp.identity).observe().first()
        if (!settings.prefetch.enabled) return@withLock
        validatePolicy(settings.prefetch, settings.cacheLimitBytes)

        val status = resultStoreFor(stamp.identity).read()
        if (status.authFailedEpoch == persistentEpoch) {
            return@withLock
        }
        val now = clock.instant()
        val cacheGeneration = readCacheGeneration(stamp.identity)
        if (currentStamp() != stamp) return@withLock

        when (reason) {
            TriggerReason.APP_START -> {
                if (appStartTriggeredEpochs[stamp.identity] == stamp.epoch) return@withLock
                if (status.notBefore != null && now.isBefore(status.notBefore)) {
                    appStartTriggeredEpochs[stamp.identity] = stamp.epoch
                    return@withLock
                }
                appStartTriggeredEpochs[stamp.identity] = stamp.epoch
                enqueueImmediateLocked(stamp, persistentEpoch, cacheGeneration, settings, WORK_KIND_APP_START)
            }
            TriggerReason.MANUAL_REFRESH -> {
                if (status.notBefore != null && now.isBefore(status.notBefore)) return@withLock
                enqueueImmediateLocked(stamp, persistentEpoch, cacheGeneration, settings, WORK_KIND_MANUAL_REFRESH)
            }
            TriggerReason.RETRY -> {
                val notBefore = status.notBefore ?: return@withLock
                if (!status.shouldScheduleRetry) return@withLock
                enqueueRetryLocked(stamp, persistentEpoch, cacheGeneration, settings, notBefore)
            }
        }
    }

    suspend fun scheduleRetry(
        stamp: SessionStamp,
        cacheGeneration: Long,
        settings: SettingsSnapshot,
        notBefore: Instant,
    ) = mutex.withLock {
        if (currentStamp() != stamp) return@withLock
        if (!settings.prefetch.enabled) return@withLock
        val persistentEpoch = try {
            persistentEpochFor(stamp)
        } catch (_: StaleSessionException) {
            return@withLock
        }
        enqueueRetryLocked(stamp, persistentEpoch, cacheGeneration, settings, notBefore)
    }

    /**
     * Cancels active runner work and pending one-time / retry work for [identity] while keeping
     * the periodic schedule eligible for its next cycle (used by `clearMailCache` and prefetch
     * settings updates). Never triggers an immediate refetch.
     */
    suspend fun cancelTransientWork(identity: IdentityKey) = mutex.withLock {
        cancelRunnerIdentity(identity)
        gateway.cancelUniqueWork(oneTimeWorkName(identity))
        gateway.cancelUniqueWork(retryWorkName(identity))
    }

    override suspend fun cancel(identity: IdentityKey) = mutex.withLock {
        cancelLocked(identity)
    }

    /**
     * Called on same-identity credential rotation and cold-start `restore()`. Stops any active
     * in-process `PrefetchRunner` and resets the in-process `APP_START` guard without cancelling
     * WorkManager's periodic schedule (so a cold-started periodic worker invoking `restore()`
     * does not self-cancel).
     */
    override suspend fun stop(identity: IdentityKey) = mutex.withLock {
        appStartTriggeredEpochs.remove(identity)
        cancelRunnerIdentity(identity)
    }

    /**
     * Called on identity replacement or connection removal: cancels ALL WorkManager work (periodic,
     * one-time, retry, and identity tag) and active/queued runner tasks for [identity].
     */
    override suspend fun stopAndPurge(identity: IdentityKey) = mutex.withLock {
        cancelLocked(identity)
    }

    override suspend fun stopAll() = mutex.withLock {
        appStartTriggeredEpochs.clear()
        cancelRunnerAll()
    }

    override suspend fun stopAndPurgeAll() = mutex.withLock {
        appStartTriggeredEpochs.clear()
        cancelRunnerAll()
        gateway.cancelAllWorkByTag(ALL_PREFETCH_WORK_TAG)
    }

    private suspend fun cancelLocked(identity: IdentityKey) {
        appStartTriggeredEpochs.remove(identity)
        cancelRunnerIdentity(identity)
        gateway.cancelUniqueWork(periodicWorkName(identity))
        gateway.cancelUniqueWork(oneTimeWorkName(identity))
        gateway.cancelUniqueWork(retryWorkName(identity))
        gateway.cancelAllWorkByTag(identityWorkTag(identity))
    }

    private suspend fun enqueueImmediateLocked(
        stamp: SessionStamp,
        persistentEpoch: Long,
        cacheGeneration: Long,
        settings: SettingsSnapshot,
        workKind: String,
    ) {
        val identityHash = DatabaseFactory.identityStorageHash(stamp.identity)
        gateway.enqueueUniqueWork(
            ScheduledOneTimeWork(
                uniqueWorkName = oneTimeWorkName(stamp.identity),
                existingPolicy = ExistingWorkPolicy.KEEP,
                initialDelayMillis = 0L,
                constraints = buildPrefetchConstraints(settings.prefetch),
                inputData = buildPrefetchWorkData(
                    identityHash = identityHash,
                    epoch = persistentEpoch,
                    cacheGeneration = cacheGeneration,
                    settingsRevision = settings.revision,
                    workKind = workKind,
                ),
                tags = setOf(
                    ALL_PREFETCH_WORK_TAG,
                    identityWorkTag(stamp.identity),
                    IMMEDIATE_WORK_TAG,
                ),
            ),
        )
    }

    private suspend fun enqueueRetryLocked(
        stamp: SessionStamp,
        persistentEpoch: Long,
        cacheGeneration: Long,
        settings: SettingsSnapshot,
        notBefore: Instant,
    ) {
        val now = clock.instant()
        val delayMillis = maxOf(0L, Duration.between(now, notBefore).toMillis())
        val identityHash = DatabaseFactory.identityStorageHash(stamp.identity)
        gateway.enqueueUniqueWork(
            ScheduledOneTimeWork(
                uniqueWorkName = retryWorkName(stamp.identity),
                existingPolicy = ExistingWorkPolicy.REPLACE,
                initialDelayMillis = delayMillis,
                constraints = buildPrefetchConstraints(settings.prefetch),
                inputData = buildPrefetchWorkData(
                    identityHash = identityHash,
                    epoch = persistentEpoch,
                    cacheGeneration = cacheGeneration,
                    settingsRevision = settings.revision,
                    workKind = WORK_KIND_RETRY,
                ),
                tags = setOf(
                    ALL_PREFETCH_WORK_TAG,
                    identityWorkTag(stamp.identity),
                    RETRY_WORK_TAG,
                ),
            ),
        )
    }

    override fun toString(): String = "DefaultPrefetchScheduler(redacted)"
}

/**
 * Serializes startup session restoration, cache crash recovery, periodic prefetch reconciliation,
 * and optional at-most-once `APP_START` triggering in strict dependency order.
 */
class PrefetchStartupBootstrap(
    private val currentStamp: () -> SessionStamp? = { null },
    private val restoreSession: suspend () -> SessionStamp?,
    private val isRecoveryReady: suspend (IdentityKey) -> Boolean,
    private val reconcileCacheRecovery: suspend (IdentityKey) -> Unit,
    private val readSettings: suspend (IdentityKey) -> SettingsSnapshot,
    private val reconcileScheduler: suspend (SessionStamp, SettingsSnapshot) -> Unit,
    private val triggerAppStart: suspend (SessionStamp) -> Unit,
    private val reconcileCacheRecoveryFast: suspend (IdentityKey) -> Unit = reconcileCacheRecovery,
    private val verifyCommittedObjectsBackground: suspend (IdentityKey) -> Unit = {},
) {
    private val mutex = Mutex()

    suspend fun bootstrap(triggerAppStart: Boolean): SessionStamp? = mutex.withLock {
        val stamp = restoreSession() ?: return@withLock null
        if (!isRecoveryReady(stamp.identity)) {
            reconcileCacheRecovery(stamp.identity)
        }
        val settings = readSettings(stamp.identity)
        reconcileScheduler(stamp, settings)
        if (triggerAppStart) {
            triggerAppStart(stamp)
        }
        stamp
    }

    suspend fun bootstrapFast(): SessionStamp? = mutex.withLock {
        val stamp = restoreSession() ?: return@withLock null
        if (!isRecoveryReady(stamp.identity)) {
            reconcileCacheRecoveryFast(stamp.identity)
        }
        stamp
    }

    suspend fun completePostBootstrap(stamp: SessionStamp, triggerAppStart: Boolean) {
        val shouldVerify = mutex.withLock {
            if (currentStamp() != stamp) return@withLock false
            val settings = readSettings(stamp.identity)
            if (currentStamp() != stamp) return@withLock false
            reconcileScheduler(stamp, settings)
            if (triggerAppStart && currentStamp() == stamp) {
                triggerAppStart(stamp)
            }
            currentStamp() == stamp
        }
        if (shouldVerify && currentStamp() == stamp) {
            verifyCommittedObjectsBackground(stamp.identity)
        }
    }

    suspend fun ensureReadyForWorker(): SessionStamp? = mutex.withLock {
        val existing = currentStamp()
        if (existing != null && isRecoveryReady(existing.identity)) {
            return@withLock existing
        }
        val stamp = existing ?: restoreSession() ?: return@withLock null
        if (!isRecoveryReady(stamp.identity)) {
            reconcileCacheRecovery(stamp.identity)
        }
        if (existing == null) {
            val settings = readSettings(stamp.identity)
            reconcileScheduler(stamp, settings)
        }
        stamp
    }
}
