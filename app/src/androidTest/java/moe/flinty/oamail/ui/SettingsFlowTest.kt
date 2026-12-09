package moe.flinty.oamail.ui

import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import moe.flinty.oamail.cache.LimitChangeResult
import moe.flinty.oamail.cache.MIB
import moe.flinty.oamail.state.ReadingDensity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SettingsFlowTest {
    @get:Rule
    val rule = createComposeRule()

    private fun openCategory(dependencies: TestAppDependencies, title: String) {
        rule.setContent { OAMailApp(dependencies = dependencies) }
        rule.onNodeWithText("设置").performClick()
        rule.onNodeWithText(title).performClick()
    }

    @Test
    fun densityIsChangedOnlyInAppearanceSettings() {
        val dependencies = connectedFakeDependencies()
        rule.setContent { OAMailApp(dependencies = dependencies) }
        rule.onNodeWithText("阅读密度").assertDoesNotExist()
        rule.onNodeWithText("设置").performClick()
        rule.onNodeWithText("外观与阅读").performClick()
        rule.onNodeWithText("阅读密度").performClick()
        rule.onNodeWithText("舒适").performClick()
        rule.onNodeWithText("舒适").assertExists()
        assertEquals(ReadingDensity.COMFORTABLE, dependencies.primary.settingsRepository.state.value.appearance.density)
    }

    @Test
    fun clearingAllCacheKeepsReadStateAndImagePermissions() {
        val dependencies = connectedFakeDependencies()
        runBlocking {
            dependencies.primary.readStateStore.markOpened(testMail("m1").key)
            dependencies.primary.imagePermissionStore.allow("alice@mail.example")
        }
        openCategory(dependencies, "存储空间")
        rule.onNodeWithText("清理全部邮件缓存").performScrollTo().performClick()
        rule.onNodeWithText("连接、已读记录和图片许可会保留", substring = true).assertExists()
        rule.onNodeWithText("清理").performClick()
        rule.waitUntil(5_000) { dependencies.primary.cacheMaintenance.clearMailCalls == 1 }
        assertTrue(dependencies.primary.readStateStore.isRecorded("m1"))
        assertEquals(setOf("alice@mail.example"), dependencies.primary.imagePermissionStore.allowed.value)
        assertTrue(dependencies.prefetchScheduler.triggers.isEmpty())
    }

    @Test
    fun loweringLimitShowsReclaimPreviewBeforeApplying() {
        val dependencies = connectedFakeDependencies()
        openCategory(dependencies, "存储空间")
        rule.onNodeWithText("缓存上限").performScrollTo().performClick()
        rule.onNodeWithTag("storage-limit-input").performTextClearance()
        rule.onNodeWithTag("storage-limit-input").performTextInput("100")
        rule.onNodeWithText("下一步").performClick()
        rule.onNodeWithText("预计需要清理约 200.0 MB", substring = true).assertExists()
        assertTrue(dependencies.primary.cacheMaintenance.applied.isEmpty())
        rule.onNodeWithText("应用").performClick()
        rule.waitUntil(5_000) { dependencies.primary.settingsRepository.state.value.cacheLimitBytes == 100 * MIB }
    }

    @Test
    fun pinnedContentBlocksLimitWithoutClaimingSuccess() {
        val dependencies = connectedFakeDependencies()
        dependencies.primary.cacheMaintenance.applyResults += LimitChangeResult.NEEDS_CLOSE_READERS
        openCategory(dependencies, "存储空间")
        rule.onNodeWithText("缓存上限").performScrollTo().performClick()
        rule.onNodeWithTag("storage-limit-input").performTextClearance()
        rule.onNodeWithTag("storage-limit-input").performTextInput("100")
        rule.onNodeWithText("下一步").performClick()
        rule.onNodeWithText("应用").performClick()
        rule.onNodeWithText("上限未更改", substring = true).assertExists()
        assertEquals(512 * MIB, dependencies.primary.settingsRepository.state.value.cacheLimitBytes)
    }

    @Test
    fun stalePreviewIsRecomputedAndConfirmedAgain() {
        val dependencies = connectedFakeDependencies()
        dependencies.primary.cacheMaintenance.applyResults += LimitChangeResult.STALE_PREVIEW
        openCategory(dependencies, "存储空间")
        rule.onNodeWithText("缓存上限").performScrollTo().performClick()
        rule.onNodeWithTag("storage-limit-input").performTextClearance()
        rule.onNodeWithTag("storage-limit-input").performTextInput("100")
        rule.onNodeWithText("下一步").performClick()
        rule.onNodeWithText("应用").performClick()
        rule.onNodeWithText("缓存已变化，请再次确认").assertExists()
        rule.onNodeWithText("应用").performClick()
        rule.waitUntil(5_000) { dependencies.primary.cacheMaintenance.applied.size == 2 }
    }

    @Test
    fun invalidLimitIsRejectedBeforePreview() {
        val dependencies = connectedFakeDependencies()
        openCategory(dependencies, "存储空间")
        rule.onNodeWithText("缓存上限").performScrollTo().performClick()
        rule.onNodeWithTag("storage-limit-input").performTextClearance()
        rule.onNodeWithTag("storage-limit-input").performTextInput("0")
        rule.onNodeWithText("下一步").performClick()
        rule.onNodeWithText("必须是大于 0 的整数").assertExists()
        assertTrue(dependencies.primary.cacheMaintenance.applied.isEmpty())
    }

    @Test
    fun prefetchNumbersAreValidatedLikeTheStore() {
        val dependencies = connectedFakeDependencies()
        openCategory(dependencies, "自动预取")
        fun replace(tag: String, value: String) {
            rule.onNodeWithTag(tag).performScrollTo().performTextClearance()
            rule.onNodeWithTag(tag).performTextInput(value)
        }
        fun save() = rule.onNodeWithText("保存").performScrollTo().performClick()

        replace("prefetch-days", "0")
        save()
        rule.onNodeWithText("必须是大于 0 的整数").assertExists()

        replace("prefetch-days", "-3")
        save()
        rule.onNodeWithText("必须是大于 0 的整数").assertExists()

        replace("prefetch-days", "1.5")
        save()
        rule.onNodeWithText("请输入整数").assertExists()

        replace("prefetch-days", "99999999999")
        save()
        rule.onNodeWithText("数值过大").assertExists()

        replace("prefetch-days", "7")
        replace("prefetch-interval", "14")
        save()
        rule.onNodeWithText("后台周期不能低于 15 分钟", substring = true).assertExists()

        replace("prefetch-interval", "30")
        replace("prefetch-size", "500")
        save()
        rule.onNodeWithText("单封上限不能超过后台预取预算", substring = true).assertExists()
        assertEquals(0, dependencies.primary.settingsRepository.prefetchUpdates)

        replace("prefetch-size", "5")
        replace("prefetch-days", "14")
        save()
        rule.waitUntil(5_000) { dependencies.primary.settingsRepository.prefetchUpdates == 1 }
        assertEquals(14, dependencies.primary.settingsRepository.state.value.prefetch.days)
    }

    @Test
    fun revokingSenderPermissionRemovesExactAddress() {
        val dependencies = connectedFakeDependencies()
        runBlocking {
            dependencies.primary.imagePermissionStore.allow("alice@mail.example")
            dependencies.primary.imagePermissionStore.allow("bob@mail.example")
        }
        openCategory(dependencies, "外观与阅读")
        rule.onNodeWithText("外部图片许可").performClick()
        rule.onNodeWithText("alice@mail.example").assertExists()
        rule.onAllNodes(hasText("撤销"))[0].performClick()
        rule.waitUntil(5_000) { dependencies.primary.imagePermissionStore.allowed.value == setOf("bob@mail.example") }
    }

    @Test
    fun settingsSearchIsLocalOnly() {
        val dependencies = connectedFakeDependencies()
        rule.setContent { OAMailApp(dependencies = dependencies) }
        rule.onNodeWithText("设置").performClick()
        rule.onNode(hasSetTextAction()).performTextInput("密度")
        rule.onNodeWithText("阅读密度").assertExists()
        rule.onNodeWithText("阅读密度").performClick()
        rule.onNodeWithText("外观与阅读").assertExists()
        assertEquals(0, dependencies.searchRepository.searchCalls)
        assertEquals(0, dependencies.searchRepository.facetCalls)
        assertEquals(0, dependencies.connectionRepository.testCalls)
    }
}
