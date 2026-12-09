package moe.flinty.oamail.ui

import androidx.annotation.DrawableRes
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.ripple.RippleAlpha
import androidx.compose.material.ripple.createRippleModifierNode
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorProducer
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt

/** Destination item rendered inside [GoogleBottomNavBar]. */
@Immutable
data class GoogleNavBarItem(
    @param:DrawableRes val iconRes: Int,
    val label: String,
    val contentDescription: String = label,
)

/** Geometry and timing tokens ported from mdbox's `GoogleBottomNavBar` (`google_nav_bar` 5.0.7). */
object GoogleBottomNavBarDefaults {
    val ContainerCornerRadius: Dp = 36.dp
    val ContainerBorderWidth: Dp = 1.dp
    val ContainerHorizontalPadding: Dp = 10.dp
    val ContainerVerticalPadding: Dp = 8.dp
    val OuterTopPadding: Dp = 8.dp
    val OuterHorizontalPadding: Dp = 16.dp
    val OuterMinBottomPadding: Dp = 12.dp
    val TabGap: Dp = 10.dp
    val TabIconLabelGap: Dp = 8.dp
    val TabLabelSlideOffset: Dp = 8.dp
    val TabIconSize: Dp = 24.dp
    val TabHorizontalPadding: Dp = 16.dp
    val TabVerticalPadding: Dp = 10.dp
    val TabMinHeight: Dp = 48.dp

    /** Height of the floating pill itself at default font scale (`48.dp + 8.dp * 2 = 64.dp`). */
    val PillHeight: Dp = TabMinHeight + ContainerVerticalPadding * 2

    /** Height occupied above the bottom lift (`64.dp + 8.dp = 72.dp`). */
    val BarHeightAboveBottomLift: Dp = PillHeight + OuterTopPadding

    const val AnimationDurationMillis: Int = 250

    /**
     * Total vertical space occupied by the floating bottom bar from the physical bottom edge of
     * the screen, matching mdbox's `getFloatingBottomBarReserveHeight`
     * (`84.dp + max(navBarBottom - 12.dp, 0.dp)`).
     */
    fun reserveHeight(navigationBarBottom: Dp): Dp =
        BarHeightAboveBottomLift + maxOf(navigationBarBottom, OuterMinBottomPadding)
}

// Exact Flutter `Curves` equivalents used by `google_nav_bar` 5.0.7 (`gnav.dart` / `button.dart`).
private val FlutterEaseIn = CubicBezierEasing(0.42f, 0.0f, 1.0f, 1.0f)
private val FlutterEaseOut = CubicBezierEasing(0.0f, 0.0f, 0.58f, 1.0f)
private val FlutterEaseInCubic = CubicBezierEasing(0.55f, 0.055f, 0.675f, 0.19f)
private val FlutterEaseOutSine = CubicBezierEasing(0.39f, 0.575f, 0.565f, 1.0f)
private val FlutterEaseInExpo = CubicBezierEasing(0.95f, 0.05f, 0.795f, 0.035f)
private val FlutterEaseOutCirc = CubicBezierEasing(0.075f, 0.82f, 0.165f, 1.0f)

/**
 * Computes `GButton`'s label slot width factor (`0f..1f`).
 *
 * Expanding uses `Curves.easeInCubic.flipped` (`1 - c(1 - t)`) and collapsing uses
 * `Curves.easeInCubic` (`c(t)`), so during a tab switch (`expanding(u) + collapsing(1 - u) == 1f`)
 * equal-width tabs keep the floating pill's total width completely steady.
 */
internal fun gButtonWidthFactor(progress: Float, expanding: Boolean): Float {
    val t = progress.coerceIn(0f, 1f)
    return if (expanding) {
        1f - FlutterEaseInCubic.transform(1f - t)
    } else {
        FlutterEaseInCubic.transform(t)
    }
}

/**
 * Computes `GButton`'s label opacity (`0f..1f`).
 *
 * Collapsing uses `t^13` so the text vanishes almost immediately before the pill contracts,
 * while expanding fades in along `Curves.easeIn`.
 */
internal fun gButtonLabelAlpha(progress: Float, expanding: Boolean): Float {
    val t = progress.coerceIn(0f, 1f)
    return if (expanding) {
        FlutterEaseIn.transform(t)
    } else {
        t.pow(13)
    }
}

/** Computes `GButton`'s icon color interpolation fraction (`0f..1f`). */
internal fun gButtonIconColorFraction(progress: Float, expanding: Boolean): Float {
    val t = progress.coerceIn(0f, 1f)
    return if (expanding) {
        FlutterEaseOutCirc.transform(t)
    } else {
        FlutterEaseInExpo.transform(t)
    }
}

/** Computes `GButton`'s active pill background opacity fraction (`0f..1f`). */
internal fun gButtonBackgroundFraction(progress: Float): Float =
    FlutterEaseOut.transform(progress.coerceIn(0f, 1f))

/** Computes `GButton`'s horizontal label slide progress (`0f..1f`). */
internal fun gButtonLabelSlideFraction(progress: Float): Float =
    FlutterEaseOutSine.transform(progress.coerceIn(0f, 1f))

/**
 * Floating pill bottom navigation bar ported from mdbox's `GoogleBottomNavBar` (`GNav`/`GButton`),
 * centered horizontally with compact proportions suited for oa-mail's 2 root destinations.
 */
@Composable
fun GoogleBottomNavBar(
    items: List<GoogleNavBarItem>,
    selectedIndex: Int,
    onTabChange: (Int) -> Unit,
    modifier: Modifier = Modifier,
    onTabReselect: ((Int) -> Unit)? = null,
    enableHapticFeedback: Boolean = true,
) {
    if (items.isEmpty()) return

    val colorScheme = MaterialTheme.colorScheme
    val isLight = colorScheme.surface.luminance() > 0.5f
    val haptic = LocalHapticFeedback.current

    val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val effectiveBottomPadding = maxOf(navBarBottom, GoogleBottomNavBarDefaults.OuterMinBottomPadding)

    val containerShape = RoundedCornerShape(GoogleBottomNavBarDefaults.ContainerCornerRadius)
    val borderColor = colorScheme.outlineVariant.copy(alpha = if (isLight) 0.5f else 0.4f)
    val ambientShadowAlpha = if (isLight) 0.08f else 0.18f
    val keyShadowAlpha = if (isLight) 0.04f else 0.10f

    val tabIndication = remember(colorScheme.onSurface, enableHapticFeedback) {
        if (enableHapticFeedback) MdboxTabRippleIndication(colorScheme.onSurface) else null
    }

    fun handleTabClick(index: Int) {
        val isReselect = index == selectedIndex
        if (enableHapticFeedback) {
            haptic.performHapticFeedback(HapticFeedbackType.SegmentTick)
        }
        if (isReselect) {
            onTabReselect?.invoke(index)
            return
        }
        onTabChange(index)
    }

    Box(
        modifier = modifier.padding(
            start = GoogleBottomNavBarDefaults.OuterHorizontalPadding,
            end = GoogleBottomNavBarDefaults.OuterHorizontalPadding,
            top = GoogleBottomNavBarDefaults.OuterTopPadding,
            bottom = effectiveBottomPadding,
        ),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier
                .testTag("google-bottom-nav-bar")
                .dropShadow(
                    shape = containerShape,
                    shadow = Shadow(
                        radius = 30.dp,
                        color = Color.Black,
                        alpha = ambientShadowAlpha,
                        offset = DpOffset(0.dp, 10.dp),
                    ),
                )
                .dropShadow(
                    shape = containerShape,
                    shadow = Shadow(
                        radius = 10.dp,
                        color = Color.Black,
                        alpha = keyShadowAlpha,
                        offset = DpOffset(0.dp, 2.dp),
                    ),
                )
                .background(
                    color = colorScheme.surfaceContainer,
                    shape = containerShape,
                )
                .border(
                    width = GoogleBottomNavBarDefaults.ContainerBorderWidth,
                    color = borderColor,
                    shape = containerShape,
                )
                .clip(containerShape)
                .pointerInput(Unit) {
                    // Intercept hit-testing on the solid pill container so taps in the gap
                    // between tabs do not fall through to list content scrolling beneath it.
                }
                .padding(
                    horizontal = GoogleBottomNavBarDefaults.ContainerHorizontalPadding,
                    vertical = GoogleBottomNavBarDefaults.ContainerVerticalPadding,
                )
                .selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(GoogleBottomNavBarDefaults.TabGap),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            items.forEachIndexed { index, item ->
                GoogleNavBarTab(
                    item = item,
                    selected = index == selectedIndex,
                    indication = tabIndication,
                    onClick = { handleTabClick(index) },
                    modifier = Modifier.testTag("google-bottom-nav-tab-$index"),
                )
            }
        }
    }
}

/**
 * Bounded pill ripple matching mdbox's `GNav` state layers:
 * `rippleColor = onSurface` at 15% pressed alpha and `hoverColor = onSurface` at 10% hover alpha.
 */
@Immutable
private data class MdboxTabRippleIndication(
    private val color: Color,
) : IndicationNodeFactory {
    override fun create(interactionSource: InteractionSource): DelegatableNode =
        createRippleModifierNode(
            interactionSource = interactionSource,
            bounded = true,
            radius = Dp.Unspecified,
            color = ColorProducer { color },
            rippleAlpha = { MdboxTabRippleAlpha },
        )

    private companion object {
        val MdboxTabRippleAlpha = RippleAlpha(
            draggedAlpha = 0.16f,
            focusedAlpha = 0.10f,
            hoveredAlpha = 0.10f,
            pressedAlpha = 0.15f,
        )
    }
}

@Composable
private fun GoogleNavBarTab(
    item: GoogleNavBarItem,
    selected: Boolean,
    indication: IndicationNodeFactory?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colorScheme = MaterialTheme.colorScheme
    val activeColor = colorScheme.onSecondaryContainer
    val inactiveColor = colorScheme.onSurfaceVariant
    val activePillColor = colorScheme.secondaryContainer
    val labelStyle = MaterialTheme.typography.bodyMedium.copy(
        fontWeight = FontWeight.SemiBold,
        color = activeColor,
    )

    val progress = remember { Animatable(if (selected) 1f else 0f) }
    var isExpanding by remember { mutableStateOf(selected) }

    LaunchedEffect(selected) {
        isExpanding = selected
        val target = if (selected) 1f else 0f
        if (progress.value != target) {
            val remainingMillis = (
                GoogleBottomNavBarDefaults.AnimationDurationMillis *
                    abs(target - progress.value)
                ).roundToInt().coerceAtLeast(1)
            progress.animateTo(
                targetValue = target,
                animationSpec = tween(
                    durationMillis = remainingMillis,
                    easing = LinearEasing,
                ),
            )
        }
    }

    val t = progress.value
    val widthFactor = gButtonWidthFactor(t, isExpanding)
    val labelAlpha = gButtonLabelAlpha(t, isExpanding)
    val iconColor = lerp(inactiveColor, activeColor, gButtonIconColorFraction(t, isExpanding))
    val pillBackground = lerp(
        activePillColor.copy(alpha = 0f),
        activePillColor,
        gButtonBackgroundFraction(t),
    )
    val slideFraction = gButtonLabelSlideFraction(t)
    val labelStartPadding = GoogleBottomNavBarDefaults.TabIconLabelGap +
        GoogleBottomNavBarDefaults.TabLabelSlideOffset * (1f - slideFraction)
    val labelEndPadding = GoogleBottomNavBarDefaults.TabLabelSlideOffset * slideFraction

    val interactionSource = remember { MutableInteractionSource() }

    Box(
        modifier = modifier
            .heightIn(min = GoogleBottomNavBarDefaults.TabMinHeight)
            .clip(CircleShape)
            .background(pillBackground, CircleShape)
            .then(
                if (item.contentDescription != item.label) {
                    Modifier.semantics { contentDescription = item.contentDescription }
                } else {
                    Modifier
                },
            )
            .selectable(
                selected = selected,
                interactionSource = interactionSource,
                indication = indication,
                role = Role.Tab,
                onClick = onClick,
            )
            .padding(
                horizontal = GoogleBottomNavBarDefaults.TabHorizontalPadding,
                vertical = GoogleBottomNavBarDefaults.TabVerticalPadding,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            Icon(
                painter = painterResource(item.iconRes),
                contentDescription = null,
                tint = iconColor,
                modifier = Modifier.size(GoogleBottomNavBarDefaults.TabIconSize),
            )
            // Keep Text composed even when collapsed (widthFactor = 0, alpha = 0), matching
            // Flutter GButton's Align(widthFactor) + Opacity, so TalkBack and UI tests can
            // reliably identify and click every tab by label.
            Box(
                modifier = Modifier
                    .clipToBounds()
                    .layout { measurable, constraints ->
                        val placeable = measurable.measure(
                            constraints.copy(minWidth = 0, maxWidth = Constraints.Infinity),
                        )
                        val animatedWidth = (placeable.width * widthFactor)
                            .roundToInt()
                            .coerceIn(0, constraints.maxWidth)
                        layout(animatedWidth, placeable.height) {
                            val x = animatedWidth - placeable.width
                            placeable.placeRelative(x, 0)
                        }
                    }
                    .graphicsLayer { alpha = labelAlpha },
            ) {
                Text(
                    text = item.label,
                    style = labelStyle,
                    color = activeColor,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier.padding(
                        start = labelStartPadding,
                        end = labelEndPadding,
                    ),
                )
            }
        }
    }
}
