package moe.flinty.oamail.prefetch

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ListenableWorker
import androidx.work.WorkerParameters
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import moe.flinty.oamail.cache.DatabaseFactory
import moe.flinty.oamail.cache.StaleCacheGenerationException
import moe.flinty.oamail.connection.StaleSessionException
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.SessionStamp
import moe.flinty.oamail.state.SettingsSnapshot

interface PrefetchWorkerDependencies {
    suspend fun ensureSessionReadyForWorker(): SessionStamp?
    fun currentStamp(): SessionStamp?
    suspend fun persistentSessionEpoch(stamp: SessionStamp): Long = stamp.epoch
    suspend fun readSettings(identity: IdentityKey): SettingsSnapshot
    suspend fun readCacheGeneration(identity: IdentityKey): Long
    suspend fun readPrefetchStatus(identity: IdentityKey): PrefetchStatusSnapshot
    suspend fun runPrefetch(stamp: SessionStamp, settingsRevision: Long): PrefetchResult
    suspend fun scheduleRetry(
        stamp: SessionStamp,
        cacheGeneration: Long,
        settings: SettingsSnapshot,
        notBefore: Instant,
    )
}

class PrefetchWorker(
    appContext: Context,
    workerParams: WorkerParameters,
    private val dependencies: PrefetchWorkerDependencies,
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result = executePrefetchWork(inputData, dependencies)
}

private sealed interface WorkerStep<out T> {
    data class Value<T>(val value: T) : WorkerStep<T>
    data object AbortCleanly : WorkerStep<Nothing>
}

private suspend inline fun <T> runWorkerStep(block: () -> T): WorkerStep<T> = try {
    WorkerStep.Value(block())
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: StaleSessionException) {
    currentCoroutineContext().ensureActive()
    WorkerStep.AbortCleanly
} catch (_: StaleCacheGenerationException) {
    currentCoroutineContext().ensureActive()
    WorkerStep.AbortCleanly
} catch (_: AppFailureException) {
    currentCoroutineContext().ensureActive()
    WorkerStep.AbortCleanly
} catch (_: IllegalStateException) {
    currentCoroutineContext().ensureActive()
    WorkerStep.AbortCleanly
}

internal suspend fun executePrefetchWork(
    inputData: Data,
    dependencies: PrefetchWorkerDependencies,
): ListenableWorker.Result {
    val inputIdentityHash = inputData.getString(KEY_IDENTITY_HASH)
    val inputEpoch = inputData.getLong(KEY_EPOCH, -1L)
    val inputCacheGeneration = inputData.getLong(KEY_CACHE_GENERATION, -1L)
    val inputSettingsRevision = inputData.getLong(KEY_SETTINGS_REVISION, -1L)
    val workKind = inputData.getString(KEY_WORK_KIND) ?: WORK_KIND_PERIODIC

    if (inputIdentityHash.isNullOrBlank() ||
        inputEpoch <= 0L ||
        inputCacheGeneration <= 0L ||
        inputSettingsRevision <= 0L
    ) {
        return ListenableWorker.Result.success()
    }

    val activeStamp = try {
        dependencies.ensureSessionReadyForWorker()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // KeyUnavailable / unrecoverable startup failure: never infinite-retry via WorkManager.
        currentCoroutineContext().ensureActive()
        return ListenableWorker.Result.success()
    } ?: run {
        currentCoroutineContext().ensureActive()
        return ListenableWorker.Result.success()
    }

    val activePersistentEpoch = when (val step = runWorkerStep { dependencies.persistentSessionEpoch(activeStamp) }) {
        is WorkerStep.Value -> step.value
        WorkerStep.AbortCleanly -> return ListenableWorker.Result.success()
    }

    // Identity or credential/session epoch mismatch -> stale generation, finish cleanly without retry loop.
    if (DatabaseFactory.identityStorageHash(activeStamp.identity) != inputIdentityHash ||
        activePersistentEpoch != inputEpoch
    ) {
        return ListenableWorker.Result.success()
    }

    val settings = when (val step = runWorkerStep { dependencies.readSettings(activeStamp.identity) }) {
        is WorkerStep.Value -> step.value
        WorkerStep.AbortCleanly -> return ListenableWorker.Result.success()
    }

    if (!settings.prefetch.enabled || settings.revision != inputSettingsRevision) {
        return ListenableWorker.Result.success()
    }

    val startCacheGeneration = when (val step = runWorkerStep { dependencies.readCacheGeneration(activeStamp.identity) }) {
        is WorkerStep.Value -> step.value
        WorkerStep.AbortCleanly -> return ListenableWorker.Result.success()
    }

    val isPeriodic = workKind == WORK_KIND_PERIODIC
    if (isPeriodic) {
        if (startCacheGeneration < inputCacheGeneration) {
            return ListenableWorker.Result.success()
        }
    } else {
        // One-time / retry work must match the exact cache generation so clearMailCache() never refetches.
        if (startCacheGeneration != inputCacheGeneration) {
            return ListenableWorker.Result.success()
        }
    }

    val result = when (val step = runWorkerStep { dependencies.runPrefetch(activeStamp, settings.revision) }) {
        is WorkerStep.Value -> step.value
        WorkerStep.AbortCleanly -> return ListenableWorker.Result.success()
    }

    // Re-verify identity, persistent epoch, cacheGeneration, and settingsRevision before completing / scheduling retry.
    currentCoroutineContext().ensureActive()
    if (dependencies.currentStamp() != activeStamp) {
        return ListenableWorker.Result.success()
    }
    val postPersistentEpoch = when (val step = runWorkerStep { dependencies.persistentSessionEpoch(activeStamp) }) {
        is WorkerStep.Value -> step.value
        WorkerStep.AbortCleanly -> return ListenableWorker.Result.success()
    }
    if (postPersistentEpoch != activePersistentEpoch) {
        return ListenableWorker.Result.success()
    }
    val postGeneration = when (val step = runWorkerStep { dependencies.readCacheGeneration(activeStamp.identity) }) {
        is WorkerStep.Value -> step.value
        WorkerStep.AbortCleanly -> return ListenableWorker.Result.success()
    }
    val postSettings = when (val step = runWorkerStep { dependencies.readSettings(activeStamp.identity) }) {
        is WorkerStep.Value -> step.value
        WorkerStep.AbortCleanly -> return ListenableWorker.Result.success()
    }
    if (postGeneration != startCacheGeneration || postSettings.revision != settings.revision || !postSettings.prefetch.enabled) {
        return ListenableWorker.Result.success()
    }

    if (result.pauseReason != PauseReason.AUTHENTICATION && result.pauseReason != PauseReason.DISABLED) {
        val status = when (val step = runWorkerStep { dependencies.readPrefetchStatus(activeStamp.identity) }) {
            is WorkerStep.Value -> step.value
            WorkerStep.AbortCleanly -> return ListenableWorker.Result.success()
        }
        val retryAt = status.notBefore
        if (status.shouldScheduleRetry && retryAt != null) {
            when (
                runWorkerStep {
                    dependencies.scheduleRetry(
                        stamp = activeStamp,
                        cacheGeneration = postGeneration,
                        settings = postSettings,
                        notBefore = retryAt,
                    )
                }
            ) {
                is WorkerStep.Value -> Unit
                WorkerStep.AbortCleanly -> return ListenableWorker.Result.success()
            }
        }
    }

    currentCoroutineContext().ensureActive()
    return ListenableWorker.Result.success()
}
