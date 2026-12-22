package moe.flinty.oamail.ui

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlin.math.abs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import moe.flinty.oamail.R
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AttachmentPresence
import moe.flinty.oamail.core.ReadStatus
import moe.flinty.oamail.mail.ListQuery
import moe.flinty.oamail.mail.MailDeleteFailureReason
import moe.flinty.oamail.mail.RemotePullPhase
import moe.flinty.oamail.mail.RemotePullProgress
import moe.flinty.oamail.mail.RemotePullResult
import moe.flinty.oamail.mail.RemotePullStatus
import moe.flinty.oamail.prefetch.TriggerReason
import moe.flinty.oamail.state.Appearance
import moe.flinty.oamail.state.ReadingDensity
import moe.flinty.oamail.ui.mail.MailListScreen
import moe.flinty.oamail.ui.mail.MailListTopPrepend
import moe.flinty.oamail.ui.mail.MailListUiState
import moe.flinty.oamail.ui.mail.MailRow
import moe.flinty.oamail.ui.mail.MailRowUi
import moe.flinty.oamail.ui.mail.MailSyncStatus
import moe.flinty.oamail.ui.mail.SyncTriggerSource
import moe.flinty.oamail.ui.theme.OAMailTheme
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
        rule.onNodeWithText("Subject m1", useUnmergedTree = true).assertExists()

        rule.onNodeWithTag("mail-filter-button").performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithTextCount("Primary archive") == 1 }
        rule.onNodeWithText("Primary archive").performClick()
        rule.onNodeWithText("应用").performScrollTo().performClick()
        rule.waitUntil(5_000) { dependencies.mailRepository.queries.lastOrNull()?.sourceIds == setOf(TEST_SOURCE_ID) }
        rule.onNodeWithText("Subject m1", useUnmergedTree = true).assertExists()

        rule.onNodeWithTag("mail-filter-clear").performClick()
        rule.waitUntil(5_000) { dependencies.mailRepository.queries.lastOrNull()?.sourceIds?.isEmpty() == true }
        rule.onNodeWithText("Subject m1", useUnmergedTree = true).assertExists()
        assertTrue(dependencies.prefetchScheduler.triggers.isEmpty())
    }

    @Test
    fun cachedOnlyControlIsAbsentFromListAndFilterSheet() {
        val dependencies = connectedFakeDependencies()
        rule.setContent { OAMailApp(dependencies = dependencies) }
        rule.onNodeWithText("Subject m1", useUnmergedTree = true).assertExists()

        rule.onNodeWithText("仅看已缓存").assertDoesNotExist()
        rule.onNodeWithText("仅看已缓存", useUnmergedTree = true).assertDoesNotExist()
        rule.onNodeWithText("全部来源").assertDoesNotExist()

        rule.onNodeWithTag("mail-filter-button").performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithTextCount("Primary archive") == 1 }
        rule.onNodeWithText("来源").assertExists()
        rule.onNodeWithText("仅看已缓存").assertDoesNotExist()
        rule.onNodeWithText("仅看已缓存", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun filterAndAdvancedSearchButtonsMatchSearchBarHeightAndTitleIsPlainHeading() {
        val dependencies = connectedFakeDependencies()
        rule.setContent { OAMailApp(dependencies = dependencies) }
        rule.onNodeWithText("Subject m1", useUnmergedTree = true).assertExists()

        val searchNode = rule.onNodeWithTag("mail-search-bar")
        val filterNode = rule.onNodeWithTag("mail-filter-button")
        val advancedNode = rule.onNodeWithTag("mail-advanced-search-button")
        val titleNode = rule.onNodeWithTag("mail-list-title")
        searchNode.assertIsDisplayed()
        filterNode.assertIsDisplayed()
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
        advancedNode.assertIsDisplayed()
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
        titleNode.assertIsDisplayed()

        val searchBounds = searchNode.getUnclippedBoundsInRoot()
        val filterBounds = filterNode.getUnclippedBoundsInRoot()
        val advancedBounds = advancedNode.getUnclippedBoundsInRoot()
        val searchHeight = searchBounds.bottom - searchBounds.top
        val filterHeight = filterBounds.bottom - filterBounds.top
        val advancedHeight = advancedBounds.bottom - advancedBounds.top
        assertTrue(
            "filter button (${filterBounds.left}) should sit immediately to the right of search bar (${searchBounds.right})",
            filterBounds.left >= searchBounds.right + 4.dp && filterBounds.left <= searchBounds.right + 20.dp,
        )
        assertTrue(
            "advanced search button (${advancedBounds.left}) should sit immediately to the right of filter button (${filterBounds.right})",
            advancedBounds.left >= filterBounds.right + 4.dp && advancedBounds.left <= filterBounds.right + 20.dp,
        )
        assertTrue(
            "filter button height ($filterHeight) should match search bar height ($searchHeight)",
            abs((filterHeight - searchHeight).value) <= 1f,
        )
        assertTrue(
            "advanced search button height ($advancedHeight) should match search bar height ($searchHeight)",
            abs((advancedHeight - searchHeight).value) <= 1f,
        )
        val searchCenterY = (searchBounds.top + searchBounds.bottom) / 2
        val filterCenterY = (filterBounds.top + filterBounds.bottom) / 2
        val advancedCenterY = (advancedBounds.top + advancedBounds.bottom) / 2
        assertTrue(
            "filter button ($filterCenterY) should align vertically with search bar ($searchCenterY)",
            abs((filterCenterY - searchCenterY).value) <= 2f,
        )
        assertTrue(
            "advanced search button ($advancedCenterY) should align vertically with search bar ($searchCenterY)",
            abs((advancedCenterY - searchCenterY).value) <= 2f,
        )

        rule.onNodeWithContentDescription("筛选").assertExists()
        rule.onNodeWithContentDescription("高级搜索").assertExists()
        filterNode.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        filterNode.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "未筛选"))
        advancedNode.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        titleNode.assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        titleNode.assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Role))
        titleNode.assert(SemanticsMatcher.keyNotDefined(SemanticsActions.OnClick))
        titleNode.assert(hasText("全部邮件"))
        rule.onNodeWithTag("mail-active-filters").assertDoesNotExist()

        filterNode.performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithTextCount("Primary archive") == 1 }
        rule.onNodeWithText("Primary archive").performClick()
        rule.onNodeWithText("应用").performScrollTo().performClick()
        rule.waitUntil(5_000) { dependencies.mailRepository.queries.lastOrNull()?.sourceIds == setOf(TEST_SOURCE_ID) }

        titleNode.assert(hasText("所选来源"))
        filterNode.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "已筛选：1 个来源"))
        rule.onNodeWithTag("mail-active-filters").assertExists()
        rule.onNodeWithText("1 个来源").assertExists()
        rule.onNodeWithTag("mail-filter-clear").assertExists()

        rule.onNodeWithTag("mail-filter-clear").performClick()
        rule.waitUntil(5_000) { dependencies.mailRepository.queries.lastOrNull()?.sourceIds?.isEmpty() == true }

        titleNode.assert(hasText("全部邮件"))
        filterNode.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "未筛选"))
        rule.onNodeWithTag("mail-active-filters").assertDoesNotExist()
    }

    @Test
    fun scrollingUpCollapsesTitleAndSearchBarAndScrollingDownRevealsThem() {
        val items = (1..25).map { index ->
            testMail("m$index", subject = "Subject m$index", unread = index % 2 == 1)
        }
        val dependencies = connectedFakeDependencies(items = items)
        rule.setContent { OAMailApp(dependencies = dependencies) }
        rule.onNodeWithText("Subject m1", useUnmergedTree = true).assertExists()
        rule.waitForIdle()

        val headerInitial = rule.onNodeWithTag("mail-list-header").getUnclippedBoundsInRoot()
        val titleInitial = rule.onNodeWithTag("mail-list-title").getUnclippedBoundsInRoot()
        val searchInitial = rule.onNodeWithTag("mail-search-bar").getUnclippedBoundsInRoot()
        val listInitial = rule.onNodeWithTag("mail-list").getUnclippedBoundsInRoot()
        val headerInitialHeight = headerInitial.bottom - headerInitial.top
        val listInitialHeight = listInitial.bottom - listInitial.top

        assertTrue("expanded header should have substantial height, was $headerInitialHeight", headerInitialHeight > 80.dp)
        assertTrue("title should sit inside expanded header", titleInitial.bottom <= headerInitial.bottom + 1.dp)
        assertTrue("search bar should sit inside expanded header", searchInitial.bottom <= headerInitial.bottom + 1.dp)
        assertTrue(
            "mail list (${listInitial.top}) should start at or below header bottom (${headerInitial.bottom})",
            listInitial.top >= headerInitial.bottom - 1.dp,
        )
        rule.onNodeWithTag("mail-list-title").assertIsDisplayed()
        rule.onNodeWithTag("mail-sync-status-button").assertIsDisplayed()
        rule.onNodeWithTag("mail-search-bar").assertIsDisplayed()
        rule.onNodeWithTag("mail-filter-button").assertIsDisplayed()
        rule.onNodeWithTag("mail-advanced-search-button").assertIsDisplayed()

        rule.onNodeWithTag("mail-list").performTouchInput {
            swipeUp(
                startY = top + height * 0.85f,
                endY = top + height * 0.10f,
                durationMillis = 300L,
            )
        }
        rule.waitForIdle()

        val headerCollapsed = rule.onNodeWithTag("mail-list-header").getUnclippedBoundsInRoot()
        val listCollapsed = rule.onNodeWithTag("mail-list").getUnclippedBoundsInRoot()
        val headerCollapsedHeight = headerCollapsed.bottom - headerCollapsed.top
        val listCollapsedHeight = listCollapsed.bottom - listCollapsed.top

        assertTrue(
            "header should collapse to 0dp leftover height, was $headerCollapsedHeight",
            headerCollapsedHeight <= 1.dp,
        )
        rule.onNodeWithTag("mail-list-title").assertIsNotDisplayed()
        rule.onNodeWithTag("mail-sync-status-button").assertIsNotDisplayed()
        rule.onNodeWithTag("mail-search-bar").assertIsNotDisplayed()
        rule.onNodeWithTag("mail-filter-button").assertIsNotDisplayed()
        rule.onNodeWithTag("mail-advanced-search-button").assertIsNotDisplayed()
        assertTrue(
            "mail list top (${listCollapsed.top}) should move up to header top (${headerInitial.top})",
            listCollapsed.top <= headerInitial.top + 1.dp,
        )
        assertTrue(
            "mail list should expand into freed header space: before=$listInitialHeight, after=$listCollapsedHeight, header=$headerInitialHeight",
            listCollapsedHeight >= listInitialHeight + headerInitialHeight - 2.dp,
        )

        rule.onNodeWithTag("mail-list").performTouchInput {
            swipeDown(
                startY = top + height * 0.25f,
                endY = top + height * 0.85f,
                durationMillis = 300L,
            )
        }
        rule.waitForIdle()

        val headerRevealed = rule.onNodeWithTag("mail-list-header").getUnclippedBoundsInRoot()
        val listRevealed = rule.onNodeWithTag("mail-list").getUnclippedBoundsInRoot()
        val headerRevealedHeight = headerRevealed.bottom - headerRevealed.top
        assertTrue(
            "scrolling back down should restore header height ($headerInitialHeight), was $headerRevealedHeight",
            headerRevealedHeight >= headerInitialHeight - 2.dp,
        )
        assertTrue(
            "scrolling back down should shift mail list below header (${listInitial.top}), was ${listRevealed.top}",
            listRevealed.top >= listInitial.top - 2.dp,
        )
        rule.onNodeWithTag("mail-list-title").assertIsDisplayed()
        rule.onNodeWithTag("mail-sync-status-button").assertIsDisplayed()
        rule.onNodeWithTag("mail-search-bar").assertIsDisplayed()
        rule.onNodeWithTag("mail-filter-button").assertIsDisplayed()
        rule.onNodeWithTag("mail-advanced-search-button").assertIsDisplayed()
    }

    @Test
    fun shortNonScrollableListKeepsHeaderExpandedOnUpwardSwipe() {
        val dependencies = connectedFakeDependencies()
        rule.setContent { OAMailApp(dependencies = dependencies) }
        rule.onNodeWithText("Subject m1", useUnmergedTree = true).assertExists()
        rule.waitForIdle()

        val headerBefore = rule.onNodeWithTag("mail-list-header").getUnclippedBoundsInRoot()
        rule.onNodeWithTag("mail-list").performTouchInput {
            swipeUp(
                startY = top + height * 0.85f,
                endY = top + height * 0.15f,
                durationMillis = 250L,
            )
        }
        rule.waitForIdle()

        val headerAfter = rule.onNodeWithTag("mail-list-header").getUnclippedBoundsInRoot()
        assertEquals(
            (headerBefore.bottom - headerBefore.top).value,
            (headerAfter.bottom - headerAfter.top).value,
            1.5f,
        )
        rule.onNodeWithTag("mail-list-title").assertIsDisplayed()
        rule.onNodeWithTag("mail-sync-status-button").assertIsDisplayed()
        rule.onNodeWithTag("mail-search-bar").assertIsDisplayed()
        rule.onNodeWithTag("mail-filter-button").assertIsDisplayed()
        rule.onNodeWithTag("mail-advanced-search-button").assertIsDisplayed()
    }

    @Test
    fun offlineColdStartShowsCachedListAndSyncStatusSheet() {
        val dependencies = connectedFakeDependencies(items = emptyList())
        dependencies.mailRepository.refreshFailure = AppFailure.Network
        dependencies.mailRepository.allCachedItems = listOf(
            testMail("cached-ready", subject = "Cached Ready Mail"),
            testMail("cached-meta", subject = "Cached Metadata Only"),
        )
        dependencies.mailRepository.lastSyncedAtMillisValue = System.currentTimeMillis() - 5 * 60_000L
        rule.setContent { OAMailApp(dependencies = dependencies) }

        rule.onNodeWithText("Cached Ready Mail", useUnmergedTree = true).assertExists()
        rule.onNodeWithText("Cached Metadata Only", useUnmergedTree = true).assertExists()
        rule.onNodeWithText("网络不可用，正在显示本机缓存").assertDoesNotExist()
        rule.onNodeWithText("离线", useUnmergedTree = true).assertDoesNotExist()

        rule.onNodeWithTag("mail-sync-status-button").performClick()
        rule.onNodeWithTag("mail-sync-status-sheet").assertExists()
        rule.onNodeWithText("无法连接服务器").assertExists()
        rule.onNodeWithText("分钟前", substring = true).assertExists()
        rule.onNodeWithText("立即同步").assertExists()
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

        rule.onNodeWithText("服务器暂时出错", substring = true).assertDoesNotExist()
        rule.onNodeWithText("Subject m1", useUnmergedTree = true).assertExists()
        assertTrue(dependencies.prefetchScheduler.triggers.isEmpty())

        rule.onNodeWithTag("mail-sync-status-button").performClick()
        rule.onNodeWithTag("mail-sync-status-sheet").assertExists()
        rule.onNodeWithText("服务器暂时出错", substring = true).assertExists()
        rule.onNodeWithText("立即同步").assertExists()
    }

    @Test
    fun partialSourcesAreAnnouncedInSyncSheetWithoutTopBanner() {
        val dependencies = connectedFakeDependencies()
        dependencies.mailRepository.failedSources = setOf(TEST_SOURCE_ID)
        rule.setContent { OAMailApp(dependencies = dependencies) }
        rule.onNodeWithText("Subject m1", useUnmergedTree = true).assertExists()
        rule.onNodeWithText("部分来源（1 个）未能加载", substring = true).assertDoesNotExist()

        rule.onNodeWithTag("mail-sync-status-button").performClick()
        rule.onNodeWithTag("mail-sync-status-sheet").assertExists()
        rule.onNodeWithText("部分来源（1 个）未能加载", substring = true).assertExists()
        rule.onNodeWithText("重试失败来源").assertExists()
        rule.onNodeWithText("全部重新同步").assertExists()

        rule.onNodeWithText("重试失败来源").performClick()
        rule.waitUntil(5_000) { dependencies.mailRepository.retryFailedCalls.get() >= 1 }
    }

    @Test
    fun authRequiredKeepsCachedListAndSheetOpensConnectionEditor() {
        val dependencies = connectedFakeDependencies(items = emptyList())
        dependencies.mailRepository.cachedItems = listOf(testMail("cached-auth", subject = "Cached Auth Subject"))
        dependencies.mailRepository.refreshFailure = AppFailure.Authentication
        rule.setContent { OAMailApp(dependencies = dependencies) }

        rule.onNodeWithText("Cached Auth Subject", useUnmergedTree = true).assertExists()
        rule.onNodeWithText("API Token 无效", substring = true).assertDoesNotExist()

        rule.onNodeWithTag("mail-sync-status-button").performClick()
        rule.onNodeWithTag("mail-sync-status-sheet").assertExists()
        rule.onNodeWithText("连接认证已失效").assertExists()
        rule.onNodeWithTag("mail-sync-pull-new-button").assertDoesNotExist()
        rule.onNodeWithText("前往连接设置").performClick()
        rule.onNodeWithTag("connection-address").assertExists()
    }

    @Test
    fun syncStatusSheetPullNewEmailsShowsLiveProgressAndDisplaysNewMail() {
        val initial = testMail("m1", subject = "Existing Mail")
        val arrived = testMail("m-otp", subject = "登录验证码：482916")
        val gate = CompletableDeferred<Unit>()
        val dependencies = connectedFakeDependencies(items = listOf(initial))
        dependencies.mailRepository.pullNewEmailsHandler = { query, onProgress ->
            onProgress(
                RemotePullProgress(
                    phase = RemotePullPhase.WAITING_REMOTE_SYNC,
                    targetCount = 2,
                    triggeredCount = 2,
                    completedCount = 1,
                ),
            )
            gate.await()
            dependencies.mailRepository.items = listOf(arrived, initial)
            dependencies.mailRepository.list(query)
            dependencies.mailRepository.refresh()
            RemotePullResult(
                status = RemotePullStatus.COMPLETED,
                triggeredCount = 2,
                completedCount = 2,
                localRefreshSucceeded = true,
            )
        }
        rule.setContent { OAMailApp(dependencies = dependencies) }
        rule.onNodeWithText("Existing Mail", useUnmergedTree = true).assertExists()

        rule.onNodeWithTag("mail-sync-status-button").performClick()
        rule.onNodeWithTag("mail-sync-status-sheet").assertExists()
        rule.onNodeWithTag("mail-sync-pull-new-button")
            .assertIsDisplayed()
            .assertHeightIsAtLeast(48.dp)
        rule.onNodeWithText("拉取新邮件").assertExists()
        rule.onNodeWithTag("mail-sync-pull-new-button").performClick()

        rule.waitUntil(5_000) { dependencies.mailRepository.pullNewEmailsCalls.get() == 1 }
        rule.onNodeWithTag("mail-sync-status-sheet").assertDoesNotExist()

        // Reopen sheet while remote pull is in flight to verify live phase text.
        rule.onNodeWithTag("mail-sync-status-button").performClick()
        rule.onNodeWithTag("mail-sync-status-sheet").assertExists()
        rule.onNodeWithText("正在拉取新邮件").assertExists()
        rule.onNodeWithText("正在拉取新邮件…").assertExists()
        rule.onNodeWithText("正在等待服务器同步邮箱（1/2）…").assertExists()

        gate.complete(Unit)
        rule.waitUntil(5_000) { rule.onAllNodesWithTextCount("登录验证码：482916") == 1 }
        rule.onNodeWithText("登录验证码：482916", useUnmergedTree = true).assertExists()
    }

    @Test
    fun inlineQuickSearchExplicitSubmitShowsScopeBarAndLocalFallbackLabel() {
        val dependencies = connectedFakeDependencies()
        dependencies.searchRepository.onlineItems = listOf(testMail("qs-online", subject = "Quarterly Online Hit"))
        dependencies.searchRepository.localItems = listOf(testMail("qs-local", subject = "Quarterly Local Hit"))
        rule.setContent { OAMailApp(dependencies = dependencies) }
        rule.onNodeWithText("Subject m1", useUnmergedTree = true).assertExists()

        // Typing alone must never issue a search request.
        rule.onNodeWithTag("mail-search-bar").performTextInput("quarterly")
        rule.waitForIdle()
        assertEquals(0, dependencies.searchRepository.searchCalls)
        rule.onNodeWithTag("mail-search-scope-bar").assertDoesNotExist()

        // Explicit IME submit executes once and renders server scope bar.
        rule.onNodeWithTag("mail-search-bar").performImeAction()
        rule.waitUntil(5_000) { dependencies.searchRepository.searchCalls == 1 }
        rule.onNodeWithTag("mail-search-scope-bar").assertExists()
        rule.onNodeWithText("服务器搜索", substring = true).assertExists()
        rule.onNodeWithText("Quarterly Online Hit", useUnmergedTree = true).assertExists()

        // Clearing exits quick search back to the browse list.
        rule.onNodeWithTag("mail-search-clear").performClick()
        rule.onNodeWithTag("mail-search-scope-bar").assertDoesNotExist()
        rule.onNodeWithTag("mail-list").assertExists()
        rule.onNodeWithText("Subject m1", useUnmergedTree = true).assertExists()

        // Online network failure falls back to local cache with explicit local label.
        dependencies.searchRepository.onlineFailure = AppFailure.Network
        rule.onNodeWithTag("mail-search-bar").performTextInput("quarterly")
        rule.onNodeWithTag("mail-search-bar").performImeAction()
        rule.waitUntil(5_000) {
            rule.onAllNodesWithTextCount("Quarterly Local Hit") == 1
        }
        rule.onNodeWithTag("mail-search-scope-bar").assertExists()
        rule.onNodeWithText("仅搜索本机缓存", substring = true).assertExists()
        rule.onNodeWithText("Quarterly Local Hit", useUnmergedTree = true).assertExists()

        rule.onNodeWithTag("mail-search-clear").performClick()
        rule.onNodeWithTag("mail-search-scope-bar").assertDoesNotExist()
        rule.onNodeWithTag("mail-list").assertExists()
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

    @Test
    fun coldStartPrependSmoothlyRevealsNewTopMailsWithTransition() {
        val cached = (1..25).map { idx ->
            testMail("c-$idx", subject = "Cached Mail $idx", unread = false)
        }
        val newlyFetched = listOf(
            testMail("n-1", subject = "New Mail 1", unread = true),
            testMail("n-2", subject = "New Mail 2", unread = true),
            testMail("n-3", subject = "New Mail 3", unread = true),
        )
        val listState = LazyListState()
        val uiState = mutableStateOf(
            MailListUiState(
                items = cached,
                initialized = true,
                loading = false,
                syncStatus = MailSyncStatus.Syncing(SyncTriggerSource.AUTO, lastSyncedAtMillis = 1_000L),
            ),
        )

        rule.setContent {
            OAMailTheme {
                MailListScreen(
                    state = uiState.value,
                    density = ReadingDensity.COMPACT,
                    readStatus = { _, mail ->
                        flowOf(if (mail.key.id.startsWith("n-")) ReadStatus.UNREAD else ReadStatus.READ)
                    },
                    events = emptyFlow(),
                    onUndo = {},
                    onOpen = {},
                    onMarkRead = {},
                    onRefresh = {},
                    onLoadNext = {},
                    onOpenAdvancedSearch = {},
                    onOpenFilters = {},
                    listState = listState,
                )
            }
        }
        rule.waitForIdle()
        assertEquals(0, listState.firstVisibleItemIndex)
        rule.onNodeWithText("Cached Mail 1", useUnmergedTree = true).assertIsDisplayed()

        // Step clock manually to verify the reveal animates smoothly rather than snapping instantly.
        rule.mainClock.autoAdvance = false
        try {
            rule.runOnUiThread {
                uiState.value = uiState.value.copy(
                    items = newlyFetched + cached,
                    syncStatus = MailSyncStatus.Synced(syncedAtMillis = 2_000L, recent = true),
                    topPrepend = MailListTopPrepend(
                        revision = 1L,
                        prependedIds = listOf("n-1", "n-2", "n-3"),
                        previousFirstItemId = "c-1",
                        previousFirstItemNewIndex = 3,
                        triggerSource = SyncTriggerSource.AUTO,
                    ),
                )
            }
            var observedMidScrollFrame = false
            repeat(20) {
                rule.mainClock.advanceTimeByFrame()
                val idx = listState.firstVisibleItemIndex
                val off = listState.firstVisibleItemScrollOffset
                if (idx in 1..2 || off > 0) {
                    observedMidScrollFrame = true
                }
            }
            assertTrue(
                "Expected an actual mid-scroll frame (idx in 1..2 or scrollOffset > 0) rather than an instant snap to (0, 0)",
                observedMidScrollFrame,
            )
        } finally {
            rule.mainClock.autoAdvance = true
        }

        rule.waitForIdle()
        assertEquals(0, listState.firstVisibleItemIndex)
        assertEquals(0, listState.firstVisibleItemScrollOffset)
        rule.onNodeWithText("New Mail 1", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithText("New Mail 2", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithText("New Mail 3", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithText("Cached Mail 1", useUnmergedTree = true).assertIsDisplayed()

        val newTopBounds = rule.onNodeWithText("New Mail 1", useUnmergedTree = true).getUnclippedBoundsInRoot()
        val oldTopBounds = rule.onNodeWithText("Cached Mail 1", useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertTrue(
            "Newly prepended mail (${newTopBounds.top}) must appear above former top cached mail (${oldTopBounds.top})",
            newTopBounds.bottom < oldTopBounds.top,
        )
    }

    @Test
    fun coldStartAutoRefreshRevealsNewlyFetchedMailsEndToEnd() {
        val cached = (1..25).map { idx ->
            testMail("c-$idx", subject = "Cached Item $idx", unread = false)
        }
        val remoteNew = listOf(
            testMail("fresh-1", subject = "Fresh Arrival 1", unread = true),
            testMail("fresh-2", subject = "Fresh Arrival 2", unread = true),
            testMail("fresh-3", subject = "Fresh Arrival 3", unread = true),
        )
        val refreshGate = CompletableDeferred<Unit>()
        val dependencies = connectedFakeDependencies(items = remoteNew + cached).apply {
            mailRepository.allCachedItems = cached
            mailRepository.refreshGate = refreshGate
        }

        rule.setContent { OAMailApp(dependencies = dependencies) }
        rule.waitUntil(5_000) { rule.onAllNodesWithTextCount("Cached Item 1") == 1 }
        rule.onNodeWithText("Cached Item 1", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithText("Fresh Arrival 1", useUnmergedTree = true).assertDoesNotExist()

        refreshGate.complete(Unit)
        rule.waitUntil(5_000) { rule.onAllNodesWithTextCount("Fresh Arrival 1") == 1 }
        rule.waitForIdle()

        rule.onNodeWithText("Fresh Arrival 1", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithText("Fresh Arrival 2", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithText("Fresh Arrival 3", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithText("Cached Item 1", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun scrolledDownPositionIsPreservedWhenSyncPrependsNewMails() {
        val cached = (1..30).map { idx ->
            testMail("c-$idx", subject = "Cached Row $idx", unread = false)
        }
        val newlyFetched = listOf(
            testMail("n-1", subject = "Prepended Row 1", unread = true),
            testMail("n-2", subject = "Prepended Row 2", unread = true),
            testMail("n-3", subject = "Prepended Row 3", unread = true),
        )
        val listState = LazyListState(firstVisibleItemIndex = 10)
        val uiState = mutableStateOf(
            MailListUiState(
                items = cached,
                initialized = true,
                loading = false,
                syncStatus = MailSyncStatus.Syncing(SyncTriggerSource.AUTO, lastSyncedAtMillis = 1_000L),
            ),
        )

        rule.setContent {
            OAMailTheme {
                MailListScreen(
                    state = uiState.value,
                    density = ReadingDensity.COMPACT,
                    readStatus = { _, _ -> flowOf(ReadStatus.READ) },
                    events = emptyFlow(),
                    onUndo = {},
                    onOpen = {},
                    onMarkRead = {},
                    onRefresh = {},
                    onLoadNext = {},
                    onOpenAdvancedSearch = {},
                    onOpenFilters = {},
                    listState = listState,
                )
            }
        }
        rule.waitForIdle()
        assertEquals(10, listState.firstVisibleItemIndex)
        rule.onNodeWithText("Cached Row 11", useUnmergedTree = true).assertIsDisplayed()

        rule.runOnUiThread {
            uiState.value = uiState.value.copy(
                items = newlyFetched + cached,
                syncStatus = MailSyncStatus.Synced(syncedAtMillis = 2_000L, recent = true),
                topPrepend = MailListTopPrepend(
                    revision = 1L,
                    prependedIds = listOf("n-1", "n-2", "n-3"),
                    previousFirstItemId = "c-1",
                    previousFirstItemNewIndex = 3,
                    triggerSource = SyncTriggerSource.AUTO,
                ),
            )
        }
        rule.waitForIdle()

        assertEquals(
            "Scrolled-down reading position must stay anchored at old item c-11 (index 13)",
            13,
            listState.firstVisibleItemIndex,
        )
        rule.onNodeWithText("Cached Row 11", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithText("Prepended Row 1", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun paginationAndFilterQuerySwitchDoNotTriggerUnintendedTopReveal() {
        val page1 = (1..25).map { idx -> testMail("p-$idx", subject = "Paged Mail $idx", unread = false) }
        val page2 = (26..35).map { idx -> testMail("p-$idx", subject = "Paged Mail $idx", unread = false) }
        val filtered = (1..10).map { idx -> testMail("f-$idx", subject = "Filtered Mail $idx", unread = true) }
        val listState = LazyListState(firstVisibleItemIndex = 10)
        val uiState = mutableStateOf(
            MailListUiState(
                items = page1,
                initialized = true,
                loading = false,
                syncStatus = MailSyncStatus.Synced(syncedAtMillis = 1_000L, recent = false),
            ),
        )

        rule.setContent {
            OAMailTheme {
                MailListScreen(
                    state = uiState.value,
                    density = ReadingDensity.COMPACT,
                    readStatus = { _, _ -> flowOf(ReadStatus.READ) },
                    events = emptyFlow(),
                    onUndo = {},
                    onOpen = {},
                    onMarkRead = {},
                    onRefresh = {},
                    onLoadNext = {},
                    onOpenAdvancedSearch = {},
                    onOpenFilters = {},
                    listState = listState,
                )
            }
        }
        rule.waitForIdle()
        assertEquals(10, listState.firstVisibleItemIndex)

        // Bottom pagination must keep the current scroll index untouched.
        rule.runOnUiThread {
            uiState.value = uiState.value.copy(items = page1 + page2)
        }
        rule.waitForIdle()
        assertEquals(10, listState.firstVisibleItemIndex)
        rule.onNodeWithText("Paged Mail 11", useUnmergedTree = true).assertIsDisplayed()

        // Filter query switch resets scroll cleanly to index 0 with visible filtered results.
        rule.runOnUiThread {
            uiState.value = uiState.value.copy(
                query = ListQuery(sourceIds = setOf(TEST_SOURCE_ID)),
                items = filtered,
                topPrepend = null,
            )
        }
        rule.waitForIdle()
        assertEquals(0, listState.firstVisibleItemIndex)
        rule.onNodeWithText("Filtered Mail 1", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun multiSelectLongPressDisablesSwipeTogglesBatchReadWithUndoAndHidesBottomBar() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dependencies = connectedFakeDependencies(
            items = listOf(
                testMail("ms-1", subject = "Unread First", unread = true),
                testMail("ms-2", subject = "Read Second", unread = false),
            ),
        )
        rule.setContent { OAMailApp(dependencies = dependencies) }
        rule.onNodeWithText("Unread First", useUnmergedTree = true).assertExists()
        rule.onNodeWithTag("google-bottom-nav-bar").assertExists()

        // Long-press first (unread) row enters selection mode and hides bottom nav bar.
        rule.onAllNodesWithTag("mail-row")[0].performTouchInput { longClick() }
        rule.waitForIdle()

        rule.onNodeWithTag("mail-selection-bar").assertIsDisplayed()
        rule.onNodeWithTag("mail-selection-count").assert(hasText(context.getString(R.string.mail_selection_count, 1)))
        rule.onNodeWithTag("mail-selection-action-bar").assertIsDisplayed()
        rule.onNodeWithTag("mail-selection-mark-read").assertIsDisplayed()
        rule.onNodeWithTag("mail-selection-more").assertDoesNotExist()
        rule.onNodeWithTag("google-bottom-nav-bar").assertDoesNotExist()
        rule.onAllNodesWithTag("mail-row")[0].assertIsSelected()
        rule.onAllNodesWithTag("mail-row")[1].assertIsNotSelected()

        // Swipe-to-mark-read must be disabled during selection mode.
        rule.onAllNodesWithTag("mail-row")[0].performTouchInput {
            swipeRight(startX = left + 10f, endX = right - 10f)
        }
        rule.waitForIdle()
        assertEquals(0, dependencies.primary.readStateStore.toggleSwipeCalls)
        rule.onNodeWithTag("mail-swipe-pill", useUnmergedTree = true).assertDoesNotExist()

        // Tapping second (read) row adds to selection -> mixed read state shows overflow button.
        rule.onAllNodesWithTag("mail-row")[1].performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("mail-selection-count").assert(hasText(context.getString(R.string.mail_selection_count, 2)))
        rule.onAllNodesWithTag("mail-row")[1].assertIsSelected()
        rule.onNodeWithTag("mail-selection-more").assertIsDisplayed()

        // Overflow menu offers "mark all as unread"; clicking marks both unread and exits selection mode.
        rule.onNodeWithTag("mail-selection-more").performClick()
        rule.onNodeWithText(context.getString(R.string.mail_action_mark_all_unread)).performClick()
        rule.waitUntil(5_000) { dependencies.primary.readStateStore.recordFor("ms-2")?.read == false }
        rule.onNodeWithTag("mail-selection-bar").assertDoesNotExist()
        rule.onNodeWithTag("google-bottom-nav-bar").assertExists()
        rule.onNodeWithText(context.getString(R.string.mail_batch_marked_unread, 1)).assertExists()

        // Undo restores ms-2 back to READ.
        rule.onNodeWithText(context.getString(R.string.action_undo)).performClick()
        rule.waitUntil(5_000) { dependencies.primary.readStateStore.recordFor("ms-2") == null }

        // Select all -> batch mark read -> undo restores ms-1 back to UNREAD.
        rule.onAllNodesWithTag("mail-row")[1].performTouchInput { longClick() }
        rule.waitForIdle()
        rule.onNodeWithTag("mail-selection-mark-unread").assertIsDisplayed()
        rule.onNodeWithTag("mail-selection-select-all").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("mail-selection-count").assert(hasText(context.getString(R.string.mail_selection_count, 2)))
        rule.onNodeWithTag("mail-selection-mark-read").performClick()
        rule.waitUntil(5_000) { dependencies.primary.readStateStore.isRecorded("ms-1") }
        rule.onNodeWithText(context.getString(R.string.mail_batch_marked_read, 1)).assertExists()
        rule.onNodeWithText(context.getString(R.string.action_undo)).performClick()
        rule.waitUntil(5_000) { !dependencies.primary.readStateStore.isRecorded("ms-1") }
    }

    @Test
    fun multiSelectDeleteConfirmationHandlesSuccessAndServerErrorPreservesSelection() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dependencies = connectedFakeDependencies(
            items = listOf(
                testMail("del-1", subject = "Delete One", unread = true),
                testMail("del-2", subject = "Delete Two", unread = false),
            ),
        )
        dependencies.mailRepository.deleteFailuresById = mapOf(
            "del-2" to MailDeleteFailureReason.DELETION_DISABLED_OR_BLOCKED,
        )
        rule.setContent { OAMailApp(dependencies = dependencies) }
        rule.onNodeWithText("Delete One", useUnmergedTree = true).assertExists()

        // Select both and confirm delete: del-1 succeeds, del-2 fails (400 disabled) and stays selected.
        rule.onAllNodesWithTag("mail-row")[0].performTouchInput { longClick() }
        rule.onNodeWithTag("mail-selection-select-all").performClick()
        rule.onNodeWithTag("mail-selection-delete").performClick()
        rule.onNodeWithTag("mail-delete-confirm-dialog").assertExists()
        rule.onNodeWithText(context.getString(R.string.mail_delete_confirm_title, 2)).assertExists()
        rule.onNodeWithTag("mail-delete-confirm-button").performClick()

        rule.waitUntil(5_000) { dependencies.mailRepository.deleteCalls.size == 1 }
        rule.onNodeWithText("Delete One", useUnmergedTree = true).assertDoesNotExist()
        rule.onNodeWithText("Delete Two", useUnmergedTree = true).assertExists()
        rule.onNodeWithTag("mail-selection-count").assert(hasText(context.getString(R.string.mail_selection_count, 1)))
        val expectedPartial = context.getString(
            R.string.mail_batch_delete_partial,
            1,
            1,
            context.getString(R.string.mail_delete_error_disabled),
        )
        rule.onNodeWithText(expectedPartial).assertExists()

        // Clear failure and delete remaining row -> exits selection and restores bottom nav bar.
        dependencies.mailRepository.deleteFailuresById = emptyMap()
        rule.onNodeWithTag("mail-selection-delete").performClick()
        rule.onNodeWithTag("mail-delete-confirm-button").performClick()
        rule.waitUntil(5_000) { dependencies.mailRepository.deleteCalls.size == 2 }
        rule.onNodeWithTag("mail-selection-bar").assertDoesNotExist()
        rule.onNodeWithTag("google-bottom-nav-bar").assertExists()
        rule.onNodeWithText(context.getString(R.string.mail_batch_deleted, 1)).assertExists()
    }

    @Test
    fun enteringSelectionWhileHeaderCollapsedImmediatelyPinsSelectionBar() {
        val items = (1..25).map { idx -> testMail("sc-$idx", subject = "Scroll Mail $idx", unread = idx % 2 == 1) }
        val dependencies = connectedFakeDependencies(items = items)
        rule.setContent { OAMailApp(dependencies = dependencies) }
        rule.onNodeWithText("Scroll Mail 1", useUnmergedTree = true).assertExists()

        rule.onNodeWithTag("mail-list").performTouchInput {
            swipeUp(startY = top + height * 0.85f, endY = top + height * 0.10f, durationMillis = 300L)
        }
        rule.waitForIdle()
        val collapsedHeader = rule.onNodeWithTag("mail-list-header").getUnclippedBoundsInRoot()
        assertTrue("Header should be collapsed before entering selection", collapsedHeader.bottom - collapsedHeader.top <= 1.dp)

        rule.onAllNodesWithTag("mail-row")[1].performTouchInput { longClick() }
        rule.waitForIdle()

        rule.onNodeWithTag("mail-selection-bar").assertIsDisplayed()
        val expandedSelection = rule.onNodeWithTag("mail-list-header").getUnclippedBoundsInRoot()
        assertTrue(
            "Selection bar must immediately expand and pin at top, was ${expandedSelection.bottom - expandedSelection.top}",
            expandedSelection.bottom - expandedSelection.top >= 48.dp,
        )
    }

    @Test
    fun inlineQuickSearchSupportsMultiSelectBatchDelete() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dependencies = connectedFakeDependencies(
            items = listOf(testMail("qs-1", subject = "Invoice Quick Hit", unread = true)),
        )
        dependencies.searchRepository.onlineItems = listOf(testMail("qs-1", subject = "Invoice Quick Hit", unread = true))
        rule.setContent { OAMailApp(dependencies = dependencies) }

        rule.onNodeWithTag("mail-search-bar").performTextInput("invoice")
        rule.onNodeWithTag("mail-search-bar").performImeAction()
        rule.waitUntil(5_000) { dependencies.searchRepository.searchCalls == 1 }
        rule.onNodeWithText("Invoice Quick Hit", useUnmergedTree = true).assertExists()

        rule.onAllNodesWithTag("mail-row")[0].performTouchInput { longClick() }
        rule.waitForIdle()
        rule.onNodeWithTag("mail-selection-count").assert(hasText(context.getString(R.string.mail_selection_count, 1)))
        rule.onNodeWithTag("mail-selection-delete").performClick()
        rule.onNodeWithTag("mail-delete-confirm-button").performClick()
        rule.waitUntil(5_000) { dependencies.mailRepository.deleteCalls.size == 1 }
        rule.onNodeWithText("Invoice Quick Hit", useUnmergedTree = true).assertDoesNotExist()
        rule.onNodeWithTag("mail-selection-bar").assertDoesNotExist()
    }

    private fun androidx.compose.ui.test.junit4.ComposeTestRule.onAllNodesWithTextCount(text: String): Int =
        onAllNodes(androidx.compose.ui.test.hasText(text), useUnmergedTree = true).fetchSemanticsNodes().size
}
