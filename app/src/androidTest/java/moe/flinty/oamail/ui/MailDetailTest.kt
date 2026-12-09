package moe.flinty.oamail.ui

import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import moe.flinty.oamail.attachment.AttachmentExceedsCacheLimitException
import moe.flinty.oamail.cache.MIB
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.mail.RemoteAttachment
import moe.flinty.oamail.reader.AttachmentRef
import moe.flinty.oamail.reader.Mailbox
import moe.flinty.oamail.ui.reader.MailDetailScreen
import moe.flinty.oamail.ui.reader.MailDetailViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MailDetailTest {
    @get:Rule
    val rule = createComposeRule()

    private class DetailHarness(val dependencies: TestAppDependencies, val viewModel: MailDetailViewModel) {
        val markOpenedCalls: Int get() = dependencies.primary.readStateStore.markOpenedCalls
    }

    private fun detailTestDependencies(
        bodyCached: Boolean,
        online: Boolean,
        configure: FakeBodyRepository.() -> Unit = {},
    ): DetailHarness {
        val dependencies = connectedFakeDependencies()
        runBlocking { dependencies.startSession(triggerAppStart = false) }
        dependencies.bodyRepository.apply {
            failure = if (bodyCached || online) null else AppFailure.Network
            text = "Plain body text"
            configure()
        }
        val summary = testMail("d1", subject = "Quarterly report")
        val viewModel = MailDetailViewModel(
            key = summary.key,
            initialSummary = summary,
            openSession = dependencies::openReadingSession,
            imagePolicy = dependencies.externalImagePolicy,
            imagePermissionStore = dependencies.primary.imagePermissionStore,
            attachmentRepository = dependencies.attachmentRepository,
            attachmentExporter = dependencies.attachmentExporter,
            shareLeaseStore = dependencies.shareLeaseStore,
        )
        return DetailHarness(dependencies, viewModel)
    }

    @Test
    fun metadataOnlyOfflineDoesNotCountAsReading() {
        val dependencies = detailTestDependencies(bodyCached = false, online = false)
        rule.setContent { MailDetailScreen(viewModel = dependencies.viewModel) }
        rule.onNodeWithText("此邮件正文尚未缓存").assertExists()
        rule.onNodeWithText("Quarterly report").assertExists()
        assertEquals(0, dependencies.markOpenedCalls)
        rule.onNodeWithText("回复").assertDoesNotExist()
        rule.onNodeWithText("删除").assertDoesNotExist()
    }

    @Test
    fun plainTextBodyMarksReadOnceAfterItIsShown() {
        val dependencies = detailTestDependencies(bodyCached = true, online = false)
        rule.setContent { MailDetailScreen(viewModel = dependencies.viewModel) }
        rule.onNodeWithText("Plain body text").assertExists()
        rule.waitUntil(5_000) { dependencies.markOpenedCalls == 1 }
        rule.onNodeWithText("回复").assertDoesNotExist()
        rule.onNodeWithText("转发").assertDoesNotExist()
        rule.onNodeWithText("删除").assertDoesNotExist()
        rule.onNodeWithText("显示收件人").performClick()
        rule.onNodeWithText("收件人：me@mail.example").assertExists()
    }

    @Test
    fun corruptBodyIsNotARead() {
        val dependencies = detailTestDependencies(bodyCached = true, online = true) { failure = AppFailure.CorruptContent }
        rule.setContent { MailDetailScreen(viewModel = dependencies.viewModel) }
        rule.onNodeWithText("无法显示正文").assertExists()
        rule.onNodeWithText("内容格式损坏", substring = true).assertExists()
        assertEquals(0, dependencies.markOpenedCalls)
    }

    @Test
    fun rotationKeepsOneSessionAndOneRead() {
        val dependencies = detailTestDependencies(bodyCached = true, online = false)
        val restoration = StateRestorationTester(rule)
        restoration.setContent { MailDetailScreen(viewModel = dependencies.viewModel) }
        rule.waitUntil(5_000) { dependencies.markOpenedCalls == 1 }
        restoration.emulateSavedInstanceStateRestore()
        rule.onNodeWithText("Plain body text").assertExists()
        rule.waitForIdle()
        assertEquals(1, dependencies.markOpenedCalls)
        assertEquals(1, dependencies.dependencies.bodyRepository.ensureCalls)
    }

    @Test
    fun htmlBodyBlocksExternalImagesUntilShownOnce() {
        val dependencies = detailTestDependencies(bodyCached = true, online = true) {
            text = null
            html = "<!DOCTYPE html><html><body><p>HTML body</p></body></html>"
            externalImages = mapOf("image/abc" to "https://images.example/pixel.png")
        }
        rule.setContent { MailDetailScreen(viewModel = dependencies.viewModel) }
        rule.onNodeWithTag("mail-body-html").assertExists()
        rule.onNodeWithText("已阻止外部图片").assertExists()
        rule.onNodeWithText("本次显示").performClick()
        rule.onNodeWithText("已阻止外部图片").assertDoesNotExist()
        // Read state never waits on external images.
        rule.waitUntil(10_000) { dependencies.markOpenedCalls == 1 }
    }

    @Test
    fun persistentConsentConfirmsTheExactAddress() {
        val dependencies = detailTestDependencies(bodyCached = true, online = true) {
            text = null
            html = "<!DOCTYPE html><html><body><p>HTML body</p></body></html>"
            externalImages = mapOf("image/abc" to "https://images.example/pixel.png")
        }
        rule.setContent { MailDetailScreen(viewModel = dependencies.viewModel) }
        rule.onNodeWithText("始终允许此发件人").performClick()
        rule.onNodeWithTag("image-consent-address").assertExists()
        rule.onNodeWithText("alice@mail.example").assertExists()
        rule.onNodeWithText("取消").performClick()
        assertTrue(dependencies.dependencies.primary.imagePermissionStore.allowed.value.isEmpty())
        rule.onNodeWithText("始终允许此发件人").performClick()
        rule.onNodeWithText("始终允许").performClick()
        rule.waitUntil(5_000) {
            dependencies.dependencies.primary.imagePermissionStore.allowed.value == setOf("alice@mail.example")
        }
    }

    @Test
    fun multipleFromOnlyOffersThisSession() {
        val dependencies = detailTestDependencies(bodyCached = true, online = true) {
            text = null
            html = "<!DOCTYPE html><html><body><p>HTML body</p></body></html>"
            externalImages = mapOf("image/abc" to "https://images.example/pixel.png")
            from = listOf(Mailbox("alice@mail.example", "Alice"), Mailbox("bob@mail.example", "Bob"))
        }
        rule.setContent { MailDetailScreen(viewModel = dependencies.viewModel) }
        rule.onNodeWithText("本次显示").assertExists()
        rule.onNodeWithText("始终允许此发件人").assertDoesNotExist()
    }

    @Test
    fun attachmentLargerThanCacheOffersLimitOrDirectSave() {
        val big = AttachmentRef.Remote(RemoteAttachment("a1", "big.zip", "application/zip", 900 * MIB, "storage/opaque"))
        val dependencies = detailTestDependencies(bodyCached = true, online = true) { attachments = listOf(big) }
        dependencies.dependencies.attachmentRepository.failure =
            AttachmentExceedsCacheLimitException(declaredSizeBytes = 900 * MIB, cacheLimitBytes = 512 * MIB, unknownSizeExceeded = false)
        rule.setContent { MailDetailScreen(viewModel = dependencies.viewModel) }
        rule.onNodeWithText("big.zip").performScrollTo()
        rule.onNodeWithContentDescription("打开 big.zip").performClick()
        rule.onNodeWithText("附件超过缓存上限").assertExists()
        rule.onNodeWithText("增大缓存上限").assertExists()
        rule.onNodeWithText("保存到文件").assertExists()
    }
}
