package moe.flinty.oamail.ui

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import moe.flinty.oamail.connection.Capability
import moe.flinty.oamail.connection.ConnectionCapabilities
import moe.flinty.oamail.core.AppFailure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ConnectionFlowTest {
    @get:Rule
    val rule = createComposeRule()

    private val hasTypedText = SemanticsMatcher("has typed text") { node ->
        node.config.getOrNull(SemanticsProperties.EditableText)?.text?.isNotEmpty() == true
    }
    private val hasNoTypedText = SemanticsMatcher("has no typed text") { node ->
        node.config.getOrNull(SemanticsProperties.EditableText)?.text.isNullOrEmpty()
    }

    @Test
    fun connectedShellHasOnlyTwoRootDestinations() {
        rule.setContent { OAMailApp(dependencies = connectedFakeDependencies()) }
        rule.onNodeWithText("邮件", useUnmergedTree = true).assertExists()
        rule.onNodeWithText("设置", useUnmergedTree = true).assertExists()
        rule.onNodeWithText("离线", useUnmergedTree = true).assertDoesNotExist()
        rule.onNodeWithText("回复").assertDoesNotExist()
        rule.onNodeWithText("删除").assertDoesNotExist()
    }

    @Test
    fun appStartIsTriggeredOnceAndNotOnTabSwitches() {
        val dependencies = connectedFakeDependencies()
        rule.setContent { OAMailApp(dependencies = dependencies) }
        rule.onNodeWithText("设置").performClick()
        rule.onNodeWithText("邮件").performClick()
        rule.onNodeWithText("设置").performClick()
        rule.waitForIdle()
        assertEquals(1, dependencies.appStartTriggers)
        assertTrue(dependencies.prefetchScheduler.triggers.isEmpty())
    }

    @Test
    fun wizardTestsAndCommitsThenClearsTokenInput() {
        val dependencies = disconnectedFakeDependencies()
        rule.setContent { OAMailApp(dependencies = dependencies) }
        rule.onNodeWithText("连接到 OpenArchiver").assertExists()
        rule.onNodeWithTag("connection-address").performTextInput("https://archive.example/")
        rule.onNodeWithTag("connection-token").performTextInput("fictional-token")
        rule.onNodeWithText("测试连接").performScrollTo().performClick()
        rule.waitUntil(5_000) { dependencies.connectionRepository.testCalls == 1 }
        rule.onNodeWithTag("connection-token").assert(hasNoTypedText)
        rule.onNodeWithText("尚无可验证邮件", substring = true).assertDoesNotExist()
        rule.onNodeWithText("保存连接").performScrollTo().assertIsEnabled().performClick()
        rule.waitUntil(5_000) { dependencies.connectionRepository.saved != null }
        rule.onNodeWithText("邮件", useUnmergedTree = true).assertExists()
        assertEquals(listOf(false), dependencies.connectionRepository.committedWithConfirmation)
    }

    @Test
    fun searchDeniedDegradesButArchiveDeniedBlocksCommit() {
        val dependencies = disconnectedFakeDependencies()
        dependencies.connectionRepository.capabilities =
            ConnectionCapabilities(Capability.AVAILABLE, Capability.AVAILABLE, Capability.DENIED)
        rule.setContent { OAMailApp(dependencies = dependencies) }
        rule.onNodeWithTag("connection-address").performTextInput("https://archive.example/")
        rule.onNodeWithTag("connection-token").performTextInput("fictional-token")
        rule.onNodeWithText("测试连接").performScrollTo().performClick()
        rule.onNodeWithText("缺少在线搜索权限", substring = true).performScrollTo().assertExists()
        rule.onNodeWithText("保存连接").performScrollTo().assertIsEnabled()

        dependencies.connectionRepository.capabilities =
            ConnectionCapabilities(Capability.AVAILABLE, Capability.DENIED, Capability.AVAILABLE)
        rule.onNodeWithTag("connection-token").performTextInput("fictional-token-2")
        rule.onNodeWithText("测试连接").performScrollTo().performClick()
        rule.waitUntil(5_000) { dependencies.connectionRepository.testCalls == 2 }
        rule.onNodeWithText("保存连接").performScrollTo().assertIsNotEnabled()
    }

    @Test
    fun authenticationFailureIsShownOnIdentityStage() {
        val dependencies = disconnectedFakeDependencies()
        dependencies.connectionRepository.testFailure = AppFailure.Authentication
        rule.setContent { OAMailApp(dependencies = dependencies) }
        rule.onNodeWithTag("connection-address").performTextInput("https://archive.example/")
        rule.onNodeWithTag("connection-token").performTextInput("wrong-token")
        rule.onNodeWithText("测试连接").performScrollTo().performClick()
        rule.onNodeWithText("API Token 无效或已过期", substring = true).performScrollTo().assertExists()
        rule.onNodeWithText("保存连接").performScrollTo().assertIsNotEnabled()
    }

    @Test
    fun tokenInputIsNotRestoredAfterRecreation() {
        val dependencies = disconnectedFakeDependencies()
        val restoration = StateRestorationTester(rule)
        restoration.setContent { OAMailApp(dependencies = dependencies) }
        rule.onNodeWithTag("connection-token").performTextInput("fictional-token")
        rule.onNodeWithTag("connection-token").assert(hasTypedText)
        restoration.emulateSavedInstanceStateRestore()
        rule.onNodeWithTag("connection-token").assert(hasNoTypedText)
    }

    @Test
    fun identityChangeNeedsExplicitConfirmationAndCancelKeepsData() {
        val dependencies = connectedFakeDependencies()
        dependencies.connectionRepository.nextIdentity = OTHER_IDENTITY
        rule.setContent { OAMailApp(dependencies = dependencies) }
        rule.onNodeWithText("设置").performClick()
        rule.onNodeWithText("服务器连接").performClick()
        rule.onNodeWithText("修改连接").performClick()
        rule.onNodeWithTag("connection-token").performTextInput("fictional-token")
        rule.onNodeWithText("测试连接").performScrollTo().performClick()
        rule.onNodeWithText("保存连接").performScrollTo().performClick()
        rule.onNodeWithText("切换到另一个身份？").assertExists()
        rule.onNodeWithText("取消").performClick()
        rule.waitForIdle()
        assertTrue(dependencies.connectionRepository.committedWithConfirmation.isEmpty())
        assertEquals(TEST_IDENTITY, dependencies.connectionRepository.saved?.identity)

        rule.onNodeWithText("保存连接").performScrollTo().performClick()
        rule.onNodeWithText("清除并切换").performClick()
        rule.waitUntil(5_000) { dependencies.connectionRepository.committedWithConfirmation == listOf(true) }
        rule.waitUntil(5_000) { dependencies.currentSession.value?.identity == OTHER_IDENTITY }
        rule.onNodeWithText("邮件", useUnmergedTree = true).assertExists()
    }

    @Test
    fun keyUnavailableRequiresConfirmationBeforeReset() {
        val dependencies = connectedFakeDependencies()
        dependencies.connectionRepository.restoreFailure = AppFailure.KeyUnavailable
        rule.setContent { OAMailApp(dependencies = dependencies) }
        rule.onNodeWithText("本机加密数据无法解密").assertExists()
        rule.onNodeWithText("重置本机连接数据").performClick()
        rule.onNodeWithText("确认重置？").assertExists()
        rule.onNodeWithText("取消").performClick()
        assertEquals(0, dependencies.connectionRepository.resetCalls)
        rule.onNodeWithText("重置本机连接数据").performClick()
        rule.onNodeWithText("重置").performClick()
        rule.waitUntil(5_000) { dependencies.connectionRepository.resetCalls == 1 }
        rule.onNodeWithText("连接到 OpenArchiver").assertExists()
    }

    @Test
    fun removingConnectionNeedsTwoConfirmations() {
        val dependencies = connectedFakeDependencies()
        rule.setContent { OAMailApp(dependencies = dependencies) }
        rule.onNodeWithText("设置").performClick()
        rule.onNodeWithText("服务器连接").performClick()
        rule.onNodeWithText("移除连接").performScrollTo().performClick()
        rule.onNodeWithText("继续").performClick()
        rule.onNodeWithText("再次确认").assertExists()
        assertEquals(0, dependencies.connectionRepository.removeCalls)
        rule.onNodeWithText("移除").performClick()
        rule.waitUntil(5_000) { dependencies.connectionRepository.removeCalls == 1 }
        rule.onNodeWithText("连接到 OpenArchiver").assertExists()
        assertNull(dependencies.connectionRepository.saved)
    }
}
