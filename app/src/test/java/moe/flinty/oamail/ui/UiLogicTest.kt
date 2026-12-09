package moe.flinty.oamail.ui

import androidx.compose.runtime.saveable.SaverScope
import androidx.compose.ui.unit.dp
import java.time.Instant
import moe.flinty.oamail.R
import moe.flinty.oamail.connection.Capability
import moe.flinty.oamail.connection.ConnectionCapabilities
import moe.flinty.oamail.connection.VerifiedConnection
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.mail.cachedBodyPreview
import moe.flinty.oamail.ui.connection.StageStatus
import moe.flinty.oamail.ui.connection.TestStage
import moe.flinty.oamail.ui.connection.stagesFor
import moe.flinty.oamail.ui.connection.stagesForFailure
import moe.flinty.oamail.ui.mail.HorizontalDragResolution
import moe.flinty.oamail.ui.mail.MailCardCornerRadii
import moe.flinty.oamail.ui.mail.MailCardInnerCorner
import moe.flinty.oamail.ui.mail.MailCardOuterCorner
import moe.flinty.oamail.ui.mail.MailCardPosition
import moe.flinty.oamail.ui.mail.MailCardSwipeCorner
import moe.flinty.oamail.ui.mail.computeSwipePillMetrics
import moe.flinty.oamail.ui.mail.mailCardCornerRadii
import moe.flinty.oamail.ui.mail.mailCardPosition
import moe.flinty.oamail.ui.mail.resolveSwipeDragAxis
import moe.flinty.oamail.ui.mail.shouldCommitSwipe
import moe.flinty.oamail.ui.settings.SettingCategory
import moe.flinty.oamail.ui.settings.SettingsCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UiLogicTest {
    private val identity = IdentityKey("https://archive.example/api/v1/", "user-1")

    @Test
    fun previewUsesOnlyExtractedBodyTextCollapsedToOneLine() {
        assertNull(cachedBodyPreview("Subject\nAlice\nalice@mail.example"))
        assertEquals("Hello world again", cachedBodyPreview("Subject\u001E  Hello\n\n world\tagain  "))
        assertEquals(10, cachedBodyPreview("h\u001E" + "x".repeat(50), maxChars = 10)!!.length)
        assertNull(cachedBodyPreview("h\u001E   \n "))
    }

    @Test
    fun settingsSearchMatchesOnlyFixedLocalStrings() {
        val strings = mapOf(
            R.string.settings_item_density to "阅读密度",
            R.string.settings_item_density_desc to "邮件列表的紧凑或舒适布局",
        )
        val results = SettingsCatalog.search("密度") { strings[it].orEmpty() }
        assertEquals(listOf(R.string.settings_item_density), results.map { it.titleRes })
        assertEquals(SettingCategory.APPEARANCE, results.single().category)
        assertTrue(SettingsCatalog.search("   ") { "anything" }.isEmpty())
        assertTrue(SettingsCatalog.search("token-value") { strings[it].orEmpty() }.isEmpty())
    }

    @Test
    fun everyCategoryIsReachableFromTheCatalog() {
        val categories = SettingsCatalog.entries.map { it.category }.toSet()
        assertEquals(SettingCategory.entries.toSet(), categories)
    }

    @Test
    fun transportFailuresStopAtTlsStageAndAuthAtIdentity() {
        val tls = stagesForFailure(AppFailure.ClientTlsUncertain)
        assertEquals(StageStatus.FAILED, tls.first { it.stage == TestStage.TLS }.status)
        assertTrue(tls.filter { it.stage != TestStage.TLS }.all { it.status == StageStatus.SKIPPED })

        val auth = stagesForFailure(AppFailure.Authentication)
        assertEquals(StageStatus.PASSED, auth.first { it.stage == TestStage.TLS }.status)
        assertEquals(StageStatus.FAILED, auth.first { it.stage == TestStage.IDENTITY }.status)
    }

    @Test
    fun emptyArchiveIsReportedAsUnverifiedNotAsGranted() {
        val result = VerifiedConnection(
            draftId = "d",
            revision = 0,
            identity = identity,
            capabilities = ConnectionCapabilities(Capability.AVAILABLE, Capability.UNVERIFIED, Capability.DENIED),
            baselineCandidate = Instant.EPOCH,
            deviceClockFallback = false,
            searchFailure = AppFailure.CapabilityDenied,
        )
        val stages = stagesFor(result).associateBy { it.stage }
        assertEquals(StageStatus.UNVERIFIED, stages.getValue(TestStage.READING).status)
        assertEquals(R.string.stage_no_mail, stages.getValue(TestStage.READING).detailRes)
        assertEquals(StageStatus.DENIED, stages.getValue(TestStage.SEARCH).status)
    }

    @Test
    fun navigationKeepsPerTabStacksAndFallsBackToMail() {
        val navigation = AppNavigationState()
        navigation.push(AppRoute.MailDetail(MailKey(identity, "m1")))
        navigation.selectTab(RootTab.SETTINGS)
        assertTrue(navigation.childStack.isEmpty())
        navigation.push(AppRoute.SettingPage(SettingCategory.STORAGE))
        assertTrue(navigation.back())
        assertEquals(RootTab.SETTINGS, navigation.rootTab)
        assertTrue(navigation.back())
        assertEquals(RootTab.MAIL, navigation.rootTab)
        assertEquals(AppRoute.MailDetail(MailKey(identity, "m1")), navigation.currentRoute)
        assertTrue(navigation.back())
        assertFalse(navigation.back())
    }

    @Test
    fun savedNavigationHoldsOnlyIdsAndRebindsTheIdentity() {
        val navigation = AppNavigationState()
        navigation.push(AppRoute.MailSearch)
        navigation.push(AppRoute.MailDetail(MailKey(identity, "mail:with:colons")))
        navigation.push(AppRoute.SettingPage(SettingCategory.PREFETCH), tab = RootTab.SETTINGS)
        val saver = AppNavigationState.saver(identity)
        val saved = with(saver) { SaverScope { true }.save(navigation) }!!
        assertFalse(saved.any { it.contains(identity.apiBase) || it.contains(identity.userId) })

        val restored = saver.restore(saved)!!
        assertEquals(RootTab.SETTINGS, restored.rootTab)
        assertEquals(AppRoute.SettingPage(SettingCategory.PREFETCH), restored.currentRoute)
        restored.selectTab(RootTab.MAIL)
        assertEquals(AppRoute.MailDetail(MailKey(identity, "mail:with:colons")), restored.currentRoute)
        navigation.selectTab(RootTab.MAIL)
        assertEquals(navigation.childStack.map { it.id }, restored.childStack.map { it.id })
    }

    @Test
    fun mailCardPositionAssignsSegmentedSlotsCorrectly() {
        assertEquals(MailCardPosition.SINGLE, mailCardPosition(0, 1))
        assertEquals(MailCardPosition.TOP, mailCardPosition(0, 2))
        assertEquals(MailCardPosition.BOTTOM, mailCardPosition(1, 2))
        assertEquals(MailCardPosition.TOP, mailCardPosition(0, 4))
        assertEquals(MailCardPosition.MIDDLE, mailCardPosition(1, 4))
        assertEquals(MailCardPosition.MIDDLE, mailCardPosition(2, 4))
        assertEquals(MailCardPosition.BOTTOM, mailCardPosition(3, 4))
    }

    @Test
    fun mailCardCornerRadiiFollowSegmentsAndMorphDuringSwipe() {
        assertEquals(
            MailCardCornerRadii(MailCardOuterCorner, MailCardOuterCorner, MailCardOuterCorner, MailCardOuterCorner),
            mailCardCornerRadii(MailCardPosition.SINGLE),
        )
        assertEquals(
            MailCardCornerRadii(MailCardOuterCorner, MailCardOuterCorner, MailCardInnerCorner, MailCardInnerCorner),
            mailCardCornerRadii(MailCardPosition.TOP),
        )
        assertEquals(
            MailCardCornerRadii(MailCardInnerCorner, MailCardInnerCorner, MailCardInnerCorner, MailCardInnerCorner),
            mailCardCornerRadii(MailCardPosition.MIDDLE),
        )
        assertEquals(
            MailCardCornerRadii(MailCardInnerCorner, MailCardInnerCorner, MailCardOuterCorner, MailCardOuterCorner),
            mailCardCornerRadii(MailCardPosition.BOTTOM),
        )

        val morphedTop = mailCardCornerRadii(MailCardPosition.TOP, swipeMorphProgress = 1f)
        assertEquals(MailCardOuterCorner, morphedTop.topStart)
        assertEquals(MailCardSwipeCorner, morphedTop.bottomStart)

        val morphedMiddle = mailCardCornerRadii(MailCardPosition.MIDDLE, swipeMorphProgress = 1f)
        assertEquals(MailCardSwipeCorner, morphedMiddle.topStart)
        assertEquals(MailCardSwipeCorner, morphedMiddle.bottomEnd)

        val morphedSingle = mailCardCornerRadii(MailCardPosition.SINGLE, swipeMorphProgress = 1f)
        assertEquals(MailCardOuterCorner, morphedSingle.topStart)
        assertEquals(MailCardOuterCorner, morphedSingle.bottomEnd)
    }

    @Test
    fun swipePillMetricsPreservesGapAndExpandsFromCircleToStadium() {
        val beforeGap = computeSwipePillMetrics(
            offsetPx = 6f,
            rowWidthPx = 360f,
            rowHeightPx = 60f,
            horizontalInsetPx = 12f,
            gapPx = 8f,
            morphDistancePx = 28f,
            iconRevealStartPx = 20f,
            iconRevealEndPx = 44f,
        )
        assertEquals(0f, beforeGap.widthPx, 0.001f)
        assertEquals(0f, beforeGap.heightPx, 0.001f)
        assertEquals(0f, beforeGap.iconAlpha, 0.001f)

        val circleStage = computeSwipePillMetrics(
            offsetPx = 40f,
            rowWidthPx = 360f,
            rowHeightPx = 60f,
            horizontalInsetPx = 12f,
            gapPx = 8f,
            morphDistancePx = 28f,
            iconRevealStartPx = 20f,
            iconRevealEndPx = 44f,
        )
        assertEquals(32f, circleStage.widthPx, 0.001f)
        assertEquals(32f, circleStage.heightPx, 0.001f)
        assertEquals(0.5f, circleStage.iconAlpha, 0.001f)
        assertEquals(1f, circleStage.morphProgress, 0.001f)

        val stadiumStage = computeSwipePillMetrics(
            offsetPx = 160f,
            rowWidthPx = 360f,
            rowHeightPx = 60f,
            horizontalInsetPx = 12f,
            gapPx = 8f,
            morphDistancePx = 28f,
            iconRevealStartPx = 20f,
            iconRevealEndPx = 44f,
        )
        assertEquals(152f, stadiumStage.widthPx, 0.001f)
        assertEquals(60f, stadiumStage.heightPx, 0.001f)
        assertEquals(1f, stadiumStage.iconAlpha, 0.001f)

        val maxDrag = computeSwipePillMetrics(
            offsetPx = 360f,
            rowWidthPx = 360f,
            rowHeightPx = 60f,
            horizontalInsetPx = 12f,
            gapPx = 8f,
            morphDistancePx = 28f,
            iconRevealStartPx = 20f,
            iconRevealEndPx = 44f,
        )
        assertEquals(336f, maxDrag.widthPx, 0.001f)
        assertEquals(60f, maxDrag.heightPx, 0.001f)
    }

    @Test
    fun resolveSwipeDragAxisArbitratesDiagonalAndVerticalDrags() {
        assertEquals(HorizontalDragResolution.PENDING, resolveSwipeDragAxis(10f, 5f, touchSlop = 24f))
        assertEquals(HorizontalDragResolution.CAPTURE_RIGHT, resolveSwipeDragAxis(26f, 0f, touchSlop = 24f))
        assertEquals(HorizontalDragResolution.CAPTURE_RIGHT, resolveSwipeDragAxis(26f, 20f, touchSlop = 24f))
        assertEquals(HorizontalDragResolution.CAPTURE_RIGHT, resolveSwipeDragAxis(24f, -24f, touchSlop = 24f))
        assertEquals(HorizontalDragResolution.CAPTURE_LEFT, resolveSwipeDragAxis(-28f, 12f, touchSlop = 24f))
        assertEquals(HorizontalDragResolution.YIELD_VERTICAL, resolveSwipeDragAxis(10f, 26f, touchSlop = 24f))
        assertEquals(HorizontalDragResolution.YIELD_VERTICAL, resolveSwipeDragAxis(-15f, -25f, touchSlop = 24f))
    }

    @Test
    fun shouldCommitSwipeEvaluatesDistanceAndFlingVelocity() {
        assertFalse(shouldCommitSwipe(offsetPx = 0f, rowWidthPx = 1000f, velocityXPxPerSec = 3000f, flingCommitVelocityPxPerSec = 2000f))
        assertFalse(shouldCommitSwipe(offsetPx = 400f, rowWidthPx = 0f, velocityXPxPerSec = 3000f, flingCommitVelocityPxPerSec = 2000f))
        assertFalse(shouldCommitSwipe(offsetPx = 200f, rowWidthPx = 1000f, velocityXPxPerSec = 400f, flingCommitVelocityPxPerSec = 2000f))
        assertTrue(shouldCommitSwipe(offsetPx = 350f, rowWidthPx = 1000f, velocityXPxPerSec = 0f, flingCommitVelocityPxPerSec = 2000f))
        // Short 15% drag must never commit even with high velocity.
        assertFalse(shouldCommitSwipe(offsetPx = 150f, rowWidthPx = 1000f, velocityXPxPerSec = 4000f, flingCommitVelocityPxPerSec = 2000f))
        // Crisp 25% rightward flick above velocity threshold commits cleanly.
        assertTrue(shouldCommitSwipe(offsetPx = 250f, rowWidthPx = 1000f, velocityXPxPerSec = 2500f, flingCommitVelocityPxPerSec = 2000f))
        // Reversed leftward flick below distance threshold does not commit.
        assertFalse(shouldCommitSwipe(offsetPx = 250f, rowWidthPx = 1000f, velocityXPxPerSec = -2500f, flingCommitVelocityPxPerSec = 2000f))
    }
}
