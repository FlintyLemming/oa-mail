package moe.flinty.oamail.prefetch

import androidx.room.withTransaction
import java.time.DateTimeException
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.temporal.ChronoField
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.state.PrefetchResultEntity
import moe.flinty.oamail.state.UserStateDatabase

enum class PauseReason {
    DISABLED,
    NETWORK,
    BATTERY,
    STORAGE,
    BUDGET,
    AUTHENTICATION,
    CERTIFICATE,
    PARTIAL_SOURCES,
    SETTINGS_CHANGED,
    NONE,
}

data class PrefetchResult(
    val completed: Int,
    val skipped: Int,
    val failed: Int,
    val pauseReason: PauseReason,
    val lastSuccess: Instant?,
)

const val MAX_TRANSIENT_ATTEMPTS: Int = 3
const val INITIAL_BACKOFF_SECONDS: Long = 30L
const val MAX_BACKOFF_SECONDS: Long = 30L * 60L

data class PrefetchStatusSnapshot(
    val result: PrefetchResult,
    val notBefore: Instant? = null,
    val consecutiveTransientFailures: Int = 0,
    val authFailedEpoch: Long? = null,
    val updatedAt: Instant? = null,
) {
    val shouldScheduleRetry: Boolean
        get() = notBefore != null && consecutiveTransientFailures in 1 until MAX_TRANSIENT_ATTEMPTS
}

fun computeExponentialBackoff(failureCount: Int): Duration {
    require(failureCount >= 1) { "failureCount must be at least 1" }
    val shift = minOf(failureCount - 1, 10)
    val rawSeconds = try {
        Math.multiplyExact(INITIAL_BACKOFF_SECONDS, 1L shl shift)
    } catch (_: ArithmeticException) {
        MAX_BACKOFF_SECONDS
    }
    return Duration.ofSeconds(minOf(MAX_BACKOFF_SECONDS, rawSeconds))
}

private val RFC_850_FORMATTER: DateTimeFormatter = DateTimeFormatterBuilder()
    .parseCaseInsensitive()
    .appendPattern("EEEE, dd-MMM-")
    .appendValueReduced(ChronoField.YEAR, 2, 2, 1970)
    .appendPattern(" HH:mm:ss zzz")
    .toFormatter(Locale.US)

private val ASCTIME_FORMATTER: DateTimeFormatter = DateTimeFormatterBuilder()
    .parseCaseInsensitive()
    .appendPattern("EEE MMM ")
    .padNext(2)
    .appendValue(ChronoField.DAY_OF_MONTH)
    .appendPattern(" HH:mm:ss yyyy")
    .toFormatter(Locale.US)

/**
 * Parses an HTTP `Retry-After` header value according to RFC 7231 (both delta-seconds and
 * HTTP-date: IMF-fixdate, RFC 850, and asctime). Returns `null` when missing, malformed,
 * negative, overflowing, or strictly in the past relative to [now].
 */
fun parseRetryAfter(headerValue: String?, now: Instant): Instant? {
    val text = headerValue?.trim() ?: return null
    if (text.isEmpty()) return null
    if (text.all { it in '0'..'9' }) {
        val seconds = text.toLongOrNull() ?: return null
        return try {
            now.plusSeconds(seconds)
        } catch (_: DateTimeException) {
            null
        } catch (_: ArithmeticException) {
            null
        }
    }
    val parsed = parseHttpDate(text) ?: return null
    return parsed.takeUnless { it.isBefore(now) }
}

private fun parseHttpDate(text: String): Instant? {
    runCatching {
        return ZonedDateTime.parse(text, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()
    }
    runCatching {
        return ZonedDateTime.parse(text, RFC_850_FORMATTER).toInstant()
    }
    runCatching {
        return LocalDateTime.parse(text, ASCTIME_FORMATTER).toInstant(ZoneOffset.UTC)
    }
    return null
}

interface PrefetchResultStore {
    fun observe(): Flow<PrefetchStatusSnapshot>
    suspend fun read(): PrefetchStatusSnapshot
    suspend fun save(snapshot: PrefetchStatusSnapshot)
}

class DefaultPrefetchResultStore(
    val identity: IdentityKey,
    private val database: UserStateDatabase,
) : PrefetchResultStore {
    private val dao = database.prefetchResultDao()

    override fun observe(): Flow<PrefetchStatusSnapshot> = dao.observe()
        .map { entity -> (entity ?: PrefetchResultEntity()).toSnapshot() }
        .distinctUntilChanged()

    override suspend fun read(): PrefetchStatusSnapshot = withContext(Dispatchers.IO) {
        (dao.get() ?: PrefetchResultEntity()).toSnapshot()
    }

    override suspend fun save(snapshot: PrefetchStatusSnapshot) {
        withContext(Dispatchers.IO) {
            database.withTransaction {
                dao.upsert(snapshot.toEntity())
            }
        }
    }

    override fun toString(): String = "DefaultPrefetchResultStore(redacted)"

    private companion object {
        fun PrefetchResultEntity.toSnapshot(): PrefetchStatusSnapshot = PrefetchStatusSnapshot(
            result = PrefetchResult(
                completed = completed,
                skipped = skipped,
                failed = failed,
                pauseReason = runCatching { PauseReason.valueOf(pauseReason) }.getOrDefault(PauseReason.NONE),
                lastSuccess = lastSuccessMillis?.let(Instant::ofEpochMilli),
            ),
            notBefore = notBeforeMillis?.let(Instant::ofEpochMilli),
            consecutiveTransientFailures = consecutiveTransientFailures,
            authFailedEpoch = authFailedEpoch,
            updatedAt = updatedAtMillis?.let(Instant::ofEpochMilli),
        )

        fun PrefetchStatusSnapshot.toEntity(): PrefetchResultEntity = PrefetchResultEntity(
            id = 1,
            completed = result.completed,
            skipped = result.skipped,
            failed = result.failed,
            pauseReason = result.pauseReason.name,
            lastSuccessMillis = result.lastSuccess?.toEpochMilli(),
            notBeforeMillis = notBefore?.toEpochMilli(),
            consecutiveTransientFailures = consecutiveTransientFailures,
            authFailedEpoch = authFailedEpoch,
            updatedAtMillis = updatedAt?.toEpochMilli(),
        )
    }
}
