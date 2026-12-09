package moe.flinty.oamail.ui

import android.os.Build
import android.view.RoundedCorner
import androidx.activity.BackEventCompat
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.animateTo
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.util.lerp
import androidx.compose.ui.zIndex
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import moe.flinty.oamail.R

/** Target scale of the floating rounded card at full pre-commit drag (matches AOSP cross-activity back). */
internal const val PREDICTIVE_BACK_DRAG_TARGET_SCALE: Float = 0.90f

/** Target scale of the floating rounded card as it finishes exiting after commit. */
internal const val PREDICTIVE_BACK_COMMIT_TARGET_SCALE: Float = 0.85f

/** Maximum subtle horizontal shift (dp) away from the swiped edge during pre-commit drag. */
internal const val PREDICTIVE_BACK_MAX_HORIZONTAL_SHIFT_DP: Float = 8f

/** Maximum subtle vertical follow shift (dp) driven by `BackEventCompat.touchY` delta. */
internal const val PREDICTIVE_BACK_MAX_VERTICAL_SHIFT_DP: Float = 8f

/** Maximum drop-shadow elevation (dp) of the floating outgoing card during drag. */
internal const val PREDICTIVE_BACK_MAX_SHADOW_ELEVATION_DP: Float = 12f

/** Fallback rounded-corner radius (dp) when system display corners are unavailable (API < 31 / rectangular display). */
internal const val PREDICTIVE_BACK_FALLBACK_CORNER_DP: Float = 32f
internal const val PREDICTIVE_BACK_MIN_CORNER_DP: Float = 28f
internal const val PREDICTIVE_BACK_MAX_CORNER_DP: Float = 40f

/** Maximum dark scrim opacity over the dimmed underlying screen in light theme. */
internal const val PREDICTIVE_BACK_MAX_SCRIM_ALPHA: Float = 0.22f

/** Maximum dark scrim opacity over the dimmed underlying screen in dark theme. */
internal const val PREDICTIVE_BACK_DARK_MAX_SCRIM_ALPHA: Float = 0.30f

/** Horizontal parallax start fraction of the incoming screen underneath during predictive back. */
internal const val PREDICTIVE_BACK_INCOMING_PARALLAX_FRACTION: Float = 0.05f

/** Additional horizontal exit travel fraction of the outgoing floating card after commit. */
internal const val PREDICTIVE_BACK_COMMIT_EXIT_SHIFT_FRACTION: Float = 0.14f

/**
 * Standard Android 15/16 predictive-back progress curve (AOSP `PREDICTIVE_BACK_INTERPOLATOR`):
 * responds briskly on initial pull and resists smoothly near full drag.
 */
internal val PredictiveBackProgressEasing: Easing = CubicBezierEasing(0.1f, 0.1f, 0f, 1f)

/** Material 3 EmphasizedDecelerate curve used for post-commit motion. */
internal val PredictiveBackCommitEasing: Easing = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1f)

/** Smooth post-commit alpha curve keeping the exiting card crisp initially, then clearing cleanly to 0. */
internal val PredictiveBackCommitFadeEasing: Easing = CubicBezierEasing(0.2f, 0f, 0.8f, 1f)

/** Decelerate curve used when rewinding a cancelled predictive-back gesture. */
internal val PredictiveBackSettleEasing: Easing = LinearOutSlowInEasing

/** Horizontal sign of the outgoing card's shift/exit direction (+1 = right for left-edge swipe, -1 = left for right-edge swipe). */
internal fun predictiveBackExitDirection(swipeEdge: Int): Int =
    if (swipeEdge == BackEventCompat.EDGE_RIGHT) -1 else 1

internal fun sanitizeBackProgress(progress: Float): Float =
    if (progress.isFinite()) progress.coerceIn(0f, 1f) else 0f

/** Resolves display-matched rounded corner radius (dp) for the floating outgoing card. */
internal fun resolvePredictiveBackCornerRadiusDp(systemCornerPx: Int?, density: Float): Float {
    if (systemCornerPx == null || systemCornerPx <= 0 || !density.isFinite() || density <= 0f) {
        return PREDICTIVE_BACK_FALLBACK_CORNER_DP
    }
    return (systemCornerPx / density).coerceIn(PREDICTIVE_BACK_MIN_CORNER_DP, PREDICTIVE_BACK_MAX_CORNER_DP)
}

internal fun predictiveBackCommitDurationMillis(currentFraction: Float): Int {
    val progress = sanitizeBackProgress(currentFraction)
    return (260f - 40f * progress).roundToInt().coerceIn(220, 260)
}

internal fun predictiveBackCancelDurationMillis(currentFraction: Float): Int {
    val progress = sanitizeBackProgress(currentFraction)
    return (220f * progress).roundToInt().coerceIn(80, 220)
}

/** Visual transform for one screen layer during predictive back or standard transitions. */
@Immutable
internal data class PredictiveBackLayerTransform(
    val scale: Float = 1f,
    val translationX: Float = 0f,
    val translationY: Float = 0f,
    val cornerRadiusPx: Float = 0f,
    val shadowElevationPx: Float = 0f,
    val alpha: Float = 1f,
)

/** Combined outgoing card, incoming screen, and dark scrim transforms for a single predictive-back frame. */
@Immutable
internal data class PredictiveBackFrameState(
    val outgoing: PredictiveBackLayerTransform = PredictiveBackLayerTransform(),
    val incoming: PredictiveBackLayerTransform = PredictiveBackLayerTransform(),
    val scrimAlpha: Float = 0f,
)

/**
 * Computes Phase 1 (pre-commit drag / cancel rewind) transforms matching native Android 15/16
 * cross-activity predictive back:
 * - Outgoing screen stays 100% opaque (`alpha = 1f`), scales smoothly `1.0f -> 0.90f` around
 *   center with rounded corners, subtle drop shadow, and up to `8.dp` shift away from the swiped edge.
 * - Incoming screen fills the viewport full-bleed (`scale = 1f`) with gentle LTR horizontal parallax.
 * - Dark scrim dims the incoming layer smoothly up to [maxScrimAlpha].
 */
internal fun computePredictiveBackDragFrame(
    rawProgress: Float,
    swipeEdge: Int,
    widthPx: Float,
    heightPx: Float,
    density: Float,
    maxCornerRadiusDp: Float = PREDICTIVE_BACK_FALLBACK_CORNER_DP,
    touchYDeltaPx: Float = 0f,
    maxScrimAlpha: Float = PREDICTIVE_BACK_MAX_SCRIM_ALPHA,
): PredictiveBackFrameState {
    val safeWidth = widthPx.coerceAtLeast(0f)
    val safeHeight = heightPx.coerceAtLeast(0f)
    val safeDensity = if (density.isFinite() && density > 0f) density else 1f
    val eased = PredictiveBackProgressEasing.transform(sanitizeBackProgress(rawProgress))
    val exitDirection = predictiveBackExitDirection(swipeEdge)

    val maxShiftX = if (safeWidth > 0f) {
        min(PREDICTIVE_BACK_MAX_HORIZONTAL_SHIFT_DP * safeDensity, safeWidth * 0.025f)
    } else {
        PREDICTIVE_BACK_MAX_HORIZONTAL_SHIFT_DP * safeDensity
    }
    val maxShiftY = if (safeHeight > 0f) {
        min(PREDICTIVE_BACK_MAX_VERTICAL_SHIFT_DP * safeDensity, safeHeight * 0.015f)
    } else {
        0f
    }
    val normalizedY = if (safeHeight > 0f && touchYDeltaPx.isFinite()) {
        (touchYDeltaPx / (safeHeight * 0.5f)).coerceIn(-1f, 1f)
    } else {
        0f
    }

    val outgoing = PredictiveBackLayerTransform(
        scale = lerp(1f, PREDICTIVE_BACK_DRAG_TARGET_SCALE, eased),
        translationX = exitDirection * maxShiftX * eased,
        translationY = normalizedY * maxShiftY * eased,
        cornerRadiusPx = maxCornerRadiusDp.coerceAtLeast(0f) * safeDensity * eased,
        shadowElevationPx = PREDICTIVE_BACK_MAX_SHADOW_ELEVATION_DP * safeDensity * eased,
        alpha = 1f,
    )
    val incoming = PredictiveBackLayerTransform(
        scale = 1f,
        translationX = -safeWidth * PREDICTIVE_BACK_INCOMING_PARALLAX_FRACTION * (1f - 0.35f * eased),
        translationY = 0f,
        cornerRadiusPx = 0f,
        shadowElevationPx = 0f,
        alpha = 1f,
    )
    return PredictiveBackFrameState(
        outgoing = outgoing,
        incoming = incoming,
        scrimAlpha = (maxScrimAlpha.coerceIn(0f, 1f) * eased),
    )
}

/**
 * Computes Phase 2 (post-commit exit) transforms starting continuously from [startFrame] at `t = 0f`
 * (zero snap/jump on release) and settling cleanly at `t = 1f`:
 * - Outgoing rounded card glides further in the exit direction, scales `start -> 0.85f`, and fades to `0f`.
 * - Incoming screen glides cleanly to `translationX = 0f` while the scrim lifts to `0f`.
 */
internal fun computePredictiveBackCommitFrame(
    startFrame: PredictiveBackFrameState,
    commitFraction: Float,
    swipeEdge: Int,
    widthPx: Float,
    density: Float,
    maxCornerRadiusDp: Float = PREDICTIVE_BACK_FALLBACK_CORNER_DP,
): PredictiveBackFrameState {
    val t = sanitizeBackProgress(commitFraction)
    val motionT = PredictiveBackCommitEasing.transform(t)
    val fadeT = PredictiveBackCommitFadeEasing.transform(t)
    val safeWidth = widthPx.coerceAtLeast(0f)
    val safeDensity = if (density.isFinite() && density > 0f) density else 1f
    val exitDirection = predictiveBackExitDirection(swipeEdge)
    val targetExitX = startFrame.outgoing.translationX +
        exitDirection * safeWidth * PREDICTIVE_BACK_COMMIT_EXIT_SHIFT_FRACTION
    val targetCornerPx = maxCornerRadiusDp.coerceAtLeast(0f) * safeDensity

    val outgoing = PredictiveBackLayerTransform(
        scale = lerp(startFrame.outgoing.scale, PREDICTIVE_BACK_COMMIT_TARGET_SCALE, motionT),
        translationX = lerp(startFrame.outgoing.translationX, targetExitX, motionT),
        translationY = startFrame.outgoing.translationY,
        cornerRadiusPx = lerp(startFrame.outgoing.cornerRadiusPx, targetCornerPx, motionT),
        shadowElevationPx = lerp(startFrame.outgoing.shadowElevationPx, 0f, fadeT),
        alpha = lerp(startFrame.outgoing.alpha, 0f, fadeT).coerceIn(0f, 1f),
    )
    val incoming = PredictiveBackLayerTransform(
        scale = 1f,
        translationX = lerp(startFrame.incoming.translationX, 0f, motionT),
        translationY = 0f,
        cornerRadiusPx = 0f,
        shadowElevationPx = 0f,
        alpha = 1f,
    )
    return PredictiveBackFrameState(
        outgoing = outgoing,
        incoming = incoming,
        scrimAlpha = lerp(startFrame.scrimAlpha, 0f, motionT).coerceIn(0f, 1f),
    )
}

/**
 * Tracks per-contentKey z-indices across transitions so the exiting screen is guaranteed to stay
 * above the revealed screen during POP and predictive back — even when restored directly at
 * depth >= 1 or falling back across tabs with different stack depths.
 */
internal class NavigationZIndexTracker {
    private val zIndices = HashMap<String, Float>()

    fun resolve(
        initialKey: String,
        targetKey: String,
        transition: NavTransition,
        isPredictiveBack: Boolean,
    ): Float {
        val initialZIndex = zIndices.getOrPut(initialKey) { 0f }
        val targetZIndex = when {
            targetKey == initialKey -> initialZIndex
            isPredictiveBack || transition == NavTransition.POP -> initialZIndex - 1f
            transition == NavTransition.PUSH -> initialZIndex + 1f
            transition == NavTransition.TAB_SWITCH -> initialZIndex + 1f
            else -> initialZIndex
        }
        zIndices[targetKey] = targetZIndex
        return targetZIndex
    }

    fun zIndexOf(key: String): Float? = zIndices[key]

    fun pruneExcept(activeKey: String) {
        val activeZIndex = zIndices[activeKey] ?: return
        if (zIndices.size > 1) {
            zIndices.clear()
            zIndices[activeKey] = activeZIndex
        }
    }
}

internal enum class PredictiveBackPhase { DRAGGING, CANCELLING, COMMITTING }

internal enum class StandardTransitionDirection { PUSH, POP, TAB_FORWARD, TAB_BACKWARD }

@Immutable
internal data class PredictiveBackHostState<S>(
    val currentState: S,
    val incomingState: S?,
    val isPredictiveBack: Boolean,
    val predictiveBackPhase: PredictiveBackPhase?,
    val justFinishedPredictiveBack: Boolean,
)

private sealed interface HostTransition<S> {
    data class PredictiveBack<S>(
        val token: Int,
        val outgoing: S,
        val incoming: S,
        val swipeEdge: Int,
        val phase: PredictiveBackPhase,
    ) : HostTransition<S>

    data class Standard<S>(
        val token: Int,
        val outgoing: S,
        val incoming: S,
        val direction: StandardTransitionDirection,
    ) : HostTransition<S>
}

private enum class SlotRole {
    IDLE,
    PREDICTIVE_INCOMING,
    PREDICTIVE_OUTGOING,
    STANDARD_OUTGOING,
    STANDARD_INCOMING,
}

private data class RenderSlot<S>(
    val state: S,
    val role: SlotRole,
)

private const val Z_BOTTOM_SCREEN = 0f
private const val Z_TAB_INCOMING = 0.5f
private const val Z_BETWEEN_OVERLAY = 1f
private const val Z_SCRIM = 2f
private const val Z_TOP_SCREEN = 3f

/** Shared top-bar back button with consistent subtle haptic feedback. */
@Composable
internal fun BackIconButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptic = LocalHapticFeedback.current
    IconButton(
        onClick = {
            haptic.performHapticFeedback(HapticFeedbackType.SegmentTick)
            onClick()
        },
        modifier = modifier,
        shapes = IconButtonDefaults.shapes(),
    ) {
        Icon(painterResource(R.drawable.ic_arrow_back), stringResource(R.string.action_back))
    }
}

/**
 * Unified screen transition host that keeps every destination inside a stable `key(contentKey)`
 * composition slot across idle, standard MD3E push/pop/tab transitions, and two-phase native
 * Android 15/16 predictive-back gestures:
 * - **Pre-commit drag**: renders the outgoing screen as a 100% opaque floating rounded-corner card
 *   with shadow over the dimmed full-bleed incoming screen (and any [betweenLayersOverlay] such as
 *   a root bottom nav bar sits underneath the scrim and floating card).
 * - **Commit**: glides the floating card smoothly out from its exact dragged transform without jump.
 * - **Cancel**: smoothly rewinds the floating card back to full screen without losing destination state.
 * - **Non-gesture back (0 progress events)**: runs the standard MD3E pop/tab transition cleanly.
 */
@Composable
internal fun <S> PredictiveBackHost(
    targetState: S,
    contentKey: (S) -> String,
    enabled: Boolean,
    peekTarget: () -> S?,
    onCommitBack: () -> S,
    standardDirection: (from: S, to: S) -> StandardTransitionDirection,
    key: Any? = Unit,
    modifier: Modifier = Modifier,
    incomingBackdropColor: Color = MaterialTheme.colorScheme.background,
    cardBackgroundColor: Color = MaterialTheme.colorScheme.background,
    betweenLayersOverlay: (@Composable BoxScope.(PredictiveBackHostState<S>) -> Unit)? = null,
    content: @Composable (S) -> Unit,
) {
    val motionScheme = MaterialTheme.motionScheme
    val coroutineScope = rememberCoroutineScope()
    val density = LocalDensity.current.density
    val haptic = LocalHapticFeedback.current
    val view = LocalView.current
    val systemCornerPx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        view.rootWindowInsets?.getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT)?.radius
    } else {
        null
    }
    val maxCornerRadiusDp = resolvePredictiveBackCornerRadiusDp(systemCornerPx, density)
    val isDark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val maxScrimAlpha = if (isDark) PREDICTIVE_BACK_DARK_MAX_SCRIM_ALPHA else PREDICTIVE_BACK_MAX_SCRIM_ALPHA

    var displayedState by remember(key) { mutableStateOf(targetState) }
    var activeTransition by remember(key) { mutableStateOf<HostTransition<S>?>(null) }
    var transitionJob by remember(key) { mutableStateOf<Job?>(null) }
    var activeToken by remember(key) { mutableIntStateOf(0) }
    var justFinishedPredictiveBack by remember(key) { mutableStateOf(false) }

    // Predictive back animated state (reset synchronously before activating a phase so no stale frame flashes).
    var dragProgress by remember(key) { mutableFloatStateOf(0f) }
    var touchYDeltaPx by remember(key) { mutableFloatStateOf(0f) }
    var commitFraction by remember(key) { mutableFloatStateOf(0f) }
    var commitStartFrame by remember(key) { mutableStateOf<PredictiveBackFrameState?>(null) }

    // Standard non-predictive MD3E transition fractions.
    var standardSpatial by remember(key) { mutableFloatStateOf(1f) }
    var standardEnterFade by remember(key) { mutableFloatStateOf(1f) }
    var standardExitFade by remember(key) { mutableFloatStateOf(1f) }

    var containerSize by remember(key) { mutableStateOf(IntSize.Zero) }

    val currentTargetState by rememberUpdatedState(targetState)
    val currentContentKey by rememberUpdatedState(contentKey)
    val currentPeekTarget by rememberUpdatedState(peekTarget)
    val currentOnCommitBack by rememberUpdatedState(onCommitBack)
    val currentStandardDirection by rememberUpdatedState(standardDirection)
    val currentDensity by rememberUpdatedState(density)
    val currentHaptic by rememberUpdatedState(haptic)
    val currentMaxCornerRadiusDp by rememberUpdatedState(maxCornerRadiusDp)
    val currentMaxScrimAlpha by rememberUpdatedState(maxScrimAlpha)

    LaunchedEffect(key, targetState) {
        val active = activeTransition
        if (active is HostTransition.PredictiveBack &&
            active.phase == PredictiveBackPhase.COMMITTING &&
            currentContentKey(active.incoming) == currentContentKey(targetState)
        ) {
            return@LaunchedEffect
        }

        val previousState = when (active) {
            is HostTransition.Standard -> active.incoming
            is HostTransition.PredictiveBack ->
                if (active.phase == PredictiveBackPhase.COMMITTING) active.incoming else active.outgoing
            null -> displayedState
        }

        if (currentContentKey(previousState) == currentContentKey(targetState)) {
            if (active != null) {
                activeToken += 1
                transitionJob?.cancel()
                transitionJob = null
                activeTransition = null
                commitStartFrame = null
                dragProgress = 0f
                touchYDeltaPx = 0f
                commitFraction = 0f
            }
            displayedState = targetState
            return@LaunchedEffect
        }

        val token = ++activeToken
        transitionJob?.cancel()
        transitionJob = null
        justFinishedPredictiveBack = false
        commitStartFrame = null
        dragProgress = 0f
        touchYDeltaPx = 0f
        commitFraction = 0f

        val direction = currentStandardDirection(previousState, targetState)
        standardSpatial = 0f
        standardEnterFade = 0f
        standardExitFade = 0f
        activeTransition = HostTransition.Standard(
            token = token,
            outgoing = previousState,
            incoming = targetState,
            direction = direction,
        )
        transitionJob = coroutineScope.launch {
            try {
                coroutineScope {
                    launch {
                        AnimationState(0f).animateTo(
                            targetValue = 1f,
                            animationSpec = motionScheme.defaultSpatialSpec(),
                        ) { standardSpatial = value }
                        standardSpatial = 1f
                    }
                    launch {
                        AnimationState(0f).animateTo(
                            targetValue = 1f,
                            animationSpec = motionScheme.defaultEffectsSpec(),
                        ) { standardEnterFade = value }
                        standardEnterFade = 1f
                    }
                    launch {
                        AnimationState(0f).animateTo(
                            targetValue = 1f,
                            animationSpec = motionScheme.fastEffectsSpec(),
                        ) { standardExitFade = value }
                        standardExitFade = 1f
                    }
                }
            } finally {
                if (activeToken == token) {
                    displayedState = targetState
                    activeTransition = null
                    transitionJob = null
                }
            }
        }
    }

    PredictiveBackHandler(enabled = enabled) { progressFlow ->
        val peek = currentPeekTarget()
        if (peek == null) {
            // Always collect progressFlow so activity-compose's completion check never throws
            // if a gesture fires in the frame before `enabled` updates (b/375343407).
            progressFlow.collect {}
            return@PredictiveBackHandler
        }

        var myToken: Int? = null
        var receivedProgress = false
        var lastEdge = BackEventCompat.EDGE_LEFT
        var startTouchY: Float? = null
        var gestureOutgoing: S = currentTargetState

        try {
            progressFlow.collect { backEvent ->
                if (!receivedProgress) {
                    currentHaptic.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
                    val token = ++activeToken
                    myToken = token
                    transitionJob?.cancel()
                    transitionJob = null
                    justFinishedPredictiveBack = false
                    gestureOutgoing = currentTargetState
                    displayedState = gestureOutgoing
                    startTouchY = backEvent.touchY.takeIf { it.isFinite() }
                    commitStartFrame = null
                    commitFraction = 0f
                    receivedProgress = true
                }
                val token = myToken ?: return@collect
                if (token != activeToken) return@collect

                lastEdge = backEvent.swipeEdge
                dragProgress = sanitizeBackProgress(backEvent.progress)
                val originY = startTouchY
                touchYDeltaPx = if (originY != null && backEvent.touchY.isFinite()) {
                    backEvent.touchY - originY
                } else {
                    0f
                }
                activeTransition = HostTransition.PredictiveBack(
                    token = token,
                    outgoing = gestureOutgoing,
                    incoming = peek,
                    swipeEdge = lastEdge,
                    phase = PredictiveBackPhase.DRAGGING,
                )
            }
        } catch (cancelled: CancellationException) {
            val token = myToken
            if (token != null && token == activeToken && receivedProgress) {
                val startProgress = dragProgress
                val startDeltaY = touchYDeltaPx
                activeTransition = HostTransition.PredictiveBack(
                    token = token,
                    outgoing = gestureOutgoing,
                    incoming = peek,
                    swipeEdge = lastEdge,
                    phase = PredictiveBackPhase.CANCELLING,
                )
                transitionJob?.cancel()
                transitionJob = coroutineScope.launch {
                    try {
                        if (startProgress > 0f) {
                            AnimationState(1f).animateTo(
                                targetValue = 0f,
                                animationSpec = tween(
                                    durationMillis = predictiveBackCancelDurationMillis(startProgress),
                                    easing = PredictiveBackSettleEasing,
                                ),
                            ) {
                                dragProgress = startProgress * value
                                touchYDeltaPx = startDeltaY * value
                            }
                        }
                    } finally {
                        if (activeToken == token) {
                            displayedState = gestureOutgoing
                            activeTransition = null
                            commitStartFrame = null
                            dragProgress = 0f
                            touchYDeltaPx = 0f
                            commitFraction = 0f
                            justFinishedPredictiveBack = true
                            transitionJob = null
                        }
                    }
                }
            }
            throw cancelled
        }

        if (!receivedProgress) {
            // Non-gesture back (3-button nav / hardware back): let LaunchedEffect run the
            // regular non-predictive MD3E POP / TAB_SWITCH motion spec.
            currentHaptic.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
            activeToken += 1
            transitionJob?.cancel()
            transitionJob = null
            activeTransition = null
            commitStartFrame = null
            dragProgress = 0f
            touchYDeltaPx = 0f
            commitFraction = 0f
            justFinishedPredictiveBack = false
            currentOnCommitBack()
            return@PredictiveBackHandler
        }

        val token = myToken ?: return@PredictiveBackHandler
        if (token != activeToken) return@PredictiveBackHandler

        val startProgress = dragProgress
        val startFrame = computePredictiveBackDragFrame(
            rawProgress = startProgress,
            swipeEdge = lastEdge,
            widthPx = containerSize.width.toFloat(),
            heightPx = containerSize.height.toFloat(),
            density = currentDensity,
            maxCornerRadiusDp = currentMaxCornerRadiusDp,
            touchYDeltaPx = touchYDeltaPx,
            maxScrimAlpha = currentMaxScrimAlpha,
        )
        val committed = currentOnCommitBack()
        commitStartFrame = startFrame
        commitFraction = 0f
        activeTransition = HostTransition.PredictiveBack(
            token = token,
            outgoing = gestureOutgoing,
            incoming = committed,
            swipeEdge = lastEdge,
            phase = PredictiveBackPhase.COMMITTING,
        )
        transitionJob?.cancel()
        transitionJob = coroutineScope.launch {
            try {
                AnimationState(0f).animateTo(
                    targetValue = 1f,
                    animationSpec = tween(
                        durationMillis = predictiveBackCommitDurationMillis(startProgress),
                        easing = LinearEasing,
                    ),
                ) {
                    commitFraction = value
                }
                commitFraction = 1f
            } finally {
                if (activeToken == token) {
                    displayedState = committed
                    activeTransition = null
                    commitStartFrame = null
                    dragProgress = 0f
                    touchYDeltaPx = 0f
                    commitFraction = 0f
                    justFinishedPredictiveBack = true
                    transitionJob = null
                }
            }
        }
    }

    val currentTransition = activeTransition
    val predictiveTransition = currentTransition as? HostTransition.PredictiveBack
    val predictiveFrame: PredictiveBackFrameState? = predictiveTransition?.let { pb ->
        val widthPx = containerSize.width.toFloat()
        val heightPx = containerSize.height.toFloat()
        if (pb.phase == PredictiveBackPhase.COMMITTING) {
            val start = commitStartFrame ?: computePredictiveBackDragFrame(
                rawProgress = dragProgress,
                swipeEdge = pb.swipeEdge,
                widthPx = widthPx,
                heightPx = heightPx,
                density = density,
                maxCornerRadiusDp = maxCornerRadiusDp,
                touchYDeltaPx = touchYDeltaPx,
                maxScrimAlpha = maxScrimAlpha,
            )
            computePredictiveBackCommitFrame(
                startFrame = start,
                commitFraction = commitFraction,
                swipeEdge = pb.swipeEdge,
                widthPx = widthPx,
                density = density,
                maxCornerRadiusDp = maxCornerRadiusDp,
            )
        } else {
            computePredictiveBackDragFrame(
                rawProgress = dragProgress,
                swipeEdge = pb.swipeEdge,
                widthPx = widthPx,
                heightPx = heightPx,
                density = density,
                maxCornerRadiusDp = maxCornerRadiusDp,
                touchYDeltaPx = touchYDeltaPx,
                maxScrimAlpha = maxScrimAlpha,
            )
        }
    }

    val slots: List<RenderSlot<S>> = when (currentTransition) {
        null -> listOf(RenderSlot(displayedState, SlotRole.IDLE))
        is HostTransition.PredictiveBack -> {
            if (contentKey(currentTransition.outgoing) == contentKey(currentTransition.incoming)) {
                listOf(RenderSlot(currentTransition.incoming, SlotRole.IDLE))
            } else {
                listOf(
                    RenderSlot(currentTransition.incoming, SlotRole.PREDICTIVE_INCOMING),
                    RenderSlot(currentTransition.outgoing, SlotRole.PREDICTIVE_OUTGOING),
                )
            }
        }
        is HostTransition.Standard -> {
            if (contentKey(currentTransition.outgoing) == contentKey(currentTransition.incoming)) {
                listOf(RenderSlot(currentTransition.incoming, SlotRole.IDLE))
            } else {
                listOf(
                    RenderSlot(currentTransition.outgoing, SlotRole.STANDARD_OUTGOING),
                    RenderSlot(currentTransition.incoming, SlotRole.STANDARD_INCOMING),
                )
            }
        }
    }

    val hostState = PredictiveBackHostState(
        currentState = when (currentTransition) {
            is HostTransition.Standard -> currentTransition.incoming
            is HostTransition.PredictiveBack -> currentTransition.outgoing
            null -> displayedState
        },
        incomingState = predictiveTransition?.incoming,
        isPredictiveBack = predictiveTransition != null,
        predictiveBackPhase = predictiveTransition?.phase,
        justFinishedPredictiveBack = justFinishedPredictiveBack,
    )

    Box(
        modifier = modifier
            .fillMaxSize()
            .then(
                if (predictiveTransition != null) {
                    Modifier.background(incomingBackdropColor)
                } else {
                    Modifier
                },
            )
            .onSizeChanged { containerSize = it },
    ) {
        slots.forEach { slot ->
            val slotKey = contentKey(slot.state)
            key(slotKey) {
                val layerZIndex = when (slot.role) {
                    SlotRole.IDLE, SlotRole.PREDICTIVE_INCOMING -> Z_BOTTOM_SCREEN
                    SlotRole.PREDICTIVE_OUTGOING -> Z_TOP_SCREEN
                    SlotRole.STANDARD_OUTGOING -> when ((currentTransition as? HostTransition.Standard)?.direction) {
                        StandardTransitionDirection.POP -> Z_TOP_SCREEN
                        else -> Z_BOTTOM_SCREEN
                    }
                    SlotRole.STANDARD_INCOMING -> when ((currentTransition as? HostTransition.Standard)?.direction) {
                        StandardTransitionDirection.PUSH -> Z_TOP_SCREEN
                        StandardTransitionDirection.POP -> Z_BOTTOM_SCREEN
                        StandardTransitionDirection.TAB_FORWARD,
                        StandardTransitionDirection.TAB_BACKWARD,
                        null,
                        -> Z_TAB_INCOMING
                    }
                }
                val isPredictiveOutgoing = slot.role == SlotRole.PREDICTIVE_OUTGOING
                val isPredictiveIncoming = slot.role == SlotRole.PREDICTIVE_INCOMING

                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .zIndex(layerZIndex)
                        .graphicsLayer {
                            when (slot.role) {
                                SlotRole.IDLE -> Unit
                                SlotRole.PREDICTIVE_INCOMING -> {
                                    val transform = predictiveFrame?.incoming
                                    if (transform != null) {
                                        scaleX = transform.scale
                                        scaleY = transform.scale
                                        translationX = transform.translationX
                                        translationY = transform.translationY
                                        alpha = transform.alpha
                                    }
                                }
                                SlotRole.PREDICTIVE_OUTGOING -> {
                                    val transform = predictiveFrame?.outgoing
                                    if (transform != null) {
                                        scaleX = transform.scale
                                        scaleY = transform.scale
                                        translationX = transform.translationX
                                        translationY = transform.translationY
                                        alpha = transform.alpha
                                        transformOrigin = TransformOrigin.Center
                                        if (transform.cornerRadiusPx > 0.5f || transform.shadowElevationPx > 0.5f) {
                                            shape = RoundedCornerShape(transform.cornerRadiusPx)
                                            clip = transform.cornerRadiusPx > 0.5f
                                            shadowElevation = transform.shadowElevationPx
                                            ambientShadowColor = Color.Black.copy(alpha = 0.25f)
                                            spotShadowColor = Color.Black.copy(alpha = 0.25f)
                                        }
                                    }
                                }
                                SlotRole.STANDARD_OUTGOING -> {
                                    val dir = (currentTransition as? HostTransition.Standard)?.direction
                                    val w = size.width
                                    val sp = standardSpatial
                                    val ef = standardExitFade.coerceIn(0f, 1f)
                                    when (dir) {
                                        StandardTransitionDirection.PUSH -> {
                                            translationX = lerp(0f, -w * 0.08f, sp)
                                            val sc = lerp(1f, 0.96f, sp.coerceAtLeast(0f)).coerceIn(0.90f, 1.02f)
                                            scaleX = sc
                                            scaleY = sc
                                            alpha = 1f - ef
                                        }
                                        StandardTransitionDirection.POP -> {
                                            translationX = lerp(0f, w * 0.25f, sp)
                                            alpha = 1f - ef
                                        }
                                        StandardTransitionDirection.TAB_FORWARD -> {
                                            translationX = lerp(0f, -w * 0.08f, sp)
                                            alpha = 1f - ef
                                        }
                                        StandardTransitionDirection.TAB_BACKWARD -> {
                                            translationX = lerp(0f, w * 0.08f, sp)
                                            alpha = 1f - ef
                                        }
                                        null -> Unit
                                    }
                                }
                                SlotRole.STANDARD_INCOMING -> {
                                    val dir = (currentTransition as? HostTransition.Standard)?.direction
                                    val w = size.width
                                    val sp = standardSpatial
                                    val nf = standardEnterFade.coerceIn(0f, 1f)
                                    when (dir) {
                                        StandardTransitionDirection.PUSH -> {
                                            translationX = lerp(w * 0.22f, 0f, sp)
                                            alpha = nf
                                        }
                                        StandardTransitionDirection.POP -> {
                                            translationX = lerp(-w * 0.08f, 0f, sp)
                                            val sc = lerp(0.96f, 1f, sp.coerceAtLeast(0f)).coerceIn(0.90f, 1.02f)
                                            scaleX = sc
                                            scaleY = sc
                                            alpha = nf
                                        }
                                        StandardTransitionDirection.TAB_FORWARD -> {
                                            translationX = lerp(w * 0.08f, 0f, sp)
                                            alpha = nf
                                        }
                                        StandardTransitionDirection.TAB_BACKWARD -> {
                                            translationX = lerp(-w * 0.08f, 0f, sp)
                                            alpha = nf
                                        }
                                        null -> Unit
                                    }
                                }
                            }
                        }
                        .then(
                            when {
                                isPredictiveOutgoing -> Modifier
                                    .testTag("predictive-back-outgoing")
                                    .background(cardBackgroundColor)
                                isPredictiveIncoming -> Modifier.testTag("predictive-back-incoming")
                                else -> Modifier
                            },
                        ),
                ) {
                    content(slot.state)
                }
            }
        }

        if (betweenLayersOverlay != null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .zIndex(Z_BETWEEN_OVERLAY)
                    .graphicsLayer {
                        val incomingTx = predictiveFrame?.incoming?.translationX ?: 0f
                        translationX = incomingTx
                    },
            ) {
                betweenLayersOverlay(hostState)
            }
        }

        if (predictiveTransition != null && predictiveFrame != null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .zIndex(Z_SCRIM)
                    .testTag("predictive-back-scrim")
                    .background(Color.Black.copy(alpha = predictiveFrame.scrimAlpha))
                    .then(
                        if (predictiveTransition.phase != PredictiveBackPhase.COMMITTING) {
                            Modifier.pointerInput(Unit) {
                                // Block stray taps on the dimmed underlying screen during drag/cancel.
                            }
                        } else {
                            Modifier
                        },
                    ),
            )
        }
    }
}
