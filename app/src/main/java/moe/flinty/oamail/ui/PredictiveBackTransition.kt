package moe.flinty.oamail.ui

import androidx.activity.BackEventCompat
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.SeekableTransitionState
import androidx.compose.animation.core.TargetBasedAnimation
import androidx.compose.animation.core.Transition
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.rememberTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.unit.IntOffset
import kotlin.coroutines.coroutineContext
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Shared duration for all seekable predictive-back child animations so fraction tracking stays 1:1. */
internal const val PREDICTIVE_BACK_DURATION_MILLIS: Int = 300

/**
 * Slow-starting fade curve for the exiting screen during predictive back: keeps the top surface
 * clearly legible while dragging across the typical 0..0.5 progress range, then smoothly reaches
 * full transparency by fraction 1.0 upon commit.
 */
internal val PredictiveBackExitFadeEasing: Easing = CubicBezierEasing(0.55f, 0f, 0.9f, 0.4f)

/** Decelerate curve used when finishing a committed or cancelled predictive-back gesture. */
internal val PredictiveBackSettleEasing: Easing = LinearOutSlowInEasing

/** Horizontal sign of the exiting screen's slide direction (+1 = right for left-edge swipe, -1 = left for right-edge swipe). */
internal fun predictiveBackExitDirection(swipeEdge: Int): Int =
    if (swipeEdge == BackEventCompat.EDGE_RIGHT) -1 else 1

/** Pivot slightly opposite the swiped edge so the pulled edge peels away cleanly while scaling down. */
internal fun predictiveBackTransformOrigin(swipeEdge: Int): TransformOrigin =
    if (swipeEdge == BackEventCompat.EDGE_RIGHT) {
        TransformOrigin(0.25f, 0.5f)
    } else {
        TransformOrigin(0.75f, 0.5f)
    }

internal fun sanitizeBackProgress(progress: Float): Float =
    if (progress.isFinite()) progress.coerceIn(0f, 1f) else 0f

internal fun predictiveBackCommitDurationMillis(currentFraction: Float): Int {
    val remaining = 1f - sanitizeBackProgress(currentFraction)
    return (260f * remaining).roundToInt().coerceIn(100, 260)
}

internal fun predictiveBackCancelDurationMillis(currentFraction: Float): Int {
    val progress = sanitizeBackProgress(currentFraction)
    return (220f * progress).roundToInt().coerceIn(80, 220)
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

/** Seekable edge-aware predictive-back motion spec with no spring overshoot during finger drag. */
internal fun predictiveBackContentTransform(
    swipeEdge: Int,
    targetContentZIndex: Float,
): ContentTransform {
    val exitDirection = predictiveBackExitDirection(swipeEdge)
    val offsetSpec = tween<IntOffset>(
        durationMillis = PREDICTIVE_BACK_DURATION_MILLIS,
        easing = LinearEasing,
    )
    val scaleSpec = tween<Float>(
        durationMillis = PREDICTIVE_BACK_DURATION_MILLIS,
        easing = LinearEasing,
    )
    val enterFadeSpec = tween<Float>(
        durationMillis = PREDICTIVE_BACK_DURATION_MILLIS,
        easing = LinearEasing,
    )
    val exitFadeSpec = tween<Float>(
        durationMillis = PREDICTIVE_BACK_DURATION_MILLIS,
        easing = PredictiveBackExitFadeEasing,
    )
    val enter = slideInHorizontally(animationSpec = offsetSpec) { width ->
        (-width * 0.08f * exitDirection).roundToInt()
    } + scaleIn(
        animationSpec = scaleSpec,
        initialScale = 0.95f,
    ) + fadeIn(
        animationSpec = enterFadeSpec,
        initialAlpha = 0.72f,
    )
    val exit = slideOutHorizontally(animationSpec = offsetSpec) { width ->
        (width * 0.22f * exitDirection).roundToInt()
    } + scaleOut(
        animationSpec = scaleSpec,
        targetScale = 0.90f,
        transformOrigin = predictiveBackTransformOrigin(swipeEdge),
    ) + fadeOut(
        animationSpec = exitFadeSpec,
        targetAlpha = 0f,
    )
    return enter.togetherWith(exit).apply {
        this.targetContentZIndex = targetContentZIndex
    }
}

/** Seekable bottom-bar enter matching [PREDICTIVE_BACK_DURATION_MILLIS] for 1:1 gesture tracking. */
internal fun predictiveBackBottomBarEnter(): EnterTransition {
    val offsetSpec = tween<IntOffset>(
        durationMillis = PREDICTIVE_BACK_DURATION_MILLIS,
        easing = LinearEasing,
    )
    val fadeSpec = tween<Float>(
        durationMillis = PREDICTIVE_BACK_DURATION_MILLIS,
        easing = LinearEasing,
    )
    return slideInVertically(animationSpec = offsetSpec) { it } +
        fadeIn(animationSpec = fadeSpec)
}

/** Seekable bottom-bar exit matching [PREDICTIVE_BACK_DURATION_MILLIS] for 1:1 gesture tracking. */
internal fun predictiveBackBottomBarExit(): ExitTransition {
    val offsetSpec = tween<IntOffset>(
        durationMillis = PREDICTIVE_BACK_DURATION_MILLIS,
        easing = LinearEasing,
    )
    val fadeSpec = tween<Float>(
        durationMillis = PREDICTIVE_BACK_DURATION_MILLIS,
        easing = LinearEasing,
    )
    return slideOutVertically(animationSpec = offsetSpec) { it } +
        fadeOut(animationSpec = fadeSpec)
}

@Immutable
private data class PredictiveBackGestureState<S>(
    val target: S,
    val swipeEdge: Int,
    val committing: Boolean = false,
)

@Stable
internal class PredictiveBackTransitionController<S>(
    val transition: Transition<S>,
    private val isPredictiveBackProvider: () -> Boolean,
    private val swipeEdgeProvider: () -> Int,
) {
    val isPredictiveBack: Boolean get() = isPredictiveBackProvider()
    val swipeEdge: Int get() = swipeEdgeProvider()
}

/**
 * Coordinates a [SeekableTransitionState] with [PredictiveBackHandler]:
 * - Seeks smoothly along `progressFlow` during an edge swipe.
 * - On commit, invokes [onCommitBack] and animates from the seeked fraction to 1f without snapping.
 * - On non-gesture back (0 progress emissions), invokes [onCommitBack] and runs the normal
 *   non-predictive transition.
 * - On gesture cancel, smoothly rewinds from the seeked fraction back to 0f on a composition-bound
 *   scope and snaps cleanly back to [targetState] so neither screen's state is lost.
 */
@Composable
internal fun <S> rememberPredictiveBackTransition(
    targetState: S,
    enabled: Boolean,
    peekTarget: () -> S?,
    onCommitBack: () -> S,
    label: String,
    key: Any? = Unit,
): PredictiveBackTransitionController<S> {
    val transitionState = remember(key) { SeekableTransitionState(targetState) }
    val transition = rememberTransition(transitionState, label = label)
    val coroutineScope = rememberCoroutineScope()

    var gestureState by remember(key) { mutableStateOf<PredictiveBackGestureState<S>?>(null) }
    var settleJob by remember(key) { mutableStateOf<Job?>(null) }
    var gestureToken by remember(key) { mutableIntStateOf(0) }

    val currentTargetState by rememberUpdatedState(targetState)
    val currentPeekTarget by rememberUpdatedState(peekTarget)
    val currentOnCommitBack by rememberUpdatedState(onCommitBack)

    LaunchedEffect(key, targetState) {
        val active = gestureState
        if (active != null && active.committing && active.target == targetState) {
            return@LaunchedEffect
        }
        if (active != null) {
            gestureToken += 1
            settleJob?.cancel()
            settleJob = null
            gestureState = null
        }
        if (transitionState.currentState != targetState || transitionState.targetState != targetState) {
            transitionState.animateTo(targetState)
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

        try {
            progressFlow.collect { backEvent ->
                if (!receivedProgress) {
                    val token = ++gestureToken
                    myToken = token
                    settleJob?.cancel()
                    settleJob = null
                    receivedProgress = true
                }
                if (myToken != gestureToken) return@collect
                lastEdge = backEvent.swipeEdge
                gestureState = PredictiveBackGestureState(
                    target = peek,
                    swipeEdge = backEvent.swipeEdge,
                    committing = false,
                )
                transitionState.seekTo(
                    fraction = sanitizeBackProgress(backEvent.progress),
                    targetState = peek,
                )
            }
        } catch (cancelled: CancellationException) {
            val token = myToken
            if (token != null && token == gestureToken && receivedProgress) {
                val restored = currentTargetState
                settleJob?.cancel()
                settleJob = coroutineScope.launch {
                    try {
                        transitionState.animateCancelTo(
                            restoredState = restored,
                            peekedTarget = peek,
                        )
                    } finally {
                        if (gestureToken == token) {
                            gestureState = null
                            settleJob = null
                        }
                    }
                }
            }
            throw cancelled
        }

        if (!receivedProgress) {
            // Non-gesture back (3-button nav / hardware back): let LaunchedEffect run the
            // regular non-predictive POP / TAB_SWITCH motion spec.
            gestureToken += 1
            settleJob?.cancel()
            settleJob = null
            gestureState = null
            currentOnCommitBack()
            return@PredictiveBackHandler
        }

        val token = myToken ?: return@PredictiveBackHandler
        if (token != gestureToken) return@PredictiveBackHandler

        val committed = currentOnCommitBack()
        gestureState = PredictiveBackGestureState(
            target = committed,
            swipeEdge = lastEdge,
            committing = true,
        )
        settleJob?.cancel()
        settleJob = coroutineScope.launch {
            try {
                val commitSpec = if (
                    transitionState.targetState == committed &&
                    transitionState.currentState != committed
                ) {
                    tween<Float>(
                        durationMillis = predictiveBackCommitDurationMillis(transitionState.fraction),
                        easing = PredictiveBackSettleEasing,
                    )
                } else {
                    null
                }
                transitionState.animateTo(
                    targetState = committed,
                    animationSpec = commitSpec,
                )
            } finally {
                if (gestureToken == token) {
                    gestureState = null
                    settleJob = null
                }
            }
        }
    }

    return remember(transition) {
        PredictiveBackTransitionController(
            transition = transition,
            isPredictiveBackProvider = { gestureState != null },
            swipeEdgeProvider = { gestureState?.swipeEdge ?: BackEventCompat.EDGE_LEFT },
        )
    }
}

/**
 * Smoothly rewinds a seeked predictive-back transition from its current [fraction] back to `0f`
 * along the exact reverse path before calling [SeekableTransitionState.snapTo], avoiding z-index
 * flips or mismatched forward transition specs on cancel.
 */
private suspend fun <S> SeekableTransitionState<S>.animateCancelTo(
    restoredState: S,
    peekedTarget: S,
) {
    val startFraction = sanitizeBackProgress(fraction)
    if (startFraction > 0f && targetState == peekedTarget && currentState == restoredState) {
        val durationScale = coroutineContext[MotionDurationScale]?.scaleFactor ?: 1f
        if (durationScale > 0f) {
            val anim = TargetBasedAnimation(
                animationSpec = tween(
                    durationMillis = predictiveBackCancelDurationMillis(startFraction),
                    easing = PredictiveBackSettleEasing,
                ),
                typeConverter = Float.VectorConverter,
                initialValue = startFraction,
                targetValue = 0f,
            )
            val startTimeNanos = withFrameNanos { it }
            var playTimeNanos = 0L
            while (!anim.isFinishedFromNanos(playTimeNanos)) {
                val frameTimeNanos = withFrameNanos { it }
                val elapsedNanos = (frameTimeNanos - startTimeNanos).coerceAtLeast(0L)
                playTimeNanos = (elapsedNanos / durationScale.toDouble()).roundToLong()
                val nextFraction = sanitizeBackProgress(anim.getValueFromNanos(playTimeNanos))
                if (targetState != peekedTarget || currentState != restoredState) return
                seekTo(fraction = nextFraction, targetState = peekedTarget)
            }
        }
    }
    snapTo(restoredState)
}
