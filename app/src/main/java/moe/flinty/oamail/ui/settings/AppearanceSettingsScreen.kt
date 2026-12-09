package moe.flinty.oamail.ui.settings

import android.os.Build
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import moe.flinty.oamail.R
import moe.flinty.oamail.state.Appearance
import moe.flinty.oamail.state.ReadingDensity
import moe.flinty.oamail.state.ThemeMode

private enum class AppearanceDialog { THEME, DENSITY }

@Composable
fun AppearanceSettingsScreen(viewModel: SettingsViewModel, onBack: () -> Unit, onImagePermissions: () -> Unit) {
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val allowed by viewModel.allowedSenders.collectAsStateWithLifecycle()
    var dialog by rememberSaveable { mutableStateOf<AppearanceDialog?>(null) }
    val appearance = settings?.appearance ?: Appearance()

    SettingsPage(SettingCategory.APPEARANCE.titleRes, onBack, viewModel.events) {
        SettingsGroup {
            ActionRow(
                stringResource(R.string.settings_item_theme),
                stringResource(appearance.theme.labelRes()),
                groupShape(0, 3),
            ) { dialog = AppearanceDialog.THEME }
            ActionRow(
                stringResource(R.string.settings_item_density),
                stringResource(appearance.density.labelRes()),
                groupShape(1, 3),
            ) { dialog = AppearanceDialog.DENSITY }
            ToggleRow(
                title = stringResource(R.string.settings_item_dynamic_color),
                description = stringResource(
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) R.string.dynamic_color_hint else R.string.dynamic_color_unsupported,
                ),
                checked = appearance.dynamicColor,
                shape = groupShape(2, 3),
                onChange = { viewModel.updateAppearance(appearance.copy(dynamicColor = it)) },
            )
        }
        SettingsGroup {
            ActionRow(
                stringResource(R.string.settings_item_images),
                pluralStringResource(R.plurals.images_allowed_count, allowed.size, allowed.size),
                groupShape(0, 1),
                onImagePermissions,
            )
        }
    }

    when (dialog) {
        AppearanceDialog.THEME -> ChoiceDialog(
            title = stringResource(R.string.settings_item_theme),
            options = ThemeMode.entries.map { it to stringResource(it.labelRes()) },
            selected = appearance.theme,
            onSelect = {
                dialog = null
                viewModel.updateAppearance(appearance.copy(theme = it))
            },
            onDismiss = { dialog = null },
        )
        AppearanceDialog.DENSITY -> ChoiceDialog(
            title = stringResource(R.string.settings_item_density),
            options = ReadingDensity.entries.map { it to stringResource(it.labelRes()) },
            selected = appearance.density,
            onSelect = {
                dialog = null
                viewModel.updateAppearance(appearance.copy(density = it))
            },
            onDismiss = { dialog = null },
        )
        null -> Unit
    }
}

@Composable
private fun <T> ChoiceDialog(
    title: String,
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.selectableGroup()) {
                options.forEach { (value, label) ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .selectable(selected = value == selected, role = Role.RadioButton, onClick = { onSelect(value) }),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = value == selected, onClick = null)
                        Spacer(Modifier.width(12.dp))
                        Text(label, style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}

internal fun ThemeMode.labelRes(): Int = when (this) {
    ThemeMode.SYSTEM -> R.string.theme_system
    ThemeMode.LIGHT -> R.string.theme_light
    ThemeMode.DARK -> R.string.theme_dark
}

internal fun ReadingDensity.labelRes(): Int = when (this) {
    ReadingDensity.COMPACT -> R.string.density_compact
    ReadingDensity.COMFORTABLE -> R.string.density_comfortable
}
