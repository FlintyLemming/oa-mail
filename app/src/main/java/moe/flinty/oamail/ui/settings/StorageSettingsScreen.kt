package moe.flinty.oamail.ui.settings

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import moe.flinty.oamail.R
import moe.flinty.oamail.cache.MIB
import moe.flinty.oamail.ui.formatBytes

private enum class StorageDialog { LIMIT, CLEAR_ATTACHMENTS, CLEAR_ALL }

@Composable
fun StorageSettingsScreen(viewModel: SettingsViewModel, onBack: () -> Unit) {
    val resources = LocalResources.current
    val storage by viewModel.storage.collectAsStateWithLifecycle()
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    var dialog by rememberSaveable { mutableStateOf<StorageDialog?>(null) }
    var limitInput by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(viewModel) { viewModel.refreshUsage() }

    SettingsPage(SettingCategory.STORAGE.titleRes, onBack, viewModel.events) {
        Card(
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            ),
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 16.dp),
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val usage = storage.usage
                if (usage == null) {
                    Text(stringResource(R.string.storage_loading))
                } else {
                    Text(
                        stringResource(R.string.storage_used, formatBytes(resources, usage.usedBytes), formatBytes(resources, usage.limit)),
                        style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier.testTag("storage-used"),
                    )
                    val targetProgress = if (usage.limit > 0) (usage.usedBytes.toFloat() / usage.limit).coerceIn(0f, 1f) else 0f
                    val animatedProgress by animateFloatAsState(
                        targetValue = targetProgress,
                        animationSpec = MaterialTheme.motionScheme.defaultSpatialSpec(),
                        label = "storage-usage-progress",
                    )
                    LinearProgressIndicator(
                        progress = { animatedProgress },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(stringResource(R.string.storage_database, formatBytes(resources, usage.database)), style = MaterialTheme.typography.bodySmall)
                    Text(stringResource(R.string.storage_content, formatBytes(resources, usage.content)), style = MaterialTheme.typography.bodySmall)
                    Text(stringResource(R.string.storage_temporary, formatBytes(resources, usage.temporary)), style = MaterialTheme.typography.bodySmall)
                }
                Text(stringResource(R.string.storage_units_note), style = MaterialTheme.typography.bodySmall)
                Text(stringResource(R.string.storage_user_state_note), style = MaterialTheme.typography.bodySmall)
            }
        }
        val motionScheme = MaterialTheme.motionScheme
        AnimatedVisibility(
            visible = storage.busy,
            enter = expandVertically(animationSpec = motionScheme.fastSpatialSpec()) +
                fadeIn(animationSpec = motionScheme.fastEffectsSpec()),
            exit = shrinkVertically(animationSpec = motionScheme.fastSpatialSpec()) +
                fadeOut(animationSpec = motionScheme.fastEffectsSpec()),
        ) {
            LinearProgressIndicator(Modifier.fillMaxWidth().padding(bottom = 8.dp))
        }
        SettingsGroup {
            ActionRow(
                stringResource(R.string.settings_item_cache_limit),
                settings?.cacheLimitBytes?.let { stringResource(R.string.storage_limit_value, it / MIB) },
                settingsGroupShapes(0, 3),
            ) {
                if (!storage.busy) {
                    limitInput = settings?.cacheLimitBytes?.let { (it / MIB).toString() }.orEmpty()
                    viewModel.clearLimitError()
                    dialog = StorageDialog.LIMIT
                }
            }
            ActionRow(
                stringResource(R.string.settings_item_clear_attachments),
                stringResource(R.string.settings_item_clear_attachments_desc),
                settingsGroupShapes(1, 3),
            ) { if (!storage.busy) dialog = StorageDialog.CLEAR_ATTACHMENTS }
            ActionRow(
                stringResource(R.string.settings_item_clear_all),
                stringResource(R.string.settings_item_clear_all_desc),
                settingsGroupShapes(2, 3),
            ) { if (!storage.busy) dialog = StorageDialog.CLEAR_ALL }
        }
        Spacer(Modifier.height(16.dp))
    }

    when (dialog) {
        StorageDialog.LIMIT -> AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text(stringResource(R.string.settings_item_cache_limit)) },
            text = {
                OutlinedTextField(
                    value = limitInput,
                    onValueChange = {
                        limitInput = it
                        viewModel.clearLimitError()
                    },
                    label = { Text(stringResource(R.string.storage_limit_input)) },
                    supportingText = {
                        Text(stringResource(storage.limitInputError ?: R.string.storage_limit_input_hint))
                    },
                    isError = storage.limitInputError != null,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.testTag("storage-limit-input"),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        dialog = null
                        viewModel.requestLimitChange(limitInput)
                    },
                    shapes = ButtonDefaults.shapes(),
                ) { Text(stringResource(R.string.action_next)) }
            },
            dismissButton = {
                TextButton(onClick = { dialog = null }, shapes = ButtonDefaults.shapes()) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
        StorageDialog.CLEAR_ATTACHMENTS -> ConfirmDialog(
            title = stringResource(R.string.settings_item_clear_attachments),
            body = stringResource(R.string.storage_clear_attachments_body),
            confirm = stringResource(R.string.action_clear),
            onConfirm = {
                dialog = null
                viewModel.clearAttachments()
            },
            onDismiss = { dialog = null },
        )
        StorageDialog.CLEAR_ALL -> ConfirmDialog(
            title = stringResource(R.string.settings_item_clear_all),
            body = stringResource(R.string.storage_clear_all_body),
            confirm = stringResource(R.string.action_clear),
            onConfirm = {
                dialog = null
                viewModel.clearMailCache()
            },
            onDismiss = { dialog = null },
        )
        null -> Unit
    }

    // Shown again when the limit input was rejected, so the error is visible next to the field.
    LaunchedEffect(storage.limitInputError) {
        if (storage.limitInputError != null && dialog == null) dialog = StorageDialog.LIMIT
    }

    storage.confirmation?.let { confirmation ->
        ConfirmDialog(
            title = stringResource(if (confirmation.repeated) R.string.storage_limit_reconfirm_title else R.string.storage_limit_confirm_title),
            body = stringResource(
                R.string.storage_limit_confirm_body,
                confirmation.preview.requestedBytes / MIB,
                SettingsViewModel.bytesInMb(confirmation.preview.reclaimBytes),
            ),
            confirm = stringResource(R.string.action_apply),
            onConfirm = viewModel::confirmLimitChange,
            onDismiss = viewModel::cancelLimitChange,
        )
    }
}

@Composable
internal fun ConfirmDialog(
    title: String,
    body: String,
    confirm: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(body) },
        confirmButton = {
            TextButton(onClick = onConfirm, shapes = ButtonDefaults.shapes()) { Text(confirm) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, shapes = ButtonDefaults.shapes()) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}
