package moe.flinty.oamail.reader

import java.io.Closeable
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import moe.flinty.oamail.cache.CacheBodyState
import moe.flinty.oamail.cache.IdentityStorageHandle
import moe.flinty.oamail.cache.StaleCacheGenerationException
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.FetchPriority
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.core.SessionStamp
import moe.flinty.oamail.state.ReadStateStore

/**
 * Single-fire presentation gate bound to one [ReadingSession] identifier.
 *
 * Ensures stale callbacks from prior sessions cannot acknowledge a read and repeated
 * `onPageCommitVisible` callbacks (e.g., across screen rotation) execute [onPresented] at most once.
 */
class PresentationGate(
    private val id: String,
    private val onPresented: suspend () -> Unit,
) {
    private val mutex = Mutex()
    private var consumed = false

    suspend fun presented(actual: String) = mutex.withLock {
        if (actual == id && !consumed) {
            onPresented()
            consumed = true
        }
    }
}

internal interface ReadingCacheBackend {
    suspend fun isReadyForGeneration(
        stamp: SessionStamp,
        mailId: String,
        expectedGeneration: Long,
    ): Boolean

    suspend fun markCacheOpened(
        stamp: SessionStamp,
        mailId: String,
        expectedGeneration: Long,
        lastAccessMillis: Long,
    )
}

internal class RealReadingCacheBackend(
    private val storageHandleFor: suspend (IdentityKey) -> IdentityStorageHandle,
) : ReadingCacheBackend {
    override suspend fun isReadyForGeneration(
        stamp: SessionStamp,
        mailId: String,
        expectedGeneration: Long,
    ): Boolean {
        val handle = storageHandleFor(stamp.identity)
        val ticket = runCatching {
            handle.cacheManager.ticket(stamp, FetchPriority.FOREGROUND)
        }.getOrNull() ?: return false
        if (ticket.generation != expectedGeneration) return false

        return handle.cacheManager.readExistingCache(stamp) { db ->
            withContext(Dispatchers.IO) {
                val mail = db.mailDao().findById(mailId) ?: return@withContext false
                val manifest = db.bodyManifestDao().findByMailId(mailId) ?: return@withContext false
                mail.bodyState == CacheBodyState.READY && manifest.generation == expectedGeneration
            }
        } ?: false
    }

    override suspend fun markCacheOpened(
        stamp: SessionStamp,
        mailId: String,
        expectedGeneration: Long,
        lastAccessMillis: Long,
    ) {
        val handle = storageHandleFor(stamp.identity)
        val ticket = handle.cacheManager.ticket(stamp, FetchPriority.FOREGROUND)
        if (ticket.generation != expectedGeneration) {
            throw StaleCacheGenerationException()
        }
        val rowPayloadBytes = handle.cacheManager.readExistingCache(stamp) { db ->
            withContext(Dispatchers.IO) {
                val mail = db.mailDao().findById(mailId) ?: return@withContext 0L
                Math.addExact(
                    mail.searchText.toByteArray(StandardCharsets.UTF_8).size.toLong(),
                    mail.searchFolded.toByteArray(StandardCharsets.UTF_8).size.toLong(),
                )
            }
        } ?: 0L
        val growthPages = estimateMarkOpenedGrowthPages(rowPayloadBytes)
        handle.cacheManager.writeMetadata(ticket, growthPages = growthPages) { db ->
            val updated = db.mailDao().markOpened(mailId, lastAccessMillis)
            if (updated != 1) {
                throw AppFailureException(AppFailure.Storage)
            }
        }
    }
}

internal fun estimateMarkOpenedGrowthPages(rowPayloadBytes: Long): Int {
    require(rowPayloadBytes >= 0L) { "rowPayloadBytes must be non-negative" }
    val minGrowthPages = 4
    val overflowPages = ((rowPayloadBytes + 2_047L) / 2_048L)
        .coerceAtMost(Int.MAX_VALUE.toLong() - minGrowthPages)
        .toInt()
    return minGrowthPages + overflowPages
}

/**
 * Coordinates a foreground mail-reading lifecycle, coupling the ViewModel-owned [BodyHandle],
 * [BodySession], [ExternalImageLoader] visibility/lifecycle, and one-shot first-paint read
 * acknowledgment via [PresentationGate] + [ReadStateStore].
 *
 * Lifecycle invariants:
 * - [detachRenderer] releases the current WebView/renderer resources on configuration change
 *   (e.g., screen rotation) WITHOUT closing [bodyHandle] or revoking `allowOnce`, and without
 *   repeating `markOpened`.
 * - [setVisible]`(false)` pauses external image loading and prevents non-visible presentation.
 * - [close] releases the renderer, [bodySession], external image requests + `allowOnce` consent,
 *   and [bodyHandle] (`CachePin`).
 * - Presentation NEVER waits on external images and NEVER reverts if external images fail.
 */
class ReadingSession internal constructor(
    val bodyHandle: BodyHandle,
    private val readStateStore: ReadStateStore,
    private val cacheBackend: ReadingCacheBackend,
    private val currentStamp: () -> SessionStamp,
    private val onSetExternalImageVisible: (sessionId: String, visible: Boolean) -> Unit = { _, _ -> },
    private val onCloseExternalImageSession: (BodySession) -> Unit = {},
    private val onCacheMetadataError: (AppFailure) -> Unit = {},
    private val clockMillis: () -> Long = System::currentTimeMillis,
    initialVisible: Boolean = true,
) : Closeable {

    constructor(
        bodyHandle: BodyHandle,
        readStateStore: ReadStateStore,
        storageHandleFor: suspend (IdentityKey) -> IdentityStorageHandle,
        currentStamp: () -> SessionStamp,
        externalImageLoader: ExternalImageLoader? = null,
        onCacheMetadataError: (AppFailure) -> Unit = {},
        clockMillis: () -> Long = System::currentTimeMillis,
        initialVisible: Boolean = true,
    ) : this(
        bodyHandle = bodyHandle,
        readStateStore = readStateStore,
        cacheBackend = RealReadingCacheBackend(storageHandleFor),
        currentStamp = currentStamp,
        onSetExternalImageVisible = { sessionId, visible ->
            externalImageLoader?.setSessionVisible(sessionId, visible)
        },
        onCloseExternalImageSession = { session ->
            externalImageLoader?.closeSession(session)
        },
        onCacheMetadataError = onCacheMetadataError,
        clockMillis = clockMillis,
        initialVisible = initialVisible,
    ) {
        val session = bodySession
        if (session != null && externalImageLoader != null) {
            try {
                externalImageLoader.attachSession(
                    session = session,
                    uniqueSender = ExternalImagePolicy.extractUniqueSender(bodyHandle.headers),
                    visible = visible.get(),
                )
            } catch (error: Throwable) {
                runCatching { session.close() }
                throw error
            }
        }
    }

    private class PresentationDeferredException : RuntimeException("Presentation preconditions not satisfied")

    val key: MailKey get() = bodyHandle.key
    val bodySession: BodySession? = if (bodyHandle.hasHtml) bodyHandle.openBodySession() else null
    val id: String = bodySession?.id ?: BodyResourceRouter.generateSessionId()

    private val closed = AtomicBoolean(false)
    private val visible = AtomicBoolean(initialVisible)
    private val rendererLock = Any()
    private var rendererDetachCallback: (() -> Unit)? = null
    private val presentMutex = Mutex()
    private var currentInvocationCacheError: AppFailureException? = null

    private val gate = PresentationGate(id) {
        if (closed.get() || !visible.get()) throw PresentationDeferredException()
        val stamp = runCatching { currentStamp() }.getOrNull() ?: throw PresentationDeferredException()
        if (stamp.identity != bodyHandle.key.identity) throw PresentationDeferredException()
        if (!cacheBackend.isReadyForGeneration(stamp, bodyHandle.key.id, bodyHandle.cacheGeneration)) {
            throw PresentationDeferredException()
        }

        // Persist user read acknowledgment FIRST in independent UserStateDatabase.
        readStateStore.markOpened(bodyHandle.key)

        // Update cache.openedByUser = true and lastAccessMillis; if this fails, keep read state
        // intact while surfacing the storage failure cleanly after gate consumption.
        try {
            cacheBackend.markCacheOpened(
                stamp = stamp,
                mailId = bodyHandle.key.id,
                expectedGeneration = bodyHandle.cacheGeneration,
                lastAccessMillis = clockMillis(),
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: AppFailureException) {
            currentInvocationCacheError = error
            runCatching { onCacheMetadataError(error.failure) }
        } catch (_: IOException) {
            val wrapped = AppFailureException(AppFailure.Storage)
            currentInvocationCacheError = wrapped
            runCatching { onCacheMetadataError(AppFailure.Storage) }
        } catch (_: StaleCacheGenerationException) {
            val wrapped = AppFailureException(AppFailure.Storage)
            currentInvocationCacheError = wrapped
            runCatching { onCacheMetadataError(AppFailure.Storage) }
        } catch (_: RuntimeException) {
            val wrapped = AppFailureException(AppFailure.Storage)
            currentInvocationCacheError = wrapped
            runCatching { onCacheMetadataError(AppFailure.Storage) }
        }
    }

    val isClosed: Boolean get() = closed.get()
    val isVisible: Boolean get() = visible.get()

    fun attachRenderer(onDetach: () -> Unit) {
        if (closed.get()) {
            throw IllegalStateException("ReadingSession is already closed")
        }
        val prior = synchronized(rendererLock) {
            if (closed.get()) {
                throw IllegalStateException("ReadingSession is already closed")
            }
            rendererDetachCallback.also { rendererDetachCallback = onDetach }
        }
        prior?.let { runCatching(it) }
    }

    /**
     * Releases the active WebView/renderer resources (e.g., on configuration change / rotation)
     * without closing [bodyHandle], closing [bodySession], or revoking one-time image consent.
     */
    fun detachRenderer() {
        val current = synchronized(rendererLock) {
            rendererDetachCallback.also { rendererDetachCallback = null }
        }
        current?.let { runCatching(it) }
    }

    fun setVisible(visible: Boolean) {
        if (closed.get()) return
        this.visible.set(visible)
        runCatching { onSetExternalImageVisible(id, visible) }
    }

    suspend fun presented(sessionId: String) = presentMutex.withLock {
        if (closed.get() || !visible.get()) return@withLock
        currentInvocationCacheError = null
        try {
            gate.presented(sessionId)
        } catch (_: PresentationDeferredException) {
            return@withLock
        }
        val cacheError = currentInvocationCacheError
        currentInvocationCacheError = null
        if (cacheError != null) {
            throw cacheError
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        visible.set(false)
        detachRenderer()
        bodySession?.let { session ->
            runCatching { onCloseExternalImageSession(session) }
            runCatching { session.close() }
        }
        runCatching { bodyHandle.close() }
    }

    override fun toString(): String = "ReadingSession(mailId=${key.id}, closed=${closed.get()})"

    companion object {
        internal suspend fun open(
            key: MailKey,
            priority: FetchPriority,
            bodyRepository: BodyRepository,
            readStateStore: ReadStateStore,
            cacheBackend: ReadingCacheBackend,
            currentStamp: () -> SessionStamp,
            onSetExternalImageVisible: (sessionId: String, visible: Boolean) -> Unit = { _, _ -> },
            onCloseExternalImageSession: (BodySession) -> Unit = {},
            onCacheMetadataError: (AppFailure) -> Unit = {},
            clockMillis: () -> Long = System::currentTimeMillis,
            initialVisible: Boolean = true,
        ): ReadingSession {
            require(priority == FetchPriority.FOREGROUND) {
                "ReadingSession must only be created for FOREGROUND viewing, never PREFETCH"
            }
            val handle = bodyRepository.ensureBody(key, FetchPriority.FOREGROUND)
            return try {
                ReadingSession(
                    bodyHandle = handle,
                    readStateStore = readStateStore,
                    cacheBackend = cacheBackend,
                    currentStamp = currentStamp,
                    onSetExternalImageVisible = onSetExternalImageVisible,
                    onCloseExternalImageSession = onCloseExternalImageSession,
                    onCacheMetadataError = onCacheMetadataError,
                    clockMillis = clockMillis,
                    initialVisible = initialVisible,
                )
            } catch (error: Throwable) {
                runCatching { handle.close() }
                throw error
            }
        }

        suspend fun openForeground(
            key: MailKey,
            bodyRepository: BodyRepository,
            readStateStore: ReadStateStore,
            storageHandleFor: suspend (IdentityKey) -> IdentityStorageHandle,
            currentStamp: () -> SessionStamp,
            externalImageLoader: ExternalImageLoader? = null,
            onCacheMetadataError: (AppFailure) -> Unit = {},
            clockMillis: () -> Long = System::currentTimeMillis,
            initialVisible: Boolean = true,
        ): ReadingSession {
            val handle = bodyRepository.ensureBody(key, FetchPriority.FOREGROUND)
            return try {
                ReadingSession(
                    bodyHandle = handle,
                    readStateStore = readStateStore,
                    storageHandleFor = storageHandleFor,
                    currentStamp = currentStamp,
                    externalImageLoader = externalImageLoader,
                    onCacheMetadataError = onCacheMetadataError,
                    clockMillis = clockMillis,
                    initialVisible = initialVisible,
                )
            } catch (error: Throwable) {
                runCatching { handle.close() }
                throw error
            }
        }
    }
}
