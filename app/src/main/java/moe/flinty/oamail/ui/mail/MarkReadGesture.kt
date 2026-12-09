package moe.flinty.oamail.ui.mail

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.absolutePadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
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
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import moe.flinty.oamail.R

/** Fraction of the row width a rightward drag must cross before release commits "mark read". */
const val MARK_READ_THRESHOLD: Float = 0.35f

/** Visible gap between the revealed action pill and the leading edge of the sliding mail card. */
internal val SWIPE_PILL_GAP: Dp = 8.dp

/** Horizontal drag distance over which segmented inner card corners smoothly round during swipe. */
private val SWIPE_CORNER_MORPH_DISTANCE: Dp = 28.dp

/** Pill diameter range over which the centered action icon fades and blooms into view. */
private val SWIPE_ICON_REVEAL_START: Dp = 20.dp
private val SWIPE_ICON_REVEAL_END: Dp = 44.dp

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
 * Physical-rightward swipe that commits only on a normal release past [MARK_READ_THRESHOLD].
 *
 * - Short drags, cancelled pointer sequences and leftward drags spring back without committing.
 * - Vertical scrolling wins before horizontal slop: the parent list consumes it and this detector
 *   gives up, so scrolling never marks anything.
 * - Once horizontal slop is crossed the sequence is consumed, so the same gesture cannot also
 *   trigger the row's click (open).
 * - Rows that cannot be marked (READ / UNKNOWN) still consume the drag but never move or commit.
 * - Behind the sliding card, renders an MD3E capsule pill aligned to [horizontalInset] with a
 *   clear [SWIPE_PILL_GAP] before the card edge, expressive threshold emphasis, and haptic tick.
 */
@Composable
fun MarkReadSwipeBox(
    canMark: Boolean,
    onMarkRead: () -> Unit,
    modifier: Modifier = Modifier,
    horizontalInset: Dp = 0.dp,
    content: @Composable (rowModifier: Modifier, swipeMorphProgress: Float) -> Unit,
) {
    var offset by remember { mutableFloatStateOf(0f) }
    var rowSize by remember { mutableStateOf(IntSize.Zero) }
    var committedDuringSwipe by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val currentCanMark by rememberUpdatedState(canMark)
    val currentOnMarkRead by rememberUpdatedState(onMarkRead)
    var settle by remember { mutableStateOf<Job?>(null) }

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

    val pillColor by animateColorAsState(
        targetValue = if (thresholdReached) {
            MaterialTheme.colorScheme.primary
        } else {
            MaterialTheme.colorScheme.primaryContainer
        },
        animationSpec = tween(durationMillis = 160),
        label = "swipe-pill-color",
    )
    val iconTint by animateColorAsState(
        targetValue = if (thresholdReached) {
            MaterialTheme.colorScheme.onPrimary
        } else {
            MaterialTheme.colorScheme.onPrimaryContainer
        },
        animationSpec = tween(durationMillis = 160),
        label = "swipe-pill-icon-tint",
    )
    val thresholdIconScale by animateFloatAsState(
        targetValue = if (thresholdReached) 1.18f else 1.0f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMediumLow,
        ),
        label = "swipe-pill-icon-scale",
    )

    Box(
        modifier
            .onSizeChanged { rowSize = it }
            .clipToBounds()
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    var crossedThreshold = false
                    val drag = awaitHorizontalTouchSlopOrCancellation(down.id) { change, overSlop ->
                        change.consume()
                        settle?.cancel()
                        committedDuringSwipe = false
                        if (currentCanMark) {
                            val next = (offset + overSlop).coerceIn(0f, rowSize.width.toFloat())
                            offset = next
                            val thresholdPx = rowSize.width * MARK_READ_THRESHOLD
                            if (rowSize.width > 0 && next >= thresholdPx) {
                                crossedThreshold = true
                                haptic.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
                            }
                        }
                    } ?: return@awaitEachGesture
                    val released = horizontalDrag(drag.id) { change ->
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
                    val commit = released && currentCanMark && rowSize.width > 0 &&
                        offset >= rowSize.width * MARK_READ_THRESHOLD
                    if (commit) {
                        committedDuringSwipe = true
                        currentOnMarkRead()
                    }
                    val from = offset
                    settle = scope.launch {
                        try {
                            animate(
                                initialValue = from,
                                targetValue = 0f,
                                animationSpec = spring(
                                    dampingRatio = Spring.DampingRatioNoBouncy,
                                    stiffness = Spring.StiffnessMedium,
                                ),
                            ) { value, _ -> offset = value.coerceAtLeast(0f) }
                        } finally {
                            if (offset <= 0f) committedDuringSwipe = false
                        }
                    }
                }
            },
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
                            painter = painterResource(R.drawable.ic_done),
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
    ) { rowModifier, _ ->
        content(rowModifier)
    }
}
