package moe.flinty.oamail.cache

import androidx.room.withTransaction
import com.squareup.moshi.JsonReader
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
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
            val (readyMails, stagingMails, allManifests, allObjects, allAttachments) = withContext(Dispatchers.IO) {
                Snapshot(
                    readyMails = db.mailDao().findByBodyState(CacheBodyState.READY),
                    stagingMails = db.mailDao().findByBodyState(CacheBodyState.STAGING),
                    allManifests = db.bodyManifestDao().findAll(),
                    allObjects = db.cacheObjectDao().findAll(),
                    allAttachments = db.attachmentDao().findAll(),
                )
            }

            val objectsById = allObjects.associateBy { it.objectId }
            val manifestsByMailId = allManifests.associateBy { it.mailId }

            val validReadyMailIds = HashSet<String>()
            val validObjectIds = HashSet<String>()
            val mailsToDowngrade = LinkedHashSet<String>()
            val attachmentsToClear = LinkedHashSet<String>()

            // 4. Verify every READY mail's manifest and required objects (MIME, HTML, TEXT, and all CIDs).
            for (mail in readyMails) {
                val pin = cacheManager.pin(MailKey(identity, mail.id))
                try {
                    val manifest = manifestsByMailId[mail.id]
                    val required = manifest?.let { parseRequiredManifestObjects(it) }
                    if (manifest == null || required == null) {
                        mailsToDowngrade += mail.id
                        continue
                    }

                    val allValid = verifyObjectSet(mail.id, required, objectsById)
                    if (!allValid) {
                        mailsToDowngrade += mail.id
                    } else {
                        validReadyMailIds += mail.id
                        required.forEach { (id, _) -> validObjectIds += id.value }

                        // Optional standalone attachments listed in manifest do NOT invalidate body READY if missing.
                        parseOptionalManifestAttachments(manifest).forEach { attObjId ->
                            if (verifySingleObject(mail.id, attObjId, CacheObjectKind.ATTACHMENT, objectsById)) {
                                validObjectIds += attObjId.value
                            }
                        }
                    }
                } finally {
                    pin.close()
                }
            }

            // 5. Any mail left in STAGING state did not complete atomic commit and must be downgraded.
            stagingMails.forEach { mail -> mailsToDowngrade += mail.id }

            // 6. Reconcile standalone attachment object references.
            for (attachment in allAttachments) {
                val rawObjectId = attachment.objectId ?: continue
                val mailExists = withContext(Dispatchers.IO) {
                    db.mailDao().findById(attachment.mailId) != null
                }
                if (!mailExists || attachment.mailId in mailsToDowngrade) {
                    attachmentsToClear += attachment.id
                    continue
                }
                val parsedId = runCatching { ObjectId(rawObjectId) }.getOrNull()
                if (parsedId != null && verifySingleObject(attachment.mailId, parsedId, CacheObjectKind.ATTACHMENT, objectsById)) {
                    validObjectIds += parsedId.value
                } else {
                    attachmentsToClear += attachment.id
                }
            }

            val manifestsToDelete = allManifests
                .map { it.mailId }
                .filter { it !in validReadyMailIds }
            val cacheObjectIdsToDelete = allObjects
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

    private suspend fun deleteTemporaryAndStrayFiles() {
        val files = cacheManager.cacheFiles
        withContext(Dispatchers.IO) {
            if (!files.exists(files.rootDir)) return@withContext
            if (files.isSymlink(files.rootDir) || !files.rootDir.isDirectory) {
                throw AppFailureException(AppFailure.Storage)
            }
            deleteDirectoryContents(files.stagingDir)
            deleteDirectoryContents(files.tempDir)
            deleteDirectoryContents(files.shareDir)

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
                }
            }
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

    private fun deleteDirectoryContents(directory: File) {
        val files = cacheManager.cacheFiles
        if (!files.exists(directory)) return
        // Check symlink BEFORE isDirectory()/listFiles() so a symlinked directory is unlinked
        // itself and never descended into.
        if (files.isSymlink(directory)) {
            if (!directory.delete() && files.exists(directory)) {
                throw AppFailureException(AppFailure.Storage)
            }
            return
        }
        if (!directory.isDirectory) {
            deleteRecursivelyChecked(directory)
            return
        }
        val children = directory.listFiles() ?: throw AppFailureException(AppFailure.Storage)
        for (child in children) {
            deleteRecursivelyChecked(child)
        }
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
        val readyMails: List<MailEntity>,
        val stagingMails: List<MailEntity>,
        val allManifests: List<BodyManifestEntity>,
        val allObjects: List<CacheObjectEntity>,
        val allAttachments: List<AttachmentEntity>,
    )
}
