package moe.flinty.oamail.ui

import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import moe.flinty.oamail.core.ReadStatus
import moe.flinty.oamail.state.ReadingDensity
import moe.flinty.oamail.ui.mail.MailRow
import moe.flinty.oamail.ui.mail.MailRowUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MarkReadGestureTest {
    @get:Rule
    val rule = createComposeRule()

    private class Recorder {
        var opens = 0
        var marks = 0
    }

    private fun setRow(
        read: ReadStatus = ReadStatus.UNREAD,
        markReadEnabled: Boolean = true,
    ): Recorder {
        val recorder = Recorder()
        rule.setContent {
            MailRow(
                item = MailRowUi(testMail("g1", unread = read == ReadStatus.UNREAD), read, null),
                density = ReadingDensity.COMPACT,
                onOpen = { recorder.opens++ },
                onMarkRead = { recorder.marks++ },
                markReadEnabled = markReadEnabled,
                modifier = Modifier.width(360.dp),
            )
        }
        return recorder
    }

    @Test
    fun rightSwipePastThresholdMarksOnceAndDoesNotOpen() {
        val recorder = setRow()
        rule.onNodeWithTag("mail-row").performTouchInput { swipeRight(startX = left + 10f, endX = right - 10f) }
        rule.waitForIdle()
        assertEquals(1, recorder.marks)
        assertEquals(0, recorder.opens)
    }

    @Test
    fun shortDragSpringsBackWithoutMarking() {
        val recorder = setRow()
        rule.onNodeWithTag("mail-row").performTouchInput {
            swipeRight(startX = left + 10f, endX = left + 10f + width * 0.15f)
        }
        rule.waitForIdle()
        assertEquals(0, recorder.marks)
        assertEquals(0, recorder.opens)
    }

    @Test
    fun fastRightFlickPastFlingMinFractionCommits() {
        val recorder = setRow()
        rule.onNodeWithTag("mail-row").performTouchInput {
            swipeRight(
                startX = left + 20f,
                endX = left + 20f + width * 0.30f,
                durationMillis = 60L,
            )
        }
        rule.waitForIdle()
        assertEquals(1, recorder.marks)
        assertEquals(0, recorder.opens)
    }

    @Test
    fun cancelledGestureDoesNotMark() {
        val recorder = setRow()
        rule.onNodeWithTag("mail-row").performTouchInput {
            down(centerLeft)
            moveBy(Offset(width * 0.8f, 0f))
            cancel()
        }
        rule.waitForIdle()
        assertEquals(0, recorder.marks)
        assertEquals(0, recorder.opens)
    }

    @Test
    fun verticalDragDoesNotMark() {
        val recorder = setRow()
        rule.onNodeWithTag("mail-row").performTouchInput { swipeDown() }
        rule.waitForIdle()
        assertEquals(0, recorder.marks)
    }

    @Test
    fun leftSwipeDoesNothing() {
        val recorder = setRow()
        rule.onNodeWithTag("mail-row").performTouchInput { swipeLeft(startX = right - 10f, endX = left + 10f) }
        rule.waitForIdle()
        assertEquals(0, recorder.marks)
        assertEquals(0, recorder.opens)
    }

    @Test
    fun tapOpensWithoutMarking() {
        val recorder = setRow()
        rule.onNodeWithTag("mail-row").performClick()
        rule.waitForIdle()
        assertEquals(1, recorder.opens)
        assertEquals(0, recorder.marks)
    }

    @Test
    fun readRowRightSwipeMarksUnreadOnceAndDoesNotOpen() {
        val recorder = setRow(ReadStatus.READ)
        rule.onNodeWithTag("mail-row").performTouchInput { swipeRight(startX = left + 10f, endX = right - 10f) }
        rule.waitForIdle()
        assertEquals(1, recorder.marks)
        assertEquals(0, recorder.opens)
    }

    @Test
    fun disabledSwipeRowDoesNotMarkOrRevealPill() {
        val recorder = setRow(ReadStatus.READ, markReadEnabled = false)
        rule.onNodeWithTag("mail-row").performTouchInput {
            down(centerLeft)
            moveBy(Offset(width * 0.55f, 0f))
        }
        rule.waitForIdle()
        rule.onNodeWithTag("mail-swipe-pill", useUnmergedTree = true).assertDoesNotExist()
        rule.onNodeWithTag("mail-row").performTouchInput { cancel() }
        rule.waitForIdle()
        assertEquals(0, recorder.marks)
        assertEquals(0, recorder.opens)

        // Full right-swipe release on a disabled row must also be absorbed without firing onOpen or onMarkRead.
        rule.onNodeWithTag("mail-row").performTouchInput { swipeRight(startX = left + 10f, endX = right - 10f) }
        rule.waitForIdle()
        rule.onNodeWithTag("mail-swipe-pill", useUnmergedTree = true).assertDoesNotExist()
        assertEquals(0, recorder.marks)
        assertEquals(0, recorder.opens)
    }

    @Test
    fun accessibilityActionUsesSamePath() {
        val recorder = setRow()
        val actions = rule.onNodeWithTag("mail-row").fetchSemanticsNode().config[SemanticsActions.CustomActions]
        rule.runOnUiThread { actions.single { it.label == "标记已读" }.action() }
        rule.waitForIdle()
        assertEquals(1, recorder.marks)
    }

    @Test
    fun readRowAccessibilityActionOffersMarkUnread() {
        val recorder = setRow(ReadStatus.READ)
        val actions = rule.onNodeWithTag("mail-row").fetchSemanticsNode().config[SemanticsActions.CustomActions]
        rule.runOnUiThread { actions.single { it.label == "标记未读" }.action() }
        rule.waitForIdle()
        assertEquals(1, recorder.marks)
    }

    @Test
    fun undoRestoresOnlyTheSwipeVersion() {
        val dependencies = connectedFakeDependencies(items = listOf(testMail("u1", subject = "Undo me")))
        rule.setContent { OAMailApp(dependencies = dependencies) }
        rule.onNodeWithTag("mail-row").performTouchInput { swipeRight(startX = left + 10f, endX = right - 10f) }
        rule.waitUntil(5_000) { dependencies.primary.readStateStore.isRecorded("u1") }
        rule.onNodeWithText("已标记为已读").assertExists()
        rule.onNodeWithText("撤销").performClick()
        rule.waitUntil(5_000) { !dependencies.primary.readStateStore.isRecorded("u1") }
        assertFalse(dependencies.primary.readStateStore.isRecorded("u1"))
    }

    @Test
    fun readRowSwipeMarksUnreadAndUndoRestoresRead() {
        val dependencies = connectedFakeDependencies(
            items = listOf(testMail("r1", subject = "Mark unread me", unread = false)),
        )
        rule.setContent { OAMailApp(dependencies = dependencies) }
        rule.onNodeWithTag("mail-row").performTouchInput { swipeRight(startX = left + 10f, endX = right - 10f) }
        rule.waitUntil(5_000) { dependencies.primary.readStateStore.recordFor("r1")?.read == false }
        rule.onNodeWithText("已标记为未读").assertExists()
        rule.onNodeWithText("撤销").performClick()
        rule.waitUntil(5_000) { dependencies.primary.readStateStore.recordFor("r1") == null }
        assertNull(dependencies.primary.readStateStore.recordFor("r1"))
    }

    @Test
    fun mildlyDiagonalRightSwipeInsideScrollableListCommits() {
        val items = (1..20).map { index -> testMail("d$index", subject = "Diagonal $index", unread = false) }
        val dependencies = connectedFakeDependencies(items = items)
        rule.setContent { OAMailApp(dependencies = dependencies) }
        rule.onNodeWithText("Diagonal 1", useUnmergedTree = true).assertExists()
        rule.onAllNodesWithTag("mail-row")[0].performTouchInput {
            swipe(
                start = Offset(left + width * 0.15f, centerY),
                end = Offset(right - width * 0.10f, centerY + width * 0.30f),
                durationMillis = 240L,
            )
        }
        rule.waitUntil(5_000) { dependencies.primary.readStateStore.recordFor("d1")?.read == false }
        assertFalse(dependencies.primary.readStateStore.recordFor("d1")!!.read)
    }

    @Test
    fun undoAfterLaterReadIsReportedExpired() {
        val dependencies = connectedFakeDependencies(items = listOf(testMail("u2", subject = "Read later")))
        rule.setContent { OAMailApp(dependencies = dependencies) }
        rule.onNodeWithTag("mail-row").performTouchInput { swipeRight(startX = left + 10f, endX = right - 10f) }
        rule.waitUntil(5_000) { dependencies.primary.readStateStore.isRecorded("u2") }
        // A real read (new version) happens before the user taps undo.
        kotlinx.coroutines.runBlocking {
            dependencies.primary.readStateStore.markOpened(testMail("u2").key)
        }
        rule.onNodeWithText("撤销").performClick()
        rule.onNodeWithText("撤销已过期", substring = true).assertExists()
        assertTrue(dependencies.primary.readStateStore.isRecorded("u2"))
    }

    @Test
    fun midSwipeRevealsPillAlignedWithRestInsetAndGapBeforeCard() {
        val recorder = setRow()
        val restingBounds = rule.onNodeWithTag("mail-row").getUnclippedBoundsInRoot()

        rule.onNodeWithTag("mail-row").performTouchInput {
            down(centerLeft)
            moveBy(Offset(width * 0.55f, 0f))
        }
        rule.waitForIdle()

        val pillBounds = rule.onNodeWithTag("mail-swipe-pill", useUnmergedTree = true).getUnclippedBoundsInRoot()
        val swipedBounds = rule.onNodeWithTag("mail-row").getUnclippedBoundsInRoot()
        assertTrue(
            "pill left (${pillBounds.left}) should align with resting card left (${restingBounds.left})",
            kotlin.math.abs((pillBounds.left - restingBounds.left).value) <= 1.5f,
        )
        assertTrue("sliding card should move right of resting left", swipedBounds.left > restingBounds.left + 40.dp)
        assertTrue(
            "visible gap expected between pill right (${pillBounds.right}) and card left (${swipedBounds.left})",
            swipedBounds.left - pillBounds.right >= 6.dp,
        )

        rule.onNodeWithTag("mail-row").performTouchInput { cancel() }
        rule.waitForIdle()
        assertEquals(0, recorder.marks)
        rule.onNodeWithTag("mail-swipe-pill", useUnmergedTree = true).assertDoesNotExist()
    }
}
