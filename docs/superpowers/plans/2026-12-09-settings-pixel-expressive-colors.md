# Settings Pixel Expressive Colors Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Update OA Mail's Settings screen and sub-pages to Android 16 Pixel Expressive surface layering, filled pill search bar, and high-contrast semantic category icon colors in both light and dark themes.

**Architecture:** Extract pure, JVM-testable color resolution (`SettingsSurfaceColors` and `CategoryIconColors`) into `SettingsColors.kt` keyed off active `ColorScheme` luminance so in-app theme overrides work identically to system theme changes. Wire those surface and badge colors into `SettingsScreen.kt`, `PrefetchSettingsScreen.kt`, and `CertificateCard` without altering navigation, validation, or accessibility semantics.

**Tech Stack:** Kotlin, Jetpack Compose, Material 3 Expressive (`androidx.compose.material3`), JUnit4.

**Spec:** `docs/superpowers/specs/2026-12-09-settings-pixel-expressive-colors-design.md`

## Global Constraints

- Preserve minSdk 24 / targetSdk 36 / dependency lockfile; add no new dependencies.
- Derive light/dark state from `ColorScheme.surface.luminance() < 0.5f` so explicit in-app Light/Dark overrides stay accurate regardless of system dark mode.
- Keep all 5 `SettingCategory` badge icon/container pairs at WCAG contrast ≥ 4.5:1 in both light and dark themes.
- Preserve `testTag("settings-search")`, `hasSetTextAction()`, and `testTag("settings-row")` semantics in `SettingsScreen.kt`.
- Keep `ConnectionScreen`'s default `CertificateCard` color (`surfaceContainerHigh`), `StorageSettingsScreen`'s `primaryContainer` card, and `AppearanceSettingsScreen`'s `ChoiceDialog` row colors unchanged.

## Review Focus

- In-app theme override (e.g., Dark `ColorScheme` while system is Light): verify `settingsSurfaceColors` and `containerColors()` derive dark mode from `MaterialTheme.colorScheme.surface.luminance()`, never `isSystemInDarkTheme()`.
- Settings search results mode (`query.isNotBlank()`): verify search result rows reuse `CategoryRow`, keeping the same Pixel badge colors and card surface as browsing mode.
- Grouped vs standalone `ToggleRow`: verify grouped `ToggleRow` in `AppearanceSettingsScreen` gets `surfaces.card` while standalone `ToggleRow` in `PrefetchSettingsScreen` remains `Color.Transparent`.
- `TopAppBar` scroll contrast on `SettingsPage`: verify resting container matches `surfaces.canvas` and `scrolledContainerColor` still distinguishes scrolled content in both light and dark themes.
- Contrast regression on any category icon badge: verify every `SettingCategory.entries` item has a unique container color and ≥ 4.5:1 WCAG contrast in both light and dark modes.

---

### Task 1: Settings Pixel Expressive Color Tokens & Surface Layering Helper

**Files:**
- Create: `app/src/main/java/moe/flinty/oamail/ui/settings/SettingsColors.kt`
- Test: `app/src/test/java/moe/flinty/oamail/ui/SettingsColorsTest.kt`

**Interfaces:**
- Consumes: `moe.flinty.oamail.ui.settings.SettingCategory` (`CONNECTION`, `CERTIFICATE`, `STORAGE`, `PREFETCH`, `APPEARANCE`), `androidx.compose.material3.ColorScheme`, `androidx.compose.ui.graphics.Color`.
- Produces:
  - `internal data class CategoryIconColors(val container: Color, val content: Color)`
  - `internal data class SettingsSurfaceColors(val canvas: Color, val card: Color, val searchBar: Color)`
  - `internal fun isDarkSettingsScheme(scheme: ColorScheme): Boolean`
  - `internal fun settingsSurfaceColors(scheme: ColorScheme): SettingsSurfaceColors`
  - `internal fun SettingCategory.iconColors(darkTheme: Boolean): CategoryIconColors`
  - `@Composable internal fun rememberSettingsSurfaceColors(): SettingsSurfaceColors`
  - `@Composable internal fun SettingCategory.containerColors(): Pair<Color, Color>`

- [ ] **Step 1: Write the failing test in `app/src/test/java/moe/flinty/oamail/ui/SettingsColorsTest.kt`**

```kotlin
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
```

- [ ] **Step 2: Run test to verify it fails**

Run: `.\gradlew.bat :app:testDebugUnitTest --tests "moe.flinty.oamail.ui.SettingsColorsTest"`
Expected: FAIL with unresolved references (`CategoryIconColors`, `SettingsSurfaceColors`, `iconColors`, `isDarkSettingsScheme`, `settingsSurfaceColors`).

- [ ] **Step 3: Implement `app/src/main/java/moe/flinty/oamail/ui/settings/SettingsColors.kt`**

Define `CategoryIconColors`, `SettingsSurfaceColors`, `isDarkSettingsScheme(scheme: ColorScheme): Boolean`, `settingsSurfaceColors(scheme: ColorScheme): SettingsSurfaceColors`, `SettingCategory.iconColors(darkTheme: Boolean): CategoryIconColors`, `rememberSettingsSurfaceColors()`, and `SettingCategory.containerColors(): Pair<Color, Color>` (removing the old `SettingCategory.containerColors()` from `SettingsScreen.kt` in the same step or keeping package-unique definition). Note: since `SettingsScreen.kt` currently declares `SettingCategory.containerColors()`, define `containerColors()` in `SettingsColors.kt` and remove the old one from `SettingsScreen.kt` cleanly so there is no overload conflict.

- [ ] **Step 4: Run test to verify it passes**

Run: `.\gradlew.bat :app:testDebugUnitTest --tests "moe.flinty.oamail.ui.SettingsColorsTest"`
Expected: PASS (3 tests passing).

- [ ] **Step 5: Commit**

```bash
git add docs/superpowers/specs/2026-12-09-settings-pixel-expressive-colors-design.md docs/superpowers/plans/2026-12-09-settings-pixel-expressive-colors.md app/src/main/java/moe/flinty/oamail/ui/settings/SettingsColors.kt app/src/main/java/moe/flinty/oamail/ui/settings/SettingsScreen.kt app/src/test/java/moe/flinty/oamail/ui/SettingsColorsTest.kt
git commit -m "feat(settings): add Pixel Expressive color palette and surface tokens"
```

---

### Task 2: Wire Pixel Expressive Surface, Card, and Search Bar Colors Into Settings Screens

**Files:**
- Modify: `app/src/main/java/moe/flinty/oamail/ui/settings/SettingsScreen.kt`
- Modify: `app/src/main/java/moe/flinty/oamail/ui/settings/PrefetchSettingsScreen.kt`
- Modify: `app/src/main/java/moe/flinty/oamail/ui/connection/ConnectionScreen.kt`

**Interfaces:**
- Consumes: `rememberSettingsSurfaceColors()`, `SettingCategory.containerColors()` from Task 1 (`SettingsColors.kt`).
- Produces:
  - Updated `SettingsRoute`: `Scaffold(containerColor = surfaces.canvas)`, filled pill `OutlinedTextField` using `surfaces.searchBar` with transparent unfocused border & `primary` focused border, `CategoryRow` using `settingsRowColors()` (`surfaces.card`).
  - Updated `SettingsPage`: `Scaffold(containerColor = surfaces.canvas)` and `TopAppBar(colors = TopAppBarDefaults.topAppBarColors(containerColor = surfaces.canvas, scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh))`.
  - Updated `settingsRowColors(containerColor: Color = rememberSettingsSurfaceColors().card)`.
  - Updated `CertificateCard(summary: CertificateUi?, containerColor: Color = MaterialTheme.colorScheme.surfaceContainerHigh)` in `ConnectionScreen.kt`, with `CertificateSettingsPage` passing `rememberSettingsSurfaceColors().card`.
  - Updated `PrefetchSettingsScreen.kt`: grouped `ToggleRow` uses `rememberSettingsSurfaceColors().card`; status `Card` uses `rememberSettingsSurfaceColors().card`.

- [ ] **Step 1: Update `SettingsScreen.kt`, `PrefetchSettingsScreen.kt`, and `ConnectionScreen.kt`**

Apply the exact color wiring listed in the Interfaces block above while keeping all existing layouts, shapes, spacing, semantics, and `testTag` values intact.

- [ ] **Step 2: Run full JVM unit test suite**

Run: `.\gradlew.bat :app:testDebugUnitTest`
Expected: PASS (0 failures).

- [ ] **Step 3: Compile Android instrumentation tests and assemble debug APK**

Run: `.\gradlew.bat :app:compileDebugAndroidTestKotlin :app:assembleDebug`
Expected: BUILD SUCCESSFUL (exit code 0).

- [ ] **Step 4: Commit**

```bash
git add app/src/main/java/moe/flinty/oamail/ui/settings/SettingsScreen.kt app/src/main/java/moe/flinty/oamail/ui/settings/PrefetchSettingsScreen.kt app/src/main/java/moe/flinty/oamail/ui/connection/ConnectionScreen.kt
git commit -m "style(settings): apply Pixel Expressive surface, card, and search bar colors"
```
