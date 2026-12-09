package moe.flinty.oamail.state

import moe.flinty.oamail.cache.MIB
import moe.flinty.oamail.cache.prefetchCeiling

const val DEFAULT_PREFETCH_DAYS: Int = 7
const val DEFAULT_PREFETCH_COUNT: Int = 100
const val DEFAULT_PREFETCH_MAX_MIME_MB: Int = 5
const val DEFAULT_PREFETCH_INTERVAL_MINUTES: Long = 30L
const val MIN_PREFETCH_INTERVAL_MINUTES: Long = 15L
const val MIN_CACHE_LIMIT_MIB: Int = 2
const val MIN_CACHE_LIMIT_BYTES: Long = MIN_CACHE_LIMIT_MIB.toLong() * MIB

data class PrefetchPolicy(
    val enabled: Boolean = true,
    val days: Int = DEFAULT_PREFETCH_DAYS,
    val count: Int = DEFAULT_PREFETCH_COUNT,
    val maxMimeMb: Int = DEFAULT_PREFETCH_MAX_MIME_MB,
    val wifiOnly: Boolean = true,
    val intervalMinutes: Long = DEFAULT_PREFETCH_INTERVAL_MINUTES,
)

enum class ThemeMode {
    SYSTEM,
    LIGHT,
    DARK,
}

enum class ReadingDensity {
    COMPACT,
    COMFORTABLE,
}

data class Appearance(
    val theme: ThemeMode = ThemeMode.SYSTEM,
    val dynamicColor: Boolean = true,
    val density: ReadingDensity = ReadingDensity.COMPACT,
)

data class SettingsSnapshot(
    val prefetch: PrefetchPolicy,
    val appearance: Appearance,
    val cacheLimitBytes: Long,
    val revision: Long,
)

enum class NumericInputError {
    EMPTY,
    NOT_AN_INTEGER,
    NOT_POSITIVE,
    OVERFLOW,
    BELOW_MINIMUM,
    EXCEEDS_PREFETCH_BUDGET,
}

sealed interface ParsedInput<out T> {
    data class Valid<T>(val value: T) : ParsedInput<T>
    data class Invalid(val error: NumericInputError) : ParsedInput<Nothing>
}

fun PrefetchPolicy.maxMimeBytes(): Long {
    require(maxMimeMb > 0) { "Prefetch max MIME size must be positive" }
    return Math.multiplyExact(maxMimeMb.toLong(), MIB)
}

fun validatePolicy(policy: PrefetchPolicy, cacheLimitBytes: Long) {
    require(policy.days > 0) { "Prefetch days must be positive" }
    require(policy.count > 0) { "Prefetch count must be positive" }
    require(policy.maxMimeMb > 0) { "Prefetch max MIME size must be positive" }
    require(policy.intervalMinutes >= MIN_PREFETCH_INTERVAL_MINUTES) {
        "Prefetch interval must be at least $MIN_PREFETCH_INTERVAL_MINUTES minutes"
    }
    require(cacheLimitBytes >= MIN_CACHE_LIMIT_BYTES) {
        "Cache limit must be at least $MIN_CACHE_LIMIT_MIB MiB"
    }
    val maxMimeBytes = try {
        Math.multiplyExact(policy.maxMimeMb.toLong(), MIB)
    } catch (_: ArithmeticException) {
        throw IllegalArgumentException("Prefetch max MIME size overflows byte capacity")
    }
    require(maxMimeBytes <= prefetchCeiling(cacheLimitBytes)) {
        "Prefetch max MIME size exceeds 80% cache prefetch budget"
    }
}

fun isPrefetchCompatibleWithCacheLimit(policy: PrefetchPolicy, cacheLimitBytes: Long): Boolean {
    if (policy.maxMimeMb <= 0 || cacheLimitBytes <= 0L) return false
    val maxMimeBytes = try {
        Math.multiplyExact(policy.maxMimeMb.toLong(), MIB)
    } catch (_: ArithmeticException) {
        return false
    }
    return maxMimeBytes <= prefetchCeiling(cacheLimitBytes)
}

private val NEGATIVE_INTEGER_REGEX = Regex("-\\d+")
private val POSITIVE_OR_ZERO_INTEGER_REGEX = Regex("\\+?\\d+")

fun parsePositiveIntInput(raw: String): ParsedInput<Int> {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return ParsedInput.Invalid(NumericInputError.EMPTY)
    val parsed = trimmed.toIntOrNull()
    if (parsed != null) {
        return if (parsed > 0) {
            ParsedInput.Valid(parsed)
        } else {
            ParsedInput.Invalid(NumericInputError.NOT_POSITIVE)
        }
    }
    if (NEGATIVE_INTEGER_REGEX.matches(trimmed)) {
        return ParsedInput.Invalid(NumericInputError.NOT_POSITIVE)
    }
    if (POSITIVE_OR_ZERO_INTEGER_REGEX.matches(trimmed)) {
        return ParsedInput.Invalid(NumericInputError.OVERFLOW)
    }
    return ParsedInput.Invalid(NumericInputError.NOT_AN_INTEGER)
}

fun parsePositiveLongInput(raw: String): ParsedInput<Long> {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return ParsedInput.Invalid(NumericInputError.EMPTY)
    val parsed = trimmed.toLongOrNull()
    if (parsed != null) {
        return if (parsed > 0L) {
            ParsedInput.Valid(parsed)
        } else {
            ParsedInput.Invalid(NumericInputError.NOT_POSITIVE)
        }
    }
    if (NEGATIVE_INTEGER_REGEX.matches(trimmed)) {
        return ParsedInput.Invalid(NumericInputError.NOT_POSITIVE)
    }
    if (POSITIVE_OR_ZERO_INTEGER_REGEX.matches(trimmed)) {
        return ParsedInput.Invalid(NumericInputError.OVERFLOW)
    }
    return ParsedInput.Invalid(NumericInputError.NOT_AN_INTEGER)
}

fun parsePrefetchIntervalMinutesInput(raw: String): ParsedInput<Long> {
    val parsed = parsePositiveLongInput(raw)
    if (parsed !is ParsedInput.Valid) return parsed
    return if (parsed.value < MIN_PREFETCH_INTERVAL_MINUTES) {
        ParsedInput.Invalid(NumericInputError.BELOW_MINIMUM)
    } else {
        parsed
    }
}

fun parsePrefetchMaxMimeMbInput(raw: String, cacheLimitBytes: Long): ParsedInput<Int> {
    val parsed = parsePositiveIntInput(raw)
    if (parsed !is ParsedInput.Valid) return parsed
    val bytes = try {
        Math.multiplyExact(parsed.value.toLong(), MIB)
    } catch (_: ArithmeticException) {
        return ParsedInput.Invalid(NumericInputError.OVERFLOW)
    }
    if (cacheLimitBytes < MIN_CACHE_LIMIT_BYTES) {
        return ParsedInput.Invalid(NumericInputError.BELOW_MINIMUM)
    }
    return if (bytes > prefetchCeiling(cacheLimitBytes)) {
        ParsedInput.Invalid(NumericInputError.EXCEEDS_PREFETCH_BUDGET)
    } else {
        parsed
    }
}

fun parseCacheLimitMbInput(raw: String, currentPolicy: PrefetchPolicy): ParsedInput<Long> {
    val parsed = parsePositiveLongInput(raw)
    if (parsed !is ParsedInput.Valid) return parsed
    val limitBytes = try {
        Math.multiplyExact(parsed.value, MIB)
    } catch (_: ArithmeticException) {
        return ParsedInput.Invalid(NumericInputError.OVERFLOW)
    }
    if (limitBytes < MIN_CACHE_LIMIT_BYTES) {
        return ParsedInput.Invalid(NumericInputError.BELOW_MINIMUM)
    }
    if (!isPrefetchCompatibleWithCacheLimit(currentPolicy, limitBytes)) {
        return ParsedInput.Invalid(NumericInputError.EXCEEDS_PREFETCH_BUDGET)
    }
    return ParsedInput.Valid(limitBytes)
}
