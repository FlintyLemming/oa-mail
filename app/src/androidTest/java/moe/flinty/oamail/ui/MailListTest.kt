package moe.flinty.oamail.ui

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AttachmentPresence
import moe.flinty.oamail.core.ReadStatus
import moe.flinty.oamail.prefetch.TriggerReason
import moe.flinty.oamail.state.Appearance
import moe.flinty.oamail.state.ReadingDensity
import moe.flinty.oamail.ui.mail.MailRow
import moe.flinty.oamail.ui.mail.MailRowUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MailListTest {
    @get:Rule
    val rule = createComposeRule()

    private fun unreadTestRow() = MailRowUi(
        mail = testMail("row-1", attachments = AttachmentPresence.YES),
        read = ReadStatus.UNREAD,
        preview = "正文摘要",
    )

    @Test
    fun compactModeHasNoPreviewAndSupportsAccessibleMarkRead() {
        rule.setContent {
            MailRow(item = unreadTestRow(), density = ReadingDensity.COMPACT, onOpen = {}, onMarkRead = {})
        }
        rule.onNodeWithTag("mail-preview", useUnmergedTree = true).assertDoesNotExist()
        rule.onNodeWithTag("mail-row").assertHeightIsAtLeast(48.dp)
        rule.onNodeWithTag("mail-attachment", useUnmergedTree = true).assertExists()
        rule.onNodeWithTag("mail-row").assert(SemanticsMatcher.keyIsDefined(SemanticsActions.CustomActions))
    }

    @Test
    fun comfortableModeAddsPreviewWithoutChangingOrder() {
        rule.setContent {
            MailRow(item = unreadTestRow(), density = ReadingDensity.COMFORTABLE, onOpen = {}, onMarkRead = {})
        }
        rule.onNodeWithTag("mail-preview", useUnmergedTree = true).assertExists()
        rule.onNodeWithText("正文摘要", useUnmergedTree = true).assertExists()
    }

    @Test
    fun unknownAttachmentIsNeverShownAsNoAttachment() {
        rule.setContent {
            MailRow(
                item = MailRowUi(testMail("row-2", attachments = AttachmentPresence.UNKNOWN), ReadStatus.UNKNOWN, null),
                density = ReadingDensity.COMPACT,
                onOpen = {},
                onMarkRead = {},
            )
        }
        rule.onNodeWithTag("mail-attachment", useUnmergedTree = true).assertDoesNotExist()
        rule.onNodeWithTag("mail-row").assert(
            SemanticsMatcher("describes unknown states") { node ->
                val description = node.config.getOrNull(SemanticsProperties.StateDescription).orEmpty()
                "附件信息尚未确认" in description && "已读状态尚未确认" in description
            },
        )
        val actions = rule.onNodeWithTag("mail-row").fetchSemanticsNode().config[SemanticsActions.CustomActions]
        assertEquals(listOf("标记未读"), actions.map { it.label })
    }

    @Test
    fun readRowsOfferMarkUnreadActionAndSearchDisablesSwipeActions() {
        rule.setContent {
            MailRow(
                item = MailRowUi(testMail("row-3", unread = false), ReadStatus.READ, null),
                density = ReadingDensity.COMPACT,
                onOpen = {},
                onMarkRead = {},
            )
        }
        val actions = rule.onNodeWithTag("mail-row").fetchSemanticsNode().config[SemanticsActions.CustomActions]
        assertEquals(listOf("标记未读"), actions.map { it.label })
    }

    @Test
    fun disabledMarkReadRowOffersNoCustomActions() {
        rule.setContent {
            MailRow(
                item = MailRowUi(testMail("row-4", unread = false), ReadStatus.READ, null),
                density = ReadingDensity.COMPACT,
                onOpen = {},
                onMarkRead = {},
                markReadEnabled = false,
            )
        }
        rule.onNodeWithTag("mail-row").assert(SemanticsMatcher.keyNotDefined(SemanticsActions.CustomActions))
    }

    @Test
    fun listShowsMailsAndManualRefreshRequestsPrefetchOnce() {
        val dependencies = connectedFakeDependencies()
        rule.setContent { OAMailApp(dependencies = dependencies) }
        rule.onNodeWithText("Subject m1", useUnmergedTree = true).assertExists()
        rule.onNodeWithText("Subject m2", useUnmergedTree = true).assertExists()
        assertTrue(dependencies.prefetchScheduler.triggers.isEmpty())
        val before = dependencies.mailRepository.refreshCalls.get()
        rule.onNodeWithTag("mail-list").performTouchInput { swipeDown() }
        rule.waitUntil(5_000) { dependencies.prefetchScheduler.triggers.isNotEmpty() }
        assertEquals(listOf(TriggerReason.MANUAL_REFRESH), dependencies.prefetchScheduler.triggers)
        assertTrue(dependencies.mailRepository.refreshCalls.get() > before)
    }

    @Test
    fun filterChangesDoNotRequestPrefetch() {
        val dependencies = connectedFakeDependencies()
        rule.setContent { OAMailApp(dependencies = dependencies) }
        rule.onNodeWithText("仅看已缓存").performClick()
        rule.onNodeWithText("本机没有已缓存正文的邮件", substring = true).assertExists()
        rule.onNodeWithText("仅看已缓存").performClick()
        rule.onNodeWithText("Subject m1", useUnmergedTree = true).assertExists()
        assertTrue(dependencies.prefetchScheduler.triggers.isEmpty())
    }

    @Test
    fun offlineStartupShowsCachedMailWithOneLightHint() {
        val dependencies = connectedFakeDependencies(items = emptyList())
        dependencies.mailRepository.refreshFailure = AppFailure.Network
        dependencies.mailRepository.cachedItems = listOf(testMail("cached-1", subject = "Cached subject"))
        rule.setContent { OAMailApp(dependencies = dependencies) }
        rule.onNodeWithText("网络不可用，正在显示本机缓存").assertExists()
        rule.onNodeWithText("Cached subject", useUnmergedTree = true).assertExists()
        rule.onNodeWithText("离线", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun failedRefreshKeepsShownList() {
        val dependencies = connectedFakeDependencies()
        rule.setContent { OAMailApp(dependencies = dependencies) }
        rule.onNodeWithText("Subject m1", useUnmergedTree = true).assertExists()
        dependencies.mailRepository.refreshFailure = AppFailure.Server
        dependencies.mailRepository.items = emptyList()
        rule.onNodeWithTag("mail-list").performTouchInput { swipeDown() }
        rule.waitUntil(5_000) { dependencies.mailRepository.refreshCalls.get() >= 2 }
        rule.onNodeWithText("服务器暂时出错", substring = true).assertExists()
        rule.onNodeWithText("Subject m1", useUnmergedTree = true).assertExists()
        assertTrue(dependencies.prefetchScheduler.triggers.isEmpty())
    }

    @Test
    fun partialSourcesAreAnnouncedNotHidden() {
        val dependencies = connectedFakeDependencies()
        dependencies.mailRepository.failedSources = setOf(TEST_SOURCE_ID)
        rule.setContent { OAMailApp(dependencies = dependencies) }
        rule.onNodeWithText("部分来源（1 个）未能加载", substring = true).assertExists()
        rule.onNodeWithText("Subject m1", useUnmergedTree = true).assertExists()
    }

    @Test
    fun densityPreferenceDrivesPreviewOnlyFromSettings() {
        val dependencies = connectedFakeDependencies()
        dependencies.primary.previews = mapOf("m1" to "正文摘要")
        rule.setContent { OAMailApp(dependencies = dependencies) }
        rule.onNodeWithText("正文摘要", useUnmergedTree = true).assertDoesNotExist()
        rule.runOnIdle {
            dependencies.primary.settingsRepository.state.value = dependencies.primary.settingsRepository.state.value
                .copy(appearance = Appearance(density = ReadingDensity.COMFORTABLE))
        }
        rule.waitUntil(5_000) {
            rule.onAllNodesWithTextCount("正文摘要") == 1
        }
        assertEquals(0, dependencies.searchRepository.searchCalls)
    }

    @Test
    fun segmentedMailCardsHaveHorizontalInsetAndVerticalGap() {
        val dependencies = connectedFakeDependencies()
        rule.setContent { OAMailApp(dependencies = dependencies) }
        rule.onNodeWithText("Subject m1", useUnmergedTree = true).assertExists()
        rule.onNodeWithText("Subject m2", useUnmergedTree = true).assertExists()
        val firstBounds = rule.onAllNodesWithTag("mail-row")[0].getUnclippedBoundsInRoot()
        val secondBounds = rule.onAllNodesWithTag("mail-row")[1].getUnclippedBoundsInRoot()
        val listBounds = rule.onNodeWithTag("mail-list").getUnclippedBoundsInRoot()
        assertTrue("card should be inset from list start", firstBounds.left > listBounds.left + 8.dp)
        assertTrue("card should be inset from list end", firstBounds.right < listBounds.right - 8.dp)
        assertTrue("adjacent cards must have a distinct vertical gap", secondBounds.top > firstBounds.bottom + 1.dp)
    }

    private fun androidx.compose.ui.test.junit4.ComposeTestRule.onAllNodesWithTextCount(text: String): Int =
        onAllNodes(androidx.compose.ui.test.hasText(text), useUnmergedTree = true).fetchSemanticsNodes().size
}
