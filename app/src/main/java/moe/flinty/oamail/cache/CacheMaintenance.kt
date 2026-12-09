package moe.flinty.oamail.cache

import androidx.room.withTransaction
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import moe.flinty.oamail.connection.CredentialVault
import moe.flinty.oamail.connection.IdentityLifecycle
import moe.flinty.oamail.connection.SessionRuntime
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.prefetch.DefaultPrefetchResultStore
import moe.flinty.oamail.prefetch.PrefetchResultStore
import moe.flinty.oamail.state.CachePolicyEntity
import moe.flinty.oamail.state.DefaultSettingsRepository
import moe.flinty.oamail.state.DefaultSettingsRepository.Companion.toPrefetchPolicy
import moe.flinty.oamail.state.MIN_CACHE_LIMIT_BYTES
import moe.flinty.oamail.state.PrefetchPolicy
import moe.flinty.oamail.state.PreferencesEntity
import moe.flinty.oamail.state.SettingsRepository
import moe.flinty.oamail.state.SettingsSnapshot
import moe.flinty.oamail.state.UserStateDatabase
import moe.flinty.oamail.state.isPrefetchCompatibleWithCacheLimit

data class LimitChangePreview(
    val requestedBytes: Long,
    val reclaimBytes: Long,
    val generation: Long,
    val prefetchLimitConflict: Boolean = false,
    val belowMinimumFootprint: Boolean = false,
)

enum class LimitChangeResult {
    APPLIED,
    NEEDS_CLOSE_READERS,
    INSUFFICIENT_SPACE,
    STALE_PREVIEW,
    PREFETCH_LIMIT_CONFLICT,
}

data class ClearAttachmentsResult(
    val reclaimedBytes: Long,
    val embeddedBytesNotReclaimable: Long,
)

interface CacheMaintenance {
    suspend fun previewLimit(bytes: Long): LimitChangePreview
    suspend fun applyLimit(preview: LimitChangePreview, confirmed: Boolean): LimitChangeResult
    suspend fun clearAttachments(): ClearAttachmentsResult
    suspend fun clearMailCache()
}

class DefaultCacheMaintenance(
    val identity: IdentityKey,
    private val userStateDatabase: UserStateDatabase,
    private val cacheManager: DefaultCacheManager,
    private val objectStore: EncryptedObjectStore,
) : CacheMaintenance {
    init {
        require(cacheManager.identity == identity) { "CacheMaintenance cacheManager identity mismatch" }
        require(objectStore.identity == identity) { "CacheMaintenance objectStore identity mismatch" }
    }

    override suspend fun previewLimit(bytes: Long): LimitChangePreview {
        require(bytes > 0L) { "Cache limit must be positive" }
        val usage = cacheManager.reconcile()
        val (policy, prefetchPolicy) = loadPolicies()
        val reclaimBytes = if (usage.usedBytes > bytes) usage.usedBytes - bytes else 0L
        val belowMinimum = bytes < MIN_CACHE_LIMIT_BYTES
        val prefetchConflict = !belowMinimum && !isPrefetchCompatibleWithCacheLimit(prefetchPolicy, bytes)
        return LimitChangePreview(
            requestedBytes = bytes,
            reclaimBytes = reclaimBytes,
            generation = policy.cacheGeneration,
            prefetchLimitConflict = prefetchConflict,
            belowMinimumFootprint = belowMinimum,
        )
    }

    override suspend fun applyLimit(
        preview: LimitChangePreview,
        confirmed: Boolean,
    ): LimitChangeResult {
        require(preview.requestedBytes > 0L) { "Requested cache limit must be positive" }
        if (!confirmed) {
            return LimitChangeResult.STALE_PREVIEW
        }

        return cacheManager.withMaintenanceBarrier(
            expectedGeneration = preview.generation,
            bumpGeneration = true,
            onStaleGeneration = { LimitChangeResult.STALE_PREVIEW },
            preconditionFailure = {
                checkRequestedLimitCompatibility(preview.requestedBytes)
            },
        ) {
            val currentUsage = cacheManager.reconcile()
            var deletionFailed = false

            if (currentUsage.usedBytes > preview.requestedBytes) {
                deletionFailed = cacheManager.evictForMaintenanceLimit(preview.requestedBytes)
            }

            val finalUsage = cacheManager.reconcile()
            when {
                !deletionFailed && finalUsage.usedBytes <= preview.requestedBytes -> {
                    val commitResult = persistNewLimitIfCompatible(preview.requestedBytes)
                    if (commitResult != LimitChangeResult.APPLIED) {
                        commitResult
                    } else {
                        val refreshed = cacheManager.reconcile()
                        cacheManager.updatePostCommitMaxPageCountIfOpen(refreshed)
                        LimitChangeResult.APPLIED
                    }
                }
                deletionFailed -> LimitChangeResult.INSUFFICIENT_SPACE
                cacheManager.pinnedKeys().isNotEmpty() -> LimitChangeResult.NEEDS_CLOSE_READERS
                else -> LimitChangeResult.INSUFFICIENT_SPACE
            }
        }
    }

    override suspend fun clearAttachments(): ClearAttachmentsResult =
        cacheManager.withMaintenanceBarrier(bumpGeneration = true) {
            val usageBefore = cacheManager.reconcile()
            val db = cacheManager.openExistingDatabaseForRecovery()
                ?: return@withMaintenanceBarrier ClearAttachmentsResult(
                    reclaimedBytes = 0L,
                    embeddedBytesNotReclaimable = 0L,
                )

            val (allAttachments, allObjects) = withContext(Dispatchers.IO) {
                db.attachmentDao().findAll() to db.cacheObjectDao().findAll()
            }

            val mailIdsWithCommittedMime = allObjects
                .asSequence()
                .filter { it.committed && it.kind == CacheObjectKind.MIME && it.mailId != null }
                .map { it.mailId!! }
                .toSet()

            var embeddedNotReclaimable = 0L
            for (att in allAttachments) {
                if (att.embedded && att.mailId in mailIdsWithCommittedMime) {
                    val size = att.sizeBytes?.coerceAtLeast(0L) ?: 0L
                    embeddedNotReclaimable = try {
                        Math.addExact(embeddedNotReclaimable, size)
                    } catch (_: ArithmeticException) {
                        Long.MAX_VALUE
                    }
                }
            }

            val nonAttachmentObjectIds = allObjects
                .asSequence()
                .filter { it.kind != CacheObjectKind.ATTACHMENT }
                .map { it.objectId }
                .toSet()

            val releasableObjects = allObjects.filter { obj ->
                obj.kind == CacheObjectKind.ATTACHMENT &&
                    obj.objectId !in nonAttachmentObjectIds &&
                    (obj.mailId == null || !cacheManager.isPinned(MailKey(identity, obj.mailId)))
            }

            val deletedObjectIds = LinkedHashSet<String>()
            withContext(Dispatchers.IO) {
                for (obj in releasableObjects) {
                    val parsed = runCatching { ObjectId(obj.objectId) }.getOrNull()
                    if (parsed != null) {
                        val file = objectStore.objectFile(parsed)
                        if (cacheManager.cacheFiles.exists(file)) {
                            if (cacheManager.cacheFiles.isSymlink(file)) {
                                if (!file.delete() && cacheManager.cacheFiles.exists(file)) {
                                    throw AppFailureException(AppFailure.Storage)
                                }
                            } else if (!file.delete() && cacheManager.cacheFiles.exists(file)) {
                                throw AppFailureException(AppFailure.Storage)
                            }
                        }
                    }
                    deletedObjectIds += obj.objectId
                }
            }

            cacheManager.reconcile()

            if (deletedObjectIds.isNotEmpty()) {
                val ops = ArrayList<suspend (MailCacheDatabase) -> Unit>()
                for (att in allAttachments) {
                    val objId = att.objectId
                    if (objId != null && objId in deletedObjectIds) {
                        ops += { txDb -> txDb.attachmentDao().updateObjectId(att.id, null) }
                    }
                }
                for (objId in deletedObjectIds) {
                    ops += { txDb -> txDb.cacheObjectDao().deleteById(objId) }
                }
                for (chunk in ops.chunked(BudgetedDatabaseWriter.MAX_METADATA_BATCH_ROWS)) {
                    cacheManager.writeRecoveryMetadata(growthPages = 0) { txDb ->
                        chunk.forEach { op -> op(txDb) }
                    }
                }
            }

            val usageAfter = cacheManager.reconcile()
            val reclaimed = maxOf(0L, usageBefore.content - usageAfter.content)
            ClearAttachmentsResult(
                reclaimedBytes = reclaimed,
                embeddedBytesNotReclaimable = embeddedNotReclaimable,
            )
        }

    override suspend fun clearMailCache() {
        cacheManager.withMaintenanceBarrier(bumpGeneration = true) {
            cacheManager.closeDatabaseForMaintenance()
            val deletedAll = withContext(Dispatchers.IO) {
                cacheManager.deleteManagedRootContents()
            }
            cacheManager.reconcile()
            if (!deletedAll) {
                throw AppFailureException(AppFailure.Storage)
            }
        }
    }

    private suspend fun checkRequestedLimitCompatibility(requestedBytes: Long): LimitChangeResult? {
        if (requestedBytes < MIN_CACHE_LIMIT_BYTES) {
            return LimitChangeResult.INSUFFICIENT_SPACE
        }
        val (_, prefetchPolicy) = loadPolicies()
        return if (!isPrefetchCompatibleWithCacheLimit(prefetchPolicy, requestedBytes)) {
            LimitChangeResult.PREFETCH_LIMIT_CONFLICT
        } else {
            null
        }
    }

    private suspend fun persistNewLimitIfCompatible(limitBytes: Long): LimitChangeResult =
        withContext(Dispatchers.IO) {
            userStateDatabase.withTransaction {
                if (limitBytes < MIN_CACHE_LIMIT_BYTES) {
                    return@withTransaction LimitChangeResult.INSUFFICIENT_SPACE
                }
                val prefsDao = userStateDatabase.preferencesDao()
                val prefs = prefsDao.get() ?: PreferencesEntity().also { prefsDao.insertIfAbsent(it) }
                if (!isPrefetchCompatibleWithCacheLimit(prefs.toPrefetchPolicy(), limitBytes)) {
                    return@withTransaction LimitChangeResult.PREFETCH_LIMIT_CONFLICT
                }
                val dao = userStateDatabase.cachePolicyDao()
                val existing = dao.get() ?: CachePolicyEntity().also { dao.insertIfAbsent(it) }
                dao.upsert(existing.copy(limitBytes = limitBytes))
                LimitChangeResult.APPLIED
            }
        }

    private suspend fun loadPolicies(): Pair<CachePolicyEntity, PrefetchPolicy> = withContext(Dispatchers.IO) {
        userStateDatabase.withTransaction {
            val cacheDao = userStateDatabase.cachePolicyDao()
            val cachePolicy = cacheDao.get() ?: run {
                cacheDao.insertIfAbsent(CachePolicyEntity())
                cacheDao.get() ?: throw AppFailureException(AppFailure.Storage)
            }
            val prefsDao = userStateDatabase.preferencesDao()
            val prefs = prefsDao.get() ?: run {
                prefsDao.insertIfAbsent(PreferencesEntity())
                prefsDao.get() ?: PreferencesEntity()
            }
            cachePolicy to prefs.toPrefetchPolicy()
        }
    }

    override fun toString(): String = "DefaultCacheMaintenance(redacted)"
}

class IdentityStorageHandle(
    val identity: IdentityKey,
    val userStateDatabase: UserStateDatabase,
    val cacheManager: DefaultCacheManager,
    val objectStore: EncryptedObjectStore,
    val committer: CacheCommitter,
    val recovery: CacheRecovery,
    val maintenance: CacheMaintenance,
    val settingsRepository: SettingsRepository,
    val prefetchResultStore: PrefetchResultStore,
)

class IdentityStorageRuntime(
    private val noBackupFilesDir: File,
    private val databaseFactory: DatabaseFactory,
    private val vault: CredentialVault,
    private val sessionRuntime: SessionRuntime,
    private val onCancelWork: suspend (IdentityKey) -> Unit = {},
    private val onCancelRecoveryWork: suspend (IdentityKey) -> Unit = onCancelWork,
    private val onPrefetchPolicyChanged: suspend (IdentityKey, SettingsSnapshot) -> Unit = { _, _ -> },
) : IdentityLifecycle.Participant {
    private val runtimeMutex = Mutex()
    private val handles = mutableMapOf<IdentityKey, IdentityStorageHandle>()

    suspend fun getOrOpen(identity: IdentityKey): IdentityStorageHandle = runtimeMutex.withLock {
        handles[identity]?.let { return it }
        val userStateDb = withContext(Dispatchers.IO) { databaseFactory.openUserState(identity) }
        val cacheManager = DefaultCacheManager(
            identity = identity,
            sessionRuntime = sessionRuntime,
            userStateDatabase = userStateDb,
            databaseFactory = databaseFactory,
            onCancelWork = { onCancelWork(identity) },
        )
        val objectStore = EncryptedObjectStore(identity, vault, cacheManager)
        val committer = CacheCommitter(identity, cacheManager, objectStore)
        val recovery = CacheRecovery(
            identity = identity,
            userStateDatabase = userStateDb,
            cacheManager = cacheManager,
            objectStore = objectStore,
            onCancelOldWork = { onCancelRecoveryWork(identity) },
        )
        val maintenance = DefaultCacheMaintenance(identity, userStateDb, cacheManager, objectStore)
        val settingsRepository = DefaultSettingsRepository(
            identity = identity,
            database = userStateDb,
            onPrefetchPolicyChanged = { snapshot -> onPrefetchPolicyChanged(identity, snapshot) },
        )
        val prefetchResultStore = DefaultPrefetchResultStore(identity, userStateDb)
        IdentityStorageHandle(
            identity = identity,
            userStateDatabase = userStateDb,
            cacheManager = cacheManager,
            objectStore = objectStore,
            committer = committer,
            recovery = recovery,
            maintenance = maintenance,
            settingsRepository = settingsRepository,
            prefetchResultStore = prefetchResultStore,
        ).also { handles[identity] = it }
    }

    override suspend fun stop(identity: IdentityKey) {
        val removed = runtimeMutex.withLock { handles.remove(identity) }
        if (removed != null) {
            try {
                removed.cacheManager.stopForLifecycle { onCancelRecoveryWork(identity) }
            } finally {
                removed.objectStore.clearCachedKek()
            }
            withContext(Dispatchers.IO) { removed.userStateDatabase.close() }
        } else {
            onCancelRecoveryWork(identity)
        }
    }

    override suspend fun stopAndPurge(identity: IdentityKey) {
        stop(identity)
        runtimeMutex.withLock {
            withContext(Dispatchers.IO) {
                deleteDirectorySafely(databaseFactory.mailCacheDir(identity))
                deleteDirectorySafely(databaseFactory.userStateDir(identity))
                vault.remove(DatabaseFactory.userStateSecretName(identity))
                vault.remove(DatabaseFactory.mailCacheSecretName(identity))
                vault.remove(EncryptedObjectStore.objectKekSecretName(identity))
            }
        }
    }

    override suspend fun stopAll() {
        val activeIdentities = runtimeMutex.withLock { handles.keys.toList() }
        for (identity in activeIdentities) {
            stop(identity)
        }
    }

    override suspend fun stopAndPurgeAll() {
        val activeIdentities = runtimeMutex.withLock { handles.keys.toList() }
        for (identity in activeIdentities) {
            stopAndPurge(identity)
        }
        runtimeMutex.withLock {
            withContext(Dispatchers.IO) {
                deleteDirectorySafely(File(noBackupFilesDir, MAIL_CACHE_ROOT_DIR))
                deleteDirectorySafely(File(noBackupFilesDir, USER_STATE_ROOT_DIR))
            }
        }
    }

    private fun deleteDirectorySafely(target: File) {
        if (!AndroidPhysicalDiskMeter.exists(target)) return
        if (AndroidPhysicalDiskMeter.isSymlink(target)) {
            if (!target.delete() && AndroidPhysicalDiskMeter.exists(target)) {
                throw AppFailureException(AppFailure.Storage)
            }
            return
        }
        if (target.isDirectory) {
            val children = target.listFiles() ?: throw AppFailureException(AppFailure.Storage)
            for (child in children) {
                deleteDirectorySafely(child)
            }
        }
        if (!target.delete() && AndroidPhysicalDiskMeter.exists(target)) {
            throw AppFailureException(AppFailure.Storage)
        }
    }

    override fun toString(): String = "IdentityStorageRuntime(redacted)"

    private companion object {
        const val MAIL_CACHE_ROOT_DIR = "mail-cache"
        const val USER_STATE_ROOT_DIR = "user-state"
    }
}
