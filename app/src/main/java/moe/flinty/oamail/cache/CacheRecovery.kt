package moe.flinty.oamail.cache

import androidx.room.withTransaction
import com.squareup.moshi.JsonReader
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.state.CachePolicyEntity
import moe.flinty.oamail.state.UserStateDatabase
import okio.Buffer

class CacheRecovery(
    val identity: IdentityKey,
    private val userStateDatabase: UserStateDatabase,
    private val cacheManager: DefaultCacheManager,
    private val objectStore: EncryptedObjectStore,
    private val onCancelOldWork: suspend () -> Unit = {},
) {
    init {
        require(cacheManager.identity == identity) { "CacheRecovery cacheManager identity mismatch" }
        require(objectStore.identity == identity) { "CacheRecovery objectStore identity mismatch" }
    }

    private val recoveryMutex = Mutex()
    private val deepVerifyMutex = Mutex()
    private val readyState = MutableStateFlow(false)
    val isReady: StateFlow<Boolean> = readyState.asStateFlow()

    suspend fun reconcile(identity: IdentityKey) {
        require(identity == this.identity) { "CacheRecovery identity mismatch" }
        recoveryMutex.withLock {
            readyState.value = false

            // 1. Invalidate any in-flight tickets from a previous process generation before touching cache files.
            bumpPersistentGeneration()
            onCancelOldWork()

            // 2. Always delete uncommitted staging/temp/share files and unexpected root stray files,
            // then reconcile so reclaimed staging space is available before reopening mail_cache.db.
            deleteTemporaryAndStrayFiles()
            cacheManager.reconcile()

            val db = cacheManager.openExistingDatabaseForRecovery()
            if (db == null) {
                deleteAllObjectsAndStrayDbFiles()
                cacheManager.reconcile()
                readyState.value = true
                return
            }

            // 3. Read short snapshots from DB (never keep cursors open across verification I/O).
            val snapshot = readSnapshot(db)
            val objectsById = snapshot.allObjects.associateBy { it.objectId }
            val manifestsByMailId = snapshot.allManifests.associateBy { it.mailId }
            val verifiedAttachments = HashMap<Pair<String, String>, Boolean>()

            suspend fun verifyAttachmentOnce(mailId: String, objId: ObjectId): Boolean =
                verifiedAttachments.getOrPut(mailId to objId.value) {
                    verifySingleObject(mailId, objId, CacheObjectKind.ATTACHMENT, objectsById)
                }

            val validReadyMailIds = HashSet<String>()
            val validObjectIds = HashSet<String>()
            val mailsToDowngrade = LinkedHashSet<String>()
            val attachmentsToClear = LinkedHashSet<String>()

            // 4. Verify every READY mail's manifest and required objects (MIME, HTML, TEXT, and all CIDs).
            for (mailId in snapshot.readyMailIds) {
                val pin = cacheManager.pin(MailKey(identity, mailId))
                try {
                    val manifest = manifestsByMailId[mailId]
                    val required = manifest?.let { parseRequiredManifestObjects(it) }
                    if (manifest == null || required == null) {
                        mailsToDowngrade += mailId
                        continue
                    }

                    val allValid = verifyObjectSet(mailId, required, objectsById)
                    if (!allValid) {
                        mailsToDowngrade += mailId
                    } else {
                        validReadyMailIds += mailId
                        required.forEach { (id, _) -> validObjectIds += id.value }

                        // Optional standalone attachments listed in manifest do NOT invalidate body READY if missing.
                        parseOptionalManifestAttachments(manifest).forEach { attObjId ->
                            if (verifyAttachmentOnce(mailId, attObjId)) {
                                validObjectIds += attObjId.value
                            }
                        }
                    }
                } finally {
                    pin.close()
                }
            }

            // 5. Any mail left in STAGING state did not complete atomic commit and must be downgraded.
            snapshot.stagingMailIds.forEach { mailId -> mailsToDowngrade += mailId }

            // 6. Reconcile standalone attachment object references (reusing verified attachment results).
            for (attachment in snapshot.allAttachments) {
                val rawObjectId = attachment.objectId ?: continue
                if (attachment.mailId !in snapshot.existingAttachmentMailIds || attachment.mailId in mailsToDowngrade) {
                    attachmentsToClear += attachment.id
                    continue
                }
                val parsedId = runCatching { ObjectId(rawObjectId) }.getOrNull()
                if (parsedId != null && verifyAttachmentOnce(attachment.mailId, parsedId)) {
                    validObjectIds += parsedId.value
                } else {
                    attachmentsToClear += attachment.id
                }
            }

            val manifestsToDelete = snapshot.allManifests
                .map { it.mailId }
                .filter { it !in validReadyMailIds }
            val cacheObjectIdsToDelete = snapshot.allObjects
                .map { it.objectId }
                .filter { it !in validObjectIds }

            // 7. Delete unreferenced or corrupt object files on disk FIRST to reclaim budget headroom.
            deleteUnreferencedObjectFiles(validObjectIds)
            cacheManager.reconcile()

            // 8. Persist DB downgrades and cleanup in bounded chunks (<= 50 ops per transaction).
            applyDatabaseCleanup(
                mailsToDowngrade = mailsToDowngrade.toList(),
                manifestsToDelete = manifestsToDelete,
                attachmentsToClear = attachmentsToClear.toList(),
                cacheObjectIdsToDelete = cacheObjectIdsToDelete,
            )

            cacheManager.reconcile()
            readyState.value = true
        }
    }

    suspend fun reconcileFast(identity: IdentityKey) {
        require(identity == this.identity) { "CacheRecovery identity mismatch" }
        recoveryMutex.withLock {
            readyState.value = false

            // 1. Invalidate any in-flight tickets from a previous process generation before touching cache files.
            bumpPersistentGeneration()
            onCancelOldWork()

            // 2. Delete uncommitted staging/temp/share files and root strays; only reconcile before DB open
            //    if cleanup actually removed files so clean cold starts avoid redundant disk walks.
            val deletedTempOrStray = deleteTemporaryAndStrayFiles()
            if (deletedTempOrStray) {
                cacheManager.reconcile()
            }

            val dbWasOpen = cacheManager.openedDatabaseOrNull() != null
            val db = cacheManager.openExistingDatabaseForRecovery()
            if (db == null) {
                withContext(Dispatchers.IO) {
                    objectStore.verifyAndCacheKek(requireExisting = false)
                }
                deleteAllObjectsAndStrayDbFiles()
                cacheManager.reconcile()
                readyState.value = true
                return
            }

            // 3. Read short DB snapshot, then verify & cache KEK once (fail-closed if READY/objects exist).
            val snapshot = readSnapshot(db)
            withContext(Dispatchers.IO) {
                objectStore.verifyAndCacheKek(
                    requireExisting = snapshot.allObjects.isNotEmpty() || snapshot.readyMailIds.isNotEmpty(),
                )
            }

            // 4. Single-pass objects/ scan checking regular-file existence and minimum header size.
            val diskObjects = withContext(Dispatchers.IO) { scanObjectsDirectory() }
            val objectsById = snapshot.allObjects.associateBy { it.objectId }
            val manifestsByMailId = snapshot.allManifests.associateBy { it.mailId }
            val verifiedAttachments = HashMap<Pair<String, String>, Boolean>()

            fun verifyAttachmentFastOnce(mailId: String, objId: ObjectId): Boolean =
                verifiedAttachments.getOrPut(mailId to objId.value) {
                    verifySingleObjectFast(mailId, objId, CacheObjectKind.ATTACHMENT, objectsById, diskObjects)
                }

            val validReadyMailIds = HashSet<String>()
            val validObjectIds = HashSet<String>()
            val mailsToDowngrade = LinkedHashSet<String>()
            val attachmentsToClear = LinkedHashSet<String>()

            for (mailId in snapshot.readyMailIds) {
                val pin = cacheManager.pin(MailKey(identity, mailId))
                try {
                    val manifest = manifestsByMailId[mailId]
                    val required = manifest?.let { parseRequiredManifestObjects(it) }
                    if (manifest == null || required == null) {
                        mailsToDowngrade += mailId
                        continue
                    }

                    val allPresent = required.all { (objId, expectedKind) ->
                        verifySingleObjectFast(mailId, objId, expectedKind, objectsById, diskObjects)
                    }
                    if (!allPresent) {
                        mailsToDowngrade += mailId
                    } else {
                        validReadyMailIds += mailId
                        required.forEach { (id, _) -> validObjectIds += id.value }

                        parseOptionalManifestAttachments(manifest).forEach { attObjId ->
                            if (verifyAttachmentFastOnce(mailId, attObjId)) {
                                validObjectIds += attObjId.value
                            }
                        }
                    }
                } finally {
                    pin.close()
                }
            }

            snapshot.stagingMailIds.forEach { mailId -> mailsToDowngrade += mailId }

            for (attachment in snapshot.allAttachments) {
                val rawObjectId = attachment.objectId ?: continue
                if (attachment.mailId !in snapshot.existingAttachmentMailIds || attachment.mailId in mailsToDowngrade) {
                    attachmentsToClear += attachment.id
                    continue
                }
                val parsedId = runCatching { ObjectId(rawObjectId) }.getOrNull()
                if (parsedId != null && verifyAttachmentFastOnce(attachment.mailId, parsedId)) {
                    validObjectIds += parsedId.value
                } else {
                    attachmentsToClear += attachment.id
                }
            }

            val manifestsToDelete = snapshot.allManifests
                .map { it.mailId }
                .filter { it !in validReadyMailIds }
            val cacheObjectIdsToDelete = snapshot.allObjects
                .map { it.objectId }
                .filter { it !in validObjectIds }

            val deletedUnreferenced = deleteUnreferencedDiskEntries(diskObjects, validObjectIds)
            val hasDbCleanup = mailsToDowngrade.isNotEmpty() ||
                manifestsToDelete.isNotEmpty() ||
                attachmentsToClear.isNotEmpty() ||
                cacheObjectIdsToDelete.isNotEmpty()

            if (deletedUnreferenced && hasDbCleanup) {
                cacheManager.reconcile()
            }

            applyDatabaseCleanup(
                mailsToDowngrade = mailsToDowngrade.toList(),
                manifestsToDelete = manifestsToDelete,
                attachmentsToClear = attachmentsToClear.toList(),
                cacheObjectIdsToDelete = cacheObjectIdsToDelete,
            )

            // Reconcile budget once if not already reconciled by DB open or DB cleanup writes.
            if (!hasDbCleanup && (deletedUnreferenced || dbWasOpen)) {
                cacheManager.reconcile()
            }
            readyState.value = true
        }
    }

    suspend fun verifyCommittedObjectsBackground(
        identity: IdentityKey,
        batchSize: Int = DEFAULT_DEEP_VERIFY_BATCH_SIZE,
        interBatchDelayMillis: Long = DEFAULT_DEEP_VERIFY_DELAY_MILLIS,
    ) {
        require(identity == this.identity) { "CacheRecovery identity mismatch" }
        require(batchSize > 0) { "batchSize must be positive" }
        require(interBatchDelayMillis >= 0L) { "interBatchDelayMillis must be non-negative" }

        deepVerifyMutex.withLock {
            withContext(Dispatchers.IO) {
                currentCoroutineContext().ensureActive()
                val db = try {
                    cacheManager.openedDatabaseOrNull()
                        ?: cacheManager.openExistingDatabaseForRecovery()
                        ?: return@withContext
                } catch (e: CancellationException) {
                    throw e
                } catch (e: AppFailureException) {
                    if (e.failure == AppFailure.KeyUnavailable) throw e
                    return@withContext
                } catch (_: IllegalStateException) {
                    return@withContext
                }

                val snapshot = try {
                    readSnapshot(db)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: IllegalStateException) {
                    return@withContext
                }

                val objectsById = snapshot.allObjects.associateBy { it.objectId }
                val manifestsByMailId = snapshot.allManifests.associateBy { it.mailId }
                val verifiedAttachments = HashMap<Pair<String, String>, Boolean>()
                val downgradedMailIds = HashSet<String>()
                var processedInBatch = 0

                suspend fun throttleBatch() {
                    processedInBatch++
                    if (processedInBatch >= batchSize) {
                        processedInBatch = 0
                        if (interBatchDelayMillis > 0L) {
                            delay(interBatchDelayMillis)
                        } else {
                            yield()
                        }
                    }
                }

                // Verify committed READY manifests for unpinned mails only; NEVER sweep objects/ globally
                // and NEVER bump cacheGeneration.
                for (mailId in snapshot.readyMailIds) {
                    currentCoroutineContext().ensureActive()
                    val mailKey = MailKey(identity, mailId)
                    if (cacheManager.isPinned(mailKey)) continue

                    val manifest = manifestsByMailId[mailId]
                    val required = manifest?.let { parseRequiredManifestObjects(it) }
                    val allValid = if (manifest == null || required == null) {
                        false
                    } else {
                        verifyObjectSet(mailId, required, objectsById)
                    }

                    if (!allValid) {
                        val downgraded = try {
                            downgradeCorruptMailIfUnchanged(
                                mailId = mailId,
                                expectedManifest = manifest,
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: AppFailureException) {
                            if (e.failure == AppFailure.KeyUnavailable) throw e
                            false
                        } catch (_: StaleCacheGenerationException) {
                            return@withContext
                        } catch (_: IllegalStateException) {
                            return@withContext
                        }
                        if (downgraded) {
                            downgradedMailIds += mailId
                        }
                    }
                    throttleBatch()
                }

                // Verify committed standalone attachment objects for unpinned mails not already downgraded.
                for (attachment in snapshot.allAttachments) {
                    currentCoroutineContext().ensureActive()
                    val rawObjectId = attachment.objectId ?: continue
                    if (attachment.mailId in downgradedMailIds) continue
                    val mailKey = MailKey(identity, attachment.mailId)
                    if (cacheManager.isPinned(mailKey)) continue

                    val parsedId = runCatching { ObjectId(rawObjectId) }.getOrNull()
                    val valid = parsedId != null && verifiedAttachments.getOrPut(attachment.mailId to parsedId.value) {
                        verifySingleObject(attachment.mailId, parsedId, CacheObjectKind.ATTACHMENT, objectsById)
                    }
                    if (!valid) {
                        try {
                            clearCorruptAttachmentIfUnchanged(
                                attachmentId = attachment.id,
                                mailId = attachment.mailId,
                                expectedObjectId = rawObjectId,
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: AppFailureException) {
                            if (e.failure == AppFailure.KeyUnavailable) throw e
                        } catch (_: StaleCacheGenerationException) {
                            return@withContext
                        } catch (_: IllegalStateException) {
                            return@withContext
                        }
                    }
                    throttleBatch()
                }
            }
        }
    }

    suspend fun quarantineCorruptBody(mailId: String) {
        require(mailId.isNotBlank()) { "mailId must not be blank" }
        cacheManager.openedDatabaseOrNull()
            ?: cacheManager.openExistingDatabaseForRecovery()
            ?: return

        val objectIdsToDelete = cacheManager.writeRecoveryMetadata(growthPages = 0) { txDb ->
            val mail = txDb.mailDao().findById(mailId) ?: return@writeRecoveryMetadata emptyList()
            if (mail.bodyState != CacheBodyState.READY) {
                return@writeRecoveryMetadata emptyList()
            }
            val manifest = txDb.bodyManifestDao().findByMailId(mailId)
            val mailObjects = txDb.cacheObjectDao().findByMailId(mailId)
            val mailAttachments = txDb.attachmentDao().findByMailId(mailId)

            val ids = LinkedHashSet<String>()
            mailObjects.filter { it.committed }.forEach { ids += it.objectId }
            manifest?.let { collectManifestObjectIds(it, ids) }
            mailAttachments.mapNotNull { it.objectId }.forEach { ids += it }

            txDb.mailDao().updateBodyState(mailId, CacheBodyState.METADATA_ONLY)
            txDb.bodyManifestDao().deleteByMailId(mailId)
            mailAttachments.forEach { att ->
                if (att.objectId != null) {
                    txDb.attachmentDao().updateObjectId(att.id, null)
                }
            }
            txDb.cacheObjectDao().deleteByMailId(mailId)
            ids.toList()
        }

        if (objectIdsToDelete.isNotEmpty()) {
            withContext(NonCancellable + Dispatchers.IO) {
                for (rawId in objectIdsToDelete) {
                    val parsed = runCatching { ObjectId(rawId) }.getOrNull() ?: continue
                    runCatching { objectStore.deleteIfExists(parsed) }
                }
            }
            withContext(NonCancellable) {
                runCatching { cacheManager.reconcile() }
            }
        }
    }

    private suspend fun downgradeCorruptMailIfUnchanged(
        mailId: String,
        expectedManifest: BodyManifestEntity?,
    ): Boolean {
        val mailKey = MailKey(identity, mailId)
        if (cacheManager.isPinned(mailKey)) return false

        val result = cacheManager.writeRecoveryMetadata(growthPages = 0) { txDb ->
            if (cacheManager.isPinned(mailKey)) return@writeRecoveryMetadata null
            val liveMail = txDb.mailDao().findById(mailId) ?: return@writeRecoveryMetadata null
            if (liveMail.bodyState != CacheBodyState.READY) return@writeRecoveryMetadata null

            val liveManifest = txDb.bodyManifestDao().findByMailId(mailId)
            if (!manifestMatches(liveManifest, expectedManifest)) {
                return@writeRecoveryMetadata null
            }

            val mailObjects = txDb.cacheObjectDao().findByMailId(mailId)
            val mailAttachments = txDb.attachmentDao().findByMailId(mailId)
            val ids = LinkedHashSet<String>()
            mailObjects.filter { it.committed }.forEach { ids += it.objectId }
            liveManifest?.let { collectManifestObjectIds(it, ids) }
            mailAttachments.mapNotNull { it.objectId }.forEach { ids += it }

            txDb.mailDao().updateBodyState(mailId, CacheBodyState.METADATA_ONLY)
            txDb.bodyManifestDao().deleteByMailId(mailId)
            mailAttachments.forEach { att ->
                if (att.objectId != null) {
                    txDb.attachmentDao().updateObjectId(att.id, null)
                }
            }
            txDb.cacheObjectDao().deleteByMailId(mailId)
            ids.toList()
        } ?: return false

        if (result.isNotEmpty()) {
            withContext(NonCancellable + Dispatchers.IO) {
                for (rawId in result) {
                    val parsed = runCatching { ObjectId(rawId) }.getOrNull() ?: continue
                    runCatching { objectStore.deleteIfExists(parsed) }
                }
            }
            withContext(NonCancellable) {
                runCatching { cacheManager.reconcile() }
            }
        }
        return true
    }

    private suspend fun clearCorruptAttachmentIfUnchanged(
        attachmentId: String,
        mailId: String,
        expectedObjectId: String,
    ) {
        val mailKey = MailKey(identity, mailId)
        if (cacheManager.isPinned(mailKey)) return

        val deletedObjectId = cacheManager.writeRecoveryMetadata(growthPages = 0) { txDb ->
            if (cacheManager.isPinned(mailKey)) return@writeRecoveryMetadata null
            val liveAtt = txDb.attachmentDao().findByMailId(mailId)
                .firstOrNull { it.id == attachmentId }
                ?: return@writeRecoveryMetadata null
            if (liveAtt.objectId != expectedObjectId) return@writeRecoveryMetadata null

            txDb.attachmentDao().updateObjectId(attachmentId, null)
            val objRow = txDb.cacheObjectDao().findById(expectedObjectId)
            if (objRow != null && objRow.mailId == mailId && objRow.kind == CacheObjectKind.ATTACHMENT) {
                txDb.cacheObjectDao().deleteById(expectedObjectId)
            }
            expectedObjectId
        } ?: return

        val parsed = runCatching { ObjectId(deletedObjectId) }.getOrNull()
        if (parsed != null) {
            withContext(NonCancellable + Dispatchers.IO) {
                runCatching { objectStore.deleteIfExists(parsed) }
            }
            withContext(NonCancellable) {
                runCatching { cacheManager.reconcile() }
            }
        }
    }

    private suspend fun readSnapshot(db: MailCacheDatabase): Snapshot = withContext(Dispatchers.IO) {
        val readyMailIds = db.mailDao().findIdsByBodyState(CacheBodyState.READY)
        val stagingMailIds = db.mailDao().findIdsByBodyState(CacheBodyState.STAGING)
        val allManifests = db.bodyManifestDao().findAll()
        val allObjects = db.cacheObjectDao().findAll()
        val allAttachments = db.attachmentDao().findAll()
        val attachmentMailIds = allAttachments
            .asSequence()
            .filter { it.objectId != null }
            .map { it.mailId }
            .distinct()
            .toList()
        val existingAttachmentMailIds = if (attachmentMailIds.isEmpty()) {
            emptySet()
        } else {
            attachmentMailIds.chunked(500).flatMapTo(HashSet()) { chunk ->
                db.mailDao().findExistingIds(chunk)
            }
        }
        Snapshot(
            readyMailIds = readyMailIds,
            stagingMailIds = stagingMailIds,
            allManifests = allManifests,
            allObjects = allObjects,
            allAttachments = allAttachments,
            existingAttachmentMailIds = existingAttachmentMailIds,
        )
    }

    private fun verifySingleObjectFast(
        mailId: String,
        objId: ObjectId,
        expectedKind: CacheObjectKind,
        objectsById: Map<String, CacheObjectEntity>,
        diskObjects: Map<String, DiskObjectEntry>,
    ): Boolean {
        val row = objectsById[objId.value] ?: return false
        val expectedRelativeId = "${CacheFiles.OBJECTS_DIR_NAME}/${objId.value}"
        if (!row.committed ||
            row.mailId != mailId ||
            row.kind != expectedKind ||
            row.relativeId != expectedRelativeId
        ) {
            return false
        }
        val disk = diskObjects[objId.value] ?: return false
        return disk.isRegularFile && disk.lengthBytes >= EncryptedObjectStore.HEADER_BYTES.toLong()
    }

    private fun scanObjectsDirectory(): Map<String, DiskObjectEntry> {
        val files = cacheManager.cacheFiles
        val objectsDir = files.objectsDir
        if (!files.exists(objectsDir)) return emptyMap()
        if (files.isSymlink(objectsDir) || !objectsDir.isDirectory) {
            throw AppFailureException(AppFailure.Storage)
        }
        val entries = objectsDir.listFiles() ?: throw AppFailureException(AppFailure.Storage)
        val result = HashMap<String, DiskObjectEntry>(entries.size)
        for (entry in entries) {
            val symlink = files.isSymlink(entry)
            val regular = !symlink && entry.isFile
            val length = if (regular) entry.length() else 0L
            result[entry.name] = DiskObjectEntry(
                file = entry,
                isRegularFile = regular,
                lengthBytes = length,
            )
        }
        return result
    }

    private suspend fun deleteUnreferencedDiskEntries(
        diskObjects: Map<String, DiskObjectEntry>,
        validObjectIds: Set<String>,
    ): Boolean {
        var deletedAny = false
        withContext(Dispatchers.IO) {
            for ((name, entry) in diskObjects) {
                if (!entry.isRegularFile || name !in validObjectIds) {
                    deleteRecursivelyChecked(entry.file)
                    deletedAny = true
                }
            }
        }
        return deletedAny
    }

    private fun manifestMatches(
        live: BodyManifestEntity?,
        expected: BodyManifestEntity?,
    ): Boolean {
        if (expected == null) return live == null
        if (live == null) return false
        return live.generation == expected.generation &&
            live.committedAtMillis == expected.committedAtMillis &&
            live.mimeObjectId == expected.mimeObjectId &&
            live.htmlObjectId == expected.htmlObjectId &&
            live.textObjectId == expected.textObjectId &&
            live.cidMapJson == expected.cidMapJson &&
            live.attachmentsJson == expected.attachmentsJson
    }

    private fun collectManifestObjectIds(manifest: BodyManifestEntity, target: MutableSet<String>) {
        runCatching { ObjectId(manifest.mimeObjectId) }.getOrNull()?.let { target += it.value }
        manifest.htmlObjectId?.let { raw ->
            runCatching { ObjectId(raw) }.getOrNull()?.let { target += it.value }
        }
        manifest.textObjectId?.let { raw ->
            runCatching { ObjectId(raw) }.getOrNull()?.let { target += it.value }
        }
        parseStringMap(manifest.cidMapJson)?.values?.forEach { raw ->
            runCatching { ObjectId(raw) }.getOrNull()?.let { target += it.value }
        }
        parseOptionalManifestAttachments(manifest).forEach { target += it.value }
    }

    private suspend fun bumpPersistentGeneration() {
        withContext(Dispatchers.IO) {
            userStateDatabase.withTransaction {
                val dao = userStateDatabase.cachePolicyDao()
                val existing = dao.get() ?: CachePolicyEntity().also { dao.insertIfAbsent(it) }
                val nextGeneration = Math.incrementExact(existing.cacheGeneration)
                dao.upsert(existing.copy(cacheGeneration = nextGeneration))
            }
        }
    }

    private suspend fun verifyObjectSet(
        mailId: String,
        required: List<Pair<ObjectId, CacheObjectKind>>,
        objectsById: Map<String, CacheObjectEntity>,
    ): Boolean {
        for ((objId, expectedKind) in required) {
            if (!verifySingleObject(mailId, objId, expectedKind, objectsById)) {
                return false
            }
        }
        return true
    }

    private suspend fun verifySingleObject(
        mailId: String,
        objId: ObjectId,
        expectedKind: CacheObjectKind,
        objectsById: Map<String, CacheObjectEntity>,
    ): Boolean {
        val row = objectsById[objId.value] ?: return false
        val expectedRelativeId = "${CacheFiles.OBJECTS_DIR_NAME}/${objId.value}"
        if (!row.committed ||
            row.mailId != mailId ||
            row.kind != expectedKind ||
            row.relativeId != expectedRelativeId
        ) {
            return false
        }
        return withContext(Dispatchers.IO) {
            try {
                val verified = objectStore.verify(objId, expectedKind)
                verified.plaintextLength == row.plaintextLength
            } catch (failure: AppFailureException) {
                when (failure.failure) {
                    // Keystore loss must NOT be misclassified as object corruption or silently wiped.
                    AppFailure.KeyUnavailable -> throw failure
                    AppFailure.Storage -> throw failure
                    else -> false
                }
            }
        }
    }

    private fun parseRequiredManifestObjects(manifest: BodyManifestEntity): List<Pair<ObjectId, CacheObjectKind>>? {
        val required = ArrayList<Pair<ObjectId, CacheObjectKind>>()
        val mimeId = runCatching { ObjectId(manifest.mimeObjectId) }.getOrNull() ?: return null
        required += mimeId to CacheObjectKind.MIME

        manifest.htmlObjectId?.let { raw ->
            val htmlId = runCatching { ObjectId(raw) }.getOrNull() ?: return null
            required += htmlId to CacheObjectKind.HTML
        }
        manifest.textObjectId?.let { raw ->
            val textId = runCatching { ObjectId(raw) }.getOrNull() ?: return null
            required += textId to CacheObjectKind.TEXT
        }

        val cidMap = parseStringMap(manifest.cidMapJson) ?: return null
        for (rawCidObjId in cidMap.values) {
            val cidObjId = runCatching { ObjectId(rawCidObjId) }.getOrNull() ?: return null
            required += cidObjId to CacheObjectKind.CID
        }
        // Validate attachmentsJson syntax too; corrupt manifest JSON invalidates the manifest.
        parseStringList(manifest.attachmentsJson) ?: return null
        return required
    }

    private fun parseOptionalManifestAttachments(manifest: BodyManifestEntity): List<ObjectId> =
        parseStringList(manifest.attachmentsJson)
            .orEmpty()
            .mapNotNull { raw -> runCatching { ObjectId(raw) }.getOrNull() }

    private suspend fun applyDatabaseCleanup(
        mailsToDowngrade: List<String>,
        manifestsToDelete: List<String>,
        attachmentsToClear: List<String>,
        cacheObjectIdsToDelete: List<String>,
    ) {
        if (mailsToDowngrade.isEmpty() &&
            manifestsToDelete.isEmpty() &&
            attachmentsToClear.isEmpty() &&
            cacheObjectIdsToDelete.isEmpty()
        ) {
            return
        }

        val ops = ArrayList<suspend (MailCacheDatabase) -> Unit>()
        mailsToDowngrade.forEach { mailId ->
            ops += { db -> db.mailDao().updateBodyState(mailId, CacheBodyState.METADATA_ONLY) }
        }
        manifestsToDelete.forEach { mailId ->
            ops += { db -> db.bodyManifestDao().deleteByMailId(mailId) }
        }
        attachmentsToClear.forEach { attId ->
            ops += { db -> db.attachmentDao().updateObjectId(attId, null) }
        }
        cacheObjectIdsToDelete.forEach { objId ->
            ops += { db -> db.cacheObjectDao().deleteById(objId) }
        }

        for (chunk in ops.chunked(BudgetedDatabaseWriter.MAX_METADATA_BATCH_ROWS)) {
            cacheManager.writeRecoveryMetadata(growthPages = 0) { db ->
                for (op in chunk) {
                    op(db)
                }
            }
        }
    }

    private suspend fun deleteTemporaryAndStrayFiles(): Boolean {
        val files = cacheManager.cacheFiles
        return withContext(Dispatchers.IO) {
            if (!files.exists(files.rootDir)) return@withContext false
            if (files.isSymlink(files.rootDir) || !files.rootDir.isDirectory) {
                throw AppFailureException(AppFailure.Storage)
            }
            var deletedAny = false
            if (deleteDirectoryContents(files.stagingDir)) deletedAny = true
            if (deleteDirectoryContents(files.tempDir)) deletedAny = true
            if (deleteDirectoryContents(files.shareDir)) deletedAny = true

            val rootChildren = files.rootDir.listFiles() ?: throw AppFailureException(AppFailure.Storage)
            for (child in rootChildren) {
                val keep = child.name == CacheFiles.DATABASE_FILENAME ||
                    child.name.startsWith("${CacheFiles.DATABASE_FILENAME}-") ||
                    child.name == CacheFiles.OBJECTS_DIR_NAME ||
                    child.name == CacheFiles.STAGING_DIR_NAME ||
                    child.name == CacheFiles.TEMP_DIR_NAME ||
                    child.name == CacheFiles.SHARE_DIR_NAME
                if (!keep) {
                    deleteRecursivelyChecked(child)
                    deletedAny = true
                }
            }
            deletedAny
        }
    }

    private suspend fun deleteAllObjectsAndStrayDbFiles() {
        val files = cacheManager.cacheFiles
        withContext(Dispatchers.IO) {
            if (!files.exists(files.rootDir)) return@withContext
            if (files.isSymlink(files.rootDir) || !files.rootDir.isDirectory) {
                throw AppFailureException(AppFailure.Storage)
            }
            deleteDirectoryContents(files.objectsDir)
            listOf(files.walFile, files.shmFile, files.journalFile).forEach { stray ->
                if (files.exists(stray) && !stray.delete()) {
                    throw AppFailureException(AppFailure.Storage)
                }
            }
        }
    }

    private suspend fun deleteUnreferencedObjectFiles(validObjectIds: Set<String>) {
        val files = cacheManager.cacheFiles
        val objectsDir = files.objectsDir
        withContext(Dispatchers.IO) {
            if (!files.exists(objectsDir)) return@withContext
            if (files.isSymlink(objectsDir) || !objectsDir.isDirectory) {
                throw AppFailureException(AppFailure.Storage)
            }
            val entries = objectsDir.listFiles() ?: throw AppFailureException(AppFailure.Storage)
            for (entry in entries) {
                if (files.isSymlink(entry) || entry.isDirectory || entry.name !in validObjectIds) {
                    deleteRecursivelyChecked(entry)
                }
            }
        }
    }

    private fun deleteDirectoryContents(directory: File): Boolean {
        val files = cacheManager.cacheFiles
        if (!files.exists(directory)) return false
        // Check symlink BEFORE isDirectory()/listFiles() so a symlinked directory is unlinked
        // itself and never descended into.
        if (files.isSymlink(directory)) {
            if (!directory.delete() && files.exists(directory)) {
                throw AppFailureException(AppFailure.Storage)
            }
            return true
        }
        if (!directory.isDirectory) {
            deleteRecursivelyChecked(directory)
            return true
        }
        val children = directory.listFiles() ?: throw AppFailureException(AppFailure.Storage)
        if (children.isEmpty()) return false
        for (child in children) {
            deleteRecursivelyChecked(child)
        }
        return true
    }

    private fun deleteRecursivelyChecked(target: File) {
        if (!cacheManager.cacheFiles.exists(target)) return
        if (cacheManager.cacheFiles.isSymlink(target)) {
            if (!target.delete() && cacheManager.cacheFiles.exists(target)) {
                throw AppFailureException(AppFailure.Storage)
            }
            return
        }
        if (target.isDirectory) {
            val children = target.listFiles() ?: throw AppFailureException(AppFailure.Storage)
            for (child in children) {
                deleteRecursivelyChecked(child)
            }
        }
        if (!target.delete() && cacheManager.cacheFiles.exists(target)) {
            throw AppFailureException(AppFailure.Storage)
        }
    }

    private fun parseStringMap(json: String): Map<String, String>? = try {
        val result = LinkedHashMap<String, String>()
        JsonReader.of(Buffer().writeUtf8(json)).use { reader ->
            reader.beginObject()
            while (reader.hasNext()) {
                val key = reader.nextName()
                val value = reader.nextString()
                result[key] = value
            }
            reader.endObject()
            if (reader.peek() != JsonReader.Token.END_DOCUMENT) return null
        }
        result
    } catch (_: Exception) {
        null
    }

    private fun parseStringList(json: String): List<String>? = try {
        val result = ArrayList<String>()
        JsonReader.of(Buffer().writeUtf8(json)).use { reader ->
            reader.beginArray()
            while (reader.hasNext()) {
                result += reader.nextString()
            }
            reader.endArray()
            if (reader.peek() != JsonReader.Token.END_DOCUMENT) return null
        }
        result
    } catch (_: Exception) {
        null
    }

    override fun toString(): String = "CacheRecovery(redacted)"

    private data class Snapshot(
        val readyMailIds: List<String>,
        val stagingMailIds: List<String>,
        val allManifests: List<BodyManifestEntity>,
        val allObjects: List<CacheObjectEntity>,
        val allAttachments: List<AttachmentEntity>,
        val existingAttachmentMailIds: Set<String>,
    )

    private data class DiskObjectEntry(
        val file: File,
        val isRegularFile: Boolean,
        val lengthBytes: Long,
    )

    companion object {
        const val DEFAULT_DEEP_VERIFY_BATCH_SIZE: Int = 8
        const val DEFAULT_DEEP_VERIFY_DELAY_MILLIS: Long = 50L
    }
}
