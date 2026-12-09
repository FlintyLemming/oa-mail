package moe.flinty.oamail.reader

import com.squareup.moshi.JsonReader
import com.squareup.moshi.JsonWriter
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import moe.flinty.oamail.cache.AttachmentEntity
import moe.flinty.oamail.cache.BodyManifestEntity
import moe.flinty.oamail.cache.CacheBodyState
import moe.flinty.oamail.cache.CacheCommitter
import moe.flinty.oamail.cache.CacheObjectKind
import moe.flinty.oamail.cache.CachePin
import moe.flinty.oamail.cache.CacheTicket
import moe.flinty.oamail.cache.IdentityStorageHandle
import moe.flinty.oamail.cache.ObjectId
import moe.flinty.oamail.cache.StagedBody
import moe.flinty.oamail.cache.StaleCacheGenerationException
import moe.flinty.oamail.connection.StaleSessionException
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.AttachmentPresence
import moe.flinty.oamail.core.FetchPriority
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.LimitCause
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.core.SessionStamp
import moe.flinty.oamail.mail.MailRepository
import moe.flinty.oamail.mail.RemoteAttachment
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okio.Buffer

class BodyHandle internal constructor(
    val key: MailKey,
    val headers: MailHeaders,
    val manifestId: String,
    val attachments: List<AttachmentRef>,
    val hasHtml: Boolean,
    val hasText: Boolean,
    val externalImages: Map<String, HttpUrl>,
    val cacheGeneration: Long,
    private val openHtmlStream: (() -> InputStream)?,
    private val openTextStream: (() -> InputStream)?,
    private val cidProviders: Map<String, CidResourceProvider>,
    private val pin: CachePin,
) : Closeable {
    private val closed = AtomicBoolean(false)
    private val openedSessions = Collections.newSetFromMap(ConcurrentHashMap<BodySession, Boolean>())

    val isClosed: Boolean get() = closed.get()

    fun openBodySession(
        externalImageHandler: ExternalImageRequestHandler? = null,
    ): BodySession {
        check(!closed.get()) { "BodyHandle is closed" }
        val docOpener = openHtmlStream ?: throw IllegalStateException("BodyHandle does not have HTML content")
        val sessionId = BodyResourceRouter.generateSessionId()
        val router = BodyResourceRouter(
            sessionId = sessionId,
            openDocument = docOpener,
            cidResources = cidProviders,
            externalImages = externalImages,
            externalImageHandler = externalImageHandler,
        )
        val session = BodySession(id = sessionId, key = key, resources = router)
        openedSessions.add(session)
        if (closed.get()) {
            openedSessions.remove(session)
            session.close()
            throw IllegalStateException("BodyHandle is closed")
        }
        return session
    }

    fun readPlainText(): String? {
        check(!closed.get()) { "BodyHandle is closed" }
        val opener = openTextStream ?: return null
        return opener().use { stream ->
            readBoundedUtf8(stream, MimeBudgets.DEFAULT_MAX_BODY_TEXT_BYTES.toInt())
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val sessions = openedSessions.toList()
        openedSessions.clear()
        sessions.forEach { session -> runCatching { session.close() } }
        pin.close()
    }

    override fun toString(): String = "BodyHandle(mailId=${key.id}, manifestId=$manifestId)"
}

interface BodyRepository {
    suspend fun ensureBody(key: MailKey, priority: FetchPriority): BodyHandle
}

internal data class ReadyBodySnapshot(
    val bodyState: CacheBodyState,
    val manifest: BodyManifestEntity?,
)

internal interface BodyStorageBackend {
    suspend fun pin(key: MailKey): CachePin
    suspend fun currentCacheGeneration(stamp: SessionStamp): Long? = null
    suspend fun readReadySnapshot(stamp: SessionStamp, mailId: String): ReadyBodySnapshot?
    suspend fun isObjectCommitted(stamp: SessionStamp, objectId: ObjectId): Boolean
    suspend fun verifyObject(objectId: ObjectId, expectedKind: CacheObjectKind): Boolean
    suspend fun quarantineCorruptBody(stamp: SessionStamp, mailId: String) = Unit
    suspend fun writeObject(ticket: CacheTicket, kind: CacheObjectKind, source: InputStream): ObjectId
    fun openObject(objectId: ObjectId): InputStream
    suspend fun deleteObjectIfUncommitted(stamp: SessionStamp, objectId: ObjectId)
    suspend fun commit(ticket: CacheTicket, stagedBody: StagedBody)
    suspend fun reconcile()
}

class DefaultBodyRepository internal constructor(
    private val mailRepository: MailRepository,
    private val currentStamp: () -> SessionStamp,
    private val backendFor: suspend (IdentityKey) -> BodyStorageBackend,
    private val htmlSanitizer: HtmlSanitizer = HtmlSanitizer(),
    private val budgetsFactory: () -> MimeBudgets = { MimeBudgets() },
    private val mimeParserFactory: (BodyStorageBackend, SessionStamp) -> MimeParser = { backend, stamp ->
        MimeParser(
            budgetsFactory = budgetsFactory,
            writeObject = { ticket, kind, stream -> backend.writeObject(ticket, kind, stream) },
            deleteObject = { id -> backend.deleteObjectIfUncommitted(stamp, id) },
        )
    },
) : BodyRepository {
    constructor(
        mailRepository: MailRepository,
        currentStamp: () -> SessionStamp,
        storageHandleFor: suspend (IdentityKey) -> IdentityStorageHandle,
        htmlSanitizer: HtmlSanitizer = HtmlSanitizer(),
        budgetsFactory: () -> MimeBudgets = { MimeBudgets() },
    ) : this(
        mailRepository = mailRepository,
        currentStamp = currentStamp,
        backendFor = { identity -> RealBodyStorageBackend(storageHandleFor(identity)) },
        htmlSanitizer = htmlSanitizer,
        budgetsFactory = budgetsFactory,
    )

    private class KeyLockEntry(
        val mutex: Mutex = Mutex(),
        var waiters: Int = 0,
    )

    private val keyLocksGuard = Any()
    private val keyLocks = HashMap<MailKey, KeyLockEntry>()
    private val stagingGuard = Any()
    private val inFlightFetchWaiters = HashMap<MailKey, Int>()
    private val stagedObjectRefCounts = HashMap<ObjectId, Int>()

    override suspend fun ensureBody(key: MailKey, priority: FetchPriority): BodyHandle {
        require(key.id.isNotBlank()) { "MailKey id must not be blank" }
        val initialStamp = requireMatchingStamp(key.identity)
        val backend = backendFor(key.identity)
        val pin = backend.pin(key)
        var handleCreated = false
        val quarantinedManifestIds = HashSet<String>()
        try {
            // Fast path outside withKeyLock: already-READY verified bodies never contend with other work.
            when (
                val fastAttempt = tryLoadVerifiedReadyHandle(
                    backend = backend,
                    stamp = initialStamp,
                    key = key,
                    pin = pin,
                    quarantineOnCorrupt = false,
                    quarantinedManifestIds = quarantinedManifestIds,
                )
            ) {
                is ReadyHandleAttempt.Ready -> {
                    handleCreated = true
                    return fastAttempt.handle
                }
                ReadyHandleAttempt.Corrupt -> {
                    // Serialize read-time quarantine under withKeyLock so a stale corruption check
                    // never wipes a newer valid READY body committed concurrently; release lock
                    // before fetchMime so DownloadCoordinator coalescing stays unlocked.
                    val rechecked = withKeyLock(key) {
                        val lockedStamp = requireMatchingStamp(key.identity)
                        tryLoadVerifiedReadyHandle(
                            backend = backend,
                            stamp = lockedStamp,
                            key = key,
                            pin = pin,
                            quarantineOnCorrupt = true,
                            quarantinedManifestIds = quarantinedManifestIds,
                        )
                    }
                    if (rechecked is ReadyHandleAttempt.Ready) {
                        handleCreated = true
                        return rechecked.handle
                    }
                }
                ReadyHandleAttempt.Missing -> Unit
            }

            // Call mailRepository.fetchMime OUTSIDE withKeyLock(key) so a concurrent FOREGROUND caller
            // immediately enters DownloadCoordinator for coalescing, foreground promotion, preemption
            // protection, and foreground limit retry instead of blocking behind a queued PREFETCH.
            var fetchWaiterRegistered = false
            val fetched = try {
                incrementFetchWaiter(key)
                fetchWaiterRegistered = true
                val result = mailRepository.fetchMime(key, priority)
                retainStagedObject(result.objectId)
                result
            } finally {
                if (fetchWaiterRegistered) {
                    decrementFetchWaiter(key)
                }
            }

            var committedOrReused = false
            try {
                val handle = withKeyLock(key) {
                    val activeStamp = requireMatchingStamp(key.identity)
                    val lockedAttempt = tryLoadVerifiedReadyHandle(
                        backend = backend,
                        stamp = activeStamp,
                        key = key,
                        pin = pin,
                        quarantineOnCorrupt = true,
                        quarantinedManifestIds = quarantinedManifestIds,
                    )
                    if (lockedAttempt is ReadyHandleAttempt.Ready) {
                        committedOrReused = true
                        return@withKeyLock lockedAttempt.handle
                    }
                    parseSanitizeCommitAndBuildHandle(
                        backend = backend,
                        key = key,
                        pin = pin,
                        fetched = fetched,
                        onCommitted = { committedOrReused = true },
                    )
                }
                handleCreated = true
                return handle
            } catch (error: Throwable) {
                throw mapBodyError(error)
            } finally {
                val shouldDeleteUncommitted = releaseStagedObjectAndCheckCleanup(key, fetched.objectId)
                if (!committedOrReused && shouldDeleteUncommitted) {
                    withContext(NonCancellable) {
                        runCatching { backend.deleteObjectIfUncommitted(fetched.ticket.stamp, fetched.objectId) }
                        runCatching { backend.reconcile() }
                    }
                }
            }
        } finally {
            if (!handleCreated) {
                pin.close()
            }
        }
    }

    private suspend fun parseSanitizeCommitAndBuildHandle(
        backend: BodyStorageBackend,
        key: MailKey,
        pin: CachePin,
        fetched: moe.flinty.oamail.mail.FetchedMime,
        onCommitted: () -> Unit,
    ): BodyHandle {
        val stagingToCleanupOnFailure = LinkedHashSet<ObjectId>()
        var committed = false
        val discardAfterCommit = LinkedHashSet<ObjectId>()
        try {
            val parser = mimeParserFactory(backend, fetched.ticket.stamp)
            val parsed = withContext(Dispatchers.IO) {
                backend.openObject(fetched.objectId)
            }.use { mimeStream ->
                parser.parse(mimeStream, fetched.ticket, fetched.attachments)
            }
            stagingToCleanupOnFailure.addAll(parsed.stagedObjectIds)

            val sanitizedHtmlId: ObjectId?
            val committedCidMap: Map<String, ObjectId>
            val committedCidMimeTypes: Map<String, String>
            val externalImages: Map<String, HttpUrl>

            val rawHtmlId = parsed.html
            if (rawHtmlId != null) {
                val rawHtml = withContext(Dispatchers.IO) {
                    backend.openObject(rawHtmlId).use { stream ->
                        readBoundedUtf8(stream, HtmlSanitizer.MAX_HTML_BYTES)
                    }
                }
                // Mandatory sanitization gate: READY can NEVER be committed without passing HtmlSanitizer.
                val sanitized = htmlSanitizer.sanitize(rawHtml, parsed.cid.keys)
                val sanitizedBytes = sanitized.document.toByteArray(StandardCharsets.UTF_8)
                if (sanitizedBytes.size > HtmlSanitizer.MAX_HTML_BYTES) {
                    throw HtmlComplexityLimitException()
                }
                sanitizedHtmlId = backend.writeObject(
                    fetched.ticket,
                    CacheObjectKind.HTML,
                    ByteArrayInputStream(sanitizedBytes),
                )
                stagingToCleanupOnFailure += sanitizedHtmlId

                // Unsanitized raw HTML staging object must never be committed or kept on disk.
                discardAfterCommit += rawHtmlId

                val cidMap = LinkedHashMap<String, ObjectId>(sanitized.cidResources.size)
                val cidMimes = LinkedHashMap<String, String>(sanitized.cidResources.size)
                val referencedCidObjectIds = HashSet<ObjectId>()
                for ((opaquePath, canonicalCid) in sanitized.cidResources) {
                    val cidObjId = parsed.cid[canonicalCid] ?: continue
                    cidMap[opaquePath] = cidObjId
                    cidMimes[opaquePath] = parsed.cidMimeTypes[canonicalCid] ?: DEFAULT_BINARY_MIME
                    referencedCidObjectIds += cidObjId
                }
                for (cidObjId in parsed.cid.values) {
                    if (cidObjId !in referencedCidObjectIds) {
                        discardAfterCommit += cidObjId
                    }
                }
                committedCidMap = cidMap
                committedCidMimeTypes = cidMimes
                externalImages = sanitized.externalImages
            } else {
                sanitizedHtmlId = null
                committedCidMap = emptyMap()
                committedCidMimeTypes = emptyMap()
                externalImages = emptyMap()
                discardAfterCommit.addAll(parsed.cid.values)
            }

            val embeddedObjectIds = collectEmbeddedObjectIds(parsed.attachments)
            val attachmentRows = buildAttachmentEntities(key.id, parsed.attachments)
            val headersJson = ManifestMetadataCodec.encode(
                ManifestMetadata(
                    headers = parsed.headers,
                    cidMimeTypes = committedCidMimeTypes,
                    attachments = parsed.attachments,
                ),
            )
            val externalImagesJson = CacheCommitter.encodeStringMap(
                externalImages.mapValues { it.value.toString() },
            )
            val attachmentPresence = if (parsed.attachments.isNotEmpty()) {
                AttachmentPresence.YES
            } else {
                AttachmentPresence.NO
            }

            val stagedBody = StagedBody(
                key = key,
                mime = fetched.objectId,
                html = sanitizedHtmlId,
                text = parsed.text,
                cid = committedCidMap,
                attachmentObjects = embeddedObjectIds,
                headersJson = headersJson,
                externalImagesJson = externalImagesJson,
                attachmentRows = attachmentRows,
                plainSearchText = parsed.plainSearchText,
                attachmentPresence = attachmentPresence,
            )

            backend.commit(fetched.ticket, stagedBody)
            committed = true
            onCommitted()

            if (discardAfterCommit.isNotEmpty()) {
                withContext(NonCancellable) {
                    discardAfterCommit.forEach { unusedId ->
                        runCatching { backend.deleteObjectIfUncommitted(fetched.ticket.stamp, unusedId) }
                    }
                    runCatching { backend.reconcile() }
                }
            }

            val activeStamp = requireMatchingStamp(key.identity)
            val committedSnapshot = backend.readReadySnapshot(activeStamp, key.id)
            val committedManifest = committedSnapshot
                ?.takeIf { it.bodyState == CacheBodyState.READY }
                ?.manifest
                ?: throw StaleCacheGenerationException()
            if (committedManifest.mimeObjectId != fetched.objectId.value ||
                committedManifest.htmlObjectId != sanitizedHtmlId?.value ||
                committedManifest.textObjectId != parsed.text?.value
            ) {
                throw StaleCacheGenerationException()
            }

            val manifestId = buildManifestId(
                mailId = key.id,
                mimeObjectId = committedManifest.mimeObjectId,
                generation = committedManifest.generation,
                committedAtMillis = committedManifest.committedAtMillis,
            )

            val cidProviders = committedCidMap.mapValues { (opaquePath, objId) ->
                CidResourceProvider(
                    mimeType = committedCidMimeTypes[opaquePath] ?: DEFAULT_BINARY_MIME,
                    openStream = { backend.openObject(objId) },
                )
            }

            return BodyHandle(
                key = key,
                headers = parsed.headers,
                manifestId = manifestId,
                attachments = parsed.attachments,
                hasHtml = sanitizedHtmlId != null,
                hasText = parsed.text != null,
                externalImages = externalImages,
                cacheGeneration = committedManifest.generation,
                openHtmlStream = sanitizedHtmlId?.let { id -> { backend.openObject(id) } },
                openTextStream = parsed.text?.let { id -> { backend.openObject(id) } },
                cidProviders = cidProviders,
                pin = pin,
            )
        } catch (error: Throwable) {
            if (!committed) {
                withContext(NonCancellable) {
                    stagingToCleanupOnFailure.forEach { objId ->
                        runCatching { backend.deleteObjectIfUncommitted(fetched.ticket.stamp, objId) }
                    }
                    runCatching { backend.reconcile() }
                }
            }
            throw error
        }
    }

    private fun incrementFetchWaiter(key: MailKey) {
        synchronized(stagingGuard) {
            inFlightFetchWaiters[key] = (inFlightFetchWaiters[key] ?: 0) + 1
        }
    }

    private fun decrementFetchWaiter(key: MailKey) {
        synchronized(stagingGuard) {
            val next = (inFlightFetchWaiters[key] ?: 1) - 1
            if (next <= 0) {
                inFlightFetchWaiters.remove(key)
            } else {
                inFlightFetchWaiters[key] = next
            }
        }
    }

    private fun retainStagedObject(objectId: ObjectId) {
        synchronized(stagingGuard) {
            stagedObjectRefCounts[objectId] = (stagedObjectRefCounts[objectId] ?: 0) + 1
        }
    }

    private fun releaseStagedObjectAndCheckCleanup(key: MailKey, objectId: ObjectId): Boolean {
        synchronized(stagingGuard) {
            val next = (stagedObjectRefCounts[objectId] ?: 1) - 1
            if (next <= 0) {
                stagedObjectRefCounts.remove(objectId)
            } else {
                stagedObjectRefCounts[objectId] = next
            }
            val remainingRefs = stagedObjectRefCounts[objectId] ?: 0
            val remainingFetchWaiters = inFlightFetchWaiters[key] ?: 0
            return remainingRefs == 0 && remainingFetchWaiters == 0
        }
    }

    private sealed interface ReadyHandleAttempt {
        data class Ready(val handle: BodyHandle) : ReadyHandleAttempt
        data object Missing : ReadyHandleAttempt
        data object Corrupt : ReadyHandleAttempt
    }

    private suspend fun tryLoadVerifiedReadyHandle(
        backend: BodyStorageBackend,
        stamp: SessionStamp,
        key: MailKey,
        pin: CachePin,
        quarantineOnCorrupt: Boolean,
        quarantinedManifestIds: MutableSet<String>,
    ): ReadyHandleAttempt {
        val snapshot = backend.readReadySnapshot(stamp, key.id) ?: return ReadyHandleAttempt.Missing
        if (snapshot.bodyState != CacheBodyState.READY) return ReadyHandleAttempt.Missing
        val manifest = snapshot.manifest ?: return ReadyHandleAttempt.Missing

        val metadata = ManifestMetadataCodec.decode(manifest.headersJson) ?: return ReadyHandleAttempt.Missing
        val cidMapRaw = ManifestMetadataCodec.decodeStringMap(manifest.cidMapJson) ?: return ReadyHandleAttempt.Missing
        val externalImagesRaw = ManifestMetadataCodec.decodeStringMap(manifest.externalImagesJson)
            ?: return ReadyHandleAttempt.Missing

        val mimeId = runCatching { ObjectId(manifest.mimeObjectId) }.getOrNull() ?: return ReadyHandleAttempt.Missing
        val htmlId = manifest.htmlObjectId?.let {
            runCatching { ObjectId(it) }.getOrNull() ?: return ReadyHandleAttempt.Missing
        }
        val textId = manifest.textObjectId?.let {
            runCatching { ObjectId(it) }.getOrNull() ?: return ReadyHandleAttempt.Missing
        }

        val cidObjectMap = LinkedHashMap<String, ObjectId>(cidMapRaw.size)
        for ((opaquePath, rawObjId) in cidMapRaw) {
            val objId = runCatching { ObjectId(rawObjId) }.getOrNull() ?: return ReadyHandleAttempt.Missing
            cidObjectMap[opaquePath] = objId
        }

        val externalImages = LinkedHashMap<String, HttpUrl>(externalImagesRaw.size)
        for ((opaquePath, rawUrl) in externalImagesRaw) {
            val parsedUrl = rawUrl.toHttpUrlOrNull() ?: return ReadyHandleAttempt.Missing
            if (parsedUrl.scheme != "https") return ReadyHandleAttempt.Missing
            externalImages[opaquePath] = parsedUrl
        }

        val manifestId = buildManifestId(
            mailId = manifest.mailId,
            mimeObjectId = manifest.mimeObjectId,
            generation = manifest.generation,
            committedAtMillis = manifest.committedAtMillis,
        )

        suspend fun onCorruptObject(): ReadyHandleAttempt {
            if (quarantineOnCorrupt && quarantinedManifestIds.add(manifestId)) {
                try {
                    backend.quarantineCorruptBody(stamp, key.id)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: StaleSessionException) {
                    throw error
                } catch (error: AppFailureException) {
                    if (error.failure == AppFailure.KeyUnavailable) throw error
                } catch (_: Throwable) {
                    // Best-effort read-time quarantine before refetching.
                }
            }
            return ReadyHandleAttempt.Corrupt
        }

        // Verify all required objects + any embedded attachment objects referenced by the handle.
        if (!backend.verifyObject(mimeId, CacheObjectKind.MIME)) return onCorruptObject()
        if (htmlId != null && !backend.verifyObject(htmlId, CacheObjectKind.HTML)) return onCorruptObject()
        if (textId != null && !backend.verifyObject(textId, CacheObjectKind.TEXT)) return onCorruptObject()
        for (cidObjId in cidObjectMap.values) {
            if (!backend.verifyObject(cidObjId, CacheObjectKind.CID)) return onCorruptObject()
        }
        for (embObjId in collectEmbeddedObjectIds(metadata.attachments)) {
            if (!backend.verifyObject(embObjId, CacheObjectKind.ATTACHMENT)) return onCorruptObject()
        }

        val activeGeneration = backend.currentCacheGeneration(stamp)
        if (activeGeneration != null && manifest.generation > activeGeneration) return ReadyHandleAttempt.Missing

        val cidProviders = cidObjectMap.mapValues { (opaquePath, objId) ->
            CidResourceProvider(
                mimeType = metadata.cidMimeTypes[opaquePath] ?: DEFAULT_BINARY_MIME,
                openStream = { backend.openObject(objId) },
            )
        }

        return ReadyHandleAttempt.Ready(
            BodyHandle(
                key = key,
                headers = metadata.headers,
                manifestId = manifestId,
                attachments = metadata.attachments,
                hasHtml = htmlId != null,
                hasText = textId != null,
                externalImages = externalImages,
                cacheGeneration = activeGeneration ?: manifest.generation,
                openHtmlStream = htmlId?.let { id -> { backend.openObject(id) } },
                openTextStream = textId?.let { id -> { backend.openObject(id) } },
                cidProviders = cidProviders,
                pin = pin,
            ),
        )
    }

    private suspend fun <T> withKeyLock(key: MailKey, block: suspend () -> T): T {
        val entry = synchronized(keyLocksGuard) {
            val existing = keyLocks.getOrPut(key) { KeyLockEntry() }
            existing.waiters++
            existing
        }
        return try {
            entry.mutex.withLock { block() }
        } finally {
            synchronized(keyLocksGuard) {
                entry.waiters--
                if (entry.waiters <= 0) {
                    keyLocks.remove(key)
                }
            }
        }
    }

    private fun requireMatchingStamp(expectedIdentity: IdentityKey): SessionStamp {
        val stamp = currentStamp()
        if (stamp.identity != expectedIdentity) {
            throw StaleSessionException()
        }
        return stamp
    }

    private fun mapBodyError(error: Throwable): Throwable = when (error) {
        is Error,
        is CancellationException,
        is AppFailureException,
        is StaleSessionException,
        is StaleCacheGenerationException,
        -> error
        is MimeLimitException,
        is HtmlComplexityLimitException,
        -> AppFailureException(AppFailure.Limit, LimitCause.CONTENT_SIZE)
        is UnsupportedMimeCharsetException -> AppFailureException(AppFailure.CorruptContent)
        else -> AppFailureException(AppFailure.CorruptContent)
    }

    override fun toString(): String = "DefaultBodyRepository(redacted)"

    companion object {
        private const val DEFAULT_BINARY_MIME = "application/octet-stream"

        private fun buildManifestId(
            mailId: String,
            mimeObjectId: String,
            generation: Long,
            committedAtMillis: Long,
        ): String = "$mailId:$mimeObjectId:$generation:$committedAtMillis"

        internal fun collectEmbeddedObjectIds(attachments: List<AttachmentRef>): List<ObjectId> {
            val ids = LinkedHashSet<ObjectId>()
            for (ref in attachments) {
                when (ref) {
                    is AttachmentRef.Remote -> Unit
                    is AttachmentRef.Embedded -> ids += ref.objectId
                    is AttachmentRef.Alternatives -> {
                        for (entry in ref.entries) {
                            if (entry is AttachmentRef.Embedded) {
                                ids += entry.objectId
                            }
                        }
                    }
                }
            }
            return ids.toList()
        }

        internal fun buildAttachmentEntities(
            mailId: String,
            attachments: List<AttachmentRef>,
        ): List<AttachmentEntity> {
            val rows = ArrayList<AttachmentEntity>()
            fun appendRef(ref: AttachmentRef) {
                when (ref) {
                    is AttachmentRef.Remote -> {
                        val r = ref.reference
                        rows += AttachmentEntity(
                            id = "rem:$mailId:${r.id}",
                            mailId = mailId,
                            remoteAttachmentId = r.id,
                            partId = null,
                            filename = r.filename,
                            mimeType = r.mimeType,
                            sizeBytes = r.sizeBytes,
                            storagePath = r.storagePath,
                            objectId = null,
                            embedded = false,
                            sha256 = null,
                        )
                    }
                    is AttachmentRef.Embedded -> {
                        rows += AttachmentEntity(
                            id = "emb:$mailId:${ref.partId}",
                            mailId = mailId,
                            remoteAttachmentId = null,
                            partId = ref.partId,
                            filename = ref.filename,
                            mimeType = ref.mimeType,
                            sizeBytes = ref.sizeBytes,
                            storagePath = null,
                            objectId = ref.objectId.value,
                            embedded = true,
                            sha256 = null,
                        )
                    }
                    is AttachmentRef.Alternatives -> {
                        ref.entries.forEach(::appendRef)
                    }
                }
            }
            attachments.forEach(::appendRef)
            return rows
        }
    }
}

private class RealBodyStorageBackend(
    private val handle: IdentityStorageHandle,
) : BodyStorageBackend {
    override suspend fun pin(key: MailKey): CachePin = handle.cacheManager.pin(key)

    override suspend fun currentCacheGeneration(stamp: SessionStamp): Long =
        handle.cacheManager.ticket(stamp, FetchPriority.FOREGROUND).generation

    override suspend fun readReadySnapshot(stamp: SessionStamp, mailId: String): ReadyBodySnapshot? =
        handle.cacheManager.readExistingCache(stamp) { db ->
            withContext(Dispatchers.IO) {
                val mail = db.mailDao().findById(mailId) ?: return@withContext null
                val manifest = db.bodyManifestDao().findByMailId(mailId)
                ReadyBodySnapshot(bodyState = mail.bodyState, manifest = manifest)
            }
        }

    override suspend fun isObjectCommitted(stamp: SessionStamp, objectId: ObjectId): Boolean =
        handle.cacheManager.readExistingCache(stamp) { db ->
            withContext(Dispatchers.IO) {
                db.cacheObjectDao().findById(objectId.value)?.committed == true
            }
        } ?: false

    override suspend fun verifyObject(objectId: ObjectId, expectedKind: CacheObjectKind): Boolean =
        withContext(Dispatchers.IO) {
            try {
                handle.objectStore.verify(objectId, expectedKind)
                true
            } catch (failure: AppFailureException) {
                when (failure.failure) {
                    AppFailure.KeyUnavailable, AppFailure.Storage -> throw failure
                    else -> false
                }
            }
        }

    override suspend fun quarantineCorruptBody(stamp: SessionStamp, mailId: String) {
        if (stamp.identity != handle.identity) {
            throw StaleSessionException()
        }
        handle.recovery.quarantineCorruptBody(mailId)
    }

    override suspend fun writeObject(
        ticket: CacheTicket,
        kind: CacheObjectKind,
        source: InputStream,
    ): ObjectId = handle.objectStore.write(ticket, kind, source)

    override fun openObject(objectId: ObjectId): InputStream = handle.objectStore.open(objectId)

    override suspend fun deleteObjectIfUncommitted(stamp: SessionStamp, objectId: ObjectId) {
        val isCommitted = try {
            val openedDb = handle.cacheManager.openedDatabaseOrNull()
            when {
                openedDb != null -> withContext(Dispatchers.IO) {
                    openedDb.cacheObjectDao().findById(objectId.value)?.committed == true
                }
                !withContext(Dispatchers.IO) {
                    handle.cacheManager.cacheFiles.exists(handle.cacheManager.cacheFiles.databaseFile)
                } -> false
                else -> return // DB exists on disk but is closed; never force-open or risk deleting committed objects.
            }
        } catch (_: Throwable) {
            return
        }
        if (!isCommitted) {
            withContext(Dispatchers.IO) {
                runCatching { handle.objectStore.deleteIfExists(objectId) }
            }
        }
    }

    override suspend fun commit(ticket: CacheTicket, stagedBody: StagedBody) {
        handle.committer.commit(ticket, stagedBody)
    }

    override suspend fun reconcile() {
        handle.cacheManager.reconcile()
    }
}

internal data class ManifestMetadata(
    val headers: MailHeaders,
    val cidMimeTypes: Map<String, String>,
    val attachments: List<AttachmentRef>,
)

internal object ManifestMetadataCodec {
    private const val CURRENT_VERSION = 1

    fun encode(metadata: ManifestMetadata): String {
        val buffer = Buffer()
        JsonWriter.of(buffer).use { writer ->
            writer.beginObject()
            writer.name("version").value(CURRENT_VERSION)
            writer.name("headers")
            writeHeaders(writer, metadata.headers)
            writer.name("cidMimeTypes")
            writer.beginObject()
            metadata.cidMimeTypes.toSortedMap().forEach { (k, v) ->
                writer.name(k).value(v)
            }
            writer.endObject()
            writer.name("attachments")
            writer.beginArray()
            metadata.attachments.forEach { writeAttachmentRef(writer, it) }
            writer.endArray()
            writer.endObject()
        }
        return buffer.readUtf8()
    }

    fun decode(json: String): ManifestMetadata? = runCatching {
        if (json.isBlank()) return null
        var version: Int? = null
        var headers: MailHeaders? = null
        var cidMimeTypes: Map<String, String> = emptyMap()
        var attachments: List<AttachmentRef> = emptyList()

        JsonReader.of(Buffer().writeUtf8(json)).use { reader ->
            reader.beginObject()
            while (reader.hasNext()) {
                when (reader.nextName()) {
                    "version" -> version = reader.nextInt()
                    "headers" -> headers = readHeaders(reader)
                    "cidMimeTypes" -> cidMimeTypes = readStringMap(reader)
                    "attachments" -> attachments = readAttachmentRefs(reader)
                    else -> reader.skipValue()
                }
            }
            reader.endObject()
            if (reader.peek() != JsonReader.Token.END_DOCUMENT) return null
        }

        if (version != CURRENT_VERSION) return null
        val parsedHeaders = headers ?: return null
        ManifestMetadata(
            headers = parsedHeaders,
            cidMimeTypes = cidMimeTypes,
            attachments = attachments,
        )
    }.getOrNull()

    fun decodeStringMap(json: String): Map<String, String>? = runCatching {
        JsonReader.of(Buffer().writeUtf8(json)).use { reader ->
            val map = readStringMap(reader)
            if (reader.peek() != JsonReader.Token.END_DOCUMENT) return null
            map
        }
    }.getOrNull()

    private fun writeHeaders(writer: JsonWriter, headers: MailHeaders) {
        writer.beginObject()
        writer.name("from"); writeMailboxes(writer, headers.from)
        writer.name("to"); writeMailboxes(writer, headers.to)
        writer.name("cc"); writeMailboxes(writer, headers.cc)
        writer.name("bcc"); writeMailboxes(writer, headers.bcc)
        if (headers.subject != null) {
            writer.name("subject").value(headers.subject)
        }
        if (headers.sentAt != null) {
            writer.name("sentAtMillis").value(headers.sentAt.toEpochMilli())
        }
        writer.endObject()
    }

    private fun readHeaders(reader: JsonReader): MailHeaders {
        var from = emptyList<Mailbox>()
        var to = emptyList<Mailbox>()
        var cc = emptyList<Mailbox>()
        var bcc = emptyList<Mailbox>()
        var subject: String? = null
        var sentAtMillis: Long? = null

        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "from" -> from = readMailboxes(reader)
                "to" -> to = readMailboxes(reader)
                "cc" -> cc = readMailboxes(reader)
                "bcc" -> bcc = readMailboxes(reader)
                "subject" -> subject = readNullableString(reader)
                "sentAtMillis" -> sentAtMillis = readNullableLong(reader)
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        return MailHeaders(
            from = from,
            to = to,
            cc = cc,
            bcc = bcc,
            subject = subject,
            sentAt = sentAtMillis?.let(Instant::ofEpochMilli),
        )
    }

    private fun writeMailboxes(writer: JsonWriter, mailboxes: List<Mailbox>) {
        writer.beginArray()
        for (mb in mailboxes) {
            writer.beginObject()
            writer.name("address").value(mb.address)
            if (mb.displayName != null) {
                writer.name("displayName").value(mb.displayName)
            }
            writer.endObject()
        }
        writer.endArray()
    }

    private fun readMailboxes(reader: JsonReader): List<Mailbox> {
        val result = ArrayList<Mailbox>()
        reader.beginArray()
        while (reader.hasNext()) {
            var address: String? = null
            var displayName: String? = null
            reader.beginObject()
            while (reader.hasNext()) {
                when (reader.nextName()) {
                    "address" -> address = reader.nextString()
                    "displayName" -> displayName = readNullableString(reader)
                    else -> reader.skipValue()
                }
            }
            reader.endObject()
            if (address != null) {
                result += Mailbox(address = address, displayName = displayName)
            }
        }
        reader.endArray()
        return result
    }

    private fun writeAttachmentRef(writer: JsonWriter, ref: AttachmentRef) {
        writer.beginObject()
        when (ref) {
            is AttachmentRef.Remote -> {
                val r = ref.reference
                writer.name("kind").value("remote")
                writer.name("id").value(r.id)
                writer.name("filename").value(r.filename)
                if (r.mimeType != null) writer.name("mimeType").value(r.mimeType)
                if (r.sizeBytes != null) writer.name("sizeBytes").value(r.sizeBytes)
                writer.name("storagePath").value(r.storagePath)
            }
            is AttachmentRef.Embedded -> {
                writer.name("kind").value("embedded")
                writer.name("partId").value(ref.partId)
                writer.name("objectId").value(ref.objectId.value)
                writer.name("filename").value(ref.filename)
                if (ref.mimeType != null) writer.name("mimeType").value(ref.mimeType)
                writer.name("sizeBytes").value(ref.sizeBytes)
            }
            is AttachmentRef.Alternatives -> {
                writer.name("kind").value("alternatives")
                writer.name("label").value(ref.label)
                writer.name("entries")
                writer.beginArray()
                ref.entries.forEach { writeAttachmentRef(writer, it) }
                writer.endArray()
            }
        }
        writer.endObject()
    }

    private fun readAttachmentRefs(reader: JsonReader): List<AttachmentRef> {
        val result = ArrayList<AttachmentRef>()
        reader.beginArray()
        while (reader.hasNext()) {
            result += readAttachmentRef(reader, allowAlternatives = true)
        }
        reader.endArray()
        return result
    }

    private fun readAttachmentRef(reader: JsonReader, allowAlternatives: Boolean): AttachmentRef {
        var kind: String? = null
        var id: String? = null
        var partId: String? = null
        var objectId: String? = null
        var filename: String? = null
        var mimeType: String? = null
        var sizeBytes: Long? = null
        var storagePath: String? = null
        var label: String? = null
        var entries: List<AttachmentRef>? = null

        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "kind" -> kind = reader.nextString()
                "id" -> id = reader.nextString()
                "partId" -> partId = reader.nextString()
                "objectId" -> objectId = reader.nextString()
                "filename" -> filename = reader.nextString()
                "mimeType" -> mimeType = readNullableString(reader)
                "sizeBytes" -> sizeBytes = readNullableLong(reader)
                "storagePath" -> storagePath = reader.nextString()
                "label" -> label = reader.nextString()
                "entries" -> {
                    val sub = ArrayList<AttachmentRef>()
                    reader.beginArray()
                    while (reader.hasNext()) {
                        sub += readAttachmentRef(reader, allowAlternatives = false)
                    }
                    reader.endArray()
                    entries = sub
                }
                else -> reader.skipValue()
            }
        }
        reader.endObject()

        return when (kind) {
            "remote" -> AttachmentRef.Remote(
                RemoteAttachment(
                    id = requireNotNull(id),
                    filename = requireNotNull(filename),
                    mimeType = mimeType,
                    sizeBytes = sizeBytes,
                    storagePath = requireNotNull(storagePath),
                ),
            )
            "embedded" -> AttachmentRef.Embedded(
                partId = requireNotNull(partId),
                objectId = ObjectId(requireNotNull(objectId)),
                filename = requireNotNull(filename),
                mimeType = mimeType,
                sizeBytes = requireNotNull(sizeBytes),
            )
            "alternatives" -> {
                require(allowAlternatives) { "Nested Alternatives are forbidden" }
                AttachmentRef.Alternatives(
                    label = requireNotNull(label),
                    entries = requireNotNull(entries),
                )
            }
            else -> throw IllegalArgumentException("Unknown AttachmentRef kind")
        }
    }

    private fun readStringMap(reader: JsonReader): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        reader.beginObject()
        while (reader.hasNext()) {
            val k = reader.nextName()
            val v = reader.nextString()
            result[k] = v
        }
        reader.endObject()
        return result
    }

    private fun readNullableString(reader: JsonReader): String? =
        if (reader.peek() == JsonReader.Token.NULL) {
            reader.nextNull<Unit>()
            null
        } else {
            reader.nextString()
        }

    private fun readNullableLong(reader: JsonReader): Long? =
        if (reader.peek() == JsonReader.Token.NULL) {
            reader.nextNull<Unit>()
            null
        } else {
            reader.nextLong()
        }
}

private fun readBoundedUtf8(input: InputStream, maxBytes: Int): String {
    val out = ByteArrayOutputStream()
    val buf = ByteArray(8_192)
    var total = 0
    while (true) {
        val n = input.read(buf)
        if (n == -1) break
        if (n == 0) continue
        if (n > maxBytes - total) {
            throw HtmlComplexityLimitException()
        }
        out.write(buf, 0, n)
        total += n
    }
    return String(out.toByteArray(), StandardCharsets.UTF_8)
}
