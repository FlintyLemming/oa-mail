package moe.flinty.oamail.attachment

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import androidx.core.net.toUri
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import moe.flinty.oamail.cache.CacheObjectKind
import moe.flinty.oamail.cache.IdentityStorageHandle
import moe.flinty.oamail.cache.ObjectId
import moe.flinty.oamail.connection.StaleSessionException
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.FetchPriority
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.core.SessionStamp
import moe.flinty.oamail.mail.ContentLimits
import moe.flinty.oamail.mail.DefaultMailRepository
import moe.flinty.oamail.mail.DownloadCoordinator
import moe.flinty.oamail.mail.DownloadKey
import moe.flinty.oamail.mail.RemoteContentSource
import moe.flinty.oamail.mail.detailResponseLimit
import moe.flinty.oamail.reader.AttachmentRef
import okio.Buffer
import okio.Sink
import okio.Timeout

enum class SaveResult {
    SAVED,
    CANCELLED,
    FAILED,
}

data class ExportOutcome(
    val result: SaveResult,
    val residualCleanupFailed: Boolean = false,
    val residualTargetKey: String? = null,
)

interface AttachmentExporter {
    suspend fun save(key: MailKey, ref: AttachmentRef, target: Uri): SaveResult
    suspend fun saveEml(key: MailKey, target: Uri): SaveResult
}

internal interface ExportTarget {
    fun openOutputStream(targetKey: String): OutputStream?
    fun deleteDocument(targetKey: String): Boolean
}

internal class AndroidExportTarget(
    private val contentResolver: ContentResolver,
) : ExportTarget {
    override fun openOutputStream(targetKey: String): OutputStream? =
        contentResolver.openOutputStream(targetKey.toUri(), "w")

    override fun deleteDocument(targetKey: String): Boolean =
        runCatching {
            DocumentsContract.deleteDocument(contentResolver, targetKey.toUri())
        }.getOrDefault(false)
}

/**
 * Directly streams attachments or archived EML files into a user-selected SAF destination URI
 * without creating an intermediate private cache copy.
 *
 * Security & resource invariants:
 * - Zero private cache growth (supports attachments larger than the managed cache limit).
 * - Fixed 64 KiB streaming buffer in memory.
 * - Remote exports share a `FOREGROUND` permit in [DownloadCoordinator] (`maxDownloads = 2`).
 * - [SaveResult.SAVED] is returned ONLY after source EOF, `flush()`, AND `close()` all succeed.
 * - On any error or cancellation, the output handle is always closed first and
 *   `DocumentsContract.deleteDocument` is attempted; if deletion fails, [ExportOutcome.residualCleanupFailed]
 *   is reported so the caller can inform the user of the incomplete file location.
 * - Exported plaintext files are outside OA Mail's encryption and automatic cleanup lifecycle,
 *   and exported EML reflects the archived MIME (which may omit server-split standalone attachments).
 */
class DefaultAttachmentExporter internal constructor(
    private val remoteContentSource: RemoteContentSource,
    private val downloadCoordinator: DownloadCoordinator,
    private val currentStamp: () -> SessionStamp,
    private val backendFor: suspend (IdentityKey) -> AttachmentStorageBackend,
    private val exportTarget: ExportTarget,
) : AttachmentExporter {

    constructor(
        contentResolver: ContentResolver,
        remoteContentSource: RemoteContentSource,
        downloadCoordinator: DownloadCoordinator,
        currentStamp: () -> SessionStamp,
        storageHandleFor: suspend (IdentityKey) -> IdentityStorageHandle,
    ) : this(
        remoteContentSource = remoteContentSource,
        downloadCoordinator = downloadCoordinator,
        currentStamp = currentStamp,
        backendFor = { identity -> RealAttachmentStorageBackend(storageHandleFor(identity)) },
        exportTarget = AndroidExportTarget(contentResolver),
    )

    override suspend fun save(key: MailKey, ref: AttachmentRef, target: Uri): SaveResult =
        saveToTarget(key, ref, target.toString()).result

    override suspend fun saveEml(key: MailKey, target: Uri): SaveResult =
        saveEmlToTarget(key, target.toString()).result

    suspend fun saveWithOutcome(key: MailKey, ref: AttachmentRef, target: Uri): ExportOutcome =
        saveToTarget(key, ref, target.toString())

    suspend fun saveEmlWithOutcome(key: MailKey, target: Uri): ExportOutcome =
        saveEmlToTarget(key, target.toString())

    internal suspend fun saveToTarget(
        key: MailKey,
        ref: AttachmentRef,
        targetKey: String,
    ): ExportOutcome {
        require(key.id.isNotBlank()) { "MailKey id must not be blank" }
        require(targetKey.isNotBlank()) { "Export target must not be blank" }
        if (ref is AttachmentRef.Alternatives) {
            throw IllegalArgumentException(
                "AttachmentRef.Alternatives must be resolved to a concrete Remote or Embedded entry before save()",
            )
        }
        return when (ref) {
            is AttachmentRef.Embedded -> exportEmbedded(key, ref, targetKey)
            is AttachmentRef.Remote -> exportRemote(key, ref, targetKey)
            is AttachmentRef.Alternatives -> error("Unreachable")
        }
    }

    internal suspend fun saveEmlToTarget(
        key: MailKey,
        targetKey: String,
    ): ExportOutcome {
        require(key.id.isNotBlank()) { "MailKey id must not be blank" }
        require(targetKey.isNotBlank()) { "Export target must not be blank" }
        return executeExport(targetKey) { outputStream ->
            val stamp = requireMatchingStamp(key.identity)
            val backend = backendFor(key.identity)

            // Prefer already cached & verified MIME offline with 0 network calls and 0 cache writes.
            val pin = backend.pin(key)
            val cachedMimeId = try {
                backend.findVerifiedMimeObject(stamp, key.id)
            } catch (error: Throwable) {
                pin.close()
                throw error
            }
            if (cachedMimeId != null) {
                try {
                    streamInputToOutput(backend.openObject(cachedMimeId), outputStream)
                } finally {
                    pin.close()
                }
                return@executeExport
            }
            pin.close()

            // Stream directly under a FOREGROUND slot without caching:
            // Prefer GET /storage/download?path=... when storagePath is known (avoids 6x JSON Buffer
            // inflation, the 128 MiB detail cap, and an extra /archived-emails/:id READ audit);
            // fall back to /archived-emails/:id only when storagePath is absent.
            val storagePath = backend.findMailStoragePath(stamp, key.id)
            val exportToken = UUID.randomUUID().toString()
            val resourceKey = "attachment:${key.id}:eml:export:$exportToken"
            downloadCoordinator.run(
                key = DownloadKey(stamp, resourceKey),
                priority = FetchPriority.FOREGROUND,
            ) {
                val activeStamp = requireMatchingStamp(key.identity)
                val sink = NonClosingOutputStreamSink(outputStream)
                if (storagePath != null) {
                    remoteContentSource.storage(
                        stamp = activeStamp,
                        storagePath = storagePath,
                        sink = sink,
                        maxBytes = null,
                    )
                } else {
                    val limits = ContentLimits(
                        mimeBytes = DefaultMailRepository.FOREGROUND_MAX_MIME_BYTES,
                        responseBytes = detailResponseLimit(DefaultMailRepository.FOREGROUND_MAX_MIME_BYTES),
                    )
                    remoteContentSource.detail(
                        stamp = activeStamp,
                        id = key.id,
                        limits = limits,
                        mimeSink = sink,
                    )
                }
            }
        }
    }

    private suspend fun exportEmbedded(
        key: MailKey,
        ref: AttachmentRef.Embedded,
        targetKey: String,
    ): ExportOutcome = executeExport(targetKey) { outputStream ->
        val stamp = requireMatchingStamp(key.identity)
        val backend = backendFor(key.identity)
        val pin = backend.pin(key)
        try {
            val verified = backend.verifyObject(
                stamp = stamp,
                mailId = key.id,
                id = ref.objectId,
                expectedKind = CacheObjectKind.ATTACHMENT,
                requireCommitted = true,
            ) ?: throw AppFailureException(AppFailure.CorruptContent)
            streamInputToOutput(backend.openObject(verified.id), outputStream)
        } finally {
            pin.close()
        }
    }

    private suspend fun exportRemote(
        key: MailKey,
        ref: AttachmentRef.Remote,
        targetKey: String,
    ): ExportOutcome {
        val remote = ref.reference
        require(remote.id.isNotBlank()) { "RemoteAttachment id must not be blank" }
        require(remote.storagePath.isNotBlank()) { "RemoteAttachment storagePath must not be blank" }

        return executeExport(targetKey) { outputStream ->
            val stamp = requireMatchingStamp(key.identity)
            val backend = backendFor(key.identity)

            // If this remote attachment is already verified in local cache, stream offline without network!
            val pin = backend.pin(key)
            val cachedObjId = try {
                findCachedRemoteObjectId(backend, stamp, key.id, remote.id)
            } catch (error: Throwable) {
                pin.close()
                throw error
            }
            if (cachedObjId != null) {
                try {
                    streamInputToOutput(backend.openObject(cachedObjId), outputStream)
                } finally {
                    pin.close()
                }
                return@executeExport
            }
            pin.close()

            // Direct SAF streaming with maxBytes = null (no private cache copy, fixed 64 KiB buffer).
            val exportToken = UUID.randomUUID().toString()
            val resourceKey = "attachment:${key.id}:${remote.id}:export:$exportToken"
            downloadCoordinator.run(
                key = DownloadKey(stamp, resourceKey),
                priority = FetchPriority.FOREGROUND,
            ) {
                val activeStamp = requireMatchingStamp(key.identity)
                val sink = NonClosingOutputStreamSink(outputStream)
                remoteContentSource.storage(
                    stamp = activeStamp,
                    storagePath = remote.storagePath,
                    sink = sink,
                    maxBytes = null,
                )
            }
        }
    }

    private suspend fun findCachedRemoteObjectId(
        backend: AttachmentStorageBackend,
        stamp: SessionStamp,
        mailId: String,
        remoteAttachmentId: String,
    ): ObjectId? {
        val rows = backend.findAttachments(stamp, mailId)
        val match = rows.firstOrNull { !it.embedded && it.remoteAttachmentId == remoteAttachmentId }
            ?: return null
        val objId = match.objectId?.let { runCatching { ObjectId(it) }.getOrNull() } ?: return null
        return backend.verifyObject(
            stamp = stamp,
            mailId = mailId,
            id = objId,
            expectedKind = CacheObjectKind.ATTACHMENT,
            requireCommitted = true,
        )?.id
    }

    private suspend fun executeExport(
        targetKey: String,
        streamBody: suspend (OutputStream) -> Unit,
    ): ExportOutcome {
        var outputStream: OutputStream? = null
        var closedCleanly = false
        return try {
            currentCoroutineContext().ensureActive()
            outputStream = withContext(Dispatchers.IO) {
                exportTarget.openOutputStream(targetKey)
            } ?: throw IOException("Target document could not be opened for writing")

            streamBody(outputStream)

            currentCoroutineContext().ensureActive()
            // SAVED requires EOF + flush + close all succeeding without error or cancellation.
            withContext(Dispatchers.IO) {
                outputStream.flush()
                outputStream.close()
            }
            closedCleanly = true
            ExportOutcome(result = SaveResult.SAVED)
        } catch (error: Throwable) {
            val cancelled = error is CancellationException || !currentCoroutineContext().isActive
            val deleted = withContext(NonCancellable + Dispatchers.IO) {
                if (outputStream != null && !closedCleanly) {
                    runCatching { outputStream.close() }
                }
                runCatching { exportTarget.deleteDocument(targetKey) }.getOrDefault(false)
            }
            if (error is Error) {
                throw error
            }
            ExportOutcome(
                result = if (cancelled) SaveResult.CANCELLED else SaveResult.FAILED,
                residualCleanupFailed = !deleted,
                residualTargetKey = if (!deleted) targetKey else null,
            )
        }
    }

    private suspend fun streamInputToOutput(
        input: InputStream,
        output: OutputStream,
    ) = withContext(Dispatchers.IO) {
        val buffer = ByteArray(STREAM_BUFFER_BYTES)
        input.use { source ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = source.read(buffer)
                if (read == -1) break
                if (read > 0) {
                    currentCoroutineContext().ensureActive()
                    output.write(buffer, 0, read)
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

    override fun toString(): String = "DefaultAttachmentExporter(redacted)"

    private class NonClosingOutputStreamSink(
        private val output: OutputStream,
    ) : Sink {
        private val scratch = ByteArray(STREAM_BUFFER_BYTES)

        override fun write(source: Buffer, byteCount: Long) {
            var remaining = byteCount
            while (remaining > 0L) {
                val toRead = minOf(remaining, scratch.size.toLong()).toInt()
                val read = source.read(scratch, 0, toRead)
                if (read == -1) break
                output.write(scratch, 0, read)
                remaining -= read.toLong()
            }
        }

        override fun flush() {
            output.flush()
        }

        override fun timeout(): Timeout = Timeout.NONE

        override fun close() {
            // Intentionally no-op: executeExport owns the single authoritative flush() + close().
        }
    }

    companion object {
        private const val STREAM_BUFFER_BYTES: Int = 64 * 1024
    }
}
