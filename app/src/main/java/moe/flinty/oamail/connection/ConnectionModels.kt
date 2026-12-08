package moe.flinty.oamail.connection

import java.time.Instant
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.IdentityKey
import okhttp3.HttpUrl

data class SavedConnection(
    val identity: IdentityKey,
    val baseline: Instant,
    val deviceClockFallback: Boolean,
    val credentialRecord: String,
    val certificateRecord: String?,
)

class DraftHandle internal constructor(val id: String)

class CertificateSummary internal constructor(
    val subject: String,
    val issuer: String,
    val notBefore: Instant,
    val notAfter: Instant,
) {
    override fun equals(other: Any?): Boolean = other is CertificateSummary &&
        subject == other.subject &&
        issuer == other.issuer &&
        notBefore == other.notBefore &&
        notAfter == other.notAfter

    override fun hashCode(): Int {
        var result = subject.hashCode()
        result = 31 * result + issuer.hashCode()
        result = 31 * result + notBefore.hashCode()
        result = 31 * result + notAfter.hashCode()
        return result
    }

    override fun toString(): String = "CertificateSummary(redacted)"
}

class DraftSummary internal constructor(
    val handle: DraftHandle,
    val revision: Long,
    val apiBase: String,
    val hasToken: Boolean,
    val certificate: CertificateOption?,
)

enum class Capability { AVAILABLE, DENIED, UNVERIFIED }

data class ConnectionCapabilities(val sources: Capability, val archive: Capability, val search: Capability)

class ConnectionDraft internal constructor(
    internal val draftId: String,
    internal val revision: Long,
    internal val apiBase: HttpUrl,
    internal val token: String,
    internal val tls: TlsIdentity?,
) {
    init {
        require(apiBase == normalizeApiBase(apiBase.toString())) { "Invalid connection draft" }
    }
}

class VerifiedConnection internal constructor(
    val draftId: String,
    val revision: Long,
    val identity: IdentityKey,
    val capabilities: ConnectionCapabilities,
    val baselineCandidate: Instant,
    val deviceClockFallback: Boolean,
    val sourcesFailure: AppFailure? = null,
    val archiveFailure: AppFailure? = null,
    val searchFailure: AppFailure? = null,
)
