package moe.flinty.oamail.ui.settings

import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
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
                settingsGroupShapes(0, 3),
            ) { dialog = AppearanceDialog.THEME }
            ActionRow(
                stringResource(R.string.settings_item_density),
                stringResource(appearance.density.labelRes()),
                settingsGroupShapes(1, 3),
            ) { dialog = AppearanceDialog.DENSITY }
            ToggleRow(
                title = stringResource(R.string.settings_item_dynamic_color),
                description = stringResource(
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) R.string.dynamic_color_hint else R.string.dynamic_color_unsupported,
                ),
                checked = appearance.dynamicColor,
                shapes = settingsGroupShapes(2, 3),
                onChange = { viewModel.updateAppearance(appearance.copy(dynamicColor = it)) },
            )
        }
        SettingsGroup {
            ActionRow(
                stringResource(R.string.settings_item_images),
                pluralStringResource(R.plurals.images_allowed_count, allowed.size, allowed.size),
                settingsGroupShapes(0, 1),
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
            Column(
                Modifier.selectableGroup(),
                verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
            ) {
                options.forEachIndexed { index, (value, label) ->
                    val isSelected = value == selected
                    SegmentedListItem(
                        selected = isSelected,
                        onClick = { onSelect(value) },
                        shapes = settingsGroupShapes(index, options.size),
                        colors = ListItemDefaults.segmentedColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                            contentColor = MaterialTheme.colorScheme.onSurface,
                            selectedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
                            selectedContentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        ),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                        leadingContent = { RadioButton(selected = isSelected, onClick = null) },
                    ) {
                        Text(label, style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss, shapes = ButtonDefaults.shapes()) {
                Text(stringResource(R.string.action_cancel))
            }
        },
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
