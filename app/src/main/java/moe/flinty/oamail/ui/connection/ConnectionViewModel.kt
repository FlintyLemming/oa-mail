package moe.flinty.oamail.ui.connection

import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.io.InputStream
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.flinty.oamail.R
import moe.flinty.oamail.connection.Capability
import moe.flinty.oamail.connection.CertificateOption
import moe.flinty.oamail.connection.ConfirmationRequiredException
import moe.flinty.oamail.connection.ConnectionRepository
import moe.flinty.oamail.connection.DraftSummary
import moe.flinty.oamail.connection.VerifiedConnection
import moe.flinty.oamail.connection.normalizeApiBase
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.ui.SessionController
import moe.flinty.oamail.ui.UiError
import moe.flinty.oamail.ui.failureMessage
import moe.flinty.oamail.ui.toUiError

enum class TestStage { TLS, IDENTITY, SOURCES, READING, SEARCH }

enum class StageStatus { PASSED, FAILED, DENIED, UNVERIFIED, SKIPPED }

data class TestStageUi(
    val stage: TestStage,
    val status: StageStatus,
    @param:StringRes val detailRes: Int? = null,
)

/** Redacted certificate display data (no key material, no file name). */
data class CertificateUi(
    val alias: String,
    val subject: String,
    val issuer: String,
    val notBefore: Instant,
    val notAfter: Instant,
)

data class ConnectionUiState(
    val address: String = "",
    val tokenPresent: Boolean = false,
    val mtlsEnabled: Boolean = false,
    val certificateSummary: CertificateUi? = null,
    val testStages: List<TestStageUi> = emptyList(),
    val canCommit: Boolean = false,
    val error: UiError? = null,
    val requiresIdentityConfirmation: Boolean = false,
    val busy: Boolean = false,
    val editingExisting: Boolean = false,
    val testedUserId: String? = null,
    val showCertificateImport: Boolean = false,
    val aliasChoices: List<CertificateUi> = emptyList(),
    val certificateError: UiError? = null,
    val certificateBusy: Boolean = false,
)

sealed interface ConnectionEvent {
    /** The draft now holds the typed token; the screen must clear its input immediately. */
    data object TokenConsumed : ConnectionEvent

    /** Certificate import finished; the screen must clear the password field. */
    data object CertificateImported : ConnectionEvent
    data object Committed : ConnectionEvent
}

/**
 * Wizard state holder. Secrets never enter [state]: the token and P12 password stay in the
 * screen's short-lived input fields and are handed to the repository draft on demand.
 */
class ConnectionViewModel(
    private val repository: ConnectionRepository,
    private val controller: SessionController,
    private val currentIdentity: IdentityKey?,
    startWithCertificate: Boolean,
) : ViewModel() {
    private val stateFlow = MutableStateFlow(
        ConnectionUiState(
            address = currentIdentity?.apiBase.orEmpty(),
            editingExisting = currentIdentity != null,
            tokenPresent = currentIdentity != null,
            showCertificateImport = startWithCertificate,
        ),
    )
    val state: StateFlow<ConnectionUiState> = stateFlow.asStateFlow()

    private val eventChannel = Channel<ConnectionEvent>(Channel.BUFFERED)
    val events: Flow<ConnectionEvent> = eventChannel.receiveAsFlow()

    private var draft: DraftSummary? = null
    private var verified: VerifiedConnection? = null
    private var draftHasImportedCertificate = false

    init {
        if (currentIdentity != null) {
            viewModelScope.launch {
                runCatching { repository.savedCertificateSummary() }.getOrNull()?.let { saved ->
                    stateFlow.update {
                        it.copy(
                            mtlsEnabled = true,
                            certificateSummary = CertificateUi("", saved.subject, saved.issuer, saved.notBefore, saved.notAfter),
                        )
                    }
                }
            }
        }
    }

    fun onAddressChanged(address: String) {
        stateFlow.update { it.copy(address = address, error = null).invalidated() }
        verified = null
    }

    fun onMtlsChanged(enabled: Boolean) {
        if (enabled) {
            stateFlow.update { it.copy(mtlsEnabled = true).invalidated() }
            verified = null
            return
        }
        launchBusy {
            draft?.let { current ->
                if (current.certificate != null || state.value.certificateSummary != null) {
                    draft = repository.clearCertificate(current.handle.id)
                }
            }
            draftHasImportedCertificate = false
            stateFlow.update { it.copy(mtlsEnabled = false, certificateSummary = null).invalidated() }
            verified = null
            if (draft == null && state.value.editingExisting) {
                // Seed a draft without the saved certificate so the switch only changes the draft.
                draft = repository.createDraftFromSaved(apiBase = state.value.address, token = null, keepCertificate = false)
            }
        }
    }

    /** Opens certificate import after binding the current address / token into the draft. */
    fun openCertificateImport(tokenInput: String) {
        launchBusy {
            ensureDraft(tokenInput)
            stateFlow.update { it.copy(showCertificateImport = true, mtlsEnabled = true, certificateError = null) }
        }
    }

    fun closeCertificateImport() {
        stateFlow.update {
            it.copy(
                showCertificateImport = false,
                aliasChoices = emptyList(),
                certificateError = null,
                mtlsEnabled = it.certificateSummary != null,
            )
        }
    }

    /**
     * Reads the chosen PKCS#12. [password] is wiped before returning; copies handed to the
     * repository are wiped by it. [open] is invoked once per read (inspect / import).
     */
    fun importCertificate(open: () -> InputStream, password: CharArray, alias: String? = null) {
        val passwordCopy = password.copyOf()
        password.fill('\u0000')
        viewModelScope.launch {
            stateFlow.update { it.copy(certificateBusy = true, certificateError = null) }
            try {
                val current = draft ?: ensureDraft("")
                val chosen = alias ?: run {
                    val options = withContext(Dispatchers.IO) {
                        repository.inspectPkcs12(current.handle.id, open(), passwordCopy.copyOf())
                    }
                    if (options.size > 1) {
                        stateFlow.update { it.copy(aliasChoices = options.map(CertificateOption::toUi)) }
                        return@launch
                    }
                    options.single().alias
                }
                val updated = withContext(Dispatchers.IO) {
                    repository.importPkcs12(current.handle.id, open(), passwordCopy.copyOf(), chosen)
                }
                draft = updated
                draftHasImportedCertificate = true
                verified = null
                stateFlow.update {
                    it.copy(
                        certificateSummary = updated.certificate?.toUi(),
                        mtlsEnabled = true,
                        showCertificateImport = false,
                        aliasChoices = emptyList(),
                    ).invalidated()
                }
                eventChannel.trySend(ConnectionEvent.CertificateImported)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: MissingTokenException) {
                stateFlow.update { it.copy(certificateError = UiError(R.string.connection_token_required)) }
            } catch (_: java.io.FileNotFoundException) {
                stateFlow.update { it.copy(certificateError = UiError(R.string.cert_error_read)) }
            } catch (failure: Exception) {
                stateFlow.update { it.copy(certificateError = failure.toUiError()) }
            } finally {
                passwordCopy.fill('\u0000')
                stateFlow.update { it.copy(certificateBusy = false) }
            }
        }
    }

    /** Runs the layered test. The token input is consumed into the draft first. */
    fun testConnection(tokenInput: String) {
        launchBusy(clearStages = true) {
            if (state.value.mtlsEnabled && state.value.certificateSummary == null) {
                stateFlow.update { it.copy(error = UiError(R.string.connection_mtls_needs_certificate)) }
                return@launchBusy
            }
            val current = ensureDraft(tokenInput)
            val result = try {
                repository.test(current.handle.id)
            } catch (failure: AppFailureException) {
                stateFlow.update { it.copy(testStages = stagesForFailure(failure.failure), canCommit = false) }
                return@launchBusy
            }
            verified = result
            stateFlow.update {
                it.copy(
                    testStages = stagesFor(result),
                    canCommit = result.capabilities.sources != Capability.DENIED &&
                        result.capabilities.archive != Capability.DENIED,
                    testedUserId = result.identity.userId,
                )
            }
        }
    }

    fun commit() {
        val ticket = verified ?: return
        launchBusy {
            try {
                repository.commit(ticket, confirmIdentityChange = false)
            } catch (_: ConfirmationRequiredException) {
                stateFlow.update { it.copy(requiresIdentityConfirmation = true) }
                return@launchBusy
            }
            draft = null
            eventChannel.trySend(ConnectionEvent.Committed)
            controller.connectionCommitted()
        }
    }

    fun confirmIdentityChange() {
        val ticket = verified ?: return
        stateFlow.update { it.copy(requiresIdentityConfirmation = false) }
        draft = null
        controller.commitIdentityChange { repository.commit(ticket, confirmIdentityChange = true) }
    }

    fun cancelIdentityChange() {
        stateFlow.update { it.copy(requiresIdentityConfirmation = false) }
    }

    fun dismissError() {
        stateFlow.update { it.copy(error = null) }
    }

    private suspend fun ensureDraft(tokenInput: String): DraftSummary {
        val address = state.value.address.trim()
        val current = draft
        val result = when {
            current == null && state.value.editingExisting -> repository.createDraftFromSaved(
                apiBase = address,
                token = tokenInput.takeIf { it.isNotEmpty() },
                keepCertificate = state.value.mtlsEnabled,
            )
            current == null -> {
                if (tokenInput.isEmpty()) throw MissingTokenException()
                repository.createDraft(address, tokenInput)
            }
            tokenInput.isNotEmpty() -> repository.updateDraft(current.handle.id, address, tokenInput)
            sameBase(address, current.apiBase) -> current
            state.value.editingExisting && !draftHasImportedCertificate -> {
                repository.discardDraft(current.handle.id)
                repository.createDraftFromSaved(apiBase = address, token = null, keepCertificate = state.value.mtlsEnabled)
            }
            else -> throw MissingTokenException()
        }
        if (tokenInput.isNotEmpty()) eventChannel.trySend(ConnectionEvent.TokenConsumed)
        draft = result
        stateFlow.update { it.copy(tokenPresent = result.hasToken) }
        return result
    }

    private fun sameBase(address: String, draftBase: String): Boolean =
        runCatching { normalizeApiBase(address).toString() == draftBase }.getOrDefault(false)

    private fun launchBusy(clearStages: Boolean = false, block: suspend () -> Unit) {
        if (state.value.busy) return
        viewModelScope.launch {
            stateFlow.update {
                it.copy(busy = true, error = null, testStages = if (clearStages) emptyList() else it.testStages)
            }
            try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: MissingTokenException) {
                stateFlow.update { it.copy(error = UiError(R.string.connection_token_required)) }
            } catch (failure: Exception) {
                stateFlow.update { it.copy(error = failure.toUiError()) }
            } finally {
                stateFlow.update { it.copy(busy = false) }
            }
        }
    }

    override fun onCleared() {
        val pending = draft?.handle?.id ?: return
        draft = null
        // Drop the in-memory draft (token / key) even though viewModelScope is already cancelled.
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch(NonCancellable) {
            runCatching { repository.discardDraft(pending) }
        }
    }

    private class MissingTokenException : IllegalStateException("Token required")

    private fun ConnectionUiState.invalidated() = copy(testStages = emptyList(), canCommit = false, testedUserId = null)
}

internal fun CertificateOption.toUi() = CertificateUi(alias, subject, issuer, notBefore, notAfter)

internal fun stagesForFailure(failure: AppFailure): List<TestStageUi> {
    val failedStage = when (failure) {
        AppFailure.Network, AppFailure.ServerTls, AppFailure.ClientTlsUncertain -> TestStage.TLS
        else -> TestStage.IDENTITY
    }
    return TestStage.entries.map { stage ->
        when {
            stage.ordinal < failedStage.ordinal -> TestStageUi(stage, StageStatus.PASSED)
            stage == failedStage -> TestStageUi(stage, StageStatus.FAILED, failureMessage(failure))
            else -> TestStageUi(stage, StageStatus.SKIPPED)
        }
    }
}

internal fun stagesFor(result: VerifiedConnection): List<TestStageUi> {
    fun capabilityStage(stage: TestStage, capability: Capability, failure: AppFailure?, @StringRes unverified: Int) =
        when (capability) {
            Capability.AVAILABLE -> TestStageUi(stage, StageStatus.PASSED)
            Capability.DENIED -> TestStageUi(stage, StageStatus.DENIED, failure?.let(::failureMessage))
            Capability.UNVERIFIED -> if (failure == null) {
                TestStageUi(stage, StageStatus.UNVERIFIED, unverified)
            } else {
                TestStageUi(stage, StageStatus.FAILED, failureMessage(failure))
            }
        }
    return listOf(
        TestStageUi(TestStage.TLS, StageStatus.PASSED),
        TestStageUi(TestStage.IDENTITY, StageStatus.PASSED),
        capabilityStage(TestStage.SOURCES, result.capabilities.sources, result.sourcesFailure, R.string.stage_unverified),
        capabilityStage(TestStage.READING, result.capabilities.archive, result.archiveFailure, R.string.stage_no_mail),
        capabilityStage(TestStage.SEARCH, result.capabilities.search, result.searchFailure, R.string.stage_unverified),
    )
}
