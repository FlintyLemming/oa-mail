package moe.flinty.oamail.cache

import com.squareup.moshi.JsonWriter
import java.nio.charset.StandardCharsets
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import moe.flinty.oamail.connection.StaleSessionException
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.AttachmentPresence
import moe.flinty.oamail.core.FetchPriority
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.LimitCause
import moe.flinty.oamail.core.MailKey
import okio.Buffer

data class StagedBody(
    val key: MailKey,
    val mime: ObjectId,
    val html: ObjectId?,
    val text: ObjectId?,
    val cid: Map<String, ObjectId>,
    val attachmentObjects: List<ObjectId>,
    val headersJson: String? = null,
    val externalImagesJson: String? = null,
    val attachmentRows: List<AttachmentEntity>? = null,
    val plainSearchText: String? = null,
    val attachmentPresence: AttachmentPresence? = null,
)

class CacheCommitter(
    val identity: IdentityKey,
    private val cacheManager: DefaultCacheManager,
    private val objectStore: EncryptedObjectStore,
    private val clockMillis: () -> Long = System::currentTimeMillis,
) {
    init {
        require(cacheManager.identity == identity) { "CacheCommitter cacheManager identity mismatch" }
        require(objectStore.identity == identity) { "CacheCommitter objectStore identity mismatch" }
    }

    suspend fun commit(ticket: CacheTicket, body: StagedBody) {
        if (body.key.identity != identity || ticket.stamp.identity != identity) {
            throw StaleSessionException()
        }
        require(body.key.id.isNotEmpty()) { "MailKey id must not be empty" }

        val stagedByKind = LinkedHashMap<ObjectId, CacheObjectKind>()
        fun register(id: ObjectId, kind: CacheObjectKind) {
            val existing = stagedByKind[id]
            if (existing != null && existing != kind) {
                throw AppFailureException(AppFailure.CorruptContent)
            }
            stagedByKind[id] = kind
        }

        register(body.mime, CacheObjectKind.MIME)
        body.html?.let { register(it, CacheObjectKind.HTML) }
        body.text?.let { register(it, CacheObjectKind.TEXT) }
        body.cid.values.forEach { register(it, CacheObjectKind.CID) }
        body.attachmentObjects.forEach { register(it, CacheObjectKind.ATTACHMENT) }

        val plainSearchTextBytes = body.plainSearchText?.toByteArray(StandardCharsets.UTF_8)?.size?.toLong() ?: 0L
        if (plainSearchTextBytes > MAX_PLAIN_SEARCH_TEXT_BYTES) {
            throw AppFailureException(AppFailure.Limit, LimitCause.CONTENT_SIZE)
        }
        body.attachmentRows?.forEach { row ->
            require(row.mailId == body.key.id) { "AttachmentEntity mailId must match StagedBody key" }
        }

        val pin = cacheManager.pin(body.key)
        var retiredObjectIds: Set<String> = emptySet()
        var committed = false
        try {
            cacheManager.validateTicket(ticket)

            // Authenticate every required body, CID, and staged attachment object before touching DB.
            val verifiedObjects = withContext(Dispatchers.IO) {
                stagedByKind.map { (id, expectedKind) ->
                    objectStore.verify(id, expectedKind)
                }
            }

            val cidMapJson = encodeStringMap(body.cid.mapValues { it.value.value })
            val attachmentsJson = encodeStringList(body.attachmentObjects.map { it.value })
            val newObjectIdSet = verifiedObjects.map { it.id.value }.toSet()

            val metadataPayloadBytes = cidMapJson.toByteArray(StandardCharsets.UTF_8).size.toLong() +
                attachmentsJson.toByteArray(StandardCharsets.UTF_8).size.toLong() +
                (body.headersJson?.toByteArray(StandardCharsets.UTF_8)?.size?.toLong() ?: 0L) +
                (body.externalImagesJson?.toByteArray(StandardCharsets.UTF_8)?.size?.toLong() ?: 0L) +
                (body.attachmentRows?.sumOf { row ->
                    160L + row.id.length + row.filename.length +
                        (row.mimeType?.length ?: 0) + (row.storagePath?.length ?: 0)
                } ?: 0L) +
                Math.multiplyExact(plainSearchTextBytes, 2L)
            val payloadPages = ((metadataPayloadBytes + 2_047L) / 2_048L)
                .coerceAtMost(Int.MAX_VALUE.toLong())
                .toInt()
            val growthPages = maxOf(
                MIN_COMMIT_GROWTH_PAGES,
                6 + (verifiedObjects.size / 4) + payloadPages,
            )

            cacheManager.validateTicket(ticket)
            cacheManager.writeMetadata(ticket, growthPages = growthPages) { db ->
                val existingMail = db.mailDao().findById(body.key.id)
                    ?: throw AppFailureException(AppFailure.Storage)

                val existingManifest = db.bodyManifestDao().findByMailId(body.key.id)
                val existingObjects = db.cacheObjectDao().findByMailId(body.key.id)
                val existingAttachmentRows = db.attachmentDao().findByMailId(body.key.id)

                val mergedAttachmentRows: List<AttachmentEntity>? = body.attachmentRows?.let { incoming ->
                    val existingStandaloneByRemoteId = existingAttachmentRows
                        .filter { !it.embedded && !it.remoteAttachmentId.isNullOrBlank() && it.objectId != null }
                        .associateBy { it.remoteAttachmentId!! }
                    incoming.map { row ->
                        if (!row.embedded && row.objectId == null && !row.remoteAttachmentId.isNullOrBlank()) {
                            val prior = existingStandaloneByRemoteId[row.remoteAttachmentId]
                            if (prior != null) {
                                row.copy(objectId = prior.objectId, sha256 = prior.sha256)
                            } else {
                                row
                            }
                        } else {
                            row
                        }
                    }
                }

                val activeAttachmentObjectIds = if (mergedAttachmentRows != null) {
                    mergedAttachmentRows
                        .asSequence()
                        .filter { !it.embedded }
                        .mapNotNull { it.objectId }
                        .toSet()
                } else {
                    existingAttachmentRows.mapNotNull { it.objectId }.toSet()
                }

                val toRetire = existingObjects.map { it.objectId }.toSet() -
                    newObjectIdSet -
                    activeAttachmentObjectIds
                retiredObjectIds = toRetire

                toRetire.forEach { oldId ->
                    db.cacheObjectDao().deleteById(oldId)
                }

                val entities = verifiedObjects.map { info ->
                    CacheObjectEntity(
                        objectId = info.id.value,
                        mailId = body.key.id,
                        kind = info.kind,
                        relativeId = "${CacheFiles.OBJECTS_DIR_NAME}/${info.id.value}",
                        plaintextLength = info.plaintextLength,
                        physicalBytes = info.physicalBytes,
                        committed = true,
                        generation = ticket.generation,
                    )
                }
                db.cacheObjectDao().upsertAll(entities)

                if (mergedAttachmentRows != null) {
                    db.attachmentDao().deleteByMailId(body.key.id)
                    if (mergedAttachmentRows.isNotEmpty()) {
                        db.attachmentDao().upsertAll(mergedAttachmentRows)
                    }
                }

                val commitTimeMillis = clockMillis()
                db.bodyManifestDao().upsert(
                    BodyManifestEntity(
                        mailId = body.key.id,
                        mimeObjectId = body.mime.value,
                        htmlObjectId = body.html?.value,
                        textObjectId = body.text?.value,
                        cidMapJson = cidMapJson,
                        attachmentsJson = attachmentsJson,
                        headersJson = body.headersJson ?: existingManifest?.headersJson ?: "{}",
                        externalImagesJson = body.externalImagesJson ?: existingManifest?.externalImagesJson ?: "{}",
                        generation = ticket.generation,
                        committedAtMillis = commitTimeMillis,
                    ),
                )

                val prefetchedAt = if (ticket.priority == FetchPriority.PREFETCH) commitTimeMillis else null
                val updated = if (body.plainSearchText != null || body.attachmentPresence != null) {
                    val updatedSearchText = if (body.plainSearchText != null) {
                        combineHeaderAndBodySearchText(existingMail.searchText, body.plainSearchText)
                    } else {
                        existingMail.searchText
                    }
                    val updatedSearchFolded = if (body.plainSearchText != null) {
                        updatedSearchText.lowercase(Locale.ROOT)
                    } else {
                        existingMail.searchFolded
                    }
                    val updatedPresence = body.attachmentPresence ?: existingMail.attachmentPresence
                    db.mailDao().updateBodyReadyMetadata(
                        id = body.key.id,
                        bodyState = CacheBodyState.READY,
                        attachmentPresence = updatedPresence,
                        searchText = updatedSearchText,
                        searchFolded = updatedSearchFolded,
                        prefetchedAtMillis = prefetchedAt,
                    )
                } else {
                    db.mailDao().updateBodyState(
                        id = body.key.id,
                        bodyState = CacheBodyState.READY,
                        prefetchedAtMillis = prefetchedAt,
                    )
                }
                if (updated != 1) {
                    throw AppFailureException(AppFailure.Storage)
                }
            }
            committed = true

            // Retire old superseded object files ONLY after atomic DB commit succeeded.
            if (retiredObjectIds.isNotEmpty()) {
                withContext(NonCancellable + Dispatchers.IO) {
                    retiredObjectIds.forEach { oldId ->
                        runCatching { objectStore.deleteIfExists(ObjectId(oldId)) }
                    }
                }
                withContext(NonCancellable) {
                    runCatching { cacheManager.reconcile() }
                }
            }
        } catch (error: Throwable) {
            if (!committed) {
                withContext(NonCancellable) {
                    cleanupUncommittedStagedObjects(stagedByKind.keys)
                    runCatching { cacheManager.reconcile() }
                }
            }
            throw error
        } finally {
            pin.close()
        }
    }

    private suspend fun cleanupUncommittedStagedObjects(stagedIds: Set<ObjectId>) {
        val stillReferenced: Set<String> = try {
            val openedDb = cacheManager.openedDatabaseOrNull()
            when {
                openedDb != null -> withContext(Dispatchers.IO) {
                    openedDb.cacheObjectDao().findAll().map { it.objectId }.toSet()
                }
                !withContext(Dispatchers.IO) { cacheManager.cacheFiles.exists(cacheManager.cacheFiles.databaseFile) } -> {
                    emptySet()
                }
                else -> {
                    // DB exists on disk but is currently closed; never force-open on behalf of a failed
                    // or stale ticket. CacheRecovery will reconcile any unreferenced orphans safely.
                    return
                }
            }
        } catch (_: Throwable) {
            return
        }

        withContext(Dispatchers.IO) {
            stagedIds.forEach { id ->
                if (id.value !in stillReferenced) {
                    runCatching { objectStore.deleteIfExists(id) }
                }
            }
        }
    }

    override fun toString(): String = "CacheCommitter(redacted)"

    companion object {
        private const val MIN_COMMIT_GROWTH_PAGES = 6
        private const val MAX_PLAIN_SEARCH_TEXT_BYTES = 4L * MIB
        private const val BODY_TEXT_DELIMITER = "\u001E"

        internal fun combineHeaderAndBodySearchText(existingSearchText: String, plainSearchText: String): String {
            val headerPart = existingSearchText.substringBefore(BODY_TEXT_DELIMITER).trim()
            val bodyPart = plainSearchText.trim()
            return when {
                bodyPart.isEmpty() -> headerPart
                headerPart.isEmpty() -> "$BODY_TEXT_DELIMITER$bodyPart"
                else -> "$headerPart$BODY_TEXT_DELIMITER$bodyPart"
            }
        }

        internal fun encodeStringMap(entries: Map<String, String>): String {
            val buffer = Buffer()
            JsonWriter.of(buffer).use { writer ->
                writer.beginObject()
                entries.toSortedMap().forEach { (key, value) ->
                    writer.name(key)
                    writer.value(value)
                }
                writer.endObject()
            }
            return buffer.readUtf8()
        }

        internal fun encodeStringList(items: List<String>): String {
            val buffer = Buffer()
            JsonWriter.of(buffer).use { writer ->
                writer.beginArray()
                items.forEach { item -> writer.value(item) }
                writer.endArray()
            }
            return buffer.readUtf8()
        }
    }
}
