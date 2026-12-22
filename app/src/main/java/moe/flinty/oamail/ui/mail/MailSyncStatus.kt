package moe.flinty.oamail.ui.mail

import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.mail.MailSummary
import moe.flinty.oamail.mail.RemotePullProgress
import moe.flinty.oamail.mail.SearchScope
import moe.flinty.oamail.ui.UiError

enum class SyncTriggerSource {
    AUTO,
    MANUAL,
    NETWORK_RECOVERY,
}

sealed interface MailSyncStatus {
    val lastSyncedAtMillis: Long?

    data class Syncing(
        val source: SyncTriggerSource,
        override val lastSyncedAtMillis: Long?,
        val remotePull: RemotePullProgress? = null,
    ) : MailSyncStatus

    data class Synced(
        val syncedAtMillis: Long,
        val recent: Boolean,
    ) : MailSyncStatus {
        override val lastSyncedAtMillis: Long
            get() = syncedAtMillis
    }

    data class PartialFailure(
        val failedCount: Int,
        override val lastSyncedAtMillis: Long?,
    ) : MailSyncStatus

    data class Offline(
        override val lastSyncedAtMillis: Long?,
    ) : MailSyncStatus

    data class AuthRequired(
        override val lastSyncedAtMillis: Long?,
    ) : MailSyncStatus

    data class Error(
        val error: UiError,
        override val lastSyncedAtMillis: Long?,
    ) : MailSyncStatus
}

enum class QuickSearchFallbackReason {
    OFFLINE,
    ONLINE_DENIED,
    USER_SELECTED,
}

data class QuickSearchState(
    val inputText: String = "",
    val submittedKeywords: String = "",
    val active: Boolean = false,
    val scope: SearchScope = SearchScope.ONLINE,
    val fallbackReason: QuickSearchFallbackReason? = null,
    val results: List<MailSummary> = emptyList(),
    val estimatedTotal: Long = 0L,
    val loading: Boolean = false,
    val loadingMore: Boolean = false,
    val endReached: Boolean = true,
    val error: UiError? = null,
    val onlineDenied: Boolean = false,
)

internal fun MailSyncStatus.isEligibleForNetworkAutoRetry(): Boolean = when (this) {
    is MailSyncStatus.Offline -> true
    is MailSyncStatus.PartialFailure -> true
    is MailSyncStatus.Error -> when (error.failure) {
        AppFailure.Network,
        AppFailure.Server,
        AppFailure.Gateway,
        is AppFailure.RateLimited -> true
        else -> false
    }
    is MailSyncStatus.AuthRequired,
    is MailSyncStatus.Syncing,
    is MailSyncStatus.Synced -> false
}
