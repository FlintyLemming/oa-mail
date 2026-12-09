package moe.flinty.oamail.ui

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.time.LocalDate
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.mail.SearchScope
import moe.flinty.oamail.mail.SearchSort
import moe.flinty.oamail.mail.SourceSummary
import moe.flinty.oamail.ui.mail.MailSearchScreen
import moe.flinty.oamail.ui.mail.MailSearchViewModel
import moe.flinty.oamail.ui.mail.SearchForm
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MailSearchTest {
    @get:Rule
    val rule = createComposeRule()

    /**
     * Click through the node's semantics action: typing raises the soft keyboard, whose resize
     * animation can move a coordinate-based click off the button on some runs.
     */
    private fun SemanticsNodeInteraction.tap(): SemanticsNodeInteraction =
        performScrollTo().performSemanticsAction(SemanticsActions.OnClick)

    private fun scrollToForm() {
        rule.onNodeWithTag("search-list").performScrollToIndex(0)
    }

    private fun testSearchViewModel(recorder: SearchRecorder) = MailSearchViewModel(
        searchRepository = recorder,
        readStateStore = FakeReadStateStore(),
        loadSources = { listOf(SourceSummary(TEST_SOURCE_ID, "Primary archive")) },
    )

    @Test
    fun emptyKeywordAndSortOnlyDoesNotCallNetwork() {
        val recorder = SearchRecorder()
        val viewModel = testSearchViewModel(recorder)
        rule.setContent { MailSearchScreen(viewModel = viewModel) }
        rule.onNodeWithText("搜索").tap()
        rule.onNodeWithText("请输入关键词或选择筛选条件").assertExists()
        rule.runOnIdle { viewModel.update(SearchForm(sort = SearchSort.RELEVANCE)) }
        rule.onNodeWithText("搜索").tap()
        rule.onNodeWithText("请输入关键词或选择筛选条件").assertExists()
        assertEquals(0, recorder.searchCalls)
    }

    @Test
    fun keywordSearchIsLabelledAsServerScope() {
        val recorder = SearchRecorder().apply { onlineItems = listOf(testMail("s1", subject = "Budget")) }
        rule.setContent { MailSearchScreen(viewModel = testSearchViewModel(recorder)) }
        rule.onNodeWithTag("search-keywords").performTextInput("budget")
        rule.onNodeWithText("搜索").tap()
        rule.onNodeWithText("搜索服务器归档", substring = true).assertExists()
        rule.onNodeWithText("Budget", useUnmergedTree = true).assertExists()
        assertEquals(SearchScope.ONLINE, recorder.queries.single().second)
    }

    @Test
    fun dateOnlyFilterIsARealCriterionAndStaysUtcCalendarDay() {
        val recorder = SearchRecorder()
        val viewModel = testSearchViewModel(recorder)
        rule.setContent { MailSearchScreen(viewModel = viewModel) }
        val day = LocalDate.of(2026, 3, 1)
        rule.runOnIdle { viewModel.update(SearchForm(dateFrom = day, dateTo = day)) }
        rule.onNodeWithText("搜索").tap()
        rule.waitUntil(5_000) { recorder.searchCalls == 1 }
        val query = recorder.queries.single().first
        assertEquals(day, query.dateFrom)
        assertEquals(day, query.dateTo)
        assertEquals("", query.keywords)
    }

    @Test
    fun manualMailboxOutsideSuggestionsIsAccepted() {
        val recorder = SearchRecorder()
        val viewModel = testSearchViewModel(recorder)
        rule.setContent { MailSearchScreen(viewModel = viewModel) }
        rule.runOnIdle { viewModel.update(SearchForm(mailbox = "Typed.Person@Mail.Example")) }
        rule.onNodeWithText("搜索").tap()
        rule.waitUntil(5_000) { recorder.searchCalls == 1 }
        assertEquals(1, recorder.queries.single().first.mailboxes.size)
    }

    @Test
    fun invalidMailboxIsRejectedLocally() {
        val recorder = SearchRecorder()
        val viewModel = testSearchViewModel(recorder)
        rule.setContent { MailSearchScreen(viewModel = viewModel) }
        rule.runOnIdle { viewModel.update(SearchForm(mailbox = "not-an-address")) }
        rule.onNodeWithText("搜索").tap()
        rule.onNodeWithText("邮箱地址格式无效").assertExists()
        assertEquals(0, recorder.searchCalls)
    }

    @Test
    fun onlineFailureKeepsResultsAndOffersLabelledLocalSearch() {
        val recorder = SearchRecorder().apply {
            onlineItems = listOf(testMail("s1", subject = "First result"))
            localItems = listOf(testMail("l1", subject = "本机结果"))
        }
        val viewModel = testSearchViewModel(recorder)
        rule.setContent { MailSearchScreen(viewModel = viewModel) }
        rule.onNodeWithTag("search-keywords").performTextInput("report")
        rule.onNodeWithText("搜索").tap()
        rule.onNodeWithText("First result", useUnmergedTree = true).assertExists()

        recorder.onlineFailure = AppFailure.Network
        scrollToForm()
        rule.onNodeWithText("搜索").tap()
        rule.onNodeWithText("网络不可用", substring = true).assertExists()
        rule.onNodeWithText("First result", useUnmergedTree = true).assertExists()
        rule.onNodeWithText("搜索服务器归档", substring = true).assertExists()

        rule.onNodeWithText("改为搜索本机缓存").tap()
        rule.onNodeWithText("仅搜索本机缓存", substring = true).assertExists()
        rule.onNodeWithText("本机结果", useUnmergedTree = true).assertExists()
    }

    @Test
    fun missingSearchPermissionDisablesOnlineButKeepsLocal() {
        val recorder = SearchRecorder().apply { onlineFailure = AppFailure.CapabilityDenied }
        rule.setContent { MailSearchScreen(viewModel = testSearchViewModel(recorder)) }
        rule.onNodeWithTag("search-keywords").performTextInput("report")
        rule.onNodeWithText("搜索").tap()
        rule.onNodeWithText("没有在线搜索权限", substring = true).assertExists()
        scrollToForm()
        rule.onNodeWithText("搜索").assertIsNotEnabled()
        rule.onNodeWithText("改为搜索本机缓存").tap()
        rule.waitUntil(5_000) { recorder.queries.any { it.second == SearchScope.LOCAL_CACHE } }
    }

    @Test
    fun emptyLocalResultDoesNotClaimArchiveIsEmpty() {
        val recorder = SearchRecorder()
        rule.setContent { MailSearchScreen(viewModel = testSearchViewModel(recorder)) }
        rule.onNodeWithTag("search-keywords").performTextInput("中文")
        rule.onNodeWithText("搜索本机缓存").tap()
        rule.onNodeWithText("不代表服务器归档中没有", substring = true).assertExists()
        assertTrue(recorder.queries.single().first.keywords == "中文")
    }

    @Test
    fun searchThenDetailThenBackKeepsResults() {
        val dependencies = connectedFakeDependencies()
        dependencies.searchRepository.onlineItems = listOf(testMail("s9", subject = "Kept result"))
        rule.setContent { OAMailApp(dependencies = dependencies) }
        rule.onNodeWithTag("mail-advanced-search-button").performClick()
        rule.onNodeWithTag("search-keywords").performTextInput("kept")
        rule.onNodeWithText("搜索").tap()
        rule.onNodeWithText("Kept result").tap()
        rule.onNodeWithText("此邮件正文尚未缓存").assertExists()
        rule.onNodeWithTag("search-keywords").assertDoesNotExist()
        rule.onNodeWithContentDescription("返回").performClick()
        rule.onNodeWithText("Kept result", useUnmergedTree = true).assertExists()
        assertEquals(1, dependencies.searchRepository.searchCalls)
    }

    @Test
    fun homeKeywordAndFiltersPrefillAdvancedSearchWithoutAutoSubmitting() {
        val dependencies = connectedFakeDependencies()
        rule.setContent { OAMailApp(dependencies = dependencies) }
        rule.onNodeWithText("Subject m1", useUnmergedTree = true).assertExists()

        // Apply source filter on MailList and type a keyword without submitting.
        rule.onNodeWithTag("mail-filter-button").performClick()
        rule.waitUntil(5_000) {
            rule.onAllNodes(androidx.compose.ui.test.hasText("Primary archive"), useUnmergedTree = true)
                .fetchSemanticsNodes().size == 1
        }
        rule.onNodeWithText("Primary archive").performClick()
        rule.onNodeWithText("应用").performScrollTo().performClick()
        rule.waitUntil(5_000) { dependencies.mailRepository.queries.lastOrNull()?.sourceIds == setOf(TEST_SOURCE_ID) }

        rule.onNodeWithTag("mail-search-bar").performTextInput("invoice")
        rule.onNodeWithTag("mail-advanced-search-button").performClick()

        rule.onNodeWithTag("search-keywords").assert(hasEditableText("invoice"))
        rule.waitUntil(5_000) {
            rule.onAllNodes(androidx.compose.ui.test.hasText("Primary archive"), useUnmergedTree = true)
                .fetchSemanticsNodes().size == 1
        }
        rule.onNodeWithText("Primary archive").assertIsSelected()
        assertEquals(0, dependencies.searchRepository.searchCalls)

        rule.onNodeWithTag("search-keywords-clear").performClick()
        rule.onNodeWithTag("search-keywords").assert(hasEditableText(""))
    }

    @Test
    fun onlineDeniedKeepsMailboxEditableAndRoutesImeSearchToLocal() {
        val recorder = SearchRecorder().apply {
            onlineFailure = AppFailure.CapabilityDenied
            localItems = listOf(testMail("loc-1", subject = "Local Denied Result"))
        }
        rule.setContent { MailSearchScreen(viewModel = testSearchViewModel(recorder)) }
        rule.onNodeWithTag("search-keywords").performTextInput("report")
        rule.onNodeWithText("搜索").tap()
        rule.onNodeWithText("没有在线搜索权限", substring = true).assertExists()

        scrollToForm()
        rule.onNodeWithText("搜索").assertIsNotEnabled()
        rule.onNodeWithTag("search-mailbox").assertIsEnabled()
        rule.onNodeWithTag("search-mailbox").performTextInput("alice@mail.example")

        rule.onNodeWithTag("search-keywords").performImeAction()
        rule.waitUntil(5_000) { recorder.queries.any { it.second == SearchScope.LOCAL_CACHE } }
        val localQuery = recorder.queries.last { it.second == SearchScope.LOCAL_CACHE }.first
        assertEquals("report", localQuery.keywords)
        assertEquals(setOf("alice@mail.example"), localQuery.mailboxes)
        rule.onNodeWithText("仅搜索本机缓存", substring = true).assertExists()
        rule.onNodeWithText("Local Denied Result", useUnmergedTree = true).assertExists()
    }

    private fun hasEditableText(expected: String) = SemanticsMatcher("has editable text '$expected'") { node ->
        node.config.getOrNull(SemanticsProperties.EditableText)?.text == expected
    }
}
