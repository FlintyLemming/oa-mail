package moe.flinty.oamail.core

import java.io.IOException
import java.time.Instant

sealed interface AppFailure {
    data object Network : AppFailure
    data object ServerTls : AppFailure
    data object ClientTlsUncertain : AppFailure
    data object Authentication : AppFailure
    data object CapabilityDenied : AppFailure
    data object ResourceUnconfirmed : AppFailure
    data object Gateway : AppFailure
    data object Redirect : AppFailure
    data class RateLimited(val retryAt: Instant?) : AppFailure
    data object Server : AppFailure
    data object Limit : AppFailure
    data object CorruptContent : AppFailure
    data object Storage : AppFailure
    data object KeyUnavailable : AppFailure
}

enum class LimitCause {
    UNSPECIFIED,
    CONTENT_SIZE,
    CACHE_BUDGET,
}

class AppFailureException(
    val failure: AppFailure,
    val limitCause: LimitCause = LimitCause.UNSPECIFIED,
) : IOException(failure.toString())
