package moe.flinty.oamail.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import moe.flinty.oamail.R
import moe.flinty.oamail.cache.CacheUsage
import moe.flinty.oamail.cache.LimitChangePreview
import moe.flinty.oamail.cache.LimitChangeResult
import moe.flinty.oamail.cache.MIB
import moe.flinty.oamail.connection.ConnectionRepository
import moe.flinty.oamail.prefetch.PrefetchStatusSnapshot
import moe.flinty.oamail.state.Appearance
import moe.flinty.oamail.state.NumericInputError
import moe.flinty.oamail.state.ParsedInput
import moe.flinty.oamail.state.PrefetchPolicy
import moe.flinty.oamail.state.SettingsSnapshot
import moe.flinty.oamail.state.normalizeSenderAddress
import moe.flinty.oamail.state.parseCacheLimitMbInput
import moe.flinty.oamail.state.parsePositiveIntInput
import moe.flinty.oamail.state.parsePrefetchIntervalMinutesInput
import moe.flinty.oamail.state.parsePrefetchMaxMimeMbInput
import moe.flinty.oamail.ui.IdentityServices
import moe.flinty.oamail.ui.SessionController
import moe.flinty.oamail.ui.connection.CertificateUi
import moe.flinty.oamail.ui.toUiError

/** Raw text of the prefetch form; validated with the same rules as the settings store. */
data class PrefetchForm(
    val enabled: Boolean,
    val days: String,
    val count: String,
    val maxMimeMb: String,
    val wifiOnly: Boolean,
    val intervalMinutes: String,
) {
    companion object {
        fun from(policy: PrefetchPolicy) = PrefetchForm(
            enabled = policy.enabled,
            days = policy.days.toString(),
            count = policy.count.toString(),
            maxMimeMb = policy.maxMimeMb.toString(),
            wifiOnly = policy.wifiOnly,
            intervalMinutes = policy.intervalMinutes.toString(),
        )
    }
}

data class PrefetchFormErrors(
    val days: Int? = null,
    val count: Int? = null,
    val maxMimeMb: Int? = null,
    val intervalMinutes: Int? = null,
) {
    val isEmpty: Boolean get() = days == null && count == null && maxMimeMb == null && intervalMinutes == null
}

/** Pending cache-limit change shown for confirmation; [repeated] after a stale preview. */
data class LimitConfirmation(val preview: LimitChangePreview, val repeated: Boolean)

data class StorageUiState(
    val usage: CacheUsage? = null,
    val busy: Boolean = false,
    val limitInputError: Int? = null,
    val confirmation: LimitConfirmation? = null,
)

sealed interface SettingsEvent {
    data class Message(val messageRes: Int, val args: List<Any> = emptyList()) : SettingsEvent
}

class SettingsViewModel(
    private val services: IdentityServices,
    private val connectionRepository: ConnectionRepository,
    private val controller: SessionController,
) : ViewModel() {
    val settings: StateFlow<SettingsSnapshot?> = services.settingsRepository.observe()
        .catch { /* keep the last value; the page shows a retry-free read-only state */ }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val prefetchStatus: StateFlow<PrefetchStatusSnapshot?> = services.prefetchStatus
        .catch { }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val allowedSenders: StateFlow<Set<String>> = services.imagePermissionStore.allowed
        .catch { emit(emptySet()) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    private val storageFlow = MutableStateFlow(StorageUiState())
    val storage: StateFlow<StorageUiState> = storageFlow.asStateFlow()

    private val certificateFlow = MutableStateFlow<CertificateUi?>(null)
    val certificate: StateFlow<CertificateUi?> = certificateFlow.asStateFlow()

    private val prefetchErrorsFlow = MutableStateFlow(PrefetchFormErrors())
    val prefetchErrors: StateFlow<PrefetchFormErrors> = prefetchErrorsFlow.asStateFlow()

    private val removingFlow = MutableStateFlow(false)
    val removing: StateFlow<Boolean> = removingFlow.asStateFlow()

    private val eventChannel = Channel<SettingsEvent>(Channel.BUFFERED)
    val events: Flow<SettingsEvent> = eventChannel.receiveAsFlow()

    val identity = services.identity

    fun refreshUsage() {
        viewModelScope.launch {
            val usage = runCatching { services.cacheUsage() }.getOrNull()
            storageFlow.update { it.copy(usage = usage ?: it.usage) }
        }
    }

    fun refreshCertificate() {
        viewModelScope.launch {
            val summary = runCatching { connectionRepository.savedCertificateSummary() }.getOrNull()
            certificateFlow.value = summary?.let { CertificateUi("", it.subject, it.issuer, it.notBefore, it.notAfter) }
        }
    }

    /** Step 1: validate and preview; nothing changes until [confirmLimitChange]. */
    fun requestLimitChange(rawMb: String) {
        val policy = settings.value?.prefetch ?: PrefetchPolicy()
        when (val parsed = parseCacheLimitMbInput(rawMb, policy)) {
            is ParsedInput.Invalid -> storageFlow.update { it.copy(limitInputError = numericError(parsed.error, isCacheLimit = true)) }
            is ParsedInput.Valid -> runStorage {
                val preview = services.cacheMaintenance.previewLimit(parsed.value)
                if (preview.prefetchLimitConflict) {
                    storageFlow.update { it.copy(limitInputError = R.string.input_exceeds_budget_cache) }
                } else {
                    storageFlow.update { it.copy(limitInputError = null, confirmation = LimitConfirmation(preview, repeated = false)) }
                }
            }
        }
    }

    fun clearLimitError() {
        storageFlow.update { it.copy(limitInputError = null) }
    }

    fun cancelLimitChange() {
        storageFlow.update { it.copy(confirmation = null) }
    }

    /** Step 2: apply the confirmed preview; a stale preview is recomputed and confirmed again. */
    fun confirmLimitChange() {
        val pending = storageFlow.value.confirmation ?: return
        storageFlow.update { it.copy(confirmation = null) }
        runStorage {
            when (services.cacheMaintenance.applyLimit(pending.preview, confirmed = true)) {
                LimitChangeResult.APPLIED -> message(R.string.storage_limit_applied)
                LimitChangeResult.STALE_PREVIEW -> {
                    val fresh = services.cacheMaintenance.previewLimit(pending.preview.requestedBytes)
                    storageFlow.update { it.copy(confirmation = LimitConfirmation(fresh, repeated = true)) }
                }
                LimitChangeResult.NEEDS_CLOSE_READERS -> message(R.string.storage_limit_needs_close)
                LimitChangeResult.INSUFFICIENT_SPACE -> message(R.string.storage_limit_insufficient)
                LimitChangeResult.PREFETCH_LIMIT_CONFLICT -> message(R.string.input_exceeds_budget_cache)
            }
        }
    }

    fun clearAttachments() = runStorage {
        val result = services.cacheMaintenance.clearAttachments()
        message(
            R.string.storage_attachments_cleared,
            listOf(bytesInMb(result.reclaimedBytes), bytesInMb(result.embeddedBytesNotReclaimable)),
        )
    }

    fun clearMailCache() = runStorage {
        services.cacheMaintenance.clearMailCache()
        message(R.string.storage_all_cleared)
    }

    fun savePrefetch(form: PrefetchForm) {
        val limit = settings.value?.cacheLimitBytes ?: return
        val days = parsePositiveIntInput(form.days)
        val count = parsePositiveIntInput(form.count)
        val size = parsePrefetchMaxMimeMbInput(form.maxMimeMb, limit)
        val interval = parsePrefetchIntervalMinutesInput(form.intervalMinutes)
        val errors = PrefetchFormErrors(
            days = (days as? ParsedInput.Invalid)?.let { numericError(it.error) },
            count = (count as? ParsedInput.Invalid)?.let { numericError(it.error) },
            maxMimeMb = (size as? ParsedInput.Invalid)?.let { numericError(it.error) },
            intervalMinutes = (interval as? ParsedInput.Invalid)?.let { numericError(it.error, isInterval = true) },
        )
        prefetchErrorsFlow.value = errors
        if (!errors.isEmpty) return
        val policy = PrefetchPolicy(
            enabled = form.enabled,
            days = (days as ParsedInput.Valid).value,
            count = (count as ParsedInput.Valid).value,
            maxMimeMb = (size as ParsedInput.Valid).value,
            wifiOnly = form.wifiOnly,
            intervalMinutes = (interval as ParsedInput.Valid).value,
        )
        viewModelScope.launch {
            try {
                services.settingsRepository.updatePrefetch(policy)
                message(R.string.prefetch_saved)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                message(failure.toUiError().messageRes)
            }
        }
    }

    fun updateAppearance(appearance: Appearance) {
        viewModelScope.launch {
            try {
                services.settingsRepository.updateAppearance(appearance)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                message(failure.toUiError().messageRes)
            }
        }
    }

    fun revokeSender(sender: String) {
        viewModelScope.launch {
            try {
                services.imagePermissionStore.revoke(normalizeSenderAddress(sender))
                message(R.string.images_revoked)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                message(failure.toUiError().messageRes)
            }
        }
    }

    /** Called only after the second confirmation. */
    fun removeConnection() {
        if (removingFlow.value) return
        viewModelScope.launch {
            removingFlow.value = true
            try {
                connectionRepository.remove(confirm = true)
                controller.connectionRemoved()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                message(failure.toUiError().messageRes)
            } finally {
                removingFlow.value = false
            }
        }
    }

    private fun runStorage(block: suspend () -> Unit) {
        if (storageFlow.value.busy) return
        viewModelScope.launch {
            storageFlow.update { it.copy(busy = true) }
            try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                message(failure.toUiError().messageRes)
            } finally {
                storageFlow.update { it.copy(busy = false, usage = runCatching { services.cacheUsage() }.getOrNull() ?: it.usage) }
            }
        }
    }

    private suspend fun message(res: Int, args: List<Any> = emptyList()) {
        eventChannel.send(SettingsEvent.Message(res, args))
    }

    companion object {
        fun bytesInMb(bytes: Long): String = String.format(java.util.Locale.ROOT, "%.1f", bytes.toDouble() / MIB)

        fun numericError(error: NumericInputError, isCacheLimit: Boolean = false, isInterval: Boolean = false): Int = when (error) {
            NumericInputError.EMPTY -> R.string.input_empty
            NumericInputError.NOT_AN_INTEGER -> R.string.input_not_integer
            NumericInputError.NOT_POSITIVE -> R.string.input_not_positive
            NumericInputError.OVERFLOW -> R.string.input_overflow
            NumericInputError.BELOW_MINIMUM -> when {
                isInterval -> R.string.input_interval_minimum
                isCacheLimit -> R.string.input_cache_minimum
                else -> R.string.input_below_minimum
            }
            NumericInputError.EXCEEDS_PREFETCH_BUDGET ->
                if (isCacheLimit) R.string.input_exceeds_budget_cache else R.string.input_exceeds_budget
        }
    }
}
