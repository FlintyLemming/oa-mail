package moe.flinty.oamail.ui

import android.os.Build
import androidx.activity.BackEventCompat
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlin.math.roundToInt
import moe.flinty.oamail.ui.theme.OAMailTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.xmlpull.v1.XmlPullParser

@RunWith(AndroidJUnit4::class)
class PredictiveBackTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private fun SemanticsNodeInteraction.tap(): SemanticsNodeInteraction =
        performScrollTo().performSemanticsAction(SemanticsActions.OnClick)

    private fun hasEditableText(expected: String) = SemanticsMatcher("has editable text '$expected'") { node ->
        node.config.getOrNull(SemanticsProperties.EditableText)?.text == expected
    }

    private val hasTypedText = SemanticsMatcher("has typed text") { node ->
        node.config.getOrNull(SemanticsProperties.EditableText)?.text?.isNotEmpty() == true
    }

    private val hasNoTypedText = SemanticsMatcher("has no typed text") { node ->
        node.config.getOrNull(SemanticsProperties.EditableText)?.text.isNullOrEmpty()
    }

    private fun dispatchPredictiveBackProgress(
        edge: Int = BackEventCompat.EDGE_LEFT,
        progresses: List<Float> = listOf(0.15f, 0.45f),
    ) {
        val dispatcher = rule.activity.onBackPressedDispatcher
        rule.runOnUiThread {
            dispatcher.dispatchOnBackStarted(
                BackEventCompat(touchX = 0f, touchY = 200f, progress = 0f, swipeEdge = edge),
            )
        }
        rule.waitForIdle()
        progresses.forEach { progress ->
            val touchX = if (edge == BackEventCompat.EDGE_LEFT) progress * 300f else (1f - progress) * 300f
            rule.runOnUiThread {
                dispatcher.dispatchOnBackProgressed(
                    BackEventCompat(touchX = touchX, touchY = 200f, progress = progress, swipeEdge = edge),
                )
            }
            rule.waitForIdle()
        }
    }

    private fun dispatchPredictiveBackCancel() {
        rule.runOnUiThread {
            rule.activity.onBackPressedDispatcher.dispatchOnBackCancelled()
        }
        rule.waitForIdle()
    }

    private fun dispatchBackCommit() {
        rule.runOnUiThread {
            rule.activity.onBackPressedDispatcher.onBackPressed()
        }
        rule.waitForIdle()
    }

    private fun hasEnabledBackCallbacks(): Boolean {
        var enabled = false
        rule.runOnUiThread {
            enabled = rule.activity.onBackPressedDispatcher.hasEnabledCallbacks()
        }
        return enabled
    }

    @Test
    fun manifestEnablesOnBackInvokedCallback() {
        val targetContext = InstrumentationRegistry.getInstrumentation().targetContext
        val expectedPackage = targetContext.packageName
        var foundTargetManifest = false
        var foundApplication = false
        var attributePresent = false
        var attributeEnabled = false

        // Scan asset cookies explicitly so dynamically loaded WebView/overlay APKs cannot shadow
        // the target app's own base AndroidManifest.xml.
        for (cookie in 1..64) {
            val parser = try {
                targetContext.assets.openXmlResourceParser(cookie, "AndroidManifest.xml")
            } catch (_: Exception) {
                continue
            }
            try {
                var event = parser.eventType
                var manifestPackage: String? = null
                while (event != XmlPullParser.END_DOCUMENT) {
                    if (event == XmlPullParser.START_TAG) {
                        if (parser.name == "manifest") {
                            manifestPackage = parser.getAttributeValue(null, "package")
                            if (manifestPackage != expectedPackage) break
                            foundTargetManifest = true
                        } else if (parser.name == "application" && manifestPackage == expectedPackage) {
                            foundApplication = true
                            for (index in 0 until parser.attributeCount) {
                                if (parser.getAttributeName(index) == "enableOnBackInvokedCallback" &&
                                    parser.getAttributeNamespace(index) == ANDROID_NAMESPACE
                                ) {
                                    attributePresent = true
                                    attributeEnabled = parser.getAttributeBooleanValue(index, false)
                                    break
                                }
                            }
                            break
                        }
                    }
                    event = parser.next()
                }
            } finally {
                parser.close()
            }
            if (foundTargetManifest) break
        }

        assertTrue("Expected AndroidManifest.xml for package $expectedPackage", foundTargetManifest)
        assertTrue("Expected <application> element in merged AndroidManifest.xml", foundApplication)
        assertTrue(
            "Expected android:enableOnBackInvokedCallback attribute on <application>",
            attributePresent,
        )
        assertTrue(
            "Expected android:enableOnBackInvokedCallback=\"true\" on <application>",
            attributeEnabled,
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            assertNotNull(rule.activity.onBackInvokedDispatcher)
        }
    }

    @Test
    fun predictiveBackCancelFromMailSearchPreservesScreenAndViewModelState() {
        val dependencies = connectedFakeDependencies()
        dependencies.searchRepository.onlineItems = listOf(testMail("s1", subject = "Preserved Search Result"))
        rule.setContent { OAMailApp(dependencies = dependencies) }

        rule.onNodeWithTag("mail-advanced-search-button").performClick()
        rule.onNodeWithTag("google-bottom-nav-bar").assertDoesNotExist()
        rule.onNodeWithTag("search-keywords").performTextInput("preserved")
        rule.onNodeWithText("搜索").tap()
        rule.onNodeWithText("Preserved Search Result", useUnmergedTree = true).assertExists()
        assertEquals(1, dependencies.searchRepository.searchCalls)

        // Start predictive back gesture and seek mid-way: both current and peeked screens coexist.
        dispatchPredictiveBackProgress(edge = BackEventCompat.EDGE_LEFT, progresses = listOf(0.2f, 0.5f))
        rule.onNodeWithTag("search-keywords").assertExists()
        rule.onNodeWithTag("mail-list").assertExists()

        // Cancel gesture: MailSearch stays displayed with its form and ViewModel results intact.
        dispatchPredictiveBackCancel()
        rule.onNodeWithTag("search-keywords").assertExists().assert(hasEditableText("preserved"))
        rule.onNodeWithText("Preserved Search Result", useUnmergedTree = true).assertExists()
        rule.onNodeWithTag("google-bottom-nav-bar").assertDoesNotExist()
        assertEquals(1, dependencies.searchRepository.searchCalls)
    }

    @Test
    fun predictiveBackCommitFromMailSearchReturnsToMailListAndClearsPoppedEntry() {
        val dependencies = connectedFakeDependencies()
        rule.setContent { OAMailApp(dependencies = dependencies) }

        rule.onNodeWithTag("mail-advanced-search-button").performClick()
        rule.onNodeWithTag("search-keywords").performTextInput("budget")
        rule.onNodeWithTag("google-bottom-nav-bar").assertDoesNotExist()

        dispatchPredictiveBackProgress(edge = BackEventCompat.EDGE_RIGHT, progresses = listOf(0.25f, 0.65f))
        dispatchBackCommit()

        rule.onNodeWithTag("search-keywords").assertDoesNotExist()
        rule.onNodeWithTag("mail-list").assertExists()
        rule.onNodeWithText("Subject m1", useUnmergedTree = true).assertExists()
        rule.onNodeWithTag("google-bottom-nav-bar").assertExists()
        rule.onNodeWithTag("google-bottom-nav-tab-0").assertIsSelected()

        // Re-opening search after commit gets a fresh entry (prior ViewModel/state was cleared).
        rule.onNodeWithTag("mail-advanced-search-button").performClick()
        rule.onNodeWithTag("search-keywords").assert(hasEditableText(""))
    }

    @Test
    fun predictiveBackFromMailDetailCancelPreservesSessionAndCommitReturnsToMailList() {
        val dependencies = connectedFakeDependencies()
        dependencies.bodyRepository.apply {
            failure = null
            text = "Plain detail body for predictive back"
        }
        rule.setContent { OAMailApp(dependencies = dependencies) }

        rule.onAllNodesWithTag("mail-row")[0].performClick()
        rule.onNodeWithText("Plain detail body for predictive back").assertExists()
        rule.waitUntil(5_000) { dependencies.primary.readStateStore.markOpenedCalls == 1 }
        assertEquals(1, dependencies.bodyRepository.ensureCalls)

        // Mutate saveable local UI state on MailDetail before starting predictive back.
        rule.onNodeWithText("显示收件人").performClick()
        rule.onNodeWithText("收件人：me@mail.example").assertExists()
        rule.onNodeWithTag("google-bottom-nav-bar").assertDoesNotExist()

        // Cancel predictive back: detail remains active, session & recipients state preserved.
        dispatchPredictiveBackProgress(edge = BackEventCompat.EDGE_LEFT, progresses = listOf(0.2f, 0.45f))
        dispatchPredictiveBackCancel()

        rule.onNodeWithText("Plain detail body for predictive back").assertExists()
        rule.onNodeWithText("收件人：me@mail.example").assertExists()
        rule.onNodeWithTag("google-bottom-nav-bar").assertDoesNotExist()
        assertEquals(1, dependencies.bodyRepository.ensureCalls)
        assertEquals(1, dependencies.primary.readStateStore.markOpenedCalls)

        // Commit predictive back: returns to MailList and restores bottom nav bar.
        dispatchPredictiveBackProgress(edge = BackEventCompat.EDGE_LEFT, progresses = listOf(0.3f, 0.7f))
        dispatchBackCommit()

        rule.onNodeWithText("Plain detail body for predictive back").assertDoesNotExist()
        rule.onNodeWithTag("mail-list").assertExists()
        rule.onNodeWithTag("google-bottom-nav-bar").assertExists()
        rule.onNodeWithTag("google-bottom-nav-tab-0").assertIsSelected()
    }

    @Test
    fun predictiveBackAtDepthTwoPreservesPeekedSearchOnCancelAndCommit() {
        val dependencies = connectedFakeDependencies()
        dependencies.searchRepository.onlineItems = listOf(testMail("s9", subject = "Nested Search Item"))
        dependencies.bodyRepository.apply {
            failure = null
            text = "Nested detail body"
        }
        rule.setContent { OAMailApp(dependencies = dependencies) }

        // Depth 0 (MailList) -> Depth 1 (MailSearch) -> Depth 2 (MailDetail)
        rule.onNodeWithTag("mail-advanced-search-button").performClick()
        rule.onNodeWithTag("search-keywords").performTextInput("nested")
        rule.onNodeWithText("搜索").tap()
        rule.onNodeWithText("Nested Search Item").tap()
        rule.onNodeWithText("Nested detail body").assertExists()
        assertEquals(1, dependencies.searchRepository.searchCalls)

        // Predictive back from depth 2 -> depth 1, then cancel: both detail and peeked search stay intact.
        dispatchPredictiveBackProgress(edge = BackEventCompat.EDGE_LEFT, progresses = listOf(0.2f, 0.5f))
        dispatchPredictiveBackCancel()
        rule.onNodeWithText("Nested detail body").assertExists()
        rule.onNodeWithTag("google-bottom-nav-bar").assertDoesNotExist()

        // Predictive back from depth 2 -> depth 1, commit: returns to MailSearch with results intact, bottom bar still hidden.
        dispatchPredictiveBackProgress(edge = BackEventCompat.EDGE_LEFT, progresses = listOf(0.3f, 0.75f))
        dispatchBackCommit()
        rule.onNodeWithText("Nested detail body").assertDoesNotExist()
        rule.onNodeWithText("Nested Search Item", useUnmergedTree = true).assertExists()
        rule.onNodeWithTag("google-bottom-nav-bar").assertDoesNotExist()
        assertEquals(1, dependencies.searchRepository.searchCalls)

        // Predictive back from depth 1 -> depth 0, commit: returns to MailList with bottom bar visible.
        dispatchPredictiveBackProgress(edge = BackEventCompat.EDGE_RIGHT, progresses = listOf(0.35f, 0.8f))
        dispatchBackCommit()
        rule.onNodeWithTag("mail-list").assertExists()
        rule.onNodeWithTag("google-bottom-nav-bar").assertExists()
    }

    @Test
    fun predictiveBackFromSettingsRootToMailRootCancelAndCommit() {
        val dependencies = connectedFakeDependencies()
        rule.setContent { OAMailApp(dependencies = dependencies) }

        rule.onNodeWithText("设置").performClick()
        rule.onNodeWithTag("settings-search").assertExists()
        rule.onNodeWithTag("google-bottom-nav-tab-1").assertIsSelected()
        rule.onNodeWithTag("settings-search").performTextInput("密度")
        rule.onNodeWithText("阅读密度").assertExists()

        // Predictive back from Settings root -> Mail root, then cancel.
        dispatchPredictiveBackProgress(edge = BackEventCompat.EDGE_LEFT, progresses = listOf(0.2f, 0.45f))
        rule.onNodeWithTag("settings-search").assertExists()
        rule.onNodeWithTag("mail-list").assertExists()
        dispatchPredictiveBackCancel()

        rule.onNodeWithTag("settings-search").assertExists().assert(hasEditableText("密度"))
        rule.onNodeWithText("阅读密度").assertExists()
        rule.onNodeWithTag("google-bottom-nav-tab-1").assertIsSelected()

        // Predictive back from Settings root -> Mail root, then commit.
        dispatchPredictiveBackProgress(edge = BackEventCompat.EDGE_RIGHT, progresses = listOf(0.25f, 0.7f))
        dispatchBackCommit()

        rule.onNodeWithTag("settings-search").assertDoesNotExist()
        rule.onNodeWithTag("mail-list").assertExists()
        rule.onNodeWithText("Subject m1", useUnmergedTree = true).assertExists()
        rule.onNodeWithTag("google-bottom-nav-bar").assertExists()
        rule.onNodeWithTag("google-bottom-nav-tab-0").assertIsSelected()
    }

    @Test
    fun nonGestureBackPopsPushedSettingsScreenAndReturnsToMailRoot() {
        val dependencies = connectedFakeDependencies()
        rule.setContent { OAMailApp(dependencies = dependencies) }

        rule.onNodeWithText("设置").performClick()
        rule.onNodeWithText("存储空间").performClick()
        rule.onNodeWithText("清理全部邮件缓存").performScrollTo().assertExists()
        rule.onNodeWithTag("google-bottom-nav-bar").assertDoesNotExist()

        // 3-button / direct back without progress events pops Settings child to Settings root.
        dispatchBackCommit()
        rule.onNodeWithTag("settings-search").assertExists()
        rule.onNodeWithTag("google-bottom-nav-bar").assertExists()
        rule.onNodeWithTag("google-bottom-nav-tab-1").assertIsSelected()

        // Second direct back returns from Settings root to Mail root.
        dispatchBackCommit()
        rule.onNodeWithTag("mail-list").assertExists()
        rule.onNodeWithTag("google-bottom-nav-tab-0").assertIsSelected()
    }

    @Test
    fun rootMailWithEmptyStackDisablesBackHandlerAndDoesNotSwallowBack() {
        val dependencies = connectedFakeDependencies()
        rule.setContent { OAMailApp(dependencies = dependencies) }
        rule.onNodeWithTag("mail-list").assertExists()

        // At Mail root with empty stack, no back callback should be enabled.
        assertFalse("Back handler must be disabled on Mail root", hasEnabledBackCallbacks())

        // Navigating to Settings enables back handling; returning disables it again.
        rule.onNodeWithText("设置").performClick()
        rule.onNodeWithTag("settings-search").assertExists()
        assertTrue("Back handler must be enabled on Settings root", hasEnabledBackCallbacks())

        dispatchBackCommit()
        rule.onNodeWithTag("mail-list").assertExists()
        assertFalse("Back handler must be disabled after returning to Mail root", hasEnabledBackCallbacks())

        // Pushing a child destination enables back handling; popping disables it again.
        rule.onNodeWithTag("mail-advanced-search-button").performClick()
        rule.onNodeWithTag("search-keywords").assertExists()
        assertTrue("Back handler must be enabled on pushed screen", hasEnabledBackCallbacks())

        dispatchBackCommit()
        rule.onNodeWithTag("mail-list").assertExists()
        assertFalse("Back handler must be disabled after popping back to Mail root", hasEnabledBackCallbacks())
    }

    @Test
    fun rootMailAllowsLowerPriorityBackCallbackToReceiveBack() {
        var fallbackCount = 0
        val fallbackCallback = object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                fallbackCount++
            }
        }
        rule.runOnUiThread {
            rule.activity.onBackPressedDispatcher.addCallback(rule.activity, fallbackCallback)
        }

        val dependencies = connectedFakeDependencies()
        rule.setContent { OAMailApp(dependencies = dependencies) }
        rule.onNodeWithTag("mail-list").assertExists()

        // On Mail root, OAMailApp's PredictiveBackHandler is disabled, so back falls through.
        dispatchBackCommit()
        assertEquals(1, fallbackCount)

        // On a pushed screen, OAMailApp handles back and fallback is NOT called.
        rule.onNodeWithTag("mail-advanced-search-button").performClick()
        rule.onNodeWithTag("search-keywords").assertExists()
        dispatchBackCommit()
        rule.onNodeWithTag("mail-list").assertExists()
        assertEquals(1, fallbackCount)

        // Back at Mail root, back falls through again.
        dispatchBackCommit()
        assertEquals(2, fallbackCount)
    }

    @Test
    fun inlineQuickSearchBackExitsSearchAndRestoresIdleRootBackPassthrough() {
        val dependencies = connectedFakeDependencies()
        dependencies.searchRepository.onlineItems = listOf(testMail("qs-back", subject = "Quick Search Back Hit"))
        rule.setContent { OAMailApp(dependencies = dependencies) }
        rule.onNodeWithTag("mail-list").assertExists()
        assertFalse("Idle Mail root must keep back callback disabled", hasEnabledBackCallbacks())

        rule.onNodeWithTag("mail-search-bar").performTextInput("back")
        rule.onNodeWithTag("mail-search-bar").performImeAction()
        rule.waitUntil(5_000) { dependencies.searchRepository.searchCalls == 1 }
        rule.onNodeWithTag("mail-search-scope-bar").assertExists()
        rule.onNodeWithText("Quick Search Back Hit", useUnmergedTree = true).assertExists()
        assertTrue("Active quick search should enable back callback", hasEnabledBackCallbacks())

        dispatchBackCommit()
        rule.onNodeWithTag("mail-search-scope-bar").assertDoesNotExist()
        rule.onNodeWithTag("mail-list").assertExists()
        rule.onNodeWithTag("mail-search-bar").assert(hasNoTypedText)
        assertFalse("Exiting quick search must disable back callback on Mail root", hasEnabledBackCallbacks())
    }

    @Test
    fun selectionModeBackExitsSelectionBeforeQuickSearchAndRestoresIdleRootBackPassthrough() {
        val dependencies = connectedFakeDependencies()
        dependencies.searchRepository.onlineItems = listOf(testMail("qs-sel", subject = "Quick Select Hit"))
        rule.setContent { OAMailApp(dependencies = dependencies) }
        rule.onNodeWithTag("mail-list").assertExists()
        assertFalse("Idle Mail root must keep back callback disabled", hasEnabledBackCallbacks())

        // Browse selection mode enables back callback; Back exits selection and restores idle passthrough.
        rule.onAllNodesWithTag("mail-row")[0].performTouchInput { longClick() }
        rule.waitForIdle()
        rule.onNodeWithTag("mail-selection-bar").assertExists()
        assertTrue("Selection mode should enable back callback", hasEnabledBackCallbacks())

        dispatchBackCommit()
        rule.onNodeWithTag("mail-selection-bar").assertDoesNotExist()
        rule.onNodeWithTag("google-bottom-nav-bar").assertExists()
        assertFalse("Exiting browse selection must disable back callback on Mail root", hasEnabledBackCallbacks())

        // Selection inside inline quick search: first Back exits selection ONLY, second Back exits quick search.
        rule.onNodeWithTag("mail-search-bar").performTextInput("select")
        rule.onNodeWithTag("mail-search-bar").performImeAction()
        rule.waitUntil(5_000) { dependencies.searchRepository.searchCalls == 1 }
        rule.onAllNodesWithTag("mail-row")[0].performTouchInput { longClick() }
        rule.waitForIdle()
        rule.onNodeWithTag("mail-selection-bar").assertExists()

        dispatchBackCommit()
        rule.onNodeWithTag("mail-selection-bar").assertDoesNotExist()
        rule.onNodeWithTag("mail-search-scope-bar").assertExists()
        assertTrue("Quick search remains active after exiting selection", hasEnabledBackCallbacks())

        dispatchBackCommit()
        rule.onNodeWithTag("mail-search-scope-bar").assertDoesNotExist()
        assertFalse("Exiting quick search must restore idle Mail root back passthrough", hasEnabledBackCallbacks())
    }

    @Test
    fun connectionWizardCertificateImportPredictiveBackCancelPreservesPasswordAndCommitClearsIt() {
        val dependencies = disconnectedFakeDependencies()
        rule.setContent { OAMailApp(dependencies = dependencies) }

        rule.onNodeWithText("连接到 OpenArchiver").assertExists()
        assertFalse("Wizard root should not intercept back", hasEnabledBackCallbacks())

        rule.onNodeWithTag("connection-address").performTextInput("https://archive.example/")
        rule.onNodeWithTag("connection-token").performTextInput("fictional-token")
        rule.onNodeWithText("使用客户端证书（mTLS）").performScrollTo().performClick()
        rule.onNodeWithText("导入证书").performScrollTo().performClick()

        rule.onNodeWithText("导入客户端证书").assertExists()
        assertTrue("Inner certificate import screen should intercept back", hasEnabledBackCallbacks())

        rule.onNode(hasSetTextAction()).performTextInput("p12-secret")
        rule.onNode(hasSetTextAction()).assert(hasTypedText)

        // Predictive back cancel keeps CertificateImportScreen open with password preserved.
        dispatchPredictiveBackProgress(edge = BackEventCompat.EDGE_LEFT, progresses = listOf(0.2f, 0.5f))
        rule.onNodeWithText("导入客户端证书").assertExists()
        rule.onNodeWithTag("connection-address").assertExists()
        dispatchPredictiveBackCancel()

        rule.onNodeWithText("导入客户端证书").assertExists()
        rule.onNode(hasSetTextAction()).assert(hasTypedText)

        // Predictive back commit returns to ConnectionScreen and clears password.
        dispatchPredictiveBackProgress(edge = BackEventCompat.EDGE_LEFT, progresses = listOf(0.3f, 0.75f))
        dispatchBackCommit()

        rule.onNodeWithText("导入客户端证书").assertDoesNotExist()
        rule.onNodeWithText("连接到 OpenArchiver").assertExists()
        assertFalse("Returning to wizard root should disable back interception", hasEnabledBackCallbacks())

        // Re-opening CertificateImportScreen verifies password was cleared on commit.
        rule.onNodeWithText("使用客户端证书（mTLS）").performScrollTo().performClick()
        rule.onNodeWithText("导入证书").performScrollTo().performClick()
        rule.onNodeWithText("导入客户端证书").assertExists()
        rule.onNode(hasSetTextAction()).assert(hasNoTypedText)
    }

    @Test
    fun connectedSettingsConnectionEditorCertificateImportReturnsToEditorBeforePoppingRoute() {
        val dependencies = connectedFakeDependencies()
        rule.setContent { OAMailApp(dependencies = dependencies) }

        rule.onNodeWithText("设置").performClick()
        rule.onNodeWithText("服务器连接").performClick()
        rule.onNodeWithText("修改连接").performClick()
        rule.onNodeWithTag("connection-address").assertExists()

        rule.onNodeWithText("使用客户端证书（mTLS）").performScrollTo().performClick()
        rule.onNodeWithText("导入证书").performScrollTo().performClick()
        rule.onNodeWithText("导入客户端证书").assertExists()

        // First predictive back commit closes CertificateImportScreen back to ConnectionScreen (not Settings).
        dispatchPredictiveBackProgress(edge = BackEventCompat.EDGE_LEFT, progresses = listOf(0.25f, 0.7f))
        dispatchBackCommit()
        rule.onNodeWithText("导入客户端证书").assertDoesNotExist()
        rule.onNodeWithTag("connection-address").assertExists()

        // Second predictive back commit pops ConnectionEditor back to ConnectionSettingsPage.
        dispatchPredictiveBackProgress(edge = BackEventCompat.EDGE_LEFT, progresses = listOf(0.25f, 0.7f))
        dispatchBackCommit()
        rule.onNodeWithTag("connection-address").assertDoesNotExist()
        rule.onNodeWithText("修改连接").assertExists()
    }

    @Test
    fun standaloneCertificateImportRoutePopsDirectlyToCertificateSettings() {
        val dependencies = connectedFakeDependencies()
        rule.setContent { OAMailApp(dependencies = dependencies) }

        rule.onNodeWithText("设置").performClick()
        rule.onNodeWithText("客户端证书").performClick()
        rule.onNodeWithText("导入或更换证书").performClick()
        rule.onNodeWithText("导入客户端证书").assertExists()

        // When startWithCertificate == true and no certificate is saved yet, predictive back pops directly back.
        dispatchPredictiveBackProgress(edge = BackEventCompat.EDGE_LEFT, progresses = listOf(0.25f, 0.7f))
        dispatchBackCommit()

        rule.onNodeWithText("导入客户端证书").assertDoesNotExist()
        rule.onNodeWithTag("connection-address").assertDoesNotExist()
        rule.onNodeWithText("导入或更换证书").assertExists()
    }

    @Test
    fun predictiveBackDragShowsInsetFloatingCardScrimAndEdgeAwareShiftInApp() {
        val dependencies = connectedFakeDependencies()
        rule.setContent { OAMailApp(dependencies = dependencies) }

        rule.onNodeWithTag("mail-advanced-search-button").performClick()
        rule.onNodeWithTag("search-keywords").assertExists()
        rule.onNodeWithTag("google-bottom-nav-bar").assertDoesNotExist()
        rule.onNodeWithTag("predictive-back-outgoing").assertDoesNotExist()
        rule.onNodeWithTag("predictive-back-incoming").assertDoesNotExist()
        rule.onNodeWithTag("predictive-back-scrim").assertDoesNotExist()

        // Left-edge drag scales outgoing screen into a centered-ish floating card shifted subtly right.
        dispatchPredictiveBackProgress(edge = BackEventCompat.EDGE_LEFT, progresses = listOf(0.35f, 1.0f))
        rule.onNodeWithTag("predictive-back-outgoing").assertExists()
        rule.onNodeWithTag("predictive-back-incoming").assertExists()
        rule.onNodeWithTag("predictive-back-scrim").assertExists()
        rule.onNodeWithTag("google-bottom-nav-bar").assertExists()

        val scrimBounds = rule.onNodeWithTag("predictive-back-scrim").getBoundsInRoot()
        val leftOutgoing = rule.onNodeWithTag("predictive-back-outgoing").getBoundsInRoot()
        val leftWidthRatio = leftOutgoing.width.value / scrimBounds.width.value
        val leftHeightRatio = leftOutgoing.height.value / scrimBounds.height.value
        assertTrue("Floating card width should scale near 0.90, was $leftWidthRatio", leftWidthRatio in 0.86f..0.94f)
        assertTrue("Floating card height should scale near 0.90, was $leftHeightRatio", leftHeightRatio in 0.86f..0.94f)
        assertTrue("Floating card should be inset from left", leftOutgoing.left > scrimBounds.left + 8.dp)
        assertTrue("Floating card should be inset from right", leftOutgoing.right < scrimBounds.right - 8.dp)
        assertTrue("Floating card should be inset from top", leftOutgoing.top > scrimBounds.top + 8.dp)
        assertTrue("Floating card should be inset from bottom", leftOutgoing.bottom < scrimBounds.bottom - 8.dp)

        val scrimCenterX = (scrimBounds.left + scrimBounds.right) / 2
        val leftOutgoingCenterX = (leftOutgoing.left + leftOutgoing.right) / 2
        assertTrue(
            "Left-edge swipe should shift floating card subtly right of center: delta=${leftOutgoingCenterX - scrimCenterX}",
            leftOutgoingCenterX > scrimCenterX && leftOutgoingCenterX - scrimCenterX <= 16.dp,
        )

        // Cancel cleanly removes all predictive back layers and hides the peeked bottom bar again.
        dispatchPredictiveBackCancel()
        rule.onNodeWithTag("predictive-back-outgoing").assertDoesNotExist()
        rule.onNodeWithTag("predictive-back-incoming").assertDoesNotExist()
        rule.onNodeWithTag("predictive-back-scrim").assertDoesNotExist()
        rule.onNodeWithTag("google-bottom-nav-bar").assertDoesNotExist()
        rule.onNodeWithTag("search-keywords").assertExists()

        // Right-edge drag shifts floating card subtly left of center, then commit settles cleanly.
        dispatchPredictiveBackProgress(edge = BackEventCompat.EDGE_RIGHT, progresses = listOf(0.35f, 1.0f))
        val rightOutgoing = rule.onNodeWithTag("predictive-back-outgoing").getBoundsInRoot()
        val rightOutgoingCenterX = (rightOutgoing.left + rightOutgoing.right) / 2
        assertTrue(
            "Right-edge swipe should shift floating card subtly left of center: delta=${scrimCenterX - rightOutgoingCenterX}",
            rightOutgoingCenterX < scrimCenterX && scrimCenterX - rightOutgoingCenterX <= 16.dp,
        )

        dispatchBackCommit()
        rule.onNodeWithTag("predictive-back-outgoing").assertDoesNotExist()
        rule.onNodeWithTag("predictive-back-incoming").assertDoesNotExist()
        rule.onNodeWithTag("predictive-back-scrim").assertDoesNotExist()
        rule.onNodeWithTag("mail-list").assertExists()
        rule.onNodeWithTag("google-bottom-nav-bar").assertExists()
    }

    @Test
    fun predictiveBackFloatingCardIsOpaqueRoundedClippedAboveScrimAndBottomOverlay() {
        var onChild by mutableStateOf(true)
        val outgoingRed = Color(0xFFFF0000)
        val incomingGreen = Color(0xFF00CC00)
        val overlayBlue = Color(0xFF0000FF)

        rule.setContent {
            OAMailTheme(darkTheme = false, dynamicColor = false) {
                PredictiveBackHost(
                    targetState = onChild,
                    contentKey = { if (it) "child" else "root" },
                    enabled = onChild,
                    peekTarget = { if (onChild) false else null },
                    onCommitBack = {
                        onChild = false
                        false
                    },
                    standardDirection = { _, to ->
                        if (to) StandardTransitionDirection.PUSH else StandardTransitionDirection.POP
                    },
                    modifier = Modifier.fillMaxSize(),
                    incomingBackdropColor = incomingGreen,
                    cardBackgroundColor = outgoingRed,
                    betweenLayersOverlay = { hostState ->
                        val overlayTarget = if (hostState.isPredictiveBack && hostState.incomingState != null) {
                            hostState.incomingState
                        } else {
                            hostState.currentState
                        }
                        if (!overlayTarget) {
                            Box(
                                Modifier
                                    .align(Alignment.BottomCenter)
                                    .size(width = 220.dp, height = 140.dp)
                                    .background(overlayBlue),
                            )
                        }
                    },
                ) { child ->
                    Box(Modifier.fillMaxSize().background(if (child) outgoingRed else incomingGreen))
                }
            }
        }
        rule.waitForIdle()

        dispatchPredictiveBackProgress(edge = BackEventCompat.EDGE_LEFT, progresses = listOf(0.5f, 1.0f))
        val outgoingRect = rule.onNodeWithTag("predictive-back-outgoing").fetchSemanticsNode().boundsInRoot
        val dragPixels = rule.onRoot().captureToImage().toPixelMap()
        val density = rule.density.density

        // 1. Center of floating card stays 100% opaque outgoing red (never faded during drag).
        val centerPixel = dragPixels[outgoingRect.center.x.roundToInt(), outgoingRect.center.y.roundToInt()]
        assertTrue(
            "Floating card center must stay opaque red during drag, was $centerPixel",
            centerPixel.red > 0.95f && centerPixel.green < 0.05f && centerPixel.blue < 0.05f,
        )

        // 2. Bottom-center inside outgoing card overlaps the blue root overlay: outgoing card must sit ON TOP.
        val overlapX = outgoingRect.center.x.roundToInt()
        val overlapY = (outgoingRect.bottom - 20f * density).roundToInt()
        val overlapPixel = dragPixels[overlapX, overlapY]
        assertTrue(
            "Bottom nav overlay must stay underneath floating outgoing card during drag, was $overlapPixel",
            overlapPixel.red > 0.95f && overlapPixel.blue < 0.05f,
        )

        // 3. Extreme top-left corner of outgoing bounding rect must be clipped away by rounded corners.
        val cornerX = (outgoingRect.left + 2f).roundToInt().coerceIn(0, dragPixels.width - 1)
        val cornerY = (outgoingRect.top + 2f).roundToInt().coerceIn(0, dragPixels.height - 1)
        val cornerPixel = dragPixels[cornerX, cornerY]
        assertTrue(
            "Floating card top-left corner must be rounded-clipped (not solid red), was $cornerPixel",
            cornerPixel.red < 0.5f,
        )

        // 4. Left margin over incoming screen is dimmed by the dark scrim during drag.
        val marginX = 4.coerceIn(0, (outgoingRect.left.roundToInt() - 4).coerceAtLeast(0))
        val marginY = outgoingRect.center.y.roundToInt()
        val dimmedIncomingPixel = dragPixels[marginX, marginY]
        assertTrue(
            "Incoming margin should show green screen behind dark scrim, was $dimmedIncomingPixel",
            dimmedIncomingPixel.green > 0.35f && dimmedIncomingPixel.red < 0.1f,
        )

        // 5. Commit settles to un-dimmed green incoming screen with blue bottom overlay visible on top.
        dispatchBackCommit()
        rule.onNodeWithTag("predictive-back-outgoing").assertDoesNotExist()
        rule.onNodeWithTag("predictive-back-scrim").assertDoesNotExist()
        val settledPixels = rule.onRoot().captureToImage().toPixelMap()
        val settledMarginPixel = settledPixels[marginX, marginY]
        assertTrue(
            "Scrim should dim incoming during drag (${dimmedIncomingPixel.green}) and lift after commit (${settledMarginPixel.green})",
            dimmedIncomingPixel.green < settledMarginPixel.green - 0.05f && settledMarginPixel.green > 0.75f,
        )
        val settledOverlayPixel = settledPixels[overlapX, overlapY]
        assertTrue(
            "Bottom overlay should be visible on top of settled root screen after commit, was $settledOverlayPixel",
            settledOverlayPixel.blue > 0.95f && settledOverlayPixel.red < 0.05f,
        )
    }

    @Test
    fun predictiveBackGestureTriggersSingleHapticWithoutDoubleBuzzOnCommit() {
        val haptics = mutableListOf<HapticFeedbackType>()
        val recordingHaptic = object : HapticFeedback {
            override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) {
                haptics += hapticFeedbackType
            }
        }
        val dependencies = connectedFakeDependencies()
        rule.setContent {
            CompositionLocalProvider(LocalHapticFeedback provides recordingHaptic) {
                OAMailApp(dependencies = dependencies)
            }
        }

        rule.onNodeWithTag("mail-advanced-search-button").performClick()
        rule.onNodeWithTag("search-keywords").assertExists()
        haptics.clear()

        // Multiple progress frames + commit must vibrate exactly once when the gesture activates.
        dispatchPredictiveBackProgress(edge = BackEventCompat.EDGE_LEFT, progresses = listOf(0.15f, 0.45f, 0.75f))
        assertEquals(listOf(HapticFeedbackType.GestureThresholdActivate), haptics)

        dispatchBackCommit()
        rule.onNodeWithTag("mail-list").assertExists()
        assertEquals(listOf(HapticFeedbackType.GestureThresholdActivate), haptics)
    }

    @Test
    fun nonGestureBackQuickSearchBackAndTopBarBackButtonsTriggerHapticFeedback() {
        val haptics = mutableListOf<HapticFeedbackType>()
        val recordingHaptic = object : HapticFeedback {
            override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) {
                haptics += hapticFeedbackType
            }
        }
        val dependencies = connectedFakeDependencies()
        dependencies.searchRepository.onlineItems = listOf(testMail("qs-h", subject = "Haptic Hit"))
        rule.setContent {
            CompositionLocalProvider(LocalHapticFeedback provides recordingHaptic) {
                OAMailApp(dependencies = dependencies)
            }
        }

        // 1. Direct (non-gesture) back triggers GestureThresholdActivate once.
        rule.onNodeWithTag("mail-advanced-search-button").performClick()
        rule.onNodeWithTag("search-keywords").assertExists()
        haptics.clear()
        dispatchBackCommit()
        rule.onNodeWithTag("mail-list").assertExists()
        assertEquals(listOf(HapticFeedbackType.GestureThresholdActivate), haptics)

        // 2. Inline quick-search BackHandler triggers GestureThresholdActivate once.
        rule.onNodeWithTag("mail-search-bar").performTextInput("haptic")
        rule.onNodeWithTag("mail-search-bar").performImeAction()
        rule.waitUntil(5_000) { dependencies.searchRepository.searchCalls == 1 }
        rule.onNodeWithTag("mail-search-scope-bar").assertExists()
        haptics.clear()
        dispatchBackCommit()
        rule.onNodeWithTag("mail-search-scope-bar").assertDoesNotExist()
        assertEquals(listOf(HapticFeedbackType.GestureThresholdActivate), haptics)

        // 3. Top-bar back button on MailSearch triggers SegmentTick once.
        rule.onNodeWithTag("mail-advanced-search-button").performClick()
        rule.onNodeWithTag("search-keywords").assertExists()
        haptics.clear()
        rule.onNodeWithContentDescription("返回").performClick()
        rule.onNodeWithTag("mail-list").assertExists()
        assertEquals(listOf(HapticFeedbackType.SegmentTick), haptics)

        // 4. Top-bar back button on Settings subpage triggers SegmentTick once.
        rule.onNodeWithText("设置").performClick()
        rule.onNodeWithText("存储空间").performClick()
        rule.onNodeWithText("清理全部邮件缓存").performScrollTo().assertExists()
        haptics.clear()
        rule.onNodeWithContentDescription("返回").performClick()
        rule.onNodeWithTag("settings-search").assertExists()
        assertEquals(listOf(HapticFeedbackType.SegmentTick), haptics)
    }

    private companion object {
        const val ANDROID_NAMESPACE = "http://schemas.android.com/apk/res/android"
    }
}
