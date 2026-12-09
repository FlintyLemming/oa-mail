package moe.flinty.oamail.ui

import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import moe.flinty.oamail.core.AttachmentPresence
import moe.flinty.oamail.core.ReadStatus
import moe.flinty.oamail.state.ReadingDensity
import moe.flinty.oamail.ui.mail.MailRow
import moe.flinty.oamail.ui.mail.MailRowUi
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AccessibilityTest {
    @get:Rule
    val rule = createComposeRule()

    private fun rowHeightAt(fontScale: Float): Dp {
        var height = 0.dp
        rule.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale)) {
                MailRow(
                    item = MailRowUi(testMail("a1", attachments = AttachmentPresence.YES), ReadStatus.UNREAD, null),
                    density = ReadingDensity.COMPACT,
                    onOpen = {},
                    onMarkRead = {},
                    modifier = Modifier.width(320.dp),
                )
            }
        }
        rule.onNodeWithTag("mail-row").assertHeightIsAtLeast(48.dp)
        val bounds = rule.onNodeWithTag("mail-row").getUnclippedBoundsInRoot()
        height = bounds.bottom - bounds.top
        return height
    }

    @Test
    fun compactRowAtNormalFontIsAboutFiftySixDp() {
        val height = rowHeightAt(1.0f)
        assertTrue("compact row should be a two-line row near 56dp, was $height", height in 48.dp..64.dp)
    }

    @Test
    fun rowGrowsWithLargeFontInsteadOfClipping() {
        val height = rowHeightAt(2.0f)
        assertTrue("row must grow with font scale 2.0, was $height", height > 80.dp)
    }

    @Test
    fun mediumFontScaleStaysTouchable() {
        val height = rowHeightAt(1.3f)
        assertTrue(height >= 48.dp)
    }

    @Test
    fun settingsRowsAreAtLeastTouchTargetSized() {
        rule.setContent { OAMailApp(dependencies = connectedFakeDependencies()) }
        rule.onNodeWithText("设置").performClick()
        val rows = rule.onAllNodesWithTag("settings-row").fetchSemanticsNodes()
        assertTrue(rows.size >= 5)
        rows.indices.forEach { index ->
            rule.onAllNodesWithTag("settings-row")[index].assertHeightIsAtLeast(48.dp)
        }
    }

    @Test
    fun settingsRowsGrowAtDoubleFontScale() {
        rule.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, 2.0f)) {
                OAMailApp(dependencies = connectedFakeDependencies())
            }
        }
        rule.onNodeWithText("设置").performClick()
        rule.onAllNodesWithTag("settings-row")[0].assertHeightIsAtLeast(72.dp)
    }
}
