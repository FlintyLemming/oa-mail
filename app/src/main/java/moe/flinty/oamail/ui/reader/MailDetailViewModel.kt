package moe.flinty.oamail.ui.reader

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.flinty.oamail.R
import moe.flinty.oamail.attachment.AttachmentExceedsCacheLimitException
import moe.flinty.oamail.attachment.AttachmentExporter
import moe.flinty.oamail.attachment.AttachmentRepository
import moe.flinty.oamail.attachment.SaveResult
import moe.flinty.oamail.attachment.ShareLeaseStore
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.mail.MailSummary
import moe.flinty.oamail.reader.AttachmentRef
import moe.flinty.oamail.reader.BodySession
import moe.flinty.oamail.reader.ExternalImagePolicy
import moe.flinty.oamail.reader.MailHeaders
import moe.flinty.oamail.reader.ReadingSession
import moe.flinty.oamail.state.ImagePermissionStore
import moe.flinty.oamail.state.normalizeSenderAddress
import moe.flinty.oamail.ui.UiError
import moe.flinty.oamail.ui.toUiError

data class ImageUiState(
    val hasExternalImages: Boolean,
    /** External images may load in this reading session (one-time or persistent consent). */
    val allowed: Boolean,
    /** Present only when the MIME From header names exactly one mailbox. */
    val uniqueSender: String?,
    val senderPersisted: Boolean,
)

sealed interface DetailUiState {
    val summary: MailSummary?

    data class Loading(override val summary: MailSummary?) : DetailUiState

    /** Only list metadata is on this device and the network is unavailable: not a read. */
    data class MetadataOnlyOffline(override val summary: MailSummary?) : DetailUiState

    data class Failed(override val summary: MailSummary?, val error: UiError) : DetailUiState

    data class Ready(
        override val summary: MailSummary?,
        val headers: MailHeaders,
        val sessionId: String,
        val bodySession: BodySession?,
        val plainText: String?,
        val attachments: List<AttachmentRef>,
        val images: ImageUiState,
        val reloadToken: Int,
    ) : DetailUiState
}

sealed interface DetailEvent {
    data class OpenAttachment(val uri: Uri, val mimeType: String, val ref: AttachmentRef) : DetailEvent
    data class Message(val messageRes: Int) : DetailEvent
}

/** Stable, non-sensitive identifier of an attachment entry for busy / dialog state. */
fun AttachmentRef.stableKey(): String = when (this) {
    is AttachmentRef.Remote -> "r:" + reference.id
    is AttachmentRef.Embedded -> "e:" + partId
    is AttachmentRef.Alternatives -> "a:" + entries.joinToString("|") { it.stableKey() }
}

/**
 * Owns the [ReadingSession] (body pin, body session, image consent) across configuration changes;
 * WebViews come and go, the session is closed only when this ViewModel is cleared.
 */
class MailDetailViewModel(
    val key: MailKey,
    private val initialSummary: MailSummary?,
    private val openSession: suspend (MailKey) -> ReadingSession,
    private val imagePolicy: ExternalImagePolicy,
    private val imagePermissionStore: ImagePermissionStore,
    private val attachmentRepository: AttachmentRepository,
    private val attachmentExporter: AttachmentExporter,
    private val shareLeaseStore: ShareLeaseStore,
) : ViewModel() {
    private val stateFlow = MutableStateFlow<DetailUiState>(DetailUiState.Loading(initialSummary))
    val state: StateFlow<DetailUiState> = stateFlow.asStateFlow()

    private val busyFlow = MutableStateFlow<Set<String>>(emptySet())
    val busyAttachments: StateFlow<Set<String>> = busyFlow.asStateFlow()

    /** Attachment that cannot be cached under the current limit: offer raising it or direct save. */
    private val tooLargeFlow = MutableStateFlow<AttachmentRef?>(null)
    val tooLargeForCache: StateFlow<AttachmentRef?> = tooLargeFlow.asStateFlow()

    private val eventChannel = Channel<DetailEvent>(Channel.BUFFERED)
    val events: Flow<DetailEvent> = eventChannel.receiveAsFlow()

    private var session: ReadingSession? = null
    private var openJob: Job? = null
    private var permissionJob: Job? = null

    init {
        open()
    }

    fun open() {
        if (openJob?.isActive == true || stateFlow.value is DetailUiState.Ready) return
        openJob = viewModelScope.launch {
            stateFlow.value = DetailUiState.Loading(currentSummary())
            try {
                val opened = openSession(key)
                session = opened
                val handle = opened.bodyHandle
                val text = if (!handle.hasHtml && handle.hasText) {
                    withContext(Dispatchers.IO) { handle.readPlainText() }
                } else {
                    null
                }
                val sender = ExternalImagePolicy.extractUniqueSender(handle.headers)
                stateFlow.value = DetailUiState.Ready(
                    summary = currentSummary(),
                    headers = handle.headers,
                    sessionId = opened.id,
                    bodySession = opened.bodySession,
                    plainText = text,
                    attachments = handle.attachments,
                    images = ImageUiState(
                        hasExternalImages = handle.externalImages.isNotEmpty(),
                        allowed = imagePolicy.isAllowed(opened.id, sender),
                        uniqueSender = sender,
                        senderPersisted = imagePolicy.isPersistedAllowed(sender),
                    ),
                    reloadToken = 0,
                )
                if (sender != null && handle.externalImages.isNotEmpty()) observePermission(sender)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                val network = (failure as? AppFailureException)?.failure == AppFailure.Network
                stateFlow.value = if (network) {
                    DetailUiState.MetadataOnlyOffline(currentSummary())
                } else {
                    DetailUiState.Failed(currentSummary(), failure.toUiError())
                }
            }
        }
    }

    /** First committed, visible presentation of the body; the session records the read once. */
    fun bodyPresented(sessionId: String) {
        val current = session ?: return
        viewModelScope.launch {
            try {
                current.presented(sessionId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                eventChannel.send(DetailEvent.Message(failure.toUiError().messageRes))
            }
        }
    }

    fun attachRenderer(onDetach: () -> Unit) {
        val current = session
        if (current == null || current.isClosed) {
            onDetach()
            return
        }
        current.attachRenderer(onDetach)
    }

    fun detachRenderer() {
        session?.detachRenderer()
    }

    fun setVisible(visible: Boolean) {
        session?.setVisible(visible)
    }

    fun allowImagesOnce() {
        val ready = stateFlow.value as? DetailUiState.Ready ?: return
        imagePolicy.allowOnce(ready.sessionId)
        stateFlow.value = ready.copy(images = ready.images.copy(allowed = true), reloadToken = ready.reloadToken + 1)
    }

    /** Called only after the user confirmed the exact address in [ImageConsentDialog]. */
    fun allowSenderConfirmed(address: String) {
        val ready = stateFlow.value as? DetailUiState.Ready ?: return
        val sender = ready.images.uniqueSender ?: return
        val confirmed = runCatching { normalizeSenderAddress(address.trim()) }.getOrNull()
        if (confirmed != sender) return
        viewModelScope.launch {
            try {
                imagePermissionStore.allow(sender)
                imagePolicy.allowOnce(ready.sessionId)
                stateFlow.update { current ->
                    (current as? DetailUiState.Ready)?.let {
                        it.copy(images = it.images.copy(allowed = true, senderPersisted = true), reloadToken = it.reloadToken + 1)
                    } ?: current
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                eventChannel.send(DetailEvent.Message(failure.toUiError().messageRes))
            }
        }
    }

    fun openAttachment(ref: AttachmentRef) = runAttachment(ref) {
        val cached = attachmentRepository.obtain(key, ref)
        val uri = try {
            shareLeaseStore.grant(key, cached)
        } finally {
            cached.close()
        }
        eventChannel.send(DetailEvent.OpenAttachment(uri, cached.mimeType, ref))
    }

    /** No app can view the file: revoke the lease right away and let the user save instead. */
    fun noViewer(uri: Uri) {
        viewModelScope.launch { runCatching { shareLeaseStore.revoke(uri) } }
    }

    fun saveAttachment(ref: AttachmentRef, target: Uri) = runAttachment(ref) {
        eventChannel.send(DetailEvent.Message(saveMessage(attachmentExporter.save(key, ref, target))))
    }

    fun saveEml(target: Uri) = runAttachment(null) {
        eventChannel.send(DetailEvent.Message(saveMessage(attachmentExporter.saveEml(key, target))))
    }

    fun dismissTooLarge() {
        tooLargeFlow.value = null
    }

    private fun runAttachment(ref: AttachmentRef?, block: suspend () -> Unit) {
        val busyKey = ref?.stableKey() ?: EML_KEY
        if (busyKey in busyFlow.value) return
        viewModelScope.launch {
            busyFlow.update { it + busyKey }
            try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: AttachmentExceedsCacheLimitException) {
                tooLargeFlow.value = ref
            } catch (failure: Exception) {
                eventChannel.send(DetailEvent.Message(failure.toUiError().messageRes))
            } finally {
                busyFlow.update { it - busyKey }
            }
        }
    }

    private fun observePermission(sender: String) {
        permissionJob?.cancel()
        permissionJob = viewModelScope.launch {
            imagePermissionStore.allowed
                .map { allowed -> allowed.any { runCatching { normalizeSenderAddress(it) }.getOrNull() == sender } }
                .collect { persisted ->
                    val ready = stateFlow.value as? DetailUiState.Ready ?: return@collect
                    if (ready.images.senderPersisted && !persisted) {
                        // Revoked from settings while reading: wait for the policy to drop it, then re-render.
                        var attempts = 0
                        while (attempts < REVOKE_SETTLE_ATTEMPTS && imagePolicy.isPersistedAllowed(sender)) {
                            delay(REVOKE_SETTLE_DELAY_MILLIS)
                            attempts++
                        }
                        stateFlow.update { current ->
                            (current as? DetailUiState.Ready)?.let {
                                it.copy(
                                    images = it.images.copy(
                                        senderPersisted = false,
                                        allowed = imagePolicy.isAllowed(it.sessionId, sender),
                                    ),
                                    reloadToken = it.reloadToken + 1,
                                )
                            } ?: current
                        }
                    } else if (ready.images.senderPersisted != persisted) {
                        stateFlow.value = ready.copy(images = ready.images.copy(senderPersisted = persisted))
                    }
                }
        }
    }

    private fun currentSummary(): MailSummary? = stateFlow.value.summary ?: initialSummary

    override fun onCleared() {
        permissionJob?.cancel()
        session?.close()
        session = null
    }

    private companion object {
        const val EML_KEY = "eml"
        const val REVOKE_SETTLE_ATTEMPTS = 20
        const val REVOKE_SETTLE_DELAY_MILLIS = 50L

        fun saveMessage(result: SaveResult): Int = when (result) {
            SaveResult.SAVED -> R.string.attachment_saved
            SaveResult.CANCELLED -> R.string.attachment_save_cancelled
            SaveResult.FAILED -> R.string.attachment_save_failed
        }
    }
}
