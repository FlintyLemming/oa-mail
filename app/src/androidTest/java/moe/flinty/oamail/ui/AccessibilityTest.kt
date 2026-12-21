package moe.flinty.oamail.ui

import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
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

    @Test
    fun mailHeaderControlsMeetTouchTargets() {
        rule.setContent { OAMailApp(dependencies = connectedFakeDependencies()) }
        rule.onNodeWithTag("mail-list-title").assertExists()
        rule.onNodeWithTag("mail-sync-status-button")
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
        rule.onNodeWithTag("mail-search-bar").assertHeightIsAtLeast(48.dp)
        rule.onNodeWithTag("mail-filter-button")
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
        rule.onNodeWithTag("mail-advanced-search-button")
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
        rule.onNodeWithContentDescription("同步状态").assertExists()
        rule.onNodeWithContentDescription("筛选").assertExists()
        rule.onNodeWithContentDescription("高级搜索").assertExists()
    }

    @Test
    fun mailHeaderSearchAndSyncControlsStayNonOverlappingAtDoubleFontScale() {
        rule.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, 2.0f)) {
                OAMailApp(dependencies = connectedFakeDependencies())
            }
        }
        rule.onNodeWithTag("mail-search-bar").performTextInput("audit")
        rule.waitForIdle()

        val titleNode = rule.onNodeWithTag("mail-list-title")
        val syncNode = rule.onNodeWithTag("mail-sync-status-button")
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
        val searchNode = rule.onNodeWithTag("mail-search-bar")
            .assertHeightIsAtLeast(48.dp)
        val clearNode = rule.onNodeWithTag("mail-search-clear")
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
        val filterNode = rule.onNodeWithTag("mail-filter-button")
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
        val advancedNode = rule.onNodeWithTag("mail-advanced-search-button")
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)

        val titleBounds = titleNode.getUnclippedBoundsInRoot()
        val syncBounds = syncNode.getUnclippedBoundsInRoot()
        val searchBounds = searchNode.getUnclippedBoundsInRoot()
        val clearBounds = clearNode.getUnclippedBoundsInRoot()
        val filterBounds = filterNode.getUnclippedBoundsInRoot()
        val advancedBounds = advancedNode.getUnclippedBoundsInRoot()

        assertTrue(
            "sync button (${syncBounds.left}) must not overlap title (${titleBounds.right}) at 2x font scale",
            syncBounds.left >= titleBounds.right,
        )
        assertTrue(
            "filter button (${filterBounds.left}) must not overlap search bar (${searchBounds.right}) at 2x font scale",
            searchBounds.right <= filterBounds.left,
        )
        assertTrue(
            "advanced search button (${advancedBounds.left}) must not overlap filter button (${filterBounds.right}) at 2x font scale",
            filterBounds.right <= advancedBounds.left,
        )
        assertTrue(
            "search bar should retain usable width at 2x font scale, was ${searchBounds.right - searchBounds.left}",
            searchBounds.right - searchBounds.left >= 120.dp,
        )
        assertTrue(
            "clear button (${clearBounds.left}..${clearBounds.right}) should stay inside search bar (${searchBounds.left}..${searchBounds.right})",
            clearBounds.left >= searchBounds.left && clearBounds.right <= searchBounds.right + 1.dp,
        )
    }

    @Test
    fun multiSelectTopAndBottomBarsStayNonOverlappingWithTouchTargetsAtDoubleFontScale() {
        val dependencies = connectedFakeDependencies(
            items = listOf(
                testMail("acc-1", subject = "Unread Accessible", unread = true),
                testMail("acc-2", subject = "Read Accessible", unread = false),
            ),
        )
        rule.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, 2.0f)) {
                OAMailApp(dependencies = dependencies)
            }
        }
        rule.onAllNodesWithTag("mail-row")[0].performTouchInput { longClick() }
        rule.onAllNodesWithTag("mail-row")[1].performClick()
        rule.waitForIdle()

        val closeNode = rule.onNodeWithTag("mail-selection-close")
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
        val countNode = rule.onNodeWithTag("mail-selection-count")
        val selectAllNode = rule.onNodeWithTag("mail-selection-select-all")
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)

        val closeBounds = closeNode.getUnclippedBoundsInRoot()
        val countBounds = countNode.getUnclippedBoundsInRoot()
        val selectAllBounds = selectAllNode.getUnclippedBoundsInRoot()
        assertTrue("count should start right of close button", countBounds.left >= closeBounds.right)
        assertTrue("select-all should start right of count text", selectAllBounds.left >= countBounds.right)

        val primaryNode = rule.onNodeWithTag("mail-selection-mark-read")
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
        val moreNode = rule.onNodeWithTag("mail-selection-more")
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
        val deleteNode = rule.onNodeWithTag("mail-selection-delete")
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)

        val primaryBounds = primaryNode.getUnclippedBoundsInRoot()
        val moreBounds = moreNode.getUnclippedBoundsInRoot()
        val deleteBounds = deleteNode.getUnclippedBoundsInRoot()
        assertTrue("overflow button must not overlap primary button", moreBounds.left >= primaryBounds.right)
        assertTrue("delete button must not overlap overflow button", deleteBounds.left >= moreBounds.right)
    }
}
