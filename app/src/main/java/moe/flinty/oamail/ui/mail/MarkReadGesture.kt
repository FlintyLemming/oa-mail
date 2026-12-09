package moe.flinty.oamail.ui.mail

import androidx.compose.animation.core.animate
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import moe.flinty.oamail.R

/** Fraction of the row width a rightward drag must cross before release commits "mark read". */
const val MARK_READ_THRESHOLD: Float = 0.35f

/**
 * Physical-rightward swipe that commits only on a normal release past [MARK_READ_THRESHOLD].
 *
 * - Short drags, cancelled pointer sequences and leftward drags spring back without committing.
 * - Vertical scrolling wins before horizontal slop: the parent list consumes it and this detector
 *   gives up, so scrolling never marks anything.
 * - Once horizontal slop is crossed the sequence is consumed, so the same gesture cannot also
 *   trigger the row's click (open).
 * - Rows that cannot be marked (READ / UNKNOWN) still consume the drag but never move or commit.
 */
@Composable
fun MarkReadSwipeBox(
    canMark: Boolean,
    onMarkRead: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable (rowModifier: Modifier) -> Unit,
) {
    var offset by remember { mutableFloatStateOf(0f) }
    var width by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    val currentCanMark by rememberUpdatedState(canMark)
    val currentOnMarkRead by rememberUpdatedState(onMarkRead)
    var settle by remember { mutableStateOf<Job?>(null) }

    Box(
        modifier
            .onSizeChanged { width = it.width }
            .clipToBounds()
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val drag = awaitHorizontalTouchSlopOrCancellation(down.id) { change, overSlop ->
                        change.consume()
                        settle?.cancel()
                        if (currentCanMark) offset = (offset + overSlop).coerceIn(0f, width.toFloat())
                    } ?: return@awaitEachGesture
                    val released = horizontalDrag(drag.id) { change ->
                        val dx = change.positionChange().x
                        change.consume()
                        if (currentCanMark) offset = (offset + dx).coerceIn(0f, width.toFloat())
                    }
                    val commit = released && currentCanMark && width > 0 && offset >= width * MARK_READ_THRESHOLD
                    if (commit) currentOnMarkRead()
                    val from = offset
                    settle = scope.launch { animate(from, 0f) { value, _ -> offset = value } }
                }
            },
    ) {
        if (offset > 0f) {
            Row(
                Modifier
                    .matchParentSize()
                    .background(MaterialTheme.colorScheme.primaryContainer)
                    .padding(start = 20.dp)
                    .clearAndSetSemantics { },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    painterResource(R.drawable.ic_done),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    stringResource(R.string.mail_swipe_read),
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        }
        content(Modifier.absoluteOffset { IntOffset(offset.roundToInt(), 0) })
    }
}
