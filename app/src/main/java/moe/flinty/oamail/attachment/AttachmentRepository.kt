package moe.flinty.oamail.attachment

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import moe.flinty.oamail.cache.AttachmentEntity
import moe.flinty.oamail.cache.CacheFiles
import moe.flinty.oamail.cache.CacheObjectEntity
import moe.flinty.oamail.cache.CacheObjectKind
import moe.flinty.oamail.cache.CachePin
import moe.flinty.oamail.cache.CacheTicket
import moe.flinty.oamail.cache.CacheUsage
import moe.flinty.oamail.cache.IdentityStorageHandle
import moe.flinty.oamail.cache.KIB
import moe.flinty.oamail.cache.ObjectId
import moe.flinty.oamail.cache.VerifiedObjectInfo
import moe.flinty.oamail.connection.StaleSessionException
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.FetchPriority
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.core.SessionStamp
import moe.flinty.oamail.mail.DownloadCoordinator
import moe.flinty.oamail.mail.DownloadKey
import moe.flinty.oamail.mail.RemoteContentSource
import moe.flinty.oamail.reader.AttachmentRef
import okio.Buffer
import okio.Pipe
import okio.Sink
import okio.Timeout
import okio.buffer

/**
 * Thrown when caching a remote attachment would exceed the active cache limit — either detected
 * upfront from declared size (`unknownSizeExceeded == false`) or discovered while streaming an
 * unknown/misreported response (`unknownSizeExceeded == true`). Callers can offer the user to
 * raise the cache limit or directly export via SAF (`AttachmentExporter.save`).
 */
class AttachmentExceedsCacheLimitException(
    val declaredSizeBytes: Long?,
    val cacheLimitBytes: Long,
    val unknownSizeExceeded: Boolean,
) : IOException("Attachment exceeds cache limit")

class CachedAttachment internal constructor(
    val objectId: ObjectId,
    val filename: String,
    val mimeType: String,
    val plaintextBytes: Long,
    val sha256: String? = null,
    private val openObjectStream: () -> InputStream,
    private val pin: CachePin,
) : Closeable {
    private val closed = AtomicBoolean(false)

    val isClosed: Boolean
        get() = closed.get()

    fun openStream(): InputStream {
        check(!closed.get()) { "CachedAttachment is already closed" }
        return openObjectStream()
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            pin.close()
        }
    }

    override fun toString(): String = "CachedAttachment(redacted)"
}

interface AttachmentRepository {
    suspend fun obtain(key: MailKey, ref: AttachmentRef): CachedAttachment
}

internal interface AttachmentStorageBackend {
    suspend fun ticket(stamp: SessionStamp, priority: FetchPriority): CacheTicket
    suspend fun usage(): CacheUsage
    suspend fun pin(key: MailKey): CachePin
    suspend fun findAttachments(stamp: SessionStamp, mailId: String): List<AttachmentEntity>
    suspend fun findMailStoragePath(stamp: SessionStamp, mailId: String): String?
    suspend fun findVerifiedMimeObject(stamp: SessionStamp, mailId: String): ObjectId?
    suspend fun verifyObject(
        stamp: SessionStamp,
        mailId: String,
        id: ObjectId,
        expectedKind: CacheObjectKind,
        requireCommitted: Boolean = true,
    ): VerifiedObjectInfo?
    suspend fun writeObject(ticket: CacheTicket, kind: CacheObjectKind, source: InputStream): ObjectId
    fun openObject(id: ObjectId): InputStream
    suspend fun commitRemoteAttachment(
        ticket: CacheTicket,
        mailId: String,
        remoteRow: AttachmentEntity,
        newObjectInfo: VerifiedObjectInfo?,
        updatedEmbeddedRow: AttachmentEntity?,
    )
    suspend fun deleteObjectIfExists(id: ObjectId)
    suspend fun reconcile()
}

internal class RealAttachmentStorageBackend(
    private val handle: IdentityStorageHandle,
) : AttachmentStorageBackend {
    override suspend fun ticket(stamp: SessionStamp, priority: FetchPriority): CacheTicket =
        handle.cacheManager.ticket(stamp, priority)

    override suspend fun usage(): CacheUsage = handle.cacheManager.usage()

    override suspend fun pin(key: MailKey): CachePin = handle.cacheManager.pin(key)

    override suspend fun findAttachments(stamp: SessionStamp, mailId: String): List<AttachmentEntity> =
        handle.cacheManager.readExistingCache(stamp) { db ->
            withContext(Dispatchers.IO) { db.attachmentDao().findByMailId(mailId) }
        }.orEmpty()

    override suspend fun findMailStoragePath(stamp: SessionStamp, mailId: String): String? =
        handle.cacheManager.readExistingCache(stamp) { db ->
            withContext(Dispatchers.IO) {
                db.mailDao().findById(mailId)?.storagePath?.takeIf { it.isNotBlank() }
            }
        }

    override suspend fun findVerifiedMimeObject(stamp: SessionStamp, mailId: String): ObjectId? {
        val rawId = handle.cacheManager.readExistingCache(stamp) { db ->
            withContext(Dispatchers.IO) {
                db.bodyManifestDao().findByMailId(mailId)?.mimeObjectId
                    ?: db.cacheObjectDao().findByMailId(mailId)
                        .firstOrNull { it.committed && it.kind == CacheObjectKind.MIME }
                        ?.objectId
            }
        } ?: return null
        val objectId = runCatching { ObjectId(rawId) }.getOrNull() ?: return null
        val verified = verifyObject(stamp, mailId, objectId, CacheObjectKind.MIME, requireCommitted = true)
        return verified?.id
    }

    override suspend fun verifyObject(
        stamp: SessionStamp,
        mailId: String,
        id: ObjectId,
        expectedKind: CacheObjectKind,
        requireCommitted: Boolean,
    ): VerifiedObjectInfo? {
        val committedRow = if (requireCommitted) {
            val row = handle.cacheManager.readExistingCache(stamp) { db ->
                withContext(Dispatchers.IO) { db.cacheObjectDao().findById(id.value) }
            } ?: return null
            val expectedRelativeId = "${CacheFiles.OBJECTS_DIR_NAME}/${id.value}"
            if (!row.committed ||
                row.mailId != mailId ||
                row.kind != expectedKind ||
                row.relativeId != expectedRelativeId
            ) {
                return null
            }
            row
        } else {
            null
        }

        val verified = withContext(Dispatchers.IO) {
            try {
                handle.objectStore.verify(id, expectedKind)
            } catch (error: AppFailureException) {
                when (error.failure) {
                    AppFailure.KeyUnavailable, AppFailure.Storage -> throw error
                    else -> null
                }
            }
        } ?: return null

        if (committedRow != null && verified.plaintextLength != committedRow.plaintextLength) {
            return null
        }
        return verified
    }

    override suspend fun writeObject(
        ticket: CacheTicket,
        kind: CacheObjectKind,
        source: InputStream,
    ): ObjectId = handle.objectStore.write(ticket, kind, source)

    override fun openObject(id: ObjectId): InputStream = handle.objectStore.open(id)

    override suspend fun commitRemoteAttachment(
        ticket: CacheTicket,
        mailId: String,
        remoteRow: AttachmentEntity,
        newObjectInfo: VerifiedObjectInfo?,
        updatedEmbeddedRow: AttachmentEntity?,
    ) {
        val growthPages = MIN_ATTACHMENT_COMMIT_PAGES
        var retiredObjectIds: Set<String> = emptySet()
        handle.cacheManager.writeMetadata(ticket, growthPages = growthPages) { db ->
            val mailExists = db.mailDao().findById(mailId) != null
            if (!mailExists) {
                throw AppFailureException(AppFailure.Storage)
            }
            val existingAttachments = db.attachmentDao().findByMailId(mailId)
            val replacedRows = existingAttachments.filter { row ->
                row.id == remoteRow.id ||
                    (!row.embedded &&
                        !remoteRow.remoteAttachmentId.isNullOrBlank() &&
                        row.remoteAttachmentId == remoteRow.remoteAttachmentId)
            }
            val replacedIds = replacedRows.map { it.id }.toSet()
            val candidateOldObjectIds = replacedRows
                .mapNotNull { it.objectId }
                .filter { it != remoteRow.objectId }
                .toSet()

            if (newObjectInfo != null) {
                db.cacheObjectDao().upsertAll(
                    listOf(
                        CacheObjectEntity(
                            objectId = newObjectInfo.id.value,
                            mailId = mailId,
                            kind = CacheObjectKind.ATTACHMENT,
                            relativeId = "${CacheFiles.OBJECTS_DIR_NAME}/${newObjectInfo.id.value}",
                            plaintextLength = newObjectInfo.plaintextLength,
                            physicalBytes = newObjectInfo.physicalBytes,
                            committed = true,
                            generation = ticket.generation,
                        ),
                    ),
                )
            } else {
                val sharedObjId = remoteRow.objectId ?: throw AppFailureException(AppFailure.CorruptContent)
                val existingObj = db.cacheObjectDao().findById(sharedObjId)
                if (existingObj == null ||
                    !existingObj.committed ||
                    existingObj.mailId != mailId ||
                    existingObj.kind != CacheObjectKind.ATTACHMENT
                ) {
                    throw AppFailureException(AppFailure.CorruptContent)
                }
            }
            val rowsToUpsert = buildList {
                if (updatedEmbeddedRow != null) add(updatedEmbeddedRow)
                add(remoteRow)
            }
            db.attachmentDao().upsertAll(rowsToUpsert)

            if (candidateOldObjectIds.isNotEmpty()) {
                val stillReferencedByOtherAttachments = existingAttachments
                    .asSequence()
                    .filter { it.id !in replacedIds }
                    .mapNotNull { it.objectId }
                    .toSet()
                val nonAttachmentObjectIds = db.cacheObjectDao().findByMailId(mailId)
                    .asSequence()
                    .filter { it.kind != CacheObjectKind.ATTACHMENT }
                    .map { it.objectId }
                    .toSet()
                val toRetire = candidateOldObjectIds -
                    stillReferencedByOtherAttachments -
                    nonAttachmentObjectIds -
                    setOfNotNull(remoteRow.objectId)
                toRetire.forEach { oldId ->
                    db.cacheObjectDao().deleteById(oldId)
                }
                retiredObjectIds = toRetire
            }
        }

        if (retiredObjectIds.isNotEmpty()) {
            withContext(NonCancellable + Dispatchers.IO) {
                retiredObjectIds.forEach { oldId ->
                    runCatching { handle.objectStore.deleteIfExists(ObjectId(oldId)) }
                }
            }
            withContext(NonCancellable) {
                runCatching { handle.cacheManager.reconcile() }
            }
        }
    }

    override suspend fun deleteObjectIfExists(id: ObjectId) {
        withContext(Dispatchers.IO) {
            handle.objectStore.deleteIfExists(id)
        }
    }

    override suspend fun reconcile() {
        handle.cacheManager.reconcile()
    }

    private companion object {
        const val MIN_ATTACHMENT_COMMIT_PAGES = 6
    }
}

internal fun interface AttachmentBackendProvider {
    suspend fun get(identity: IdentityKey): AttachmentStorageBackend
}

class DefaultAttachmentRepository internal constructor(
    private val remoteContentSource: RemoteContentSource,
    private val downloadCoordinator: DownloadCoordinator,
    private val currentStamp: () -> SessionStamp,
    private val backendProvider: AttachmentBackendProvider,
) : AttachmentRepository {

    constructor(
        remoteContentSource: RemoteContentSource,
        downloadCoordinator: DownloadCoordinator,
        currentStamp: () -> SessionStamp,
        storageHandleFor: suspend (IdentityKey) -> IdentityStorageHandle,
    ) : this(
        remoteContentSource = remoteContentSource,
        downloadCoordinator = downloadCoordinator,
        currentStamp = currentStamp,
        backendProvider = AttachmentBackendProvider { identity ->
            RealAttachmentStorageBackend(storageHandleFor(identity))
        },
    )

    private data class ObtainedObject(
        val objectId: ObjectId,
        val plaintextBytes: Long,
        val sha256: String?,
    )

    override suspend fun obtain(key: MailKey, ref: AttachmentRef): CachedAttachment {
        require(key.id.isNotBlank()) { "MailKey id must not be blank" }
        return when (ref) {
            is AttachmentRef.Alternatives -> {
                throw IllegalArgumentException(
                    "AttachmentRef.Alternatives must be resolved to a concrete Remote or Embedded entry before obtain()",
                )
            }
            is AttachmentRef.Embedded -> obtainEmbedded(key, ref)
            is AttachmentRef.Remote -> obtainRemote(key, ref)
        }
    }

    private suspend fun obtainEmbedded(
        key: MailKey,
        ref: AttachmentRef.Embedded,
    ): CachedAttachment {
        val stamp = requireMatchingStamp(key.identity)
        val backend = backendProvider.get(key.identity)
        val pin = backend.pin(key)
        return try {
            val verified = backend.verifyObject(
                stamp = stamp,
                mailId = key.id,
                id = ref.objectId,
                expectedKind = CacheObjectKind.ATTACHMENT,
                requireCommitted = true,
            ) ?: throw AppFailureException(AppFailure.CorruptContent)
            CachedAttachment(
                objectId = verified.id,
                filename = safeDisplayFilename(ref.filename),
                mimeType = normalizedAttachmentMimeType(ref.mimeType),
                plaintextBytes = verified.plaintextLength,
                sha256 = null,
                openObjectStream = { backend.openObject(verified.id) },
                pin = pin,
            )
        } catch (error: Throwable) {
            pin.close()
            throw error
        }
    }

    private suspend fun obtainRemote(
        key: MailKey,
        ref: AttachmentRef.Remote,
    ): CachedAttachment {
        val remote = ref.reference
        require(remote.id.isNotBlank()) { "RemoteAttachment id must not be blank" }
        require(remote.storagePath.isNotBlank()) { "RemoteAttachment storagePath must not be blank" }

        val stamp = requireMatchingStamp(key.identity)
        val backend = backendProvider.get(key.identity)
        val pin = backend.pin(key)
        return try {
            // Fast path: reuse already cached & verified remote attachment with 0 network calls.
            findVerifiedCachedRemote(backend, stamp, key.id, remote.id)?.let { existing ->
                return CachedAttachment(
                    objectId = existing.objectId,
                    filename = safeDisplayFilename(remote.filename),
                    mimeType = normalizedAttachmentMimeType(remote.mimeType),
                    plaintextBytes = existing.plaintextBytes,
                    sha256 = existing.sha256,
                    openObjectStream = { backend.openObject(existing.objectId) },
                    pin = pin,
                )
            }

            // Upfront size check: reject known-oversize attachments before touching the network.
            val initialLimit = backend.usage().limit
            val declaredSize = remote.sizeBytes
            if (declaredSize != null && declaredSize > initialLimit) {
                throw AttachmentExceedsCacheLimitException(
                    declaredSizeBytes = declaredSize,
                    cacheLimitBytes = initialLimit,
                    unknownSizeExceeded = false,
                )
            }

            val resourceKey = DownloadCoordinator.attachmentResourceKey(key.id, remote.id)
            val obtained = downloadCoordinator.run(
                key = DownloadKey(stamp, resourceKey),
                priority = FetchPriority.FOREGROUND,
            ) {
                val activeStamp = requireMatchingStamp(key.identity)
                findVerifiedCachedRemote(backend, activeStamp, key.id, remote.id)?.let { return@run it }
                downloadAndCommitRemote(backend, activeStamp, key, ref)
            }

            CachedAttachment(
                objectId = obtained.objectId,
                filename = safeDisplayFilename(remote.filename),
                mimeType = normalizedAttachmentMimeType(remote.mimeType),
                plaintextBytes = obtained.plaintextBytes,
                sha256 = obtained.sha256,
                openObjectStream = { backend.openObject(obtained.objectId) },
                pin = pin,
            )
        } catch (error: Throwable) {
            pin.close()
            throw error
        }
    }

    private suspend fun findVerifiedCachedRemote(
        backend: AttachmentStorageBackend,
        stamp: SessionStamp,
        mailId: String,
        remoteAttachmentId: String,
    ): ObtainedObject? {
        val rows = backend.findAttachments(stamp, mailId)
        val existingRow = rows.firstOrNull { !it.embedded && it.remoteAttachmentId == remoteAttachmentId }
            ?: return null
        val rawObjId = existingRow.objectId ?: return null
        val objId = runCatching { ObjectId(rawObjId) }.getOrNull() ?: return null
        val verified = backend.verifyObject(
            stamp = stamp,
            mailId = mailId,
            id = objId,
            expectedKind = CacheObjectKind.ATTACHMENT,
            requireCommitted = true,
        ) ?: return null
        return ObtainedObject(
            objectId = verified.id,
            plaintextBytes = verified.plaintextLength,
            sha256 = existingRow.sha256,
        )
    }

    private suspend fun downloadAndCommitRemote(
        backend: AttachmentStorageBackend,
        stamp: SessionStamp,
        key: MailKey,
        ref: AttachmentRef.Remote,
    ): ObtainedObject {
        val remote = ref.reference
        val cacheLimit = backend.usage().limit
        val declaredSize = remote.sizeBytes
        if (declaredSize != null && declaredSize > cacheLimit) {
            throw AttachmentExceedsCacheLimitException(
                declaredSizeBytes = declaredSize,
                cacheLimitBytes = cacheLimit,
                unknownSizeExceeded = false,
            )
        }

        val ticket = backend.ticket(stamp, FetchPriority.FOREGROUND)
        val (stagedObjectId, remoteSha256) = try {
            streamRemoteToEncryptedStore(
                backend = backend,
                stamp = stamp,
                ticket = ticket,
                storagePath = remote.storagePath,
                maxPlaintextBytes = cacheLimit,
            )
        } catch (error: AppFailureException) {
            if (error.failure == AppFailure.Limit) {
                throw AttachmentExceedsCacheLimitException(
                    declaredSizeBytes = declaredSize,
                    cacheLimitBytes = cacheLimit,
                    unknownSizeExceeded = true,
                )
            }
            throw error
        }

        var committed = false
        var deduplicatedObjectId: ObjectId? = null
        try {
            val verifiedStaged = backend.verifyObject(
                stamp = stamp,
                mailId = key.id,
                id = stagedObjectId,
                expectedKind = CacheObjectKind.ATTACHMENT,
                requireCommitted = false,
            ) ?: throw AppFailureException(AppFailure.CorruptContent)

            // Post-download SHA-256 merge check against same-mail Embedded attachments only!
            // Remote attachments are NEVER prefetched solely to deduplicate.
            val existingRows = backend.findAttachments(stamp, key.id)
            val matchingEmbedded = findMatchingEmbeddedBySha256(
                backend = backend,
                stamp = stamp,
                mailId = key.id,
                existingRows = existingRows,
                expectedLength = verifiedStaged.plaintextLength,
                expectedSha256 = remoteSha256,
            )

            val existingRemoteRowId = existingRows
                .firstOrNull { !it.embedded && it.remoteAttachmentId == remote.id }
                ?.id
                ?: "rem:${key.id}:${remote.id}"

            val finalObjectId = matchingEmbedded?.first ?: verifiedStaged.id
            val updatedEmbeddedRow = matchingEmbedded?.second?.let { embRow ->
                if (embRow.sha256 == remoteSha256) null else embRow.copy(sha256 = remoteSha256)
            }
            val remoteRow = AttachmentEntity(
                id = existingRemoteRowId,
                mailId = key.id,
                remoteAttachmentId = remote.id,
                partId = null,
                filename = remote.filename,
                mimeType = remote.mimeType,
                sizeBytes = verifiedStaged.plaintextLength,
                storagePath = remote.storagePath,
                objectId = finalObjectId.value,
                embedded = false,
                sha256 = remoteSha256,
            )

            backend.commitRemoteAttachment(
                ticket = ticket,
                mailId = key.id,
                remoteRow = remoteRow,
                newObjectInfo = if (matchingEmbedded == null) verifiedStaged else null,
                updatedEmbeddedRow = updatedEmbeddedRow,
            )
            committed = true
            if (matchingEmbedded != null) {
                deduplicatedObjectId = stagedObjectId
            }

            return ObtainedObject(
                objectId = finalObjectId,
                plaintextBytes = verifiedStaged.plaintextLength,
                sha256 = remoteSha256,
            )
        } catch (error: Throwable) {
            if (!committed) {
                withContext(NonCancellable) {
                    runCatching { backend.deleteObjectIfExists(stagedObjectId) }
                    runCatching { backend.reconcile() }
                }
            }
            throw error
        } finally {
            if (deduplicatedObjectId != null) {
                withContext(NonCancellable) {
                    runCatching { backend.deleteObjectIfExists(deduplicatedObjectId) }
                    runCatching { backend.reconcile() }
                }
            }
        }
    }

    private suspend fun findMatchingEmbeddedBySha256(
        backend: AttachmentStorageBackend,
        stamp: SessionStamp,
        mailId: String,
        existingRows: List<AttachmentEntity>,
        expectedLength: Long,
        expectedSha256: String,
    ): Pair<ObjectId, AttachmentEntity>? {
        for (row in existingRows) {
            if (!row.embedded) continue
            val rawObjId = row.objectId ?: continue
            val embObjId = runCatching { ObjectId(rawObjId) }.getOrNull() ?: continue
            val verifiedEmb = backend.verifyObject(
                stamp = stamp,
                mailId = mailId,
                id = embObjId,
                expectedKind = CacheObjectKind.ATTACHMENT,
                requireCommitted = true,
            ) ?: continue
            if (verifiedEmb.plaintextLength != expectedLength) continue
            val embSha = row.sha256 ?: computeObjectSha256(backend, embObjId)
            if (embSha == expectedSha256) {
                return embObjId to row
            }
        }
        return null
    }

    private suspend fun computeObjectSha256(
        backend: AttachmentStorageBackend,
        objectId: ObjectId,
    ): String = withContext(Dispatchers.IO) {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(STREAM_BUFFER_BYTES)
        backend.openObject(objectId).use { input ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = input.read(buffer)
                if (read == -1) break
                if (read > 0) {
                    digest.update(buffer, 0, read)
                }
            }
        }
        digest.digest().toLowerHex()
    }

    private suspend fun streamRemoteToEncryptedStore(
        backend: AttachmentStorageBackend,
        stamp: SessionStamp,
        ticket: CacheTicket,
        storagePath: String,
        maxPlaintextBytes: Long,
    ): Pair<ObjectId, String> {
        currentCoroutineContext().ensureActive()
        val pipe = Pipe(PIPE_BUFFER_BYTES)
        val primaryFailure = AtomicReference<Throwable?>(null)
        val writtenObjectId = AtomicReference<ObjectId?>(null)
        val digest = MessageDigest.getInstance("SHA-256")
        var storedObjectId: ObjectId? = null

        try {
            coroutineScope {
                val pipeCancellation = launch(start = CoroutineStart.UNDISPATCHED) {
                    suspendCancellableCoroutine<Nothing> { signal ->
                        signal.invokeOnCancellation { pipe.cancel() }
                    }
                }
                try {
                    val writerJob = async(Dispatchers.IO) {
                        try {
                            val digestInput = DigestInputStream(pipe.source.buffer().inputStream(), digest)
                            backend.writeObject(ticket, CacheObjectKind.ATTACHMENT, digestInput).also {
                                writtenObjectId.set(it)
                            }
                        } catch (error: Throwable) {
                            if (error !is CancellationException) {
                                primaryFailure.compareAndSet(null, error)
                            }
                            pipe.cancel()
                            throw error
                        }
                    }
                    val readerJob = async(Dispatchers.IO) {
                        try {
                            remoteContentSource.storage(
                                stamp = stamp,
                                storagePath = storagePath,
                                sink = NonClosingPipeSink(pipe.sink),
                                maxBytes = maxPlaintextBytes,
                            )
                            pipe.sink.close()
                        } catch (error: Throwable) {
                            if (error !is CancellationException) {
                                primaryFailure.compareAndSet(null, error)
                            }
                            pipe.cancel()
                            throw error
                        }
                    }
                    readerJob.await()
                    storedObjectId = writerJob.await()
                } finally {
                    pipeCancellation.cancel()
                }
            }
        } catch (error: Throwable) {
            pipe.cancel()
            val cleanupId = storedObjectId ?: writtenObjectId.get()
            if (cleanupId != null) {
                withContext(NonCancellable) {
                    runCatching { backend.deleteObjectIfExists(cleanupId) }
                    runCatching { backend.reconcile() }
                }
            }
            currentCoroutineContext().ensureActive()
            throw primaryFailure.get() ?: error
        }

        val objectId = storedObjectId ?: throw AppFailureException(AppFailure.Storage)
        return objectId to digest.digest().toLowerHex()
    }

    private fun requireMatchingStamp(expectedIdentity: IdentityKey): SessionStamp {
        val stamp = currentStamp()
        if (stamp.identity != expectedIdentity) {
            throw StaleSessionException()
        }
        return stamp
    }

    override fun toString(): String = "DefaultAttachmentRepository(redacted)"

    private class NonClosingPipeSink(
        private val delegate: Sink,
    ) : Sink {
        override fun write(source: Buffer, byteCount: Long) {
            delegate.write(source, byteCount)
        }

        override fun flush() {
            delegate.flush()
        }

        override fun timeout(): Timeout = delegate.timeout()

        override fun close() {
            // Intentionally no-op: readerJob explicitly closes pipe.sink ONLY on clean EOF.
        }
    }

    companion object {
        private const val PIPE_BUFFER_BYTES: Long = 128L * KIB
        private const val STREAM_BUFFER_BYTES: Int = 64 * 1024

        private fun ByteArray.toLowerHex(): String {
            val hexChars = charArrayOf(
                '0', '1', '2', '3', '4', '5', '6', '7',
                '8', '9', 'a', 'b', 'c', 'd', 'e', 'f',
            )
            val out = CharArray(size * 2)
            for (i in indices) {
                val b = this[i].toInt() and 0xFF
                out[i * 2] = hexChars[b ushr 4]
                out[i * 2 + 1] = hexChars[b and 0x0F]
            }
            return String(out)
        }
    }
}
