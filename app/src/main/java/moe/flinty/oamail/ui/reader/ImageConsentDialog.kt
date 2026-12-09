package moe.flinty.oamail.ui.reader

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import moe.flinty.oamail.R

/**
 * Persistent consent for one exact, normalized sender address. Explains what image requests
 * reveal and that From can be forged; there is no domain-wide variant.
 */
@Composable
fun ImageConsentDialog(
    address: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.image_consent_title)) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(stringResource(R.string.image_consent_address_label), style = MaterialTheme.typography.labelLarge)
                Text(
                    address,
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.testTag("image-consent-address"),
                )
                Text(stringResource(R.string.image_consent_body))
            }
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                shapes = ButtonDefaults.shapes(),
            ) { Text(stringResource(R.string.image_consent_confirm)) }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                shapes = ButtonDefaults.shapes(),
            ) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

/** Lightweight banner above the body while external images are blocked. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun BlockedImagesBanner(
    canAllowSender: Boolean,
    onShowOnce: () -> Unit,
    onAllowSender: () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
            Text(
                stringResource(R.string.images_blocked),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary,
            )
            Text(
                stringResource(R.string.images_https_only),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(
                    onClick = onShowOnce,
                    shapes = ButtonDefaults.shapes(),
                ) { Text(stringResource(R.string.images_show_once)) }
                if (canAllowSender) {
                    TextButton(
                        onClick = onAllowSender,
                        shapes = ButtonDefaults.shapes(),
                    ) { Text(stringResource(R.string.images_allow_sender)) }
                }
            }
            if (!canAllowSender) {
                Text(
                    stringResource(R.string.images_no_unique_sender),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
