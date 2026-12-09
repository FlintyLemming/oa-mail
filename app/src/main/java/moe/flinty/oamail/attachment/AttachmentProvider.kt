package moe.flinty.oamail.attachment

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import moe.flinty.oamail.OAMailApplication

/**
 * Validates that an attachment open request strictly specifies read-only mode `"r"`.
 * Any write, append, truncate, or malformed mode throws [SecurityException].
 */
fun validateAttachmentOpenMode(mode: String) {
    if (mode != "r") {
        throw SecurityException("AttachmentProvider permits only read-only mode \"r\"")
    }
}

/**
 * Safe read-only [ContentProvider] for sharing encrypted cached attachments with user-selected
 * external viewers without ever writing a plaintext file to disk.
 *
 * Security invariants:
 * - Registered with `exported="false"`, `grantUriPermissions="true"`, authority `${applicationId}.attachments`.
 * - Accepts ONLY exact `"r"` mode; write/append/truncate modes throw [SecurityException].
 * - Validates random lease token, 10-minute TTL, current identity/epoch, and current cacheGeneration.
 * - Streams decrypted bytes through `ParcelFileDescriptor.createReliablePipe()` on API 24+ using a
 *   fixed 64 KiB buffer (zeroed on completion) while holding a `CachePin` until pipe closure/revocation.
 * - `query()` exposes ONLY `OpenableColumns.DISPLAY_NAME` (sanitized) and `OpenableColumns.SIZE`.
 */
class AttachmentProvider : ContentProvider() {
    private val pipeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        val store = resolveLeaseStore()
        val token = store.parseToken(uri)
            ?: throw SecurityException("Invalid attachment lease URI")
        val metadata = runBlocking(Dispatchers.IO) { store.queryActiveLease(token) }
            ?: throw SecurityException("Attachment lease is expired, revoked, or unavailable")

        val requestedCols = projection?.filter {
            it == OpenableColumns.DISPLAY_NAME || it == OpenableColumns.SIZE
        }?.takeIf { it.isNotEmpty() } ?: DEFAULT_PROJECTION

        val cursor = MatrixCursor(requestedCols.toTypedArray(), 1)
        val row = cursor.newRow()
        for (col in requestedCols) {
            when (col) {
                OpenableColumns.DISPLAY_NAME -> row.add(metadata.displayName)
                OpenableColumns.SIZE -> row.add(metadata.plaintextBytes)
            }
        }
        return cursor
    }

    override fun getType(uri: Uri): String? {
        val store = resolveLeaseStoreOrNull() ?: return null
        val token = store.parseToken(uri) ?: return null
        val metadata = runBlocking(Dispatchers.IO) {
            runCatching { store.queryActiveLease(token) }.getOrNull()
        } ?: return null
        return metadata.mimeType
    }

    override fun openAssetFile(uri: Uri, mode: String): AssetFileDescriptor {
        validateAttachmentOpenMode(mode)
        val pfd = openFile(uri, mode)
        return AssetFileDescriptor(pfd, 0L, AssetFileDescriptor.UNKNOWN_LENGTH)
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        validateAttachmentOpenMode(mode)
        val store = resolveLeaseStore()
        val token = store.parseToken(uri)
            ?: throw FileNotFoundException("Attachment lease not found")

        val pipe = ParcelFileDescriptor.createReliablePipe()
        val readEnd = pipe[0]
        val writeEnd = pipe[1]
        val writeEndClosed = AtomicBoolean(false)
        val writerJobRef = AtomicReference<Job?>(null)
        val revokedFlag = AtomicBoolean(false)

        fun closeWriteEndWithError(message: String) {
            if (writeEndClosed.compareAndSet(false, true)) {
                runCatching { writeEnd.closeWithError(message) }
                    .onFailure { runCatching { writeEnd.close() } }
            }
        }

        fun closeWriteEndCleanly() {
            if (writeEndClosed.compareAndSet(false, true)) {
                runCatching { writeEnd.close() }
            }
        }

        val opened = try {
            runBlocking(Dispatchers.IO) {
                store.openActiveLease(token) {
                    revokedFlag.set(true)
                    writerJobRef.get()?.cancel()
                    closeWriteEndWithError("Attachment access revoked")
                }
            }
        } catch (error: Throwable) {
            runCatching { readEnd.close() }
            closeWriteEndWithError("Attachment open failed")
            if (error is SecurityException) throw error
            throw FileNotFoundException("Attachment lease unavailable")
        }

        if (opened == null) {
            runCatching { readEnd.close() }
            closeWriteEndWithError("Attachment lease unavailable")
            throw FileNotFoundException("Attachment lease expired, revoked, or unavailable")
        }

        val writerJob = pipeScope.launch {
            val buffer = ByteArray(PIPE_BUFFER_BYTES)
            var streamSuccess = false
            try {
                // Use direct FileOutputStream over FD without double-closing writeEnd; we own close/closeWithError.
                val out = java.io.FileOutputStream(writeEnd.fileDescriptor)
                opened.stream.use { input ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        if (revokedFlag.get()) {
                            throw IOException("Attachment access revoked")
                        }
                        val read = input.read(buffer)
                        if (read == -1) break
                        if (read > 0) {
                            currentCoroutineContext().ensureActive()
                            out.write(buffer, 0, read)
                        }
                    }
                    out.flush()
                }
                streamSuccess = !revokedFlag.get()
            } catch (_: Throwable) {
                streamSuccess = false
            } finally {
                buffer.fill(0)
                if (streamSuccess) {
                    closeWriteEndCleanly()
                } else {
                    closeWriteEndWithError(
                        if (revokedFlag.get()) "Attachment access revoked" else "Attachment stream failed",
                    )
                }
                opened.close()
            }
        }
        writerJob.invokeOnCompletion {
            // Guarantees CachePin + stream + writeEnd are released even if writerJob is cancelled
            // before entering its try/finally block.
            closeWriteEndWithError(
                if (revokedFlag.get()) "Attachment access revoked" else "Attachment stream closed",
            )
            opened.close()
        }
        writerJobRef.set(writerJob)
        if (revokedFlag.get()) {
            writerJob.cancel()
            closeWriteEndWithError("Attachment access revoked")
        }

        return readEnd
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? =
        throw UnsupportedOperationException("AttachmentProvider is read-only")

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException("AttachmentProvider is read-only")

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = throw UnsupportedOperationException("AttachmentProvider is read-only")

    private fun resolveLeaseStore(): DefaultShareLeaseStore =
        resolveLeaseStoreOrNull()
            ?: throw IllegalStateException("ShareLeaseStore is not initialized")

    private fun resolveLeaseStoreOrNull(): DefaultShareLeaseStore? {
        testStoreOverride.get()?.let { return it }
        val app = context?.applicationContext as? OAMailApplication ?: return null
        return app.container.shareLeaseStore
    }

    companion object {
        private const val PIPE_BUFFER_BYTES: Int = 64 * 1024
        private val DEFAULT_PROJECTION = listOf(
            OpenableColumns.DISPLAY_NAME,
            OpenableColumns.SIZE,
        )

        private val testStoreOverride = AtomicReference<DefaultShareLeaseStore?>(null)

        internal fun setTestStoreOverride(store: DefaultShareLeaseStore?) {
            testStoreOverride.set(store)
        }

        /**
         * Creates a strictly minimal read-only `ACTION_VIEW` intent for a granted attachment lease
         * URI, attaching [ClipData] and ONLY [Intent.FLAG_GRANT_READ_URI_PERMISSION] (never write,
         * prefix, or persistable URI flags).
         */
        fun createViewIntent(
            leaseUri: Uri,
            displayName: String,
            mimeType: String?,
        ): Intent {
            val safeName = safeDisplayFilename(displayName)
            val safeMime = normalizedAttachmentMimeType(mimeType)
            return Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(leaseUri, safeMime)
                clipData = ClipData.newRawUri(safeName, leaseUri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }

        /**
         * Wraps [createViewIntent] in a system chooser preserving strictly read-only URI permission.
         */
        fun createChooserIntent(
            leaseUri: Uri,
            displayName: String,
            mimeType: String?,
            chooserTitle: CharSequence?,
        ): Intent {
            val target = createViewIntent(leaseUri, displayName, mimeType)
            return Intent.createChooser(target, chooserTitle).apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }

        /**
         * Attempts to open [leaseUri] in an external viewer using strictly read-only permissions.
         * Returns `false` when no viewer Activity can handle the intent so callers can gracefully
         * offer SAF export (`AttachmentExporter.save`) without prompting to install a viewer.
         */
        fun launchExternalViewer(
            context: Context,
            leaseUri: Uri,
            displayName: String,
            mimeType: String?,
            chooserTitle: CharSequence? = null,
        ): Boolean {
            val viewIntent = createViewIntent(leaseUri, displayName, mimeType)
            val launchIntent = if (chooserTitle != null) {
                Intent.createChooser(viewIntent, chooserTitle).apply {
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            } else {
                viewIntent
            }
            if (context !is Activity) {
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            return try {
                context.startActivity(launchIntent)
                true
            } catch (_: ActivityNotFoundException) {
                false
            }
        }
    }
}
