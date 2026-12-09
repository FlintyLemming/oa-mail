package moe.flinty.oamail.ui.settings

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance

/** Background/foreground pair for a circular top-level settings category icon badge. */
internal data class CategoryIconColors(
    val container: Color,
    val content: Color,
)

/**
 * Android 16 Pixel Expressive surface layering for settings screens:
 * - Light: tinted [ColorScheme.surfaceContainer] canvas with crisp [ColorScheme.surfaceContainerLowest] cards/search pill.
 * - Dark: deep [ColorScheme.surfaceContainerLowest] canvas with elevated [ColorScheme.surfaceContainer] cards and [ColorScheme.surfaceContainerHigh] search pill.
 */
internal data class SettingsSurfaceColors(
    val canvas: Color,
    val card: Color,
    val searchBar: Color,
)

/** Derives dark-theme state from the active [ColorScheme] rather than system theme so in-app theme overrides stay accurate. */
internal fun isDarkSettingsScheme(scheme: ColorScheme): Boolean = scheme.surface.luminance() < 0.5f

internal fun settingsSurfaceColors(scheme: ColorScheme): SettingsSurfaceColors {
    val dark = isDarkSettingsScheme(scheme)
    return SettingsSurfaceColors(
        canvas = if (dark) scheme.surfaceContainerLowest else scheme.surfaceContainer,
        card = if (dark) scheme.surfaceContainer else scheme.surfaceContainerLowest,
        searchBar = if (dark) scheme.surfaceContainerHigh else scheme.surfaceContainerLowest,
    )
}

@Composable
internal fun rememberSettingsSurfaceColors(): SettingsSurfaceColors =
    settingsSurfaceColors(MaterialTheme.colorScheme)

/**
 * Android 16 Pixel Expressive semantic icon badge colors for each settings category.
 * Light pairs use vibrant tonal-80 containers with deep tonal-20/30 glyphs; dark pairs use rich tonal-30
 * containers with luminous tonal-90 glyphs, all maintaining >= 4.5:1 WCAG contrast.
 */
internal fun SettingCategory.iconColors(darkTheme: Boolean): CategoryIconColors = when (this) {
    SettingCategory.CONNECTION -> if (darkTheme) {
        CategoryIconColors(container = Color(0xFF004E66), content = Color(0xFFB8EAFF))
    } else {
        CategoryIconColors(container = Color(0xFF64D5F5), content = Color(0xFF004C65))
    }
    SettingCategory.CERTIFICATE -> if (darkTheme) {
        CategoryIconColors(container = Color(0xFF0F448F), content = Color(0xFFD3E3FD))
    } else {
        CategoryIconColors(container = Color(0xFFA0C9FF), content = Color(0xFF064799))
    }
    SettingCategory.STORAGE -> if (darkTheme) {
        CategoryIconColors(container = Color(0xFF5C4300), content = Color(0xFFFFE082))
    } else {
        CategoryIconColors(container = Color(0xFFF9C900), content = Color(0xFF594500))
    }
    SettingCategory.PREFETCH -> if (darkTheme) {
        CategoryIconColors(container = Color(0xFF145328), content = Color(0xFFB9F0BA))
    } else {
        CategoryIconColors(container = Color(0xFF88D889), content = Color(0xFF145426))
    }
    SettingCategory.APPEARANCE -> if (darkTheme) {
        CategoryIconColors(container = Color(0xFF6F3814), content = Color(0xFFFFDCC2))
    } else {
        CategoryIconColors(container = Color(0xFFFFBD8C), content = Color(0xFF783E17))
    }
}

@Composable
internal fun SettingCategory.containerColors(): Pair<Color, Color> {
    val colors = iconColors(darkTheme = isDarkSettingsScheme(MaterialTheme.colorScheme))
    return colors.container to colors.content
}
