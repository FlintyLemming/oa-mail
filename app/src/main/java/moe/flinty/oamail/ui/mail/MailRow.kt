package moe.flinty.oamail.ui.mail

import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import moe.flinty.oamail.R
import moe.flinty.oamail.core.AttachmentPresence
import moe.flinty.oamail.core.ReadStatus
import moe.flinty.oamail.mail.MailSummary
import moe.flinty.oamail.state.ReadingDensity
import moe.flinty.oamail.ui.formatListTime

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
) {
    val resources = LocalResources.current
    val unread = item.read == ReadStatus.UNREAD
    val canMark = unread && markReadEnabled
    val weight = if (unread) FontWeight.Bold else FontWeight.Normal
    val comfortable = density == ReadingDensity.COMFORTABLE
    val mail = item.mail
    val sender = mail.senderName?.takeIf { it.isNotBlank() }
        ?: mail.senderAddress?.takeIf { it.isNotBlank() }
        ?: stringResource(R.string.mail_unknown_sender)
    val subject = mail.subject?.takeIf { it.isNotBlank() } ?: stringResource(R.string.mail_no_subject)
    val timeLabel = remember(mail.sentAt, resources) { formatListTime(resources, mail.sentAt) }
    val markReadLabel = stringResource(R.string.mail_action_mark_read)
    val openLabel = stringResource(R.string.mail_action_open)
    val readState = stringResource(
        when (item.read) {
            ReadStatus.UNREAD -> R.string.mail_state_unread
            ReadStatus.READ -> R.string.mail_state_read
            ReadStatus.UNKNOWN -> R.string.mail_state_unknown
        },
    )
    val attachmentUnknown = stringResource(R.string.mail_attachment_unknown)
    val state = if (mail.attachments == AttachmentPresence.UNKNOWN) "$readState，$attachmentUnknown" else readState

    MarkReadSwipeBox(canMark = canMark, onMarkRead = onMarkRead, modifier = modifier) { offsetModifier ->
        Row(
            offsetModifier
                .testTag("mail-row")
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .background(MaterialTheme.colorScheme.surface)
                .clickable(onClickLabel = openLabel, onClick = onOpen)
                .semantics(mergeDescendants = true) {
                    stateDescription = state
                    if (canMark) {
                        customActions = listOf(
                            CustomAccessibilityAction(markReadLabel) {
                                onMarkRead()
                                true
                            },
                        )
                    }
                }
                .padding(horizontal = 16.dp, vertical = if (comfortable) 14.dp else 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (unread) {
                        Box(
                            Modifier
                                .size(8.dp)
                                .background(MaterialTheme.colorScheme.primary, CircleShape),
                        )
                        Spacer(Modifier.width(6.dp))
                    }
                    Text(
                        sender,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = weight,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        timeLabel,
                        maxLines = 1,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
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
                    Spacer(Modifier.size(4.dp))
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
