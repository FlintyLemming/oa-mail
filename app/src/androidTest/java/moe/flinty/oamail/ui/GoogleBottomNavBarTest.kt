package moe.flinty.oamail.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.test.ext.junit.runners.AndroidJUnit4
import moe.flinty.oamail.R
import moe.flinty.oamail.ui.theme.OAMailTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class GoogleBottomNavBarTest {
    @get:Rule
    val rule = createComposeRule()

    private fun twoTabItems(
        mailLabel: String = "邮件",
        settingsLabel: String = "设置",
    ) = listOf(
        GoogleNavBarItem(iconRes = R.drawable.ic_mail, label = mailLabel),
        GoogleNavBarItem(iconRes = R.drawable.ic_settings, label = settingsLabel),
    )

    @Test
    fun twoTabPillIsCompactCenteredAndMeetsTouchTargets() {
        rule.setContent {
            OAMailTheme(darkTheme = false, dynamicColor = false) {
                Box(Modifier.width(400.dp).fillMaxHeight()) {
                    GoogleBottomNavBar(
                        items = twoTabItems(),
                        selectedIndex = 0,
                        onTabChange = {},
                        modifier = Modifier.align(Alignment.BottomCenter),
                    )
                }
            }
        }

        val barBounds = rule.onNodeWithTag("google-bottom-nav-bar").getUnclippedBoundsInRoot()
        assertTrue("2-tab floating pill should be visibly narrower than full width, was ${barBounds.width}", barBounds.width < 250.dp)
        assertTrue("2-tab floating pill height should stay near 64dp, was ${barBounds.height}", barBounds.height in 60.dp..68.dp)
        // Centered horizontally inside 400.dp box.
        val center = (barBounds.left + barBounds.right) / 2
        assertTrue("floating pill should be centered near 200dp, was $center", center in 196.dp..204.dp)

        // Active tab is expanded; inactive tab is collapsed icon-only yet still >= 48dp touch target.
        val mailTab = rule.onNodeWithTag("google-bottom-nav-tab-0")
        val settingsTab = rule.onNodeWithTag("google-bottom-nav-tab-1")
        mailTab.assertIsSelected().assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
        settingsTab.assertIsNotSelected().assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
        assertTrue(
            "active tab should be wider than inactive icon-only tab",
            mailTab.getUnclippedBoundsInRoot().width > settingsTab.getUnclippedBoundsInRoot().width + 20.dp,
        )

        // Inactive tab text remains discoverable in both merged and unmerged semantics trees.
        rule.onNodeWithText("邮件").assertExists()
        rule.onNodeWithText("设置").assertExists()
        rule.onNodeWithText("设置", useUnmergedTree = true).assertExists()
    }

    @Test
    fun switchingAndReselectingFiresCallbacksAndHaptics() {
        var selected by mutableIntStateOf(0)
        val changes = mutableListOf<Int>()
        val reselects = mutableListOf<Int>()
        val haptics = mutableListOf<HapticFeedbackType>()
        val fakeHaptic = object : HapticFeedback {
            override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) {
                haptics += hapticFeedbackType
            }
        }

        rule.setContent {
            CompositionLocalProvider(LocalHapticFeedback provides fakeHaptic) {
                OAMailTheme(darkTheme = true, dynamicColor = false) {
                    Box(Modifier.width(400.dp).fillMaxHeight()) {
                        GoogleBottomNavBar(
                            items = twoTabItems(),
                            selectedIndex = selected,
                            onTabChange = { index ->
                                changes += index
                                selected = index
                            },
                            onTabReselect = { index -> reselects += index },
                            modifier = Modifier.align(Alignment.BottomCenter),
                        )
                    }
                }
            }
        }

        rule.onNodeWithText("设置").performClick()
        rule.waitForIdle()
        assertEquals(listOf(1), changes)
        assertTrue(reselects.isEmpty())
        rule.onNodeWithTag("google-bottom-nav-tab-1").assertIsSelected()
        rule.onNodeWithTag("google-bottom-nav-tab-0").assertIsNotSelected()

        // Reselect active tab triggers onTabReselect, not onTabChange.
        rule.onNodeWithText("设置").performClick()
        rule.waitForIdle()
        assertEquals(listOf(1), changes)
        assertEquals(listOf(1), reselects)

        // Switch back to Mail tab.
        rule.onNodeWithText("邮件").performClick()
        rule.waitForIdle()
        assertEquals(listOf(1, 0), changes)
        assertEquals(3, haptics.size)
    }

    @Test
    fun englishLabelsAndLargeFontScaleStayUnclippedAndCompact() {
        var selected by mutableIntStateOf(0)
        rule.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, 2.0f)) {
                OAMailTheme(darkTheme = false, dynamicColor = false) {
                    Box(Modifier.width(360.dp).fillMaxHeight()) {
                        GoogleBottomNavBar(
                            items = twoTabItems(mailLabel = "Mail", settingsLabel = "Settings"),
                            selectedIndex = selected,
                            onTabChange = { selected = it },
                            modifier = Modifier.align(Alignment.BottomCenter),
                        )
                    }
                }
            }
        }

        rule.onNodeWithTag("google-bottom-nav-tab-0").assertHeightIsAtLeast(48.dp)
        rule.onNodeWithText("Settings").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("google-bottom-nav-tab-1").assertIsSelected().assertHeightIsAtLeast(48.dp)
        val barBounds = rule.onNodeWithTag("google-bottom-nav-bar").getUnclippedBoundsInRoot()
        assertTrue("2x font English pill must still fit inside 360dp viewport, was ${barBounds.width}", barBounds.width <= 328.dp)
    }

    @Test
    fun transparentSideMarginsPassClicksThroughWhilePillBlocksPassthrough() {
        var backgroundClicks = 0
        var tabChanges = 0
        rule.setContent {
            OAMailTheme(darkTheme = false, dynamicColor = false) {
                Box(Modifier.width(400.dp).fillMaxHeight()) {
                    Box(
                        Modifier
                            .fillMaxSize()
                            .testTag("underlying-content")
                            .clickable { backgroundClicks++ },
                    )
                    GoogleBottomNavBar(
                        items = twoTabItems(),
                        selectedIndex = 0,
                        onTabChange = { tabChanges++ },
                        modifier = Modifier.align(Alignment.BottomCenter),
                    )
                }
            }
        }

        // Tapping the exposed margin beside the compact pill reaches underlying content.
        rule.onNodeWithTag("underlying-content").performTouchInput {
            click(androidx.compose.ui.geometry.Offset(x = 20f, y = bottom - 40f))
        }
        rule.waitForIdle()
        assertEquals(1, backgroundClicks)

        // Tapping a tab triggers tab selection and does NOT leak to underlying content.
        rule.onNodeWithText("设置").performClick()
        rule.waitForIdle()
        assertEquals(1, tabChanges)
        assertEquals(1, backgroundClicks)
    }
}
