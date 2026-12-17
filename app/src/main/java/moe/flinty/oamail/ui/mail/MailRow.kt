package moe.flinty.oamail.ui.mail

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import moe.flinty.oamail.R
import moe.flinty.oamail.core.AttachmentPresence
import moe.flinty.oamail.core.ReadStatus
import moe.flinty.oamail.mail.MailSummary
import moe.flinty.oamail.state.ReadingDensity
import moe.flinty.oamail.ui.formatListTime

/** MD3E segmented mail card spacing and corner geometry constants. */
internal val MailListHorizontalInset: Dp = 12.dp
internal val MailListItemGap: Dp = 3.dp
internal val MailCardOuterCorner: Dp = 20.dp
internal val MailCardInnerCorner: Dp = 4.dp
internal val MailCardSwipeCorner: Dp = 16.dp
internal val MailCardPressedCorner: Dp = 12.dp

/** Position of a mail card within a segmented MD3E list group. */
enum class MailCardPosition {
    SINGLE,
    TOP,
    MIDDLE,
    BOTTOM,
}

/** Resolves a card's segmented position from its zero-based [index] and total item [count]. */
fun mailCardPosition(index: Int, count: Int): MailCardPosition = when {
    count <= 1 -> MailCardPosition.SINGLE
    index <= 0 -> MailCardPosition.TOP
    index >= count - 1 -> MailCardPosition.BOTTOM
    else -> MailCardPosition.MIDDLE
}

internal data class MailCardCornerRadii(
    val topStart: Dp,
    val topEnd: Dp,
    val bottomEnd: Dp,
    val bottomStart: Dp,
)

/**
 * Computes MD3E segmented card corner radii for [position], optionally morphing small inner corners
 * toward [MailCardSwipeCorner] as [swipeMorphProgress] rises from `0f` (at rest) to `1f` (sliding).
 */
internal fun mailCardCornerRadii(
    position: MailCardPosition,
    swipeMorphProgress: Float = 0f,
): MailCardCornerRadii {
    val topRest = when (position) {
        MailCardPosition.SINGLE, MailCardPosition.TOP -> MailCardOuterCorner
        MailCardPosition.MIDDLE, MailCardPosition.BOTTOM -> MailCardInnerCorner
    }
    val bottomRest = when (position) {
        MailCardPosition.SINGLE, MailCardPosition.BOTTOM -> MailCardOuterCorner
        MailCardPosition.TOP, MailCardPosition.MIDDLE -> MailCardInnerCorner
    }
    val t = swipeMorphProgress.coerceIn(0f, 1f)
    if (t <= 0f) {
        return MailCardCornerRadii(topRest, topRest, bottomRest, bottomRest)
    }
    val top = lerp(topRest, maxOf(topRest, MailCardSwipeCorner), t)
    val bottom = lerp(bottomRest, maxOf(bottomRest, MailCardSwipeCorner), t)
    return MailCardCornerRadii(top, top, bottom, bottom)
}

private val SingleCardShape = RoundedCornerShape(MailCardOuterCorner)
private val TopCardShape = RoundedCornerShape(
    topStart = MailCardOuterCorner,
    topEnd = MailCardOuterCorner,
    bottomEnd = MailCardInnerCorner,
    bottomStart = MailCardInnerCorner,
)
private val MiddleCardShape = RoundedCornerShape(MailCardInnerCorner)
private val BottomCardShape = RoundedCornerShape(
    topStart = MailCardInnerCorner,
    topEnd = MailCardInnerCorner,
    bottomEnd = MailCardOuterCorner,
    bottomStart = MailCardOuterCorner,
)
private val MailCardPressedShape = RoundedCornerShape(MailCardPressedCorner)

private fun mailCardShape(position: MailCardPosition, swipeMorphProgress: Float): Shape {
    if (swipeMorphProgress <= 0f) {
        return when (position) {
            MailCardPosition.SINGLE -> SingleCardShape
            MailCardPosition.TOP -> TopCardShape
            MailCardPosition.MIDDLE -> MiddleCardShape
            MailCardPosition.BOTTOM -> BottomCardShape
        }
    }
    val radii = mailCardCornerRadii(position, swipeMorphProgress)
    return RoundedCornerShape(
        topStart = radii.topStart,
        topEnd = radii.topEnd,
        bottomEnd = radii.bottomEnd,
        bottomStart = radii.bottomStart,
    )
}

private fun animatedMailCardShape(
    position: MailCardPosition,
    topRest: Dp,
    bottomRest: Dp,
    targetTopRest: Dp,
    targetBottomRest: Dp,
    swipeMorphProgress: Float,
): Shape {
    if (swipeMorphProgress <= 0f && topRest == targetTopRest && bottomRest == targetBottomRest) {
        return mailCardShape(position, 0f)
    }
    val clampedTop = topRest.coerceAtLeast(0.dp)
    val clampedBottom = bottomRest.coerceAtLeast(0.dp)
    val t = swipeMorphProgress.coerceIn(0f, 1f)
    val top = if (t <= 0f) clampedTop else lerp(clampedTop, maxOf(clampedTop, MailCardSwipeCorner), t)
    val bottom = if (t <= 0f) clampedBottom else lerp(clampedBottom, maxOf(clampedBottom, MailCardSwipeCorner), t)
    return RoundedCornerShape(
        topStart = top,
        topEnd = top,
        bottomEnd = bottom,
        bottomStart = bottom,
    )
}

private fun ColorScheme.isDarkTheme(): Boolean = surface.luminance() < 0.5f

/**
 * Tinted canvas behind the segmented mail list so bright mail cards have crisp, unmistakable edges
 * in both light and dark themes (with or without dynamic color).
 */
@Composable
internal fun mailListCanvasColor(): Color {
    val scheme = MaterialTheme.colorScheme
    return if (scheme.isDarkTheme()) scheme.surfaceContainerLowest else scheme.surfaceContainer
}

/** Contrasting card container color for each segmented mail row on top of [mailListCanvasColor]. */
@Composable
internal fun mailCardContainerColor(): Color {
    val scheme = MaterialTheme.colorScheme
    return if (scheme.isDarkTheme()) scheme.surfaceContainer else scheme.surfaceContainerLowest
}

/** Search bar pill surface color contrasting against [mailListCanvasColor]. */
@Composable
internal fun mailSearchBarContainerColor(): Color {
    val scheme = MaterialTheme.colorScheme
    return if (scheme.isDarkTheme()) scheme.surfaceContainerHigh else scheme.surfaceContainerLowest
}

/** One list entry: mail metadata, its resolved local read state and an optional cached preview. */
data class MailRowUi(
    val mail: MailSummary,
    val read: ReadStatus,
    val preview: String?,
)

/**
 * Two text lines in compact density: sender | time, then subject | attachment icon (under the
 * time, on the subject line). Minimum (not fixed) height so large font scales grow the row.
 */
@Composable
fun MailRow(
    item: MailRowUi,
    density: ReadingDensity,
    onOpen: () -> Unit,
    onMarkRead: () -> Unit,
    modifier: Modifier = Modifier,
    markReadEnabled: Boolean = true,
    position: MailCardPosition = MailCardPosition.SINGLE,
    horizontalInset: Dp = MailListHorizontalInset,
) {
    val resources = LocalResources.current
    val motionScheme = MaterialTheme.motionScheme
    val unread = item.read == ReadStatus.UNREAD
    val swipeAction = if (unread) SwipeReadAction.MARK_READ else SwipeReadAction.MARK_UNREAD
    val weight = if (unread) FontWeight.Bold else FontWeight.Normal
    val comfortable = density == ReadingDensity.COMFORTABLE
    val mail = item.mail
    val sender = mail.senderName?.takeIf { it.isNotBlank() }
        ?: mail.senderAddress?.takeIf { it.isNotBlank() }
        ?: stringResource(R.string.mail_unknown_sender)
    val subject = mail.subject?.takeIf { it.isNotBlank() } ?: stringResource(R.string.mail_no_subject)
    val timeLabel = remember(mail.sentAt, resources) { formatListTime(resources, mail.sentAt) }
    val toggleReadLabel = stringResource(
        if (unread) R.string.mail_action_mark_read else R.string.mail_action_mark_unread,
    )
    val openLabel = stringResource(R.string.mail_action_open)
    val readState = stringResource(
        when (item.read) {
            ReadStatus.UNREAD -> R.string.mail_state_unread
            ReadStatus.READ -> R.string.mail_state_read
            ReadStatus.UNKNOWN -> R.string.mail_state_unknown
        },
    )
    val attachmentUnknown = stringResource(R.string.mail_attachment_unknown)
    val listSeparator = stringResource(R.string.list_separator)
    val state = if (mail.attachments == AttachmentPresence.UNKNOWN) "$readState$listSeparator$attachmentUnknown" else readState
    val cardColor = mailCardContainerColor()
    val targetTopRest = when (position) {
        MailCardPosition.SINGLE, MailCardPosition.TOP -> MailCardOuterCorner
        MailCardPosition.MIDDLE, MailCardPosition.BOTTOM -> MailCardInnerCorner
    }
    val targetBottomRest = when (position) {
        MailCardPosition.SINGLE, MailCardPosition.BOTTOM -> MailCardOuterCorner
        MailCardPosition.TOP, MailCardPosition.MIDDLE -> MailCardInnerCorner
    }
    val animatedTopRest by animateDpAsState(
        targetValue = targetTopRest,
        animationSpec = motionScheme.fastSpatialSpec(),
        label = "mail-card-top-corner",
    )
    val animatedBottomRest by animateDpAsState(
        targetValue = targetBottomRest,
        animationSpec = motionScheme.fastSpatialSpec(),
        label = "mail-card-bottom-corner",
    )

    MarkReadSwipeBox(
        canMark = markReadEnabled,
        onMarkRead = onMarkRead,
        modifier = modifier,
        horizontalInset = horizontalInset,
        action = swipeAction,
    ) { offsetModifier, swipeMorphProgress ->
        val cardShape = animatedMailCardShape(
            position = position,
            topRest = animatedTopRest,
            bottomRest = animatedBottomRest,
            targetTopRest = targetTopRest,
            targetBottomRest = targetBottomRest,
            swipeMorphProgress = swipeMorphProgress,
        )
        val cardShapes = ListItemDefaults.shapes(
            shape = cardShape,
            pressedShape = MailCardPressedShape,
        )
        val cardColors = ListItemDefaults.segmentedColors(
            containerColor = cardColor,
            contentColor = MaterialTheme.colorScheme.onSurface,
        )
        SegmentedListItem(
            onClick = onOpen,
            shapes = cardShapes,
            colors = cardColors,
            contentPadding = PaddingValues(
                horizontal = 16.dp,
                vertical = if (comfortable) 14.dp else 8.dp,
            ),
            modifier = offsetModifier
                .padding(horizontal = horizontalInset)
                .fillMaxWidth()
                .testTag("mail-row")
                .semantics {
                    stateDescription = state
                    onClick(label = openLabel, action = null)
                    if (markReadEnabled) {
                        customActions = listOf(
                            CustomAccessibilityAction(toggleReadLabel) {
                                onMarkRead()
                                true
                            },
                        )
                    }
                },
        ) {
            Column(Modifier.fillMaxWidth()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    AnimatedVisibility(
                        visible = unread,
                        enter = fadeIn(motionScheme.fastEffectsSpec()) +
                            expandHorizontally(motionScheme.fastSpatialSpec()),
                        exit = fadeOut(motionScheme.fastEffectsSpec()) +
                            shrinkHorizontally(motionScheme.fastSpatialSpec()),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                Modifier
                                    .size(8.dp)
                                    .background(MaterialTheme.colorScheme.primary, CircleShape),
                            )
                            Spacer(Modifier.width(6.dp))
                        }
                    }
                    Text(
                        sender,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = weight,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        timeLabel,
                        maxLines = 1,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = if (unread) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (unread) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        subject,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = weight,
                        color = if (unread) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (mail.attachments == AttachmentPresence.YES) {
                        Spacer(Modifier.width(8.dp))
                        Icon(
                            painterResource(R.drawable.ic_attachment),
                            contentDescription = stringResource(R.string.mail_has_attachment),
                            modifier = Modifier
                                .size(16.dp)
                                .testTag("mail-attachment"),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (comfortable && !item.preview.isNullOrBlank()) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        item.preview,
                        modifier = Modifier.testTag("mail-preview"),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}
