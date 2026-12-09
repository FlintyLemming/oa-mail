package moe.flinty.oamail.attachment

import android.Manifest
import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsProvider
import androidx.annotation.RequiresApi
import java.io.FileNotFoundException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Instrumentation-only [DocumentsProvider] used by [AttachmentExporterTest] to verify real
 * `ContentResolver.openOutputStream(uri, "w")` streaming, handle closure, and
 * `DocumentsContract.deleteDocument` cleanup without declaring any test provider in `main`.
 */
class TestExportDocumentsProvider : DocumentsProvider() {
    class DocumentState(
        val id: String,
        val displayName: String,
        val mimeType: String,
        val failAfterBytes: Long? = null,
    ) {
        val bytesReceived = AtomicLong(0L)
        val firstWriteLatch = CountDownLatch(1)
        val closedLatch = CountDownLatch(1)
        val deletedLatch = CountDownLatch(1)
        val sha256Hex = AtomicReference<String?>(null)
    }

    override fun onCreate(): Boolean = true

    override fun queryRoots(projection: Array<out String>?): Cursor {
        val cols = projection ?: DEFAULT_ROOT_PROJECTION
        val cursor = MatrixCursor(cols)
        cursor.newRow().apply {
            add(DocumentsContract.Root.COLUMN_ROOT_ID, ROOT_ID)
            add(DocumentsContract.Root.COLUMN_DOCUMENT_ID, ROOT_DOC_ID)
            add(DocumentsContract.Root.COLUMN_TITLE, "OA Mail Test SAF")
            add(DocumentsContract.Root.COLUMN_FLAGS, DocumentsContract.Root.FLAG_SUPPORTS_CREATE)
            add(DocumentsContract.Root.COLUMN_MIME_TYPES, "*/*")
        }
        return cursor
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
        val cols = projection ?: DEFAULT_DOCUMENT_PROJECTION
        val cursor = MatrixCursor(cols)
        if (documentId == ROOT_DOC_ID) {
            cursor.newRow().apply {
                add(DocumentsContract.Document.COLUMN_DOCUMENT_ID, ROOT_DOC_ID)
                add(DocumentsContract.Document.COLUMN_DISPLAY_NAME, "Root")
                add(DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.MIME_TYPE_DIR)
                add(DocumentsContract.Document.COLUMN_FLAGS, DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE)
                add(DocumentsContract.Document.COLUMN_SIZE, 0L)
            }
            return cursor
        }
        val state = documents[documentId] ?: throw FileNotFoundException("Unknown test doc: $documentId")
        cursor.newRow().apply {
            add(DocumentsContract.Document.COLUMN_DOCUMENT_ID, state.id)
            add(DocumentsContract.Document.COLUMN_DISPLAY_NAME, state.displayName)
            add(DocumentsContract.Document.COLUMN_MIME_TYPE, state.mimeType)
            add(
                DocumentsContract.Document.COLUMN_FLAGS,
                DocumentsContract.Document.FLAG_SUPPORTS_WRITE or DocumentsContract.Document.FLAG_SUPPORTS_DELETE,
            )
            add(DocumentsContract.Document.COLUMN_SIZE, state.bytesReceived.get())
        }
        return cursor
    }

    override fun queryChildDocuments(
        parentDocumentId: String,
        projection: Array<out String>?,
        sortOrder: String?,
    ): Cursor = MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION)

    override fun openDocument(
        documentId: String,
        mode: String,
        signal: CancellationSignal?,
    ): ParcelFileDescriptor {
        val state = documents[documentId] ?: throw FileNotFoundException("Unknown test doc: $documentId")
        val pipe = ParcelFileDescriptor.createPipe()
        val readEnd = pipe[0]
        val writeEnd = pipe[1]

        Thread {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(16 * 1024)
            var total = 0L
            try {
                ParcelFileDescriptor.AutoCloseInputStream(readEnd).use { input ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        if (read > 0) {
                            digest.update(buffer, 0, read)
                            total += read.toLong()
                            state.bytesReceived.set(total)
                            state.firstWriteLatch.countDown()
                            if (state.failAfterBytes != null && total >= state.failAfterBytes) {
                                // Closing the read end causes the writer's next write() to throw IOException (EPIPE).
                                break
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                // Expected when interrupted or cancelled.
            } finally {
                state.sha256Hex.set(digest.digest().joinToString("") { "%02x".format(it) })
                state.closedLatch.countDown()
            }
        }.apply {
            isDaemon = true
            start()
        }
        return writeEnd
    }

    override fun deleteDocument(documentId: String) {
        val state = documents.remove(documentId)
        deletedDocIds.add(documentId)
        state?.deletedLatch?.countDown()
    }

    companion object {
        private const val ROOT_ID = "test-root"
        private const val ROOT_DOC_ID = "root"

        private val DEFAULT_ROOT_PROJECTION = arrayOf(
            DocumentsContract.Root.COLUMN_ROOT_ID,
            DocumentsContract.Root.COLUMN_DOCUMENT_ID,
            DocumentsContract.Root.COLUMN_TITLE,
            DocumentsContract.Root.COLUMN_FLAGS,
            DocumentsContract.Root.COLUMN_MIME_TYPES,
        )

        private val DEFAULT_DOCUMENT_PROJECTION = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_FLAGS,
            DocumentsContract.Document.COLUMN_SIZE,
        )

        private val documents = ConcurrentHashMap<String, DocumentState>()
        val deletedDocIds: MutableSet<String> = CopyOnWriteArraySet()

        fun authority(context: Context): String = "${context.packageName}.test.documents"

        @RequiresApi(Build.VERSION_CODES.Q)
        fun createWrappedResolver(context: Context): ContentResolver {
            val appContext = context.applicationContext
            val providerContext = object : ContextWrapper(appContext) {
                override fun revokeUriPermission(uri: Uri?, modeFlags: Int) = Unit
                override fun revokeUriPermission(targetPackage: String?, uri: Uri?, modeFlags: Int) = Unit
            }
            val providerInfo = ProviderInfo().apply {
                authority = authority(appContext)
                exported = true
                grantUriPermissions = true
                readPermission = Manifest.permission.MANAGE_DOCUMENTS
                writePermission = Manifest.permission.MANAGE_DOCUMENTS
            }
            val provider = TestExportDocumentsProvider()
            provider.attachInfo(providerContext, providerInfo)
            return ContentResolver.wrap(provider)
        }

        fun createDocument(
            context: Context,
            id: String,
            displayName: String = "export.bin",
            mimeType: String = "application/octet-stream",
            failAfterBytes: Long? = null,
        ): Pair<Uri, DocumentState> {
            val state = DocumentState(id, displayName, mimeType, failAfterBytes)
            documents[id] = state
            deletedDocIds.remove(id)
            val uri = DocumentsContract.buildDocumentUri(authority(context), id)
            return uri to state
        }

        fun reset() {
            documents.clear()
            deletedDocIds.clear()
        }
    }
}
