package moe.flinty.oamail.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.ListItemColors
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlin.math.abs
import moe.flinty.oamail.R
import moe.flinty.oamail.ui.settings.SettingsPage
import moe.flinty.oamail.ui.settings.rememberSettingsSurfaceColors
import moe.flinty.oamail.ui.settings.settingsRowColors
import moe.flinty.oamail.ui.theme.OAMailTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SettingsColorsUiTest {
    @get:Rule
    val rule = createComposeRule()

    @Test
    fun settingsRowColorsKeepContainerColorWhenDisabled() {
        var transparentColors: ListItemColors? = null
        var cardColors: ListItemColors? = null
        var expectedCard: Color? = null

        rule.setContent {
            OAMailTheme(darkTheme = false, dynamicColor = false) {
                expectedCard = rememberSettingsSurfaceColors().card
                transparentColors = settingsRowColors(containerColor = Color.Transparent)
                cardColors = settingsRowColors()
            }
        }
        rule.waitForIdle()

        assertEquals(Color.Transparent, transparentColors!!.disabledContainerColor)
        assertEquals(expectedCard, cardColors!!.disabledContainerColor)
    }

    @Test
    fun settingsPageTopAppBarTransitionsToScrolledColorWhenScrolled() {
        var restingColor = Color.Unspecified
        var scrolledColor = Color.Unspecified

        rule.setContent {
            OAMailTheme(darkTheme = false, dynamicColor = false) {
                restingColor = rememberSettingsSurfaceColors().canvas
                scrolledColor = MaterialTheme.colorScheme.surfaceContainerHigh
                SettingsPage(
                    titleRes = R.string.settings_prefetch,
                    onBack = {},
                    events = null,
                ) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(1800.dp)
                            .testTag("settings-scroll-body"),
                    )
                }
            }
        }
        rule.waitForIdle()

        val titleBounds = rule.onNodeWithText("自动预取").fetchSemanticsNode().boundsInRoot
        val sampleY = titleBounds.center.y.toInt()

        val beforeMap = rule.onRoot().captureToImage().toPixelMap()
        val beforePixel = beforeMap[beforeMap.width - 24, sampleY]
        assertColorClose("Resting TopAppBar should match settings canvas", restingColor, beforePixel)

        rule.onNodeWithTag("settings-scroll-body").performTouchInput { swipeUp() }
        rule.waitForIdle()

        val afterMap = rule.onRoot().captureToImage().toPixelMap()
        val afterPixel = afterMap[afterMap.width - 24, sampleY]
        assertColorClose("Scrolled TopAppBar should transition to surfaceContainerHigh", scrolledColor, afterPixel)
    }

    private fun assertColorClose(message: String, expected: Color, actual: Color) {
        val e = expected.toArgb()
        val a = actual.toArgb()
        val dr = abs(((e shr 16) and 0xFF) - ((a shr 16) and 0xFF))
        val dg = abs(((e shr 8) and 0xFF) - ((a shr 8) and 0xFF))
        val db = abs((e and 0xFF) - (a and 0xFF))
        assertTrue(
            "$message: expected=#${e.toUInt().toString(16)} actual=#${a.toUInt().toString(16)} (diff=$dr,$dg,$db)",
            dr <= 2 && dg <= 2 && db <= 2,
        )
    }
}
