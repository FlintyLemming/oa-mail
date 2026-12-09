package moe.flinty.oamail.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ListItemShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import moe.flinty.oamail.R
import moe.flinty.oamail.prefetch.PauseReason
import moe.flinty.oamail.ui.formatFullTime

@Composable
fun PrefetchSettingsScreen(viewModel: SettingsViewModel, onBack: () -> Unit) {
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val status by viewModel.prefetchStatus.collectAsStateWithLifecycle()
    val errors by viewModel.prefetchErrors.collectAsStateWithLifecycle()
    val policy = settings?.prefetch

    SettingsPage(SettingCategory.PREFETCH.titleRes, onBack, viewModel.events) {
        if (policy == null) {
            Text(stringResource(R.string.storage_loading))
            return@SettingsPage
        }
        var enabled by rememberSaveable(policy) { mutableStateOf(policy.enabled) }
        var days by rememberSaveable(policy) { mutableStateOf(policy.days.toString()) }
        var count by rememberSaveable(policy) { mutableStateOf(policy.count.toString()) }
        var size by rememberSaveable(policy) { mutableStateOf(policy.maxMimeMb.toString()) }
        var wifiOnly by rememberSaveable(policy) { mutableStateOf(policy.wifiOnly) }
        var interval by rememberSaveable(policy) { mutableStateOf(policy.intervalMinutes.toString()) }

        ToggleRow(
            title = stringResource(R.string.settings_item_prefetch_enabled),
            description = stringResource(R.string.prefetch_enabled_hint),
            checked = enabled,
            onChange = { enabled = it },
        )
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            NumberField(days, { days = it }, R.string.settings_item_prefetch_days, R.string.prefetch_days_hint, errors.days, enabled, "prefetch-days")
            NumberField(count, { count = it }, R.string.settings_item_prefetch_count, R.string.prefetch_count_hint, errors.count, enabled, "prefetch-count")
            NumberField(size, { size = it }, R.string.settings_item_prefetch_size, R.string.prefetch_size_hint, errors.maxMimeMb, enabled, "prefetch-size")
            NumberField(
                interval,
                { interval = it },
                R.string.settings_item_prefetch_interval,
                R.string.prefetch_interval_hint,
                errors.intervalMinutes,
                enabled,
                "prefetch-interval",
            )
        }
        ToggleRow(
            title = stringResource(R.string.prefetch_wifi_only),
            description = stringResource(R.string.prefetch_wifi_only_hint),
            checked = wifiOnly,
            enabled = enabled,
            onChange = { wifiOnly = it },
        )
        Button(
            onClick = { viewModel.savePrefetch(PrefetchForm(enabled, days, count, size, wifiOnly, interval)) },
            shapes = ButtonDefaults.shapes(),
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 8.dp),
        ) { Text(stringResource(R.string.action_save)) }

        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(R.string.prefetch_status_title), style = MaterialTheme.typography.titleSmall)
                val result = status?.result
                Text(
                    stringResource(
                        R.string.prefetch_last_success,
                        formatFullTime(result?.lastSuccess) ?: stringResource(R.string.prefetch_never),
                    ),
                    style = MaterialTheme.typography.bodySmall,
                )
                if (result != null) {
                    Text(
                        stringResource(R.string.prefetch_counts, result.completed, result.skipped, result.failed),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    if (result.pauseReason != PauseReason.NONE) {
                        Text(
                            stringResource(R.string.prefetch_paused, stringResource(result.pauseReason.labelRes())),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        Text(
            stringResource(R.string.prefetch_audit_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
internal fun ToggleRow(
    title: String,
    description: String?,
    checked: Boolean,
    enabled: Boolean = true,
    shapes: ListItemShapes? = null,
    onChange: (Boolean) -> Unit,
) {
    val grouped = shapes != null
    SegmentedListItem(
        onClick = { onChange(!checked) },
        shapes = shapes ?: standaloneListItemShapes(),
        enabled = enabled,
        colors = settingsRowColors(
            containerColor = if (grouped) MaterialTheme.colorScheme.surfaceContainerLow else Color.Transparent,
        ),
        contentPadding = PaddingValues(horizontal = if (grouped) 16.dp else 4.dp, vertical = 10.dp),
        modifier = Modifier
            .fillMaxWidth()
            .semantics {
                role = Role.Switch
                toggleableState = ToggleableState(checked)
            },
        supportingContent = if (description != null) {
            { Text(description, style = MaterialTheme.typography.bodySmall) }
        } else {
            null
        },
        trailingContent = {
            Switch(checked = checked, onCheckedChange = null, enabled = enabled)
        },
    ) {
        Text(title, style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
private fun NumberField(
    value: String,
    onChange: (String) -> Unit,
    label: Int,
    hint: Int,
    error: Int?,
    enabled: Boolean,
    tag: String,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        enabled = enabled,
        label = { Text(stringResource(label)) },
        supportingText = { Text(stringResource(error ?: hint)) },
        isError = error != null,
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = Modifier
            .fillMaxWidth()
            .testTag(tag),
    )
}

private fun PauseReason.labelRes(): Int = when (this) {
    PauseReason.DISABLED -> R.string.pause_disabled
    PauseReason.NETWORK -> R.string.pause_network
    PauseReason.BATTERY -> R.string.pause_battery
    PauseReason.STORAGE -> R.string.pause_storage
    PauseReason.BUDGET -> R.string.pause_budget
    PauseReason.AUTHENTICATION -> R.string.pause_authentication
    PauseReason.CERTIFICATE -> R.string.pause_certificate
    PauseReason.PARTIAL_SOURCES -> R.string.pause_partial_sources
    PauseReason.SETTINGS_CHANGED -> R.string.pause_settings_changed
    PauseReason.NONE -> R.string.pause_none
}
