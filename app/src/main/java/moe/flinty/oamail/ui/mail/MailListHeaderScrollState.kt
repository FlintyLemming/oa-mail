package moe.flinty.oamail.ui.mail

import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateTo
import androidx.compose.animation.core.spring
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.unit.Velocity
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pure snap-target decision for the collapsible mail list header.
 *
 * Returns either `0f` (fully expanded) or `-heightLimitPx` (fully collapsed) so the title and
 * search bar never remain awkwardly half-clipped after a drag or fling settles.
 */
internal fun resolveHeaderSnapTarget(
    heightOffsetPx: Float,
    heightLimitPx: Float,
    velocityYPxPerSec: Float,
    canCollapse: Boolean = true,
    flingVelocityThresholdPxPerSec: Float = 400f,
): Float {
    if (heightLimitPx <= 0f) return 0f
    val clamped = heightOffsetPx.coerceIn(-heightLimitPx, 0f)
    if (!canCollapse) return 0f
    if (clamped >= -0.5f) return 0f
    if (clamped <= -heightLimitPx + 0.5f) return -heightLimitPx
    return when {
        velocityYPxPerSec <= -flingVelocityThresholdPxPerSec -> -heightLimitPx
        velocityYPxPerSec >= flingVelocityThresholdPxPerSec -> 0f
        -clamped >= heightLimitPx * 0.5f -> -heightLimitPx
        else -> 0f
    }
}

/**
 * Tracks vertical collapse offset for the mail list header (title + search/filter bar) in pixels.
 *
 * `heightOffsetPx` moves across `[-heightLimitPx, 0f]`: `0f` is fully expanded and
 * `-heightLimitPx` collapses the header's laid-out height to `0px` so the mail list fills the
 * screen cleanly.
 */
@Stable
class MailListHeaderScrollState(
    initialHeightLimitPx: Float = 0f,
    initialHeightOffsetPx: Float = 0f,
) {
    private val sanitizedInitialLimit = initialHeightLimitPx.coerceAtLeast(0f)

    var heightLimitPx: Float by mutableFloatStateOf(sanitizedInitialLimit)
        private set

    var heightOffsetPx: Float by mutableFloatStateOf(
        initialHeightOffsetPx.coerceIn(-sanitizedInitialLimit, 0f),
    )
        private set

    val collapsedFraction: Float
        get() = if (heightLimitPx <= 0f) 0f else (-heightOffsetPx / heightLimitPx).coerceIn(0f, 1f)

    val isCollapsed: Boolean
        get() = heightLimitPx > 0f && heightOffsetPx <= -heightLimitPx + 0.5f

    /** Updates the measured full header height, preserving full collapse or clamping safely. */
    fun updateHeightLimit(newLimitPx: Float) {
        val sanitized = newLimitPx.coerceAtLeast(0f)
        if (sanitized == heightLimitPx) return
        val wasCollapsed = isCollapsed
        heightLimitPx = sanitized
        heightOffsetPx = when {
            sanitized == 0f -> 0f
            wasCollapsed -> -sanitized
            else -> heightOffsetPx.coerceIn(-sanitized, 0f)
        }
    }

    /**
     * Applies a vertical scroll delta (`< 0` swiping finger up to collapse; `> 0` swiping finger
     * down to reveal) and returns the portion actually consumed by the header.
     */
    fun consumeScrollDelta(deltaY: Float, canCollapse: Boolean): Float {
        if (heightLimitPx <= 0f || deltaY == 0f) return 0f
        if (deltaY < 0f && !canCollapse) return 0f
        val previous = heightOffsetPx
        val next = (previous + deltaY).coerceIn(-heightLimitPx, 0f)
        heightOffsetPx = next
        return next - previous
    }

    /** Returns the laid-out height of the header in pixels (`0..measuredHeightPx`). */
    fun visibleHeightPx(measuredHeightPx: Int): Int {
        if (measuredHeightPx <= 0) return 0
        return (measuredHeightPx + heightOffsetPx).roundToInt().coerceIn(0, measuredHeightPx)
    }

    /** Immediately restores the header to its fully expanded position. */
    fun resetExpanded() {
        heightOffsetPx = 0f
    }

    /**
     * Smoothly snaps a partially collapsed header to either `0f` or `-heightLimitPx`.
     * Returns `true` if a snap animation ran.
     */
    suspend fun settle(
        velocityYPxPerSec: Float,
        canCollapse: Boolean,
        snapSpec: AnimationSpec<Float> = spring(stiffness = Spring.StiffnessMediumLow),
    ): Boolean {
        if (heightLimitPx <= 0f) return false
        val target = resolveHeaderSnapTarget(
            heightOffsetPx = heightOffsetPx,
            heightLimitPx = heightLimitPx,
            velocityYPxPerSec = velocityYPxPerSec,
            canCollapse = canCollapse,
        )
        if (abs(heightOffsetPx - target) < 0.5f) {
            heightOffsetPx = target
            return false
        }
        AnimationState(
            initialValue = heightOffsetPx,
            initialVelocity = velocityYPxPerSec,
        ).animateTo(
            targetValue = target,
            animationSpec = snapSpec,
        ) {
            heightOffsetPx = value.coerceIn(-heightLimitPx, 0f)
        }
        heightOffsetPx = target
        return true
    }

    companion object {
        val Saver: Saver<MailListHeaderScrollState, *> = listSaver(
            save = { listOf(it.heightLimitPx, it.heightOffsetPx) },
            restore = { saved ->
                MailListHeaderScrollState(
                    initialHeightLimitPx = saved[0],
                    initialHeightOffsetPx = saved[1],
                )
            },
        )
    }
}

@Composable
fun rememberMailListHeaderScrollState(): MailListHeaderScrollState = rememberSaveable(
    saver = MailListHeaderScrollState.Saver,
) {
    MailListHeaderScrollState()
}

/**
 * `enterAlways`-style nested scroll connection for [MailListHeaderScrollState].
 *
 * Consumes upward drags/flings first to push the title and search bar off-screen before scrolling
 * the list, and consumes downward drags/flings first so the search bar and filter icon immediately
 * slide back in from anywhere in the list without interfering with pull-to-refresh.
 */
internal class MailListHeaderNestedScrollConnection(
    private val state: MailListHeaderScrollState,
    private val canCollapse: () -> Boolean,
    private val snapSpec: AnimationSpec<Float>,
) : NestedScrollConnection {
    override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
        val deltaY = available.y
        if (deltaY == 0f) return Offset.Zero
        val consumedY = state.consumeScrollDelta(
            deltaY = deltaY,
            canCollapse = if (deltaY < 0f) canCollapse() else true,
        )
        return if (consumedY == 0f) Offset.Zero else Offset(0f, consumedY)
    }

    override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
        val snapped = state.settle(
            velocityYPxPerSec = available.y,
            canCollapse = canCollapse(),
            snapSpec = snapSpec,
        )
        return if (snapped) Velocity(0f, available.y) else Velocity.Zero
    }
}
