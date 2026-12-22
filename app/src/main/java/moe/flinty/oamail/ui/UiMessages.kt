package moe.flinty.oamail.ui

import android.content.res.Resources
import androidx.annotation.StringRes
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlinx.coroutines.CancellationException
import moe.flinty.oamail.R
import moe.flinty.oamail.cache.MIB
import moe.flinty.oamail.connection.ConfirmationRequiredException
import moe.flinty.oamail.connection.ConnectionBusyException
import moe.flinty.oamail.connection.Pkcs12Failure
import moe.flinty.oamail.connection.Pkcs12ImportException
import moe.flinty.oamail.connection.StaleSessionException
import moe.flinty.oamail.connection.StaleVerificationException
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.LimitCause
import moe.flinty.oamail.mail.MailDeleteFailureReason
import moe.flinty.oamail.mail.RemotePullStatus

/** Maps the redacted error classification to user-facing text. Never includes server bodies or URLs. */
@StringRes
fun failureMessage(failure: AppFailure?): Int = when (failure) {
    AppFailure.Network -> R.string.error_network
    AppFailure.ServerTls -> R.string.error_server_tls
    AppFailure.ClientTlsUncertain -> R.string.error_client_tls
    AppFailure.Authentication -> R.string.error_authentication
    AppFailure.CapabilityDenied -> R.string.error_capability_denied
    AppFailure.ResourceUnconfirmed -> R.string.error_resource_unconfirmed
    AppFailure.Gateway -> R.string.error_gateway
    AppFailure.Redirect -> R.string.error_redirect
    is AppFailure.RateLimited -> R.string.error_rate_limited
    AppFailure.Server -> R.string.error_server
    AppFailure.Limit -> R.string.error_limit
    AppFailure.CorruptContent -> R.string.error_corrupt
    AppFailure.Storage -> R.string.error_storage
    AppFailure.KeyUnavailable -> R.string.error_key_unavailable
    null -> R.string.error_unknown
}

/** Maps a redacted server delete failure classification to user-facing copy. */
@StringRes
fun mailDeleteFailureMessage(reason: MailDeleteFailureReason): Int = when (reason) {
    MailDeleteFailureReason.DELETION_DISABLED_OR_BLOCKED -> R.string.mail_delete_error_disabled
    MailDeleteFailureReason.PERMISSION_DENIED_OR_LEGAL_HOLD -> R.string.mail_delete_error_forbidden
    MailDeleteFailureReason.AUTH_FAILED -> R.string.mail_delete_error_auth
    MailDeleteFailureReason.RATE_LIMITED -> R.string.error_rate_limited
    MailDeleteFailureReason.NETWORK -> R.string.mail_delete_error_network
    MailDeleteFailureReason.SERVER_ERROR -> R.string.mail_delete_error_server
    MailDeleteFailureReason.OTHER -> R.string.mail_delete_error_other
}

/** Maps a redacted remote force-sync failure outcome to user-facing copy. */
@StringRes
fun remotePullFailureMessage(status: RemotePullStatus, failure: AppFailure? = null): Int = when (status) {
    RemotePullStatus.PERMISSION_DENIED -> R.string.sync_pull_error_permission_denied
    RemotePullStatus.RATE_LIMITED -> R.string.sync_pull_error_rate_limited
    RemotePullStatus.AUTH_REQUIRED -> R.string.error_authentication
    RemotePullStatus.OFFLINE -> R.string.sync_pull_error_offline
    RemotePullStatus.FAILED -> failureMessage(failure)
    else -> R.string.error_unknown
}

@StringRes
fun pkcs12Message(failure: Pkcs12Failure): Int = when (failure) {
    Pkcs12Failure.WrongPassword -> R.string.cert_error_wrong_password
    Pkcs12Failure.NoPrivateKey -> R.string.cert_error_no_private_key
    Pkcs12Failure.Expired -> R.string.cert_error_expired
    Pkcs12Failure.NotYetValid -> R.string.cert_error_not_yet_valid
    Pkcs12Failure.Corrupt -> R.string.cert_error_corrupt
    Pkcs12Failure.Unsuitable -> R.string.cert_error_unsuitable
    Pkcs12Failure.AliasNotFound -> R.string.cert_error_alias
    Pkcs12Failure.TooLarge -> R.string.cert_error_too_large
    Pkcs12Failure.ReadFailed -> R.string.cert_error_read
}

/** Redacted classification of any failure surfaced to a screen. */
data class UiError(
    @param:StringRes val messageRes: Int,
    val failure: AppFailure? = null,
    val limitCause: LimitCause = LimitCause.UNSPECIFIED,
)

fun Throwable.toUiError(): UiError {
    if (this is CancellationException) throw this
    return when (this) {
        is AppFailureException -> {
            val res = if (failure == AppFailure.Limit && limitCause == LimitCause.CACHE_BUDGET) {
                R.string.error_limit_cache_budget
            } else {
                failureMessage(failure)
            }
            UiError(res, failure, limitCause)
        }
        is Pkcs12ImportException -> UiError(pkcs12Message(failure))
        is StaleSessionException -> UiError(R.string.error_stale_session)
        is StaleVerificationException -> UiError(R.string.error_stale_verification)
        is ConnectionBusyException -> UiError(R.string.error_busy)
        is ConfirmationRequiredException -> UiError(R.string.error_confirmation_required)
        is IllegalArgumentException -> UiError(R.string.error_invalid_input)
        else -> UiError(R.string.error_unknown)
    }
}

private val TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)
private val FULL_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT)

/** Compact list time label in the device zone (display only; filters use UTC dates). */
fun formatListTime(resources: Resources, instant: Instant?, now: Instant = Instant.now(), zone: ZoneId = ZoneId.systemDefault()): String {
    if (instant == null) return resources.getString(R.string.time_unknown)
    val local = instant.atZone(zone)
    val today = now.atZone(zone).toLocalDate()
    val date = local.toLocalDate()
    return when {
        date == today -> TIME_FORMAT.format(local)
        date.year == today.year && ChronoUnit.DAYS.between(date, today) in 0..366 ->
            resources.getString(R.string.time_month_day, date.monthValue, date.dayOfMonth)
        else -> resources.getString(R.string.time_year_month_day, date.year, date.monthValue, date.dayOfMonth)
    }
}

fun formatFullTime(instant: Instant?, zone: ZoneId = ZoneId.systemDefault()): String? =
    instant?.let { FULL_FORMAT.format(it.atZone(zone)) }

/** Binary units: 1 MB = 1,048,576 bytes, as stated on the storage page. */
fun formatBytes(resources: Resources, bytes: Long?): String {
    if (bytes == null || bytes < 0) return resources.getString(R.string.size_unknown)
    return when {
        bytes >= MIB -> resources.getString(R.string.size_mb, bytes.toDouble() / MIB)
        bytes >= 1_024L -> resources.getString(R.string.size_kb, bytes.toDouble() / 1_024.0)
        else -> resources.getString(R.string.size_bytes, bytes)
    }
}
