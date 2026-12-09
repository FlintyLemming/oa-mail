package moe.flinty.oamail.ui.reader

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import moe.flinty.oamail.R
import moe.flinty.oamail.reader.AttachmentRef
import moe.flinty.oamail.ui.formatBytes

/** Name, type, size and open / save actions. Alternatives stay one row until expanded. */
@Composable
fun AttachmentRow(
    ref: AttachmentRef,
    busy: Set<String>,
    onOpen: (AttachmentRef) -> Unit,
    onSave: (AttachmentRef) -> Unit,
) {
    when (ref) {
        is AttachmentRef.Alternatives -> AlternativesRow(ref, busy, onOpen, onSave)
        else -> AttachmentEntry(ref, origin = null, busy = ref.stableKey() in busy, onOpen = onOpen, onSave = onSave)
    }
}

@Composable
private fun AlternativesRow(
    group: AttachmentRef.Alternatives,
    busy: Set<String>,
    onOpen: (AttachmentRef) -> Unit,
    onSave: (AttachmentRef) -> Unit,
) {
    var expanded by rememberSaveable(group.stableKey()) { mutableStateOf(false) }
    val stateLabel = stringResource(if (expanded) R.string.state_expanded else R.string.state_collapsed)
    OutlinedCard(
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .clickable(role = Role.Button) { expanded = !expanded }
                .semantics { stateDescription = stateLabel }
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(painterResource(R.drawable.ic_attachment), contentDescription = null)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(group.label, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
                Text(
                    stringResource(R.string.attachment_alternatives, group.entries.size),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Icon(
                painterResource(if (expanded) R.drawable.ic_expand_less else R.drawable.ic_expand_more),
                contentDescription = null,
            )
        }
        if (expanded) {
            group.entries.forEach { entry ->
                val origin = if (entry is AttachmentRef.Remote) R.string.attachment_origin_remote else R.string.attachment_origin_embedded
                AttachmentEntry(entry, origin, entry.stableKey() in busy, onOpen, onSave, outlined = false)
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
    outlined: Boolean = true,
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
    val content: @Composable () -> Unit = {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp)
                .testTag("attachment-row"),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(painterResource(R.drawable.ic_attachment), contentDescription = null)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(name, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
                Text(details, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (busy) {
                Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                }
            } else {
                IconButton(onClick = { onOpen(ref) }) {
                    Icon(painterResource(R.drawable.ic_open_in_new), stringResource(R.string.attachment_open, name))
                }
                IconButton(onClick = { onSave(ref) }) {
                    Icon(painterResource(R.drawable.ic_download), stringResource(R.string.attachment_save, name))
                }
            }
        }
    }
    if (outlined) {
        OutlinedCard(
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
        ) { content() }
    } else {
        content()
    }
}
