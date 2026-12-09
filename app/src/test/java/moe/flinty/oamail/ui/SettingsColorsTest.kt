package moe.flinty.oamail.ui

import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.expressiveLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import moe.flinty.oamail.ui.settings.CategoryIconColors
import moe.flinty.oamail.ui.settings.SettingCategory
import moe.flinty.oamail.ui.settings.SettingsSurfaceColors
import moe.flinty.oamail.ui.settings.iconColors
import moe.flinty.oamail.ui.settings.isDarkSettingsScheme
import moe.flinty.oamail.ui.settings.settingsSurfaceColors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsColorsTest {
    @OptIn(ExperimentalMaterial3ExpressiveApi::class)
    @Test
    fun surfaceColorsSeparateCardsFromCanvasInLightAndDarkSchemes() {
        val light = lightColorScheme()
        assertFalse(isDarkSettingsScheme(light))
        assertEquals(
            SettingsSurfaceColors(
                canvas = light.surfaceContainer,
                card = light.surfaceContainerLowest,
                searchBar = light.surfaceContainerLowest,
            ),
            settingsSurfaceColors(light),
        )

        val expressiveLight = expressiveLightColorScheme()
        assertFalse(isDarkSettingsScheme(expressiveLight))
        val expressiveSurfaces = settingsSurfaceColors(expressiveLight)
        assertEquals(expressiveLight.surfaceContainer, expressiveSurfaces.canvas)
        assertEquals(expressiveLight.surfaceContainerLowest, expressiveSurfaces.card)
        assertNotEquals(expressiveSurfaces.canvas, expressiveSurfaces.card)

        val dark = darkColorScheme()
        assertTrue(isDarkSettingsScheme(dark))
        val darkSurfaces = settingsSurfaceColors(dark)
        assertEquals(
            SettingsSurfaceColors(
                canvas = dark.surfaceContainerLowest,
                card = dark.surfaceContainer,
                searchBar = dark.surfaceContainerHigh,
            ),
            darkSurfaces,
        )
        assertNotEquals(darkSurfaces.canvas, darkSurfaces.card)
    }

    @Test
    fun categoryIconColorsMatchPixelExpressivePaletteInLightAndDark() {
        val expectedLight = mapOf(
            SettingCategory.CONNECTION to CategoryIconColors(Color(0xFF64D5F5), Color(0xFF004C65)),
            SettingCategory.CERTIFICATE to CategoryIconColors(Color(0xFFA0C9FF), Color(0xFF064799)),
            SettingCategory.STORAGE to CategoryIconColors(Color(0xFFF9C900), Color(0xFF594500)),
            SettingCategory.PREFETCH to CategoryIconColors(Color(0xFF88D889), Color(0xFF145426)),
            SettingCategory.APPEARANCE to CategoryIconColors(Color(0xFFFFBD8C), Color(0xFF783E17)),
        )
        val expectedDark = mapOf(
            SettingCategory.CONNECTION to CategoryIconColors(Color(0xFF004E66), Color(0xFFB8EAFF)),
            SettingCategory.CERTIFICATE to CategoryIconColors(Color(0xFF0F448F), Color(0xFFD3E3FD)),
            SettingCategory.STORAGE to CategoryIconColors(Color(0xFF5C4300), Color(0xFFFFE082)),
            SettingCategory.PREFETCH to CategoryIconColors(Color(0xFF145328), Color(0xFFB9F0BA)),
            SettingCategory.APPEARANCE to CategoryIconColors(Color(0xFF6F3814), Color(0xFFFFDCC2)),
        )

        SettingCategory.entries.forEach { category ->
            assertEquals(expectedLight.getValue(category), category.iconColors(darkTheme = false))
            assertEquals(expectedDark.getValue(category), category.iconColors(darkTheme = true))
        }
    }

    @Test
    fun categoryIconColorsAreDistinctAndAccessibleInBothThemes() {
        for (dark in listOf(false, true)) {
            val resolved = SettingCategory.entries.map { it to it.iconColors(darkTheme = dark) }
            assertEquals(
                "Each category should have a distinct icon badge color (dark=$dark)",
                SettingCategory.entries.size,
                resolved.map { it.second.container }.toSet().size,
            )
            resolved.forEach { (category, pair) ->
                val ratio = wcagContrastRatio(pair.container, pair.content)
                assertTrue(
                    "Contrast for $category (dark=$dark) was $ratio, expected >= 4.5",
                    ratio >= 4.5,
                )
            }
        }
    }

    private fun wcagContrastRatio(a: Color, b: Color): Double {
        val la = relativeLuminance(a)
        val lb = relativeLuminance(b)
        val lighter = max(la, lb)
        val darker = min(la, lb)
        return (lighter + 0.05) / (darker + 0.05)
    }

    private fun relativeLuminance(color: Color): Double {
        fun linear(channel: Float): Double {
            val c = channel.toDouble()
            return if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * linear(color.red) + 0.7152 * linear(color.green) + 0.0722 * linear(color.blue)
    }
}
