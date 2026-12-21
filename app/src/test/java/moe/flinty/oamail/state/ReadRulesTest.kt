package moe.flinty.oamail.state

import java.time.Instant
import moe.flinty.oamail.core.ReadStatus
import org.junit.Assert.assertEquals
import org.junit.Test

class ReadRulesTest {
    private val t0 = Instant.parse("2026-12-08T00:00:00Z")

    @Test
    fun incompleteAndHistoricalTimesAreConservative() {
        assertEquals(
            ReadStatus.READ,
            resolveReadStatus(ReadFacts(t0.minusSeconds(1), t0.plusSeconds(1)), t0, false),
        )
        assertEquals(
            ReadStatus.READ,
            resolveReadStatus(ReadFacts(t0.plusSeconds(9), t0.minusSeconds(1)), t0, false),
        )
        assertEquals(
            ReadStatus.UNKNOWN,
            resolveReadStatus(ReadFacts(t0.plusSeconds(1), null), t0, false),
        )
        assertEquals(
            ReadStatus.UNREAD,
            resolveReadStatus(ReadFacts(t0.plusSeconds(1), t0.plusSeconds(2)), t0, false),
        )
        assertEquals(
            ReadStatus.READ,
            resolveReadStatus(ReadFacts(null, null), t0, true),
        )
    }

    @Test
    fun exactBaselineEqualityIsTreatedAsHistoricalRead() {
        assertEquals(
            ReadStatus.READ,
            resolveReadStatus(ReadFacts(t0, t0.plusSeconds(60)), t0, false),
        )
        assertEquals(
            ReadStatus.READ,
            resolveReadStatus(ReadFacts(t0, null), t0, false),
        )
        assertEquals(
            ReadStatus.READ,
            resolveReadStatus(ReadFacts(t0.plusSeconds(60), t0), t0, false),
        )
        assertEquals(
            ReadStatus.READ,
            resolveReadStatus(ReadFacts(null, t0), t0, false),
        )
        assertEquals(
            ReadStatus.READ,
            resolveReadStatus(ReadFacts(t0, t0), t0, false),
        )
    }

    @Test
    fun futureHistoricalAndBackfilledOldEmailsAreRead() {
        val farFuture = t0.plusSeconds(86_400L * 365L)
        val longAgo = t0.minusSeconds(86_400L * 365L)
        assertEquals(
            ReadStatus.READ,
            resolveReadStatus(ReadFacts(farFuture, t0.minusNanos(1)), t0, false),
        )
        assertEquals(
            ReadStatus.READ,
            resolveReadStatus(ReadFacts(longAgo, farFuture), t0, false),
        )
    }

    @Test
    fun missingOrInvalidDatesStayUnknownUntilConfirmedOrOverridden() {
        assertEquals(
            ReadStatus.UNKNOWN,
            resolveReadStatus(ReadFacts(null, null), t0, false),
        )
        assertEquals(
            ReadStatus.UNKNOWN,
            resolveReadStatus(ReadFacts(null, t0.plusSeconds(10)), t0, false),
        )
        assertEquals(
            ReadStatus.UNKNOWN,
            resolveReadStatus(ReadFacts(t0.plusSeconds(10), null), t0, false),
        )
        assertEquals(
            ReadStatus.READ,
            resolveReadStatus(ReadFacts(t0.plusSeconds(10), null), t0, true),
        )
        assertEquals(
            ReadStatus.READ,
            resolveReadStatus(ReadFacts(null, t0.plusSeconds(10)), t0, true),
        )
    }

    @Test
    fun bothTimestampsStrictlyAfterBaselineWithoutOverrideIsUnread() {
        assertEquals(
            ReadStatus.UNREAD,
            resolveReadStatus(ReadFacts(t0.plusNanos(1), t0.plusNanos(1)), t0, false),
        )
        assertEquals(
            ReadStatus.READ,
            resolveReadStatus(ReadFacts(t0.plusNanos(1), t0.plusNanos(1)), t0, true),
        )
    }

    @Test
    fun explicitUnreadOverrideMarksHistoricalAndUnknownMailsUnread() {
        assertEquals(
            ReadStatus.UNREAD,
            resolveReadStatus(ReadFacts(t0.minusSeconds(60), t0.minusSeconds(30)), t0, overrideRead = false),
        )
        assertEquals(
            ReadStatus.UNREAD,
            resolveReadStatus(ReadFacts(null, null), t0, overrideRead = false),
        )
        assertEquals(
            ReadStatus.READ,
            resolveReadStatus(ReadFacts(t0.plusSeconds(60), t0.plusSeconds(60)), t0, overrideRead = true),
        )
        assertEquals(
            ReadStatus.READ,
            resolveReadStatus(ReadFacts(t0.minusSeconds(60), t0.minusSeconds(30)), t0, overrideRead = null),
        )
    }

    @Test
    fun batchUndoReadTokenTracksEntryCountAndTargetStatus() {
        val identity = moe.flinty.oamail.core.IdentityKey("https://archive.example/api/v1/", "u1")
        val entries = listOf(
            UndoReadToken(moe.flinty.oamail.core.MailKey(identity, "m1"), 4L, null, ReadStatus.READ),
            UndoReadToken(moe.flinty.oamail.core.MailKey(identity, "m2"), 4L, ReadRecordEntity("m2", 2L, read = false), ReadStatus.READ),
        )
        val token = BatchUndoReadToken(entries = entries, targetStatus = ReadStatus.READ)
        assertEquals(2, token.count)
        assertEquals(ReadStatus.READ, token.targetStatus)
    }
}
