package moe.flinty.oamail.ui.mail

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.absolutePadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.positionChangeIgnoreConsumed
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import moe.flinty.oamail.R

/** Fraction of the row width a rightward drag must cross before a slow release commits. */
const val MARK_READ_THRESHOLD: Float = 0.35f

/** Minimum fraction of row width required for a high-velocity rightward flick to commit. */
internal const val SWIPE_FLING_MIN_FRACTION: Float = 0.22f

/** Minimum rightward release velocity (in dp/s) that qualifies as an intentional commit flick. */
internal val SWIPE_FLING_COMMIT_VELOCITY: Dp = 900.dp

/** Visible gap between the revealed action pill and the leading edge of the sliding mail card. */
internal val SWIPE_PILL_GAP: Dp = 8.dp

/** Horizontal drag distance over which segmented inner card corners smoothly round during swipe. */
private val SWIPE_CORNER_MORPH_DISTANCE: Dp = 28.dp

/** Pill diameter range over which the centered action icon fades and blooms into view. */
private val SWIPE_ICON_REVEAL_START: Dp = 20.dp
private val SWIPE_ICON_REVEAL_END: Dp = 44.dp

/** Target read-state action presented behind a rightward-swiping mail row. */
enum class SwipeReadAction {
    MARK_READ,
    MARK_UNREAD,
}

/** Axis arbitration outcome before locking a pointer sequence to horizontal swipe vs vertical scroll. */
internal enum class HorizontalDragResolution {
    PENDING,
    CAPTURE_RIGHT,
    CAPTURE_LEFT,
    YIELD_VERTICAL,
}

/**
 * Decides whether cumulative pointer displacement since pointer-down should capture a horizontal
 * swipe, yield to a vertical scrolling parent, or keep accumulating.
 *
 * Up to a 45-degree diagonal cone (`|dx| >= |dy|`) resolves to horizontal once `|dx| >= touchSlop`,
 * preventing slightly arched thumb swipes inside a `LazyColumn` from being stolen by vertical scroll.
 */
internal fun resolveSwipeDragAxis(
    totalDx: Float,
    totalDy: Float,
    touchSlop: Float,
): HorizontalDragResolution {
    val slop = touchSlop.coerceAtLeast(1f)
    val absDx = abs(totalDx)
    val absDy = abs(totalDy)
    return when {
        absDx >= slop && absDx >= absDy -> {
            if (totalDx >= 0f) HorizontalDragResolution.CAPTURE_RIGHT else HorizontalDragResolution.CAPTURE_LEFT
        }
        absDy >= slop && absDy > absDx -> HorizontalDragResolution.YIELD_VERTICAL
        else -> HorizontalDragResolution.PENDING
    }
}

/**
 * Pure commit predicate evaluated on normal pointer release (never on gesture cancellation):
 * commits either when dragged past [MARK_READ_THRESHOLD], or on a crisp rightward flick past
 * [SWIPE_FLING_MIN_FRACTION] at >= [flingCommitVelocityPxPerSec].
 */
internal fun shouldCommitSwipe(
    offsetPx: Float,
    rowWidthPx: Float,
    velocityXPxPerSec: Float,
    flingCommitVelocityPxPerSec: Float,
): Boolean {
    if (rowWidthPx <= 0f || offsetPx <= 0f) return false
    if (offsetPx >= rowWidthPx * MARK_READ_THRESHOLD) return true
    return velocityXPxPerSec >= flingCommitVelocityPxPerSec &&
        offsetPx >= rowWidthPx * SWIPE_FLING_MIN_FRACTION
}

/** Computed pixel geometry for the Gmail-style MD3E pill action reveal during a rightward swipe. */
internal data class SwipePillMetrics(
    val widthPx: Float,
    val heightPx: Float,
    val iconAlpha: Float,
    val morphProgress: Float,
)

/**
 * Pure geometry calculation for the revealed pill behind a sliding mail card:
 * - Preserves a clear [gapPx] between the pill's trailing edge and the card's leading edge.
 * - Starts as an expanding circle (width == height) until reaching full row height, then elongates
 *   into a full-height stadium pill clamped inside the card's horizontal insets.
 */
internal fun computeSwipePillMetrics(
    offsetPx: Float,
    rowWidthPx: Float,
    rowHeightPx: Float,
    horizontalInsetPx: Float,
    gapPx: Float,
    morphDistancePx: Float,
    iconRevealStartPx: Float,
    iconRevealEndPx: Float,
): SwipePillMetrics {
    if (offsetPx <= 0f || rowWidthPx <= 0f || rowHeightPx <= 0f) {
        return SwipePillMetrics(widthPx = 0f, heightPx = 0f, iconAlpha = 0f, morphProgress = 0f)
    }
    val maxPillWidth = (rowWidthPx - 2f * horizontalInsetPx).coerceAtLeast(0f)
    val widthPx = (offsetPx - gapPx).coerceIn(0f, maxPillWidth)
    val heightPx = widthPx.coerceAtMost(rowHeightPx)
    val iconAlpha = if (iconRevealEndPx <= iconRevealStartPx) {
        if (widthPx > 0f) 1f else 0f
    } else {
        ((widthPx - iconRevealStartPx) / (iconRevealEndPx - iconRevealStartPx)).coerceIn(0f, 1f)
    }
    val morphProgress = if (morphDistancePx <= 0f) 1f else (offsetPx / morphDistancePx).coerceIn(0f, 1f)
    return SwipePillMetrics(
        widthPx = widthPx,
        heightPx = heightPx,
        iconAlpha = iconAlpha,
        morphProgress = morphProgress,
    )
}

/**
 * Physical-rightward swipe that commits a read-state toggle on normal release past
 * [MARK_READ_THRESHOLD] (or a brisk rightward flick past [SWIPE_FLING_MIN_FRACTION]).
 *
 * - Short drags, cancelled pointer sequences and leftward drags spring back without committing.
 * - Vertical scrolling wins whenever vertical travel dominates before horizontal slop; mildly
 *   diagonal rightward thumb arcs (`|dx| >= |dy|`) capture cleanly inside `LazyColumn`.
 * - Once horizontal slop is crossed the sequence is consumed, so the same gesture cannot also
 *   trigger the row's click (open).
 * - When [canMark] is `false` (e.g. search results), horizontal drag interception is bypassed so
 *   pointer events flow untouched.
 * - Behind the sliding card, renders an MD3E capsule pill aligned to [horizontalInset] with a
 *   clear [SWIPE_PILL_GAP] before the card edge, expressive `MotionScheme` springs/effects, and
 *   haptic threshold tick.
 */
@Composable
fun MarkReadSwipeBox(
    canMark: Boolean,
    onMarkRead: () -> Unit,
    modifier: Modifier = Modifier,
    horizontalInset: Dp = 0.dp,
    action: SwipeReadAction = SwipeReadAction.MARK_READ,
    content: @Composable (rowModifier: Modifier, swipeMorphProgress: Float) -> Unit,
) {
    var offset by remember { mutableFloatStateOf(0f) }
    var rowSize by remember { mutableStateOf(IntSize.Zero) }
    var committedDuringSwipe by remember { mutableStateOf(false) }
    var latchedAction by remember { mutableStateOf(action) }
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val motionScheme = MaterialTheme.motionScheme
    val flingCommitVelocityPx = with(density) { SWIPE_FLING_COMMIT_VELOCITY.toPx() }
    val currentCanMark by rememberUpdatedState(canMark)
    val currentOnMarkRead by rememberUpdatedState(onMarkRead)
    val currentAction by rememberUpdatedState(action)
    val currentMotionScheme by rememberUpdatedState(motionScheme)
    val currentFlingVelocityPx by rememberUpdatedState(flingCommitVelocityPx)
    var settle by remember { mutableStateOf<Job?>(null) }

    fun launchSettle(releaseVelocityX: Float) {
        val from = offset
        settle?.cancel()
        if (from <= 0f) {
            offset = 0f
            committedDuringSwipe = false
            return
        }
        settle = scope.launch {
            try {
                val animatable = Animatable(from).apply {
                    updateBounds(lowerBound = 0f)
                }
                animatable.animateTo(
                    targetValue = 0f,
                    initialVelocity = releaseVelocityX.coerceAtMost(0f),
                    animationSpec = currentMotionScheme.defaultSpatialSpec(),
                ) {
                    offset = value.coerceAtLeast(0f)
                }
                offset = 0f
            } finally {
                if (offset <= 0.5f) {
                    offset = 0f
                    committedDuringSwipe = false
                }
            }
        }
    }

    // Keep the revealed action icon/tint stable while the card springs back after committing.
    LaunchedEffect(action, offset, committedDuringSwipe) {
        if (offset <= 0.5f && !committedDuringSwipe) {
            latchedAction = action
        }
    }

    LaunchedEffect(canMark) {
        if (!canMark && offset > 0f) {
            launchSettle(releaseVelocityX = 0f)
        }
    }

    val metrics = remember(offset, rowSize, horizontalInset, density) {
        with(density) {
            computeSwipePillMetrics(
                offsetPx = offset,
                rowWidthPx = rowSize.width.toFloat(),
                rowHeightPx = rowSize.height.toFloat(),
                horizontalInsetPx = horizontalInset.toPx(),
                gapPx = SWIPE_PILL_GAP.toPx(),
                morphDistancePx = SWIPE_CORNER_MORPH_DISTANCE.toPx(),
                iconRevealStartPx = SWIPE_ICON_REVEAL_START.toPx(),
                iconRevealEndPx = SWIPE_ICON_REVEAL_END.toPx(),
            )
        }
    }

    val thresholdReached = committedDuringSwipe ||
        (rowSize.width > 0 && offset >= rowSize.width * MARK_READ_THRESHOLD)

    val colorScheme = MaterialTheme.colorScheme
    val restingPillColor: Color
    val activePillColor: Color
    val restingIconTint: Color
    val activeIconTint: Color
    val pillIconRes: Int
    when (latchedAction) {
        SwipeReadAction.MARK_READ -> {
            restingPillColor = colorScheme.primaryContainer
            activePillColor = colorScheme.primary
            restingIconTint = colorScheme.onPrimaryContainer
            activeIconTint = colorScheme.onPrimary
            pillIconRes = R.drawable.ic_done
        }
        SwipeReadAction.MARK_UNREAD -> {
            restingPillColor = colorScheme.tertiaryContainer
            activePillColor = colorScheme.tertiary
            restingIconTint = colorScheme.onTertiaryContainer
            activeIconTint = colorScheme.onTertiary
            pillIconRes = R.drawable.ic_mark_email_unread
        }
    }

    val pillColor by animateColorAsState(
        targetValue = if (thresholdReached) activePillColor else restingPillColor,
        animationSpec = motionScheme.fastEffectsSpec(),
        label = "swipe-pill-color",
    )
    val iconTint by animateColorAsState(
        targetValue = if (thresholdReached) activeIconTint else restingIconTint,
        animationSpec = motionScheme.fastEffectsSpec(),
        label = "swipe-pill-icon-tint",
    )
    val thresholdIconScale by animateFloatAsState(
        targetValue = if (thresholdReached) 1.18f else 1.0f,
        animationSpec = motionScheme.fastSpatialSpec(),
        label = "swipe-pill-icon-scale",
    )

    val swipeGestureModifier = if (canMark) {
        Modifier.pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                val caughtMidSettle = offset > 0f
                if (caughtMidSettle) {
                    settle?.cancel()
                } else {
                    latchedAction = currentAction
                }
                val velocityTracker = VelocityTracker().apply {
                    addPointerInputChange(down)
                }
                var crossedThreshold = rowSize.width > 0 && offset >= rowSize.width * MARK_READ_THRESHOLD
                val drag = awaitDirectionalHorizontalSlop(
                    pointerId = down.id,
                    onPointerMove = { move -> velocityTracker.addPointerInputChange(move) },
                    onSlopReached = { change, overSlop, resolution ->
                        change.consume()
                        settle?.cancel()
                        committedDuringSwipe = false
                        if (currentCanMark && resolution == HorizontalDragResolution.CAPTURE_RIGHT) {
                            val next = (offset + overSlop).coerceIn(0f, rowSize.width.toFloat())
                            offset = next
                            val thresholdPx = rowSize.width * MARK_READ_THRESHOLD
                            if (rowSize.width > 0 && next >= thresholdPx && !crossedThreshold) {
                                crossedThreshold = true
                                haptic.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
                            }
                        }
                    },
                )
                if (drag == null) {
                    if (offset > 0f) {
                        launchSettle(releaseVelocityX = 0f)
                    }
                    return@awaitEachGesture
                }
                val released = horizontalDrag(drag.id) { change ->
                    velocityTracker.addPointerInputChange(change)
                    val dx = change.positionChange().x
                    change.consume()
                    if (currentCanMark) {
                        val next = (offset + dx).coerceIn(0f, rowSize.width.toFloat())
                        offset = next
                        val thresholdPx = rowSize.width * MARK_READ_THRESHOLD
                        val nowCrossed = rowSize.width > 0 && next >= thresholdPx
                        if (nowCrossed && !crossedThreshold) {
                            haptic.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
                        }
                        crossedThreshold = nowCrossed
                    }
                }
                val rawVelocityX = if (released) velocityTracker.calculateVelocity().x else 0f
                val releaseVelocityX = if (rawVelocityX.isFinite()) rawVelocityX else 0f
                val commit = released && currentCanMark && shouldCommitSwipe(
                    offsetPx = offset,
                    rowWidthPx = rowSize.width.toFloat(),
                    velocityXPxPerSec = releaseVelocityX,
                    flingCommitVelocityPxPerSec = currentFlingVelocityPx,
                )
                if (commit) {
                    committedDuringSwipe = true
                    if (!crossedThreshold) {
                        haptic.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
                    }
                    currentOnMarkRead()
                }
                launchSettle(releaseVelocityX = releaseVelocityX)
            }
        }
    } else {
        Modifier
    }

    Box(
        modifier
            .onSizeChanged { rowSize = it }
            .clipToBounds()
            .then(swipeGestureModifier),
    ) {
        if (metrics.widthPx > 0.5f && metrics.heightPx > 0.5f) {
            val pillWidthDp = with(density) { metrics.widthPx.toDp() }
            val pillHeightDp = with(density) { metrics.heightPx.toDp() }
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .absolutePadding(left = horizontalInset),
                contentAlignment = AbsoluteAlignment.CenterLeft,
            ) {
                Box(
                    modifier = Modifier
                        .size(width = pillWidthDp, height = pillHeightDp)
                        .clip(CircleShape)
                        .background(pillColor)
                        .clearAndSetSemantics { testTag = "mail-swipe-pill" },
                    contentAlignment = Alignment.Center,
                ) {
                    if (metrics.iconAlpha > 0.01f) {
                        val combinedScale = (0.65f + 0.35f * metrics.iconAlpha) * thresholdIconScale
                        Icon(
                            painter = painterResource(pillIconRes),
                            contentDescription = null,
                            tint = iconTint,
                            modifier = Modifier
                                .size(24.dp)
                                .graphicsLayer {
                                    alpha = metrics.iconAlpha
                                    scaleX = combinedScale
                                    scaleY = combinedScale
                                },
                        )
                    }
                }
            }
        }
        content(
            Modifier.absoluteOffset { IntOffset(offset.roundToInt(), 0) },
            metrics.morphProgress,
        )
    }
}

@Composable
fun MarkReadSwipeBox(
    canMark: Boolean,
    onMarkRead: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable (rowModifier: Modifier) -> Unit,
) {
    MarkReadSwipeBox(
        canMark = canMark,
        onMarkRead = onMarkRead,
        modifier = modifier,
        horizontalInset = 0.dp,
        action = SwipeReadAction.MARK_READ,
    ) { rowModifier, _ ->
        content(rowModifier)
    }
}

private suspend fun AwaitPointerEventScope.awaitDirectionalHorizontalSlop(
    pointerId: PointerId,
    onPointerMove: (PointerInputChange) -> Unit,
    onSlopReached: (change: PointerInputChange, overSlop: Float, resolution: HorizontalDragResolution) -> Unit,
): PointerInputChange? {
    if (currentEvent.changes.none { it.id == pointerId && it.pressed }) return null
    val touchSlop = viewConfiguration.touchSlop
    var activeId = pointerId
    var totalDx = 0f
    var totalDy = 0f

    while (true) {
        val event = awaitPointerEvent(PointerEventPass.Main)
        val change = event.changes.firstOrNull { it.id == activeId } ?: return null
        if (change.isConsumed) return null
        if (change.changedToUpIgnoreConsumed()) {
            val otherDown = event.changes.firstOrNull { it.pressed }
            if (otherDown == null) {
                return null
            } else {
                activeId = otherDown.id
            }
            continue
        }
        onPointerMove(change)
        val delta = change.positionChangeIgnoreConsumed()
        totalDx += delta.x
        totalDy += delta.y

        when (val resolution = resolveSwipeDragAxis(totalDx, totalDy, touchSlop)) {
            HorizontalDragResolution.CAPTURE_RIGHT,
            HorizontalDragResolution.CAPTURE_LEFT -> {
                val overSlop = if (resolution == HorizontalDragResolution.CAPTURE_RIGHT) {
                    (totalDx - touchSlop).coerceAtLeast(0f)
                } else {
                    (totalDx + touchSlop).coerceAtMost(0f)
                }
                onSlopReached(change, overSlop, resolution)
                if (change.isConsumed) return change
                totalDx = 0f
                totalDy = 0f
            }
            HorizontalDragResolution.YIELD_VERTICAL -> return null
            HorizontalDragResolution.PENDING -> {
                val finalEvent = awaitPointerEvent(PointerEventPass.Final)
                val finalChange = finalEvent.changes.firstOrNull { it.id == activeId } ?: return null
                if (finalChange.isConsumed) return null
            }
        }
    }
}
