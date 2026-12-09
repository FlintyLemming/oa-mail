package moe.flinty.oamail.prefetch

import moe.flinty.oamail.cache.LimitChangeResult
import moe.flinty.oamail.cache.MIB
import moe.flinty.oamail.cache.prefetchCeiling
import moe.flinty.oamail.state.Appearance
import moe.flinty.oamail.state.MIN_CACHE_LIMIT_BYTES
import moe.flinty.oamail.state.NumericInputError
import moe.flinty.oamail.state.ParsedInput
import moe.flinty.oamail.state.PrefetchPolicy
import moe.flinty.oamail.state.ReadingDensity
import moe.flinty.oamail.state.SettingsSnapshot
import moe.flinty.oamail.state.ThemeMode
import moe.flinty.oamail.state.maxMimeBytes
import moe.flinty.oamail.state.parseCacheLimitMbInput
import moe.flinty.oamail.state.parsePositiveIntInput
import moe.flinty.oamail.state.parsePositiveLongInput
import moe.flinty.oamail.state.parsePrefetchIntervalMinutesInput
import moe.flinty.oamail.state.parsePrefetchMaxMimeMbInput
import moe.flinty.oamail.state.validatePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PrefetchPolicyTest {

    @Test
    fun defaultsAndBoundaryAreExact() {
        val policy = PrefetchPolicy()
        assertTrue(policy.enabled)
        assertEquals(7, policy.days)
        assertEquals(100, policy.count)
        assertEquals(5, policy.maxMimeMb)
        assertEquals(30L, policy.intervalMinutes)
        assertTrue(policy.wifiOnly)
        assertEquals(5L * MIB, policy.maxMimeBytes())

        val appearance = Appearance()
        assertEquals(ThemeMode.SYSTEM, appearance.theme)
        assertTrue(appearance.dynamicColor)
        assertEquals(ReadingDensity.COMPACT, appearance.density)

        val snapshot = SettingsSnapshot(
            prefetch = policy,
            appearance = appearance,
            cacheLimitBytes = 512L * MIB,
            revision = 1L,
        )
        assertEquals(512L * MIB, snapshot.cacheLimitBytes)
        assertEquals(1L, snapshot.revision)

        assertTrue(LimitChangeResult.entries.contains(LimitChangeResult.PREFETCH_LIMIT_CONFLICT))

        // Exact 15-minute minimum succeeds; 14 minutes is rejected.
        validatePolicy(policy.copy(intervalMinutes = 15L), 512L * MIB)
        assertThrows(IllegalArgumentException::class.java) {
            validatePolicy(policy.copy(intervalMinutes = 14L), 512L * MIB)
        }
    }

    @Test
    fun nonPositiveAndBudgetViolatingPoliciesAreRejected() {
        val base = PrefetchPolicy()
        val defaultLimit = 512L * MIB

        assertThrows(IllegalArgumentException::class.java) {
            validatePolicy(base.copy(days = 0), defaultLimit)
        }
        assertThrows(IllegalArgumentException::class.java) {
            validatePolicy(base.copy(days = -3), defaultLimit)
        }
        assertThrows(IllegalArgumentException::class.java) {
            validatePolicy(base.copy(count = 0), defaultLimit)
        }
        assertThrows(IllegalArgumentException::class.java) {
            validatePolicy(base.copy(count = -10), defaultLimit)
        }
        assertThrows(IllegalArgumentException::class.java) {
            validatePolicy(base.copy(maxMimeMb = 0), defaultLimit)
        }
        assertThrows(IllegalArgumentException::class.java) {
            validatePolicy(base.copy(maxMimeMb = -1), defaultLimit)
        }

        // Exact 80% boundary: 5 MiB total -> 4 MiB prefetch ceiling -> maxMimeMb = 4 allowed, 5 rejected.
        validatePolicy(base.copy(maxMimeMb = 4), 5L * MIB)
        assertThrows(IllegalArgumentException::class.java) {
            validatePolicy(base.copy(maxMimeMb = 5), 5L * MIB)
        }

        // Default 512 MiB total -> prefetchCeiling = 429,496,729 bytes (~409.6 MiB) -> 409 MiB ok, 410 MiB rejected.
        validatePolicy(base.copy(maxMimeMb = 409), defaultLimit)
        assertThrows(IllegalArgumentException::class.java) {
            validatePolicy(base.copy(maxMimeMb = 410), defaultLimit)
        }

        // Even when disabled, invalid combinations are still rejected so re-enabling cannot break invariants.
        assertThrows(IllegalArgumentException::class.java) {
            validatePolicy(base.copy(enabled = false, maxMimeMb = 5), 5L * MIB)
        }

        // Cache limit that cannot accommodate minimum single-mail + DB footprint is rejected.
        assertEquals(2L * MIB, MIN_CACHE_LIMIT_BYTES)
        validatePolicy(base.copy(maxMimeMb = 1), 2L * MIB)
        assertThrows(IllegalArgumentException::class.java) {
            validatePolicy(base.copy(maxMimeMb = 1), 1L * MIB)
        }
        assertThrows(IllegalArgumentException::class.java) {
            validatePolicy(base.copy(maxMimeMb = 1), 1_310_720L) // 1.25 MiB leaves 0 bytes for DB
        }
        assertThrows(IllegalArgumentException::class.java) {
            validatePolicy(base.copy(maxMimeMb = Int.MAX_VALUE), defaultLimit)
        }
    }

    @Test
    fun safeIntegerParsingRejectsNonPositiveDecimalsAndOverflow() {
        assertEquals(ParsedInput.Valid(7), parsePositiveIntInput("7"))
        assertEquals(ParsedInput.Valid(100), parsePositiveIntInput(" 100 "))
        assertEquals(ParsedInput.Invalid(NumericInputError.EMPTY), parsePositiveIntInput("   "))
        assertEquals(ParsedInput.Invalid(NumericInputError.NOT_POSITIVE), parsePositiveIntInput("0"))
        assertEquals(ParsedInput.Invalid(NumericInputError.NOT_POSITIVE), parsePositiveIntInput("-5"))
        assertEquals(ParsedInput.Invalid(NumericInputError.NOT_POSITIVE), parsePositiveIntInput("-999999999999"))
        assertEquals(ParsedInput.Invalid(NumericInputError.NOT_AN_INTEGER), parsePositiveIntInput("3.5"))
        assertEquals(ParsedInput.Invalid(NumericInputError.NOT_AN_INTEGER), parsePositiveIntInput("12mb"))
        assertEquals(ParsedInput.Invalid(NumericInputError.OVERFLOW), parsePositiveIntInput("999999999999"))

        assertEquals(ParsedInput.Valid(30L), parsePositiveLongInput("30"))
        assertEquals(ParsedInput.Invalid(NumericInputError.OVERFLOW), parsePositiveLongInput("99999999999999999999999"))
        assertEquals(ParsedInput.Invalid(NumericInputError.NOT_POSITIVE), parsePositiveLongInput("0"))

        assertEquals(ParsedInput.Valid(15L), parsePrefetchIntervalMinutesInput("15"))
        assertEquals(ParsedInput.Invalid(NumericInputError.BELOW_MINIMUM), parsePrefetchIntervalMinutesInput("14"))
        assertEquals(ParsedInput.Invalid(NumericInputError.NOT_POSITIVE), parsePrefetchIntervalMinutesInput("0"))

        assertEquals(ParsedInput.Valid(4), parsePrefetchMaxMimeMbInput("4", 5L * MIB))
        assertEquals(
            ParsedInput.Invalid(NumericInputError.EXCEEDS_PREFETCH_BUDGET),
            parsePrefetchMaxMimeMbInput("5", 5L * MIB),
        )
        assertEquals(
            ParsedInput.Invalid(NumericInputError.OVERFLOW),
            parsePrefetchMaxMimeMbInput("999999999999", 512L * MIB),
        )

        val defaultPolicy = PrefetchPolicy() // maxMimeMb = 5
        assertEquals(ParsedInput.Valid(7L * MIB), parseCacheLimitMbInput("7", defaultPolicy))
        assertEquals(
            ParsedInput.Invalid(NumericInputError.EXCEEDS_PREFETCH_BUDGET),
            parseCacheLimitMbInput("6", defaultPolicy),
        )
        assertEquals(
            ParsedInput.Invalid(NumericInputError.BELOW_MINIMUM),
            parseCacheLimitMbInput("1", defaultPolicy.copy(maxMimeMb = 1)),
        )
        assertEquals(
            ParsedInput.Valid(2L * MIB),
            parseCacheLimitMbInput("2", defaultPolicy.copy(maxMimeMb = 1)),
        )
        assertEquals(
            ParsedInput.Invalid(NumericInputError.OVERFLOW),
            parseCacheLimitMbInput("9000000000000000", defaultPolicy),
        )
        assertTrue(prefetchCeiling(7L * MIB) >= defaultPolicy.maxMimeBytes())
        assertFalse(prefetchCeiling(6L * MIB) >= defaultPolicy.maxMimeBytes())
    }
}
