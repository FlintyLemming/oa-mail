package moe.flinty.oamail.ui.reader

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.ListItemShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import moe.flinty.oamail.R
import moe.flinty.oamail.reader.AttachmentRef
import moe.flinty.oamail.ui.formatBytes

private val AttachmentPressedShape = RoundedCornerShape(12.dp)

/** Name, type, size and open / save actions. Alternatives stay one row until expanded. */
@Composable
fun AttachmentRow(
    ref: AttachmentRef,
    busy: Set<String>,
    onOpen: (AttachmentRef) -> Unit,
    onSave: (AttachmentRef) -> Unit,
    index: Int = 0,
    count: Int = 1,
) {
    when (ref) {
        is AttachmentRef.Alternatives -> AlternativesRow(
            group = ref,
            busy = busy,
            onOpen = onOpen,
            onSave = onSave,
            index = index,
            count = count,
        )
        else -> AttachmentEntry(
            ref = ref,
            origin = null,
            busy = ref.stableKey() in busy,
            onOpen = onOpen,
            onSave = onSave,
            shapes = attachmentSegmentedShapes(index, count),
        )
    }
}

@Composable
private fun attachmentSegmentedShapes(index: Int, count: Int): ListItemShapes =
    ListItemDefaults.segmentedShapes(
        index = index.coerceIn(0, (count - 1).coerceAtLeast(0)),
        count = count.coerceAtLeast(1),
    ).copy(pressedShape = AttachmentPressedShape)

@Composable
private fun AlternativesRow(
    group: AttachmentRef.Alternatives,
    busy: Set<String>,
    onOpen: (AttachmentRef) -> Unit,
    onSave: (AttachmentRef) -> Unit,
    index: Int,
    count: Int,
) {
    var expanded by rememberSaveable(group.stableKey()) { mutableStateOf(false) }
    val stateLabel = stringResource(if (expanded) R.string.state_expanded else R.string.state_collapsed)
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "alternatives-chevron",
    )
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
    ) {
        SegmentedListItem(
            onClick = { expanded = !expanded },
            shapes = attachmentSegmentedShapes(index, count),
            colors = ListItemDefaults.segmentedColors(),
            modifier = Modifier
                .fillMaxWidth()
                .semantics { stateDescription = stateLabel },
            leadingContent = {
                Icon(painterResource(R.drawable.ic_attachment), contentDescription = null)
            },
            supportingContent = {
                Text(
                    stringResource(R.string.attachment_alternatives, group.entries.size),
                    style = MaterialTheme.typography.bodySmall,
                )
            },
            trailingContent = {
                Icon(
                    painterResource(R.drawable.ic_expand_more),
                    contentDescription = null,
                    modifier = Modifier.graphicsLayer { rotationZ = chevronRotation },
                )
            },
        ) {
            Text(group.label, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically(MaterialTheme.motionScheme.fastSpatialSpec()) +
                fadeIn(MaterialTheme.motionScheme.fastEffectsSpec()),
            exit = shrinkVertically(MaterialTheme.motionScheme.fastSpatialSpec()) +
                fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp),
                verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
            ) {
                group.entries.forEachIndexed { entryIndex, entry ->
                    val origin = if (entry is AttachmentRef.Remote) {
                        R.string.attachment_origin_remote
                    } else {
                        R.string.attachment_origin_embedded
                    }
                    AttachmentEntry(
                        ref = entry,
                        origin = origin,
                        busy = entry.stableKey() in busy,
                        onOpen = onOpen,
                        onSave = onSave,
                        shapes = attachmentSegmentedShapes(entryIndex, group.entries.size),
                    )
                }
            }
        }
    }
}

@Composable
private fun AttachmentEntry(
    ref: AttachmentRef,
    origin: Int?,
    busy: Boolean,
    onOpen: (AttachmentRef) -> Unit,
    onSave: (AttachmentRef) -> Unit,
    shapes: ListItemShapes,
) {
    val resources = LocalResources.current
    val (name, type, size) = when (ref) {
        is AttachmentRef.Remote -> Triple(ref.reference.filename, ref.reference.mimeType, ref.reference.sizeBytes)
        is AttachmentRef.Embedded -> Triple(ref.filename, ref.mimeType, ref.sizeBytes)
        is AttachmentRef.Alternatives -> return
    }
    val details = buildList {
        add(type ?: stringResource(R.string.attachment_type_unknown))
        add(formatBytes(resources, size))
        origin?.let { add(stringResource(it)) }
    }.joinToString(" · ")
    SegmentedListItem(
        onClick = { if (!busy) onOpen(ref) },
        shapes = shapes,
        enabled = !busy,
        colors = ListItemDefaults.segmentedColors(),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("attachment-row"),
        leadingContent = {
            Icon(painterResource(R.drawable.ic_attachment), contentDescription = null)
        },
        supportingContent = {
            Text(details, style = MaterialTheme.typography.bodySmall)
        },
        trailingContent = {
            if (busy) {
                Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                }
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = { onOpen(ref) },
                        shapes = IconButtonDefaults.shapes(),
                    ) {
                        Icon(painterResource(R.drawable.ic_open_in_new), stringResource(R.string.attachment_open, name))
                    }
                    IconButton(
                        onClick = { onSave(ref) },
                        shapes = IconButtonDefaults.shapes(),
                    ) {
                        Icon(painterResource(R.drawable.ic_download), stringResource(R.string.attachment_save, name))
                    }
                }
            }
        },
    ) {
        Text(name, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}
