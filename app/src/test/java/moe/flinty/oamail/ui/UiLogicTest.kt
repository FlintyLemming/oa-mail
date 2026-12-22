package moe.flinty.oamail.ui

import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.expressiveLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.SaverScope
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import java.time.Instant
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import moe.flinty.oamail.R
import moe.flinty.oamail.cache.CacheMaintenance
import moe.flinty.oamail.cache.CacheUsage
import moe.flinty.oamail.connection.Capability
import moe.flinty.oamail.connection.ConnectionCapabilities
import moe.flinty.oamail.connection.VerifiedConnection
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AttachmentPresence
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.mail.ListQuery
import moe.flinty.oamail.mail.MailDeleteFailureReason
import moe.flinty.oamail.mail.MailSummary
import moe.flinty.oamail.mail.MetadataCompleteness
import moe.flinty.oamail.mail.RemotePullPhase
import moe.flinty.oamail.mail.RemotePullProgress
import moe.flinty.oamail.mail.RemotePullStatus
import moe.flinty.oamail.mail.SourceSummary
import moe.flinty.oamail.mail.cachedBodyPreview
import moe.flinty.oamail.prefetch.PrefetchStatusSnapshot
import moe.flinty.oamail.state.ImagePermissionStore
import moe.flinty.oamail.state.ReadStateStore
import moe.flinty.oamail.state.SettingsRepository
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
import moe.flinty.oamail.ui.mail.MailListHeaderScrollState
import moe.flinty.oamail.ui.mail.MailSyncStatus
import moe.flinty.oamail.ui.mail.SearchForm
import moe.flinty.oamail.ui.mail.SyncTriggerSource
import moe.flinty.oamail.ui.mail.computeSwipePillMetrics
import moe.flinty.oamail.ui.mail.hasActiveFilters
import moe.flinty.oamail.ui.mail.isLazyListLayoutSynced
import moe.flinty.oamail.ui.mail.mailCardCornerRadii
import moe.flinty.oamail.ui.mail.mailCardPosition
import moe.flinty.oamail.ui.mail.mailRowPalette
import moe.flinty.oamail.ui.mail.resolveHeaderSnapTarget
import moe.flinty.oamail.ui.mail.resolveSwipeDragAxis
import moe.flinty.oamail.ui.mail.shouldCommitSwipe
import moe.flinty.oamail.ui.mail.shouldRevealTopPrepend
import moe.flinty.oamail.ui.mail.syncStatusBadgeColors
import moe.flinty.oamail.ui.mail.syncStatusTitleRes
import moe.flinty.oamail.ui.settings.SettingCategory
import moe.flinty.oamail.ui.settings.SettingsCatalog
import moe.flinty.oamail.ui.settings.iconColors
import moe.flinty.oamail.ui.settings.isDarkSettingsScheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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

        val selectedTop = mailCardCornerRadii(MailCardPosition.TOP, selected = true)
        assertEquals(MailCardOuterCorner, selectedTop.topStart)
        assertEquals(MailCardSwipeCorner, selectedTop.bottomStart)

        val selectedMiddle = mailCardCornerRadii(MailCardPosition.MIDDLE, selected = true)
        assertEquals(MailCardSwipeCorner, selectedMiddle.topStart)
        assertEquals(MailCardSwipeCorner, selectedMiddle.bottomEnd)

        val selectedBottom = mailCardCornerRadii(MailCardPosition.BOTTOM, selected = true)
        assertEquals(MailCardSwipeCorner, selectedBottom.topStart)
        assertEquals(MailCardOuterCorner, selectedBottom.bottomEnd)
    }

    @OptIn(ExperimentalMaterial3ExpressiveApi::class)
    @Test
    fun selectedMailRowPaletteMaintainsAccessibleContrastInLightAndDark() {
        val schemes = listOf(lightColorScheme(), expressiveLightColorScheme(), darkColorScheme())
        for (scheme in schemes) {
            val normal = mailRowPalette(selected = false, scheme = scheme)
            val selected = mailRowPalette(selected = true, scheme = scheme)
            assertNotEquals(normal.container, selected.container)
            assertTrue(
                "Selected primary text contrast too low: ${wcagContrastRatio(selected.container, selected.primaryText)}",
                wcagContrastRatio(selected.container, selected.primaryText) >= 4.5,
            )
            assertTrue(
                "Selected secondary text contrast too low: ${wcagContrastRatio(selected.container, selected.secondaryText)}",
                wcagContrastRatio(selected.container, selected.secondaryText) >= 4.5,
            )
            assertTrue(
                "Selected unread accent contrast too low: ${wcagContrastRatio(selected.container, selected.unreadAccent)}",
                wcagContrastRatio(selected.container, selected.unreadAccent) >= 4.5,
            )
        }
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

    @Test
    fun hasActiveFiltersReflectsSourceAndMailboxOnly() {
        assertFalse(ListQuery().hasActiveFilters())
        // Internal offline cache fallback is not a user-facing active filter.
        assertFalse(ListQuery(cachedOnly = true).hasActiveFilters())
        assertTrue(ListQuery(sourceIds = setOf("src-1")).hasActiveFilters())
        assertTrue(ListQuery(mailbox = "alice@mail.example").hasActiveFilters())
        assertTrue(ListQuery(sourceIds = setOf("src-1"), mailbox = "alice@mail.example").hasActiveFilters())
    }

    @Test
    fun mailListHeaderScrollStateCollapsesExpandsPreservesCollapseAndSaves() {
        val state = MailListHeaderScrollState()
        assertEquals(0f, state.collapsedFraction, 0.001f)
        assertFalse(state.isCollapsed)
        assertEquals(0f, state.consumeScrollDelta(-40f, canCollapse = true), 0.001f)

        state.updateHeightLimit(200f)
        assertEquals(200, state.visibleHeightPx(200))

        // When collapsing is disallowed (e.g., short list or pull-to-refresh), upward scroll is ignored.
        assertEquals(0f, state.consumeScrollDelta(-50f, canCollapse = false), 0.001f)
        assertEquals(0f, state.heightOffsetPx, 0.001f)

        // Upward scroll collapses partially and clamps at -heightLimitPx.
        assertEquals(-80f, state.consumeScrollDelta(-80f, canCollapse = true), 0.001f)
        assertEquals(0.4f, state.collapsedFraction, 0.001f)
        assertEquals(120, state.visibleHeightPx(200))
        assertFalse(state.isCollapsed)

        assertEquals(-120f, state.consumeScrollDelta(-300f, canCollapse = true), 0.001f)
        assertEquals(-200f, state.heightOffsetPx, 0.001f)
        assertEquals(1f, state.collapsedFraction, 0.001f)
        assertEquals(0, state.visibleHeightPx(200))
        assertTrue(state.isCollapsed)

        // Height limit changes while fully collapsed stay fully collapsed.
        state.updateHeightLimit(260f)
        assertEquals(-260f, state.heightOffsetPx, 0.001f)
        assertEquals(0, state.visibleHeightPx(260))
        assertTrue(state.isCollapsed)

        // Saver preserves both height limit and offset across recreation.
        val restored = MailListHeaderScrollState.Saver.roundTrip(state)!!
        assertEquals(260f, restored.heightLimitPx, 0.001f)
        assertEquals(-260f, restored.heightOffsetPx, 0.001f)
        assertTrue(restored.isCollapsed)

        // Downward scroll reveals the header even when canCollapse is false.
        assertEquals(100f, state.consumeScrollDelta(100f, canCollapse = false), 0.001f)
        assertEquals(-160f, state.heightOffsetPx, 0.001f)
        assertEquals(100, state.visibleHeightPx(260))
        assertFalse(state.isCollapsed)

        assertEquals(160f, state.consumeScrollDelta(500f, canCollapse = false), 0.001f)
        assertEquals(0f, state.heightOffsetPx, 0.001f)
        assertEquals(260, state.visibleHeightPx(260))

        // Reset always returns immediately to expanded.
        state.consumeScrollDelta(-260f, canCollapse = true)
        assertTrue(state.isCollapsed)
        state.resetExpanded()
        assertEquals(0f, state.heightOffsetPx, 0.001f)
        assertFalse(state.isCollapsed)
    }

    @Test
    fun resolveHeaderSnapTargetSnapsToFullEndpointsWithoutHalfClip() {
        assertEquals(0f, resolveHeaderSnapTarget(heightOffsetPx = -50f, heightLimitPx = 0f, velocityYPxPerSec = -900f), 0.001f)
        assertEquals(0f, resolveHeaderSnapTarget(heightOffsetPx = -120f, heightLimitPx = 200f, velocityYPxPerSec = -900f, canCollapse = false), 0.001f)
        assertEquals(0f, resolveHeaderSnapTarget(heightOffsetPx = 0f, heightLimitPx = 200f, velocityYPxPerSec = -900f), 0.001f)
        assertEquals(-200f, resolveHeaderSnapTarget(heightOffsetPx = -200f, heightLimitPx = 200f, velocityYPxPerSec = 900f), 0.001f)

        // Fling velocity overrides midpoint threshold.
        assertEquals(-200f, resolveHeaderSnapTarget(heightOffsetPx = -40f, heightLimitPx = 200f, velocityYPxPerSec = -500f), 0.001f)
        assertEquals(0f, resolveHeaderSnapTarget(heightOffsetPx = -160f, heightLimitPx = 200f, velocityYPxPerSec = 500f), 0.001f)

        // Low-velocity release snaps by 50% threshold.
        assertEquals(-200f, resolveHeaderSnapTarget(heightOffsetPx = -100f, heightLimitPx = 200f, velocityYPxPerSec = 0f), 0.001f)
        assertEquals(0f, resolveHeaderSnapTarget(heightOffsetPx = -99f, heightLimitPx = 200f, velocityYPxPerSec = 0f), 0.001f)
    }

    @OptIn(ExperimentalMaterial3ExpressiveApi::class)
    @Test
    fun syncStatusBadgeColorsHaveAccessibleContrastInLightAndDark() {
        val schemes = listOf(lightColorScheme(), expressiveLightColorScheme(), darkColorScheme())
        val serverError = UiError(R.string.error_server, AppFailure.Server)
        for (scheme in schemes) {
            val dark = isDarkSettingsScheme(scheme)
            val syncing = syncStatusBadgeColors(MailSyncStatus.Syncing(SyncTriggerSource.AUTO, null), scheme)
            val syncedRecent = syncStatusBadgeColors(MailSyncStatus.Synced(1_700_000_000_000L, recent = true), scheme)
            val syncedIdle = syncStatusBadgeColors(MailSyncStatus.Synced(1_700_000_000_000L, recent = false), scheme)
            val partial = syncStatusBadgeColors(MailSyncStatus.PartialFailure(2, null), scheme)
            val offline = syncStatusBadgeColors(MailSyncStatus.Offline(null), scheme)
            val auth = syncStatusBadgeColors(MailSyncStatus.AuthRequired(null), scheme)
            val error = syncStatusBadgeColors(MailSyncStatus.Error(serverError, null), scheme)

            val green = SettingCategory.PREFETCH.iconColors(darkTheme = dark)
            val amber = SettingCategory.STORAGE.iconColors(darkTheme = dark)
            assertEquals(green.container, syncedRecent.container)
            assertEquals(green.content, syncedRecent.content)
            assertEquals(amber.container, partial.container)
            assertEquals(amber.content, partial.content)
            assertEquals(amber.container, offline.container)
            assertEquals(amber.content, offline.content)
            assertEquals(scheme.errorContainer, auth.container)
            assertEquals(scheme.onErrorContainer, auth.content)
            assertEquals(scheme.errorContainer, error.container)
            assertEquals(scheme.onErrorContainer, error.content)
            assertEquals(scheme.primaryContainer, syncing.container)
            assertEquals(scheme.onPrimaryContainer, syncing.content)
            assertNotEquals(syncedRecent.container, syncedIdle.container)
            assertNotEquals(syncedRecent.container, partial.container)
            assertNotEquals(partial.container, error.container)

            val highEmphasis = listOf(
                "syncing" to syncing,
                "syncedRecent" to syncedRecent,
                "syncedIdle" to syncedIdle,
                "partial" to partial,
                "offline" to offline,
                "auth" to auth,
                "error" to error,
            )
            highEmphasis.forEach { (label, pair) ->
                val ratio = wcagContrastRatio(pair.container, pair.content)
                assertTrue("Contrast for $label (dark=$dark) was $ratio, expected >= 4.5", ratio >= 4.5)
            }
        }
    }

    @Test
    fun sessionScopeSearchPrefillIsOneShotAndNeverSavedInNavigationSaver() {
        val scope = SessionScope(identity, stubIdentityServices(identity))
        val staged = SearchForm(
            keywords = "confidential-quarterly-audit",
            sources = setOf("src-1"),
            mailbox = "alice@mail.example",
        )
        scope.stageSearchPrefill(staged)
        assertEquals(staged, scope.consumeSearchPrefill())
        assertNull(scope.consumeSearchPrefill())

        scope.stageSearchPrefill(staged)
        scope.onlineSearchDenied.value = true
        scope.clear()
        assertNull(scope.consumeSearchPrefill())
        assertFalse(scope.onlineSearchDenied.value)

        scope.stageSearchPrefill(staged)
        val navigation = AppNavigationState()
        navigation.push(AppRoute.MailSearch)
        val saver = AppNavigationState.saver(identity)
        val saved = with(saver) { SaverScope { true }.save(navigation) }!!
        assertFalse(saved.any { it.contains("confidential-quarterly-audit") || it.contains("alice@mail.example") })
        scope.clear()
    }

    @Test
    fun shouldRevealTopPrependRespectsAnchorPositionHeaderScrollAndTabReturn() {
        // Untouched at top before sync -> post-anchor index matches previousFirstItemNewIndex -> reveal!
        assertTrue(
            shouldRevealTopPrepend(
                firstVisibleItemIndex = 3,
                firstVisibleItemScrollOffset = 0,
                headerHeightOffsetPx = 0f,
                isScrollInProgress = false,
                isAutoRevealing = false,
                previousFirstItemNewIndex = 3,
                wasAtTopBeforeUpdate = true,
            ),
        )
        // Tiny sub-pixel header jitter within -0.5px tolerance still reveals.
        assertTrue(
            shouldRevealTopPrepend(
                firstVisibleItemIndex = 2,
                firstVisibleItemScrollOffset = 0,
                headerHeightOffsetPx = -0.4f,
                isScrollInProgress = false,
                isAutoRevealing = false,
                previousFirstItemNewIndex = 2,
                wasAtTopBeforeUpdate = true,
            ),
        )
        // Header partially collapsed -> user started scrolling up -> do NOT yank.
        assertFalse(
            shouldRevealTopPrepend(
                firstVisibleItemIndex = 3,
                firstVisibleItemScrollOffset = 0,
                headerHeightOffsetPx = -10f,
                isScrollInProgress = false,
                isAutoRevealing = false,
                previousFirstItemNewIndex = 3,
                wasAtTopBeforeUpdate = true,
            ),
        )
        // User scrolled down before refresh -> post-anchor index > previousFirstItemNewIndex -> preserve position.
        assertFalse(
            shouldRevealTopPrepend(
                firstVisibleItemIndex = 8,
                firstVisibleItemScrollOffset = 0,
                headerHeightOffsetPx = 0f,
                isScrollInProgress = false,
                isAutoRevealing = false,
                previousFirstItemNewIndex = 3,
                wasAtTopBeforeUpdate = false,
            ),
        )
        // User scrolled slightly into first item (offset > 0) -> preserve position.
        assertFalse(
            shouldRevealTopPrepend(
                firstVisibleItemIndex = 3,
                firstVisibleItemScrollOffset = 24,
                headerHeightOffsetPx = 0f,
                isScrollInProgress = false,
                isAutoRevealing = false,
                previousFirstItemNewIndex = 3,
                wasAtTopBeforeUpdate = false,
            ),
        )
        // User actively dragging -> never fight user gesture.
        assertFalse(
            shouldRevealTopPrepend(
                firstVisibleItemIndex = 3,
                firstVisibleItemScrollOffset = 0,
                headerHeightOffsetPx = 0f,
                isScrollInProgress = true,
                isAutoRevealing = false,
                previousFirstItemNewIndex = 3,
                wasAtTopBeforeUpdate = true,
            ),
        )
        // Incremental prepend arriving mid-auto-reveal -> continue revealing smoothly,
        // including when re-anchored index exceeds the second prepend's count or is disjoint.
        assertTrue(
            shouldRevealTopPrepend(
                firstVisibleItemIndex = 2,
                firstVisibleItemScrollOffset = 16,
                headerHeightOffsetPx = 0f,
                isScrollInProgress = true,
                isAutoRevealing = true,
                previousFirstItemNewIndex = 3,
                wasAtTopBeforeUpdate = true,
            ),
        )
        assertTrue(
            shouldRevealTopPrepend(
                firstVisibleItemIndex = 3,
                firstVisibleItemScrollOffset = 0,
                headerHeightOffsetPx = 0f,
                isScrollInProgress = true,
                isAutoRevealing = true,
                previousFirstItemNewIndex = 1,
                wasAtTopBeforeUpdate = true,
            ),
        )
        assertTrue(
            shouldRevealTopPrepend(
                firstVisibleItemIndex = 2,
                firstVisibleItemScrollOffset = 0,
                headerHeightOffsetPx = 0f,
                isScrollInProgress = true,
                isAutoRevealing = true,
                previousFirstItemNewIndex = null,
                wasAtTopBeforeUpdate = true,
            ),
        )
        // Returning from another tab where LazyListState.Saver restored (0, 0) -> do NOT replay.
        assertFalse(
            shouldRevealTopPrepend(
                firstVisibleItemIndex = 0,
                firstVisibleItemScrollOffset = 0,
                headerHeightOffsetPx = 0f,
                isScrollInProgress = false,
                isAutoRevealing = false,
                previousFirstItemNewIndex = 3,
                wasAtTopBeforeUpdate = false,
                canScrollForward = true,
            ),
        )
        // Short non-scrollable list where LazyColumn clamped back to 0 while user was live at top -> animate!
        assertTrue(
            shouldRevealTopPrepend(
                firstVisibleItemIndex = 0,
                firstVisibleItemScrollOffset = 0,
                headerHeightOffsetPx = 0f,
                isScrollInProgress = false,
                isAutoRevealing = false,
                previousFirstItemNewIndex = 2,
                wasAtTopBeforeUpdate = true,
                canScrollForward = false,
            ),
        )
        // Short list after tab return (wasAtTopBeforeUpdate = false) -> do NOT replay.
        assertFalse(
            shouldRevealTopPrepend(
                firstVisibleItemIndex = 0,
                firstVisibleItemScrollOffset = 0,
                headerHeightOffsetPx = 0f,
                isScrollInProgress = false,
                isAutoRevealing = false,
                previousFirstItemNewIndex = 2,
                wasAtTopBeforeUpdate = false,
                canScrollForward = false,
            ),
        )
        // Disjoint >50 refresh or old top item deleted (previousFirstItemNewIndex = null):
        assertTrue(
            shouldRevealTopPrepend(
                firstVisibleItemIndex = 0,
                firstVisibleItemScrollOffset = 0,
                headerHeightOffsetPx = 0f,
                isScrollInProgress = false,
                isAutoRevealing = false,
                previousFirstItemNewIndex = null,
                wasAtTopBeforeUpdate = true,
            ),
        )
        assertFalse(
            shouldRevealTopPrepend(
                firstVisibleItemIndex = 0,
                firstVisibleItemScrollOffset = 0,
                headerHeightOffsetPx = 0f,
                isScrollInProgress = false,
                isAutoRevealing = false,
                previousFirstItemNewIndex = null,
                wasAtTopBeforeUpdate = false,
            ),
        )
        assertFalse(
            shouldRevealTopPrepend(
                firstVisibleItemIndex = 1,
                firstVisibleItemScrollOffset = 0,
                headerHeightOffsetPx = 0f,
                isScrollInProgress = false,
                isAutoRevealing = false,
                previousFirstItemNewIndex = null,
                wasAtTopBeforeUpdate = true,
            ),
        )
    }

    @Test
    fun isLazyListLayoutSyncedDetectsStaleVsUpdatedVisibleItems() {
        fun sampleMail(id: String) = MailSummary(
            key = MailKey(identity, id),
            sourceId = "src-1",
            subject = "Subject $id",
            senderAddress = "alice@mail.example",
            senderName = "Alice",
            recipients = listOf("me@mail.example"),
            sentAt = Instant.EPOCH,
            archivedAt = Instant.EPOCH,
            sizeBytes = 512L,
            storagePath = null,
            attachments = AttachmentPresence.NO,
            completeness = MetadataCompleteness.LIST,
        )

        val updated = listOf(sampleMail("new-1"), sampleMail("new-2"), sampleMail("old-1"), sampleMail("old-2"))
        assertTrue(isLazyListLayoutSynced(emptyList(), emptyList()))
        assertFalse(isLazyListLayoutSynced(emptyList(), updated))
        // Pre-layout stale indices (old-1 still at 0) -> not synced yet.
        assertFalse(isLazyListLayoutSynced(listOf(0 to "old-1", 1 to "old-2"), updated))
        // Post-layout anchored indices (old-1 shifted to 2) -> synced!
        assertTrue(isLazyListLayoutSynced(listOf(2 to "old-1", 3 to "old-2"), updated))
        // Footer items like loading-more are ignored when checking mail keys.
        assertTrue(isLazyListLayoutSynced(listOf(2 to "old-1", 3 to "old-2", 4 to "loading-more"), updated))
        assertFalse(isLazyListLayoutSynced(listOf(4 to "loading-more"), updated))
    }

    @Test
    fun deleteFailureReasonMapsToDistinctNonCorruptMessages() {
        for (reason in MailDeleteFailureReason.entries) {
            val res = mailDeleteFailureMessage(reason)
            assertNotEquals("Delete failure $reason must never map to error_corrupt", R.string.error_corrupt, res)
        }
        assertEquals(R.string.mail_delete_error_disabled, mailDeleteFailureMessage(MailDeleteFailureReason.DELETION_DISABLED_OR_BLOCKED))
        assertEquals(R.string.mail_delete_error_forbidden, mailDeleteFailureMessage(MailDeleteFailureReason.PERMISSION_DENIED_OR_LEGAL_HOLD))
        assertEquals(R.string.mail_delete_error_auth, mailDeleteFailureMessage(MailDeleteFailureReason.AUTH_FAILED))
        assertEquals(R.string.error_rate_limited, mailDeleteFailureMessage(MailDeleteFailureReason.RATE_LIMITED))
        assertEquals(R.string.mail_delete_error_network, mailDeleteFailureMessage(MailDeleteFailureReason.NETWORK))
        assertEquals(R.string.mail_delete_error_server, mailDeleteFailureMessage(MailDeleteFailureReason.SERVER_ERROR))
        assertEquals(R.string.mail_delete_error_other, mailDeleteFailureMessage(MailDeleteFailureReason.OTHER))
    }

    @Test
    fun remotePullFailureMessageAndSyncStatusTitleDifferentiateRemotePull() {
        assertEquals(
            R.string.sync_pull_error_permission_denied,
            remotePullFailureMessage(RemotePullStatus.PERMISSION_DENIED),
        )
        assertEquals(
            R.string.sync_pull_error_rate_limited,
            remotePullFailureMessage(RemotePullStatus.RATE_LIMITED),
        )
        assertEquals(
            R.string.error_authentication,
            remotePullFailureMessage(RemotePullStatus.AUTH_REQUIRED),
        )
        assertEquals(
            R.string.sync_pull_error_offline,
            remotePullFailureMessage(RemotePullStatus.OFFLINE),
        )
        assertEquals(
            R.string.error_server,
            remotePullFailureMessage(RemotePullStatus.FAILED, AppFailure.Server),
        )
        assertEquals(
            R.string.sync_status_syncing,
            syncStatusTitleRes(MailSyncStatus.Syncing(SyncTriggerSource.MANUAL, lastSyncedAtMillis = null)),
        )
        assertEquals(
            R.string.sync_status_pulling_remote,
            syncStatusTitleRes(
                MailSyncStatus.Syncing(
                    source = SyncTriggerSource.MANUAL,
                    lastSyncedAtMillis = null,
                    remotePull = RemotePullProgress(RemotePullPhase.WAITING_REMOTE_SYNC, targetCount = 2),
                ),
            ),
        )
    }

    private fun stubIdentityServices(id: IdentityKey): IdentityServices = object : IdentityServices {
        override val identity: IdentityKey = id
        override val settingsRepository: SettingsRepository get() = throw UnsupportedOperationException()
        override val readStateStore: ReadStateStore get() = throw UnsupportedOperationException()
        override val imagePermissionStore: ImagePermissionStore get() = throw UnsupportedOperationException()
        override val cacheMaintenance: CacheMaintenance get() = throw UnsupportedOperationException()
        override val prefetchStatus: Flow<PrefetchStatusSnapshot> = emptyFlow()
        override suspend fun cacheUsage(): CacheUsage = throw UnsupportedOperationException()
        override suspend fun sources(): List<SourceSummary> = emptyList()
        override suspend fun previews(ids: List<String>): Map<String, String> = emptyMap()
    }

    private fun wcagContrastRatio(a: Color, b: Color): Double {
        val la = relativeLuminance(a)
        val lb = relativeLuminance(b)
        val lighter = max(la, lb)
        val darker = min(la, lb)
        return (lighter + 0.05) / (darker + 0.05)
    }

    private fun relativeLuminance(color: Color): Double {
        fun linear(channel: Float): Double {
            val c = channel.toDouble()
            return if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * linear(color.red) + 0.7152 * linear(color.green) + 0.0722 * linear(color.blue)
    }

    private fun <Original, Saveable : Any> Saver<Original, Saveable>.roundTrip(value: Original): Original? {
        val saved = with(this) { SaverScope { true }.save(value) } ?: return null
        return restore(saved)
    }
}
