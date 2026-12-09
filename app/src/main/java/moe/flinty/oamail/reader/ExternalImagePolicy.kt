package moe.flinty.oamail.reader

import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import moe.flinty.oamail.state.ImagePermissionStore
import moe.flinty.oamail.state.normalizeSenderAddress

/**
 * Default-deny consent policy for loading external HTTPS images.
 *
 * - Persistent permissions come strictly from [ImagePermissionStore.allowed] and match ONLY a
 *   unique, normalized sender mailbox (exact local part + normalized domain). Multi-From or
 *   missing-From messages pass `uniqueSender = null` and can never use persistent consent.
 * - One-time session consent (`allowOnce`) lives strictly in process memory for a single
 *   reading session ID and is cleared on [close].
 */
class ExternalImagePolicy(
    allowedSendersFlow: Flow<Set<String>>,
    scope: CoroutineScope,
    private val onSenderRevoked: (String) -> Unit = {},
) : Closeable {
    constructor(
        store: ImagePermissionStore,
        scope: CoroutineScope,
        onSenderRevoked: (String) -> Unit = {},
    ) : this(
        allowedSendersFlow = store.allowed,
        scope = scope,
        onSenderRevoked = onSenderRevoked,
    )

    private val persistedAllowed = AtomicReference<Set<String>>(emptySet())
    private val onceSessions = ConcurrentHashMap.newKeySet<String>()
    private val revocationListeners = ConcurrentHashMap.newKeySet<(String) -> Unit>()
    private val observerJob: Job

    init {
        observerJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            allowedSendersFlow.collect { rawAllowed ->
                val normalized = rawAllowed.mapNotNull { entry ->
                    runCatching { normalizeSenderAddress(entry.trim()) }.getOrNull()
                }.toSet()
                val previous = persistedAllowed.getAndSet(normalized)
                val revoked = previous - normalized
                for (sender in revoked) {
                    runCatching { onSenderRevoked(sender) }
                    for (listener in revocationListeners) {
                        runCatching { listener(sender) }
                    }
                }
            }
        }
    }

    internal fun addRevocationListener(listener: (String) -> Unit): Closeable {
        revocationListeners.add(listener)
        return Closeable { revocationListeners.remove(listener) }
    }

    fun allowOnce(sessionId: String) {
        require(sessionId.isNotBlank()) { "sessionId must not be blank" }
        onceSessions.add(sessionId)
    }

    fun isAllowed(sessionId: String, uniqueSender: String?): Boolean {
        if (sessionId.isBlank()) return false
        if (sessionId in onceSessions) return true
        return isPersistedAllowed(uniqueSender)
    }

    fun isPersistedAllowed(uniqueSender: String?): Boolean {
        if (uniqueSender.isNullOrBlank()) return false
        val normalized = runCatching { normalizeSenderAddress(uniqueSender.trim()) }.getOrNull()
            ?: return false
        return normalized in persistedAllowed.get()
    }

    fun close(sessionId: String) {
        onceSessions.remove(sessionId)
    }

    override fun close() {
        observerJob.cancel()
        onceSessions.clear()
        revocationListeners.clear()
    }

    override fun toString(): String = "ExternalImagePolicy(redacted)"

    companion object {
        /**
         * Returns the exact normalized sender address ONLY when the MIME `From` header identifies
         * a single unambiguous mailbox; returns `null` when absent, malformed, or multi-From.
         */
        fun extractUniqueSender(headers: MailHeaders): String? {
            if (headers.from.size != 1) return null
            val rawAddress = headers.from.single().address.trim()
            return runCatching { normalizeSenderAddress(rawAddress) }.getOrNull()
        }
    }
}
