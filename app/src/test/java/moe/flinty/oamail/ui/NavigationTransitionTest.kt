package moe.flinty.oamail.ui

import androidx.activity.BackEventCompat
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.ui.settings.SettingCategory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NavigationTransitionTest {
    private val identity = IdentityKey("https://archive.example/api/v1/", "user-1")

    @Test
    fun pushPopAndTabSwitchTrackExactDirectionAndDepth() {
        val nav = AppNavigationState()
        assertEquals(RootTab.MAIL, nav.snapshot.tab)
        assertNull(nav.snapshot.entry)
        assertEquals(0, nav.snapshot.depth)
        assertEquals("root-MAIL", nav.snapshot.contentKey)

        nav.push(AppRoute.MailSearch)
        assertEquals(NavTransition.PUSH, nav.snapshot.transition)
        assertEquals(1, nav.snapshot.depth)
        val searchId = nav.snapshot.entry!!.id
        assertEquals(searchId, nav.snapshot.contentKey)

        nav.push(AppRoute.MailDetail(MailKey(identity, "m1")))
        assertEquals(NavTransition.PUSH, nav.snapshot.transition)
        assertEquals(2, nav.snapshot.depth)
        assertNotEquals(searchId, nav.snapshot.contentKey)

        assertTrue(nav.back())
        assertEquals(NavTransition.POP, nav.snapshot.transition)
        assertEquals(1, nav.snapshot.depth)
        assertEquals(searchId, nav.snapshot.contentKey)

        assertTrue(nav.back())
        assertEquals(NavTransition.POP, nav.snapshot.transition)
        assertEquals(0, nav.snapshot.depth)
        assertEquals("root-MAIL", nav.snapshot.contentKey)

        nav.selectTab(RootTab.SETTINGS)
        assertEquals(NavTransition.TAB_SWITCH, nav.snapshot.transition)
        assertEquals(RootTab.SETTINGS, nav.snapshot.tab)
        assertEquals("root-SETTINGS", nav.snapshot.contentKey)

        // Back from Settings root falls back to Mail root as a TAB_SWITCH.
        assertTrue(nav.back())
        assertEquals(NavTransition.TAB_SWITCH, nav.snapshot.transition)
        assertEquals(RootTab.MAIL, nav.snapshot.tab)
    }

    @Test
    fun crossTabPushAndPopEntryUpdateTransitionDirection() {
        val nav = AppNavigationState()
        nav.push(AppRoute.MailDetail(MailKey(identity, "m1")))
        assertEquals(NavTransition.PUSH, nav.snapshot.transition)

        // Cross-tab push (e.g. "Increase cache limit" from MailDetail -> Storage settings).
        nav.push(AppRoute.SettingPage(SettingCategory.STORAGE), tab = RootTab.SETTINGS)
        assertEquals(RootTab.SETTINGS, nav.snapshot.tab)
        assertEquals(NavTransition.PUSH, nav.snapshot.transition)
        assertEquals(1, nav.snapshot.depth)

        val storageId = nav.snapshot.entry!!.id
        nav.popEntry(storageId)
        assertEquals(NavTransition.POP, nav.snapshot.transition)
        assertEquals(0, nav.snapshot.depth)
        assertEquals("root-SETTINGS", nav.snapshot.contentKey)
    }

    @Test
    fun peekBackAtMailRootReturnsNullWithoutMutating() {
        val nav = AppNavigationState()
        val before = nav.snapshot

        assertFalse(nav.canGoBack)
        assertNull(nav.peekBack())
        assertEquals(before, nav.snapshot)
        assertFalse(nav.back())
        assertEquals(before, nav.snapshot)
    }

    @Test
    fun peekBackMatchesPostBackAcrossMultiLevelAndDepthOneStacks() {
        val nav = AppNavigationState()
        nav.push(AppRoute.MailSearch)
        val searchEntry = nav.snapshot.entry!!
        nav.push(AppRoute.MailDetail(MailKey(identity, "m1")))
        val detailEntry = nav.snapshot.entry!!
        val depth2Before = nav.snapshot

        // Depth 2 -> Depth 1: peekBack matches post-back snapshot without mutating state.
        val expectedDepth1 = nav.peekBack()
        assertNotNull(expectedDepth1)
        assertEquals(
            NavigationSnapshot(
                tab = RootTab.MAIL,
                entry = searchEntry,
                depth = 1,
                transition = NavTransition.POP,
            ),
            expectedDepth1,
        )
        assertEquals(depth2Before, nav.snapshot)
        assertTrue(nav.contains(detailEntry.id))
        assertEquals(2, nav.childStack.size)

        assertTrue(nav.back())
        assertEquals(expectedDepth1, nav.snapshot)
        assertFalse(nav.contains(detailEntry.id))

        // Depth 1 -> Root Mail: peekBack matches post-back snapshot without mutating state.
        val depth1Before = nav.snapshot
        val expectedRoot = nav.peekBack()
        assertNotNull(expectedRoot)
        assertEquals(
            NavigationSnapshot(
                tab = RootTab.MAIL,
                entry = null,
                depth = 0,
                transition = NavTransition.POP,
            ),
            expectedRoot,
        )
        assertEquals(depth1Before, nav.snapshot)
        assertTrue(nav.contains(searchEntry.id))

        assertTrue(nav.back())
        assertEquals(expectedRoot, nav.snapshot)
        assertFalse(nav.contains(searchEntry.id))
        assertNull(nav.peekBack())
    }

    @Test
    fun peekBackFromSettingsRootFallsBackToMailRootWithoutMutating() {
        val nav = AppNavigationState()
        nav.selectTab(RootTab.SETTINGS)
        val before = nav.snapshot

        assertTrue(nav.canGoBack)
        val expected = nav.peekBack()
        assertEquals(
            NavigationSnapshot(
                tab = RootTab.MAIL,
                entry = null,
                depth = 0,
                transition = NavTransition.TAB_SWITCH,
            ),
            expected,
        )
        // Non-mutating check.
        assertEquals(RootTab.SETTINGS, nav.rootTab)
        assertEquals(before, nav.snapshot)

        assertTrue(nav.back())
        assertEquals(expected, nav.snapshot)
        assertNull(nav.peekBack())
    }

    @Test
    fun peekBackFromSettingsRootRestoresExistingMailChildStack() {
        val nav = AppNavigationState()
        nav.push(AppRoute.MailSearch)
        val searchEntry = nav.snapshot.entry!!
        nav.push(AppRoute.MailDetail(MailKey(identity, "m1")))
        val detailEntry = nav.snapshot.entry!!

        // Cross-tab push onto Settings, then pop back to Settings root while Mail keeps depth 2.
        nav.push(AppRoute.SettingPage(SettingCategory.STORAGE), tab = RootTab.SETTINGS)
        val settingsRootExpected = nav.peekBack()
        assertEquals(
            NavigationSnapshot(
                tab = RootTab.SETTINGS,
                entry = null,
                depth = 0,
                transition = NavTransition.POP,
            ),
            settingsRootExpected,
        )
        assertTrue(nav.back())
        assertEquals(settingsRootExpected, nav.snapshot)

        // At Settings root, peekBack must predict returning to Mail's top entry (depth 2).
        val settingsRootSnapshot = nav.snapshot
        val mailFallbackExpected = nav.peekBack()
        assertEquals(
            NavigationSnapshot(
                tab = RootTab.MAIL,
                entry = detailEntry,
                depth = 2,
                transition = NavTransition.TAB_SWITCH,
            ),
            mailFallbackExpected,
        )
        // Non-mutating check.
        assertEquals(RootTab.SETTINGS, nav.rootTab)
        assertEquals(settingsRootSnapshot, nav.snapshot)
        assertTrue(nav.contains(detailEntry.id))
        assertTrue(nav.contains(searchEntry.id))

        assertTrue(nav.back())
        assertEquals(mailFallbackExpected, nav.snapshot)

        // Continue unwinding Mail stack and check invariant at every step.
        while (nav.canGoBack) {
            val expected = nav.peekBack()
            assertNotNull(expected)
            val before = nav.snapshot
            assertEquals(before, nav.snapshot)
            assertTrue(nav.back())
            assertEquals(expected, nav.snapshot)
        }
        assertNull(nav.peekBack())
    }

    @Test
    fun peekBackMatchesPostBackAfterCrossTabPushPopEntryAndStateRestore() {
        val nav = AppNavigationState()
        nav.push(AppRoute.MailDetail(MailKey(identity, "m1")))
        nav.push(AppRoute.SettingPage(SettingCategory.STORAGE), tab = RootTab.SETTINGS)
        nav.push(AppRoute.ImagePermissions)
        val imagePermsId = nav.snapshot.entry!!.id

        val beforePopEntryPeek = nav.peekBack()
        assertNotNull(beforePopEntryPeek)
        assertEquals(1, beforePopEntryPeek!!.depth)

        nav.popEntry(imagePermsId)
        assertEquals(1, nav.snapshot.depth)

        // Simulate process/config restoration directly at depth >= 1 (initial lastTransition = TAB_SWITCH).
        val restored = AppNavigationState(
            initialTab = nav.rootTab,
            initialStacks = mapOf(
                RootTab.MAIL to listOf(BackStackEntry("mail-1", AppRoute.MailDetail(MailKey(identity, "m1")))),
                RootTab.SETTINGS to nav.childStack.toList(),
            ),
        )
        assertEquals(NavTransition.TAB_SWITCH, restored.snapshot.transition)
        while (restored.canGoBack) {
            val expected = restored.peekBack()!!
            assertTrue(restored.back())
            assertEquals(expected, restored.snapshot)
        }
        assertNull(restored.peekBack())
    }

    @Test
    fun predictiveBackEdgeDirectionAndCornerRadiusResolution() {
        assertEquals(1, predictiveBackExitDirection(BackEventCompat.EDGE_LEFT))
        assertEquals(-1, predictiveBackExitDirection(BackEventCompat.EDGE_RIGHT))
        assertEquals(1, predictiveBackExitDirection(BackEventCompat.EDGE_NONE))

        // Display corner radius resolves system px / density clamped to [28, 40]dp with 32dp fallback.
        assertEquals(PREDICTIVE_BACK_FALLBACK_CORNER_DP, resolvePredictiveBackCornerRadiusDp(null, 3f), 0.001f)
        assertEquals(PREDICTIVE_BACK_FALLBACK_CORNER_DP, resolvePredictiveBackCornerRadiusDp(0, 3f), 0.001f)
        assertEquals(PREDICTIVE_BACK_FALLBACK_CORNER_DP, resolvePredictiveBackCornerRadiusDp(-12, 3f), 0.001f)
        assertEquals(PREDICTIVE_BACK_FALLBACK_CORNER_DP, resolvePredictiveBackCornerRadiusDp(96, 0f), 0.001f)
        assertEquals(PREDICTIVE_BACK_FALLBACK_CORNER_DP, resolvePredictiveBackCornerRadiusDp(96, Float.NaN), 0.001f)
        assertEquals(PREDICTIVE_BACK_MIN_CORNER_DP, resolvePredictiveBackCornerRadiusDp(60, 3f), 0.001f)
        assertEquals(34f, resolvePredictiveBackCornerRadiusDp(102, 3f), 0.001f)
        assertEquals(PREDICTIVE_BACK_MAX_CORNER_DP, resolvePredictiveBackCornerRadiusDp(180, 3f), 0.001f)
    }

    @Test
    fun predictiveBackProgressSanitizationDurationsAndCurves() {
        assertEquals(0f, sanitizeBackProgress(-0.5f), 0f)
        assertEquals(0f, sanitizeBackProgress(0f), 0f)
        assertEquals(0.42f, sanitizeBackProgress(0.42f), 0f)
        assertEquals(1f, sanitizeBackProgress(1.5f), 0f)
        assertEquals(0f, sanitizeBackProgress(Float.NaN), 0f)
        assertEquals(0f, sanitizeBackProgress(Float.POSITIVE_INFINITY), 0f)
        assertEquals(0f, sanitizeBackProgress(Float.NEGATIVE_INFINITY), 0f)

        // Phase 2 post-commit duration stays crisp in [220, 260]ms.
        assertEquals(260, predictiveBackCommitDurationMillis(0f))
        assertEquals(240, predictiveBackCommitDurationMillis(0.5f))
        assertEquals(220, predictiveBackCommitDurationMillis(1f))
        assertEquals(260, predictiveBackCommitDurationMillis(Float.NaN))

        // Cancel duration scales up smoothly with how far the gesture was dragged.
        assertEquals(80, predictiveBackCancelDurationMillis(0f))
        assertEquals(110, predictiveBackCancelDurationMillis(0.5f))
        assertEquals(220, predictiveBackCancelDurationMillis(1f))
        assertEquals(80, predictiveBackCancelDurationMillis(Float.NaN))

        // Standard Android decelerate drag curve responds briskly on initial pull and settles at 1.0.
        assertEquals(0f, PredictiveBackProgressEasing.transform(0f), 0.001f)
        assertTrue(PredictiveBackProgressEasing.transform(0.25f) > 0.5f)
        assertEquals(1f, PredictiveBackProgressEasing.transform(1f), 0.001f)

        // Commit motion & fade curves map [0, 1] -> [0, 1] cleanly.
        assertEquals(0f, PredictiveBackCommitEasing.transform(0f), 0.001f)
        assertEquals(1f, PredictiveBackCommitEasing.transform(1f), 0.001f)
        assertEquals(0f, PredictiveBackCommitFadeEasing.transform(0f), 0.001f)
        assertEquals(1f, PredictiveBackCommitFadeEasing.transform(1f), 0.001f)
    }

    @Test
    fun computePredictiveBackDragFrameKeepsOpaqueRoundedFloatingCardAndDimmedIncoming() {
        val widthPx = 1080f
        val heightPx = 2400f
        val density = 3f

        val start = computePredictiveBackDragFrame(
            rawProgress = 0f,
            swipeEdge = BackEventCompat.EDGE_LEFT,
            widthPx = widthPx,
            heightPx = heightPx,
            density = density,
        )
        assertEquals(1f, start.outgoing.scale, 0.001f)
        assertEquals(0f, start.outgoing.translationX, 0.001f)
        assertEquals(0f, start.outgoing.translationY, 0.001f)
        assertEquals(0f, start.outgoing.cornerRadiusPx, 0.001f)
        assertEquals(0f, start.outgoing.shadowElevationPx, 0.001f)
        assertEquals(1f, start.outgoing.alpha, 0.001f)
        assertEquals(1f, start.incoming.scale, 0.001f)
        assertEquals(-widthPx * PREDICTIVE_BACK_INCOMING_PARALLAX_FRACTION, start.incoming.translationX, 0.01f)
        assertEquals(0f, start.scrimAlpha, 0.001f)

        // Mid-drag stays 100% opaque while scaling, rounding, casting shadow, and dimming incoming.
        val mid = computePredictiveBackDragFrame(
            rawProgress = 0.5f,
            swipeEdge = BackEventCompat.EDGE_LEFT,
            widthPx = widthPx,
            heightPx = heightPx,
            density = density,
        )
        assertEquals(1f, mid.outgoing.alpha, 0f)
        assertTrue(mid.outgoing.scale in PREDICTIVE_BACK_DRAG_TARGET_SCALE..0.98f)
        assertTrue(mid.outgoing.cornerRadiusPx > 0f)
        assertTrue(mid.outgoing.shadowElevationPx > 0f)
        assertTrue(mid.outgoing.translationX > 0f)
        assertEquals(1f, mid.incoming.scale, 0f)
        assertTrue(mid.incoming.translationX > start.incoming.translationX && mid.incoming.translationX < 0f)
        assertTrue(mid.scrimAlpha > 0f && mid.scrimAlpha <= PREDICTIVE_BACK_MAX_SCRIM_ALPHA)

        // Full drag reaches 0.90 scale, 100% alpha, full rounded corners & shadow, subtle shift away from edge.
        val fullLeft = computePredictiveBackDragFrame(
            rawProgress = 1f,
            swipeEdge = BackEventCompat.EDGE_LEFT,
            widthPx = widthPx,
            heightPx = heightPx,
            density = density,
            touchYDeltaPx = 600f,
        )
        val fullRight = computePredictiveBackDragFrame(
            rawProgress = 1f,
            swipeEdge = BackEventCompat.EDGE_RIGHT,
            widthPx = widthPx,
            heightPx = heightPx,
            density = density,
            touchYDeltaPx = -600f,
        )
        assertEquals(PREDICTIVE_BACK_DRAG_TARGET_SCALE, fullLeft.outgoing.scale, 0.001f)
        assertEquals(1f, fullLeft.outgoing.alpha, 0f)
        assertEquals(PREDICTIVE_BACK_FALLBACK_CORNER_DP * density, fullLeft.outgoing.cornerRadiusPx, 0.01f)
        assertEquals(PREDICTIVE_BACK_MAX_SHADOW_ELEVATION_DP * density, fullLeft.outgoing.shadowElevationPx, 0.01f)
        assertEquals(PREDICTIVE_BACK_MAX_HORIZONTAL_SHIFT_DP * density, fullLeft.outgoing.translationX, 0.01f)
        assertEquals(-fullLeft.outgoing.translationX, fullRight.outgoing.translationX, 0.01f)
        assertTrue(fullLeft.outgoing.translationY in 0.1f..(PREDICTIVE_BACK_MAX_VERTICAL_SHIFT_DP * density + 0.01f))
        assertEquals(-fullLeft.outgoing.translationY, fullRight.outgoing.translationY, 0.01f)
        assertEquals(PREDICTIVE_BACK_MAX_SCRIM_ALPHA, fullLeft.scrimAlpha, 0.001f)
        assertEquals(1f, fullLeft.incoming.scale, 0f)
    }

    @Test
    fun computePredictiveBackCommitFrameIsContinuousFromDragAndSettlesCleanly() {
        val widthPx = 1080f
        val heightPx = 2400f
        val density = 3f
        val dragStart = computePredictiveBackDragFrame(
            rawProgress = 0.6f,
            swipeEdge = BackEventCompat.EDGE_RIGHT,
            widthPx = widthPx,
            heightPx = heightPx,
            density = density,
            touchYDeltaPx = 120f,
        )

        // At commitFraction = 0f, every transform matches the dragged frame with zero jump.
        val commitStart = computePredictiveBackCommitFrame(
            startFrame = dragStart,
            commitFraction = 0f,
            swipeEdge = BackEventCompat.EDGE_RIGHT,
            widthPx = widthPx,
            density = density,
        )
        assertEquals(dragStart.outgoing.scale, commitStart.outgoing.scale, 0.001f)
        assertEquals(dragStart.outgoing.translationX, commitStart.outgoing.translationX, 0.001f)
        assertEquals(dragStart.outgoing.translationY, commitStart.outgoing.translationY, 0.001f)
        assertEquals(dragStart.outgoing.cornerRadiusPx, commitStart.outgoing.cornerRadiusPx, 0.001f)
        assertEquals(dragStart.outgoing.shadowElevationPx, commitStart.outgoing.shadowElevationPx, 0.001f)
        assertEquals(dragStart.outgoing.alpha, commitStart.outgoing.alpha, 0.001f)
        assertEquals(dragStart.incoming.translationX, commitStart.incoming.translationX, 0.001f)
        assertEquals(dragStart.scrimAlpha, commitStart.scrimAlpha, 0.001f)

        // At commitFraction = 1f, outgoing exits further left with rounded corners and alpha 0; incoming & scrim settle cleanly.
        val commitEnd = computePredictiveBackCommitFrame(
            startFrame = dragStart,
            commitFraction = 1f,
            swipeEdge = BackEventCompat.EDGE_RIGHT,
            widthPx = widthPx,
            density = density,
        )
        assertEquals(PREDICTIVE_BACK_COMMIT_TARGET_SCALE, commitEnd.outgoing.scale, 0.001f)
        assertEquals(
            dragStart.outgoing.translationX - widthPx * PREDICTIVE_BACK_COMMIT_EXIT_SHIFT_FRACTION,
            commitEnd.outgoing.translationX,
            0.01f,
        )
        assertEquals(PREDICTIVE_BACK_FALLBACK_CORNER_DP * density, commitEnd.outgoing.cornerRadiusPx, 0.01f)
        assertEquals(0f, commitEnd.outgoing.shadowElevationPx, 0.001f)
        assertEquals(0f, commitEnd.outgoing.alpha, 0.001f)
        assertEquals(1f, commitEnd.incoming.scale, 0.001f)
        assertEquals(0f, commitEnd.incoming.translationX, 0.001f)
        assertEquals(1f, commitEnd.incoming.alpha, 0.001f)
        assertEquals(0f, commitEnd.scrimAlpha, 0.001f)
    }

    @Test
    fun navigationZIndexTrackerKeepsExitingScreenOnTopIncludingRestoredDepthAndCrossTab() {
        val tracker = NavigationZIndexTracker()

        // Restored directly at depth 1 (enters first with initialKey == targetKey -> 0f).
        val restoredZ = tracker.resolve("detail-1", "detail-1", NavTransition.TAB_SWITCH, isPredictiveBack = false)
        assertEquals(0f, restoredZ, 0f)

        // Pop / predictive back to root-MAIL must place root-MAIL strictly below detail-1.
        val popRootZ = tracker.resolve("detail-1", "root-MAIL", NavTransition.POP, isPredictiveBack = true)
        assertTrue("Revealed root ($popRootZ) must sit behind exiting detail ($restoredZ)", popRootZ < restoredZ)

        // Repeated calls during the same transition segment must be idempotent.
        assertEquals(popRootZ, tracker.resolve("detail-1", "root-MAIL", NavTransition.POP, isPredictiveBack = true), 0f)

        // Prune settled state: keeps active key's exact zIndex, drops exited keys.
        tracker.pruneExcept("root-MAIL")
        assertEquals(popRootZ, tracker.zIndexOf("root-MAIL"))
        assertNull(tracker.zIndexOf("detail-1"))

        // Switch to Settings root, then predictive back to Mail tab with child stack (TAB_SWITCH + predictive back).
        val settingsZ = tracker.resolve("root-MAIL", "root-SETTINGS", NavTransition.TAB_SWITCH, isPredictiveBack = false)
        assertTrue("Incoming Settings tab ($settingsZ) must sit above outgoing Mail ($popRootZ)", settingsZ > popRootZ)

        val revealedMailDetailZ = tracker.resolve("root-SETTINGS", "detail-2", NavTransition.TAB_SWITCH, isPredictiveBack = true)
        assertTrue(
            "Revealed Mail detail ($revealedMailDetailZ) must sit behind exiting Settings ($settingsZ) during predictive back",
            revealedMailDetailZ < settingsZ,
        )

        // Cross-tab push from depth 2 -> depth 1 must still place pushed screen strictly above initial.
        val crossTabPushZ = tracker.resolve("detail-2", "storage-1", NavTransition.PUSH, isPredictiveBack = false)
        assertTrue("Pushed screen ($crossTabPushZ) must sit above previous screen ($revealedMailDetailZ)", crossTabPushZ > revealedMailDetailZ)
    }

    @Test
    fun colorOsPredictiveBackWorkaroundTargetsOnlyColorOsApi36AndAbove() {
        val colorOsFeatures = sequenceOf("android.hardware.touchscreen", "oplus.all.client")
        val comOplusFeatures = sequenceOf("com.oplus.software.fp.ultrasonic_support")
        val pixelFeatures = sequenceOf("android.hardware.touchscreen", "com.google.android.feature.PIXEL_EXPERIENCE")

        assertTrue(shouldApplyColorOsPredictiveBackWorkaround(37, colorOsFeatures))
        assertTrue(shouldApplyColorOsPredictiveBackWorkaround(36, comOplusFeatures))
        assertTrue(shouldApplyColorOsPredictiveBackWorkaround(37, sequenceOf("OPLUS.software.display")))
        assertFalse(shouldApplyColorOsPredictiveBackWorkaround(35, colorOsFeatures))
        assertFalse(shouldApplyColorOsPredictiveBackWorkaround(34, colorOsFeatures))
        assertFalse(shouldApplyColorOsPredictiveBackWorkaround(37, pixelFeatures))
        assertFalse(shouldApplyColorOsPredictiveBackWorkaround(37, emptySequence()))
    }
}
