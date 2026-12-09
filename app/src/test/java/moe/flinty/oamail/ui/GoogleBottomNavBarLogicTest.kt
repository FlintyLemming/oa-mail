package moe.flinty.oamail.ui

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GoogleBottomNavBarLogicTest {

    @Test
    fun reserveHeightMatchesMdboxBottomClearanceContract() {
        assertEquals(84.dp, GoogleBottomNavBarDefaults.reserveHeight(0.dp))
        assertEquals(84.dp, GoogleBottomNavBarDefaults.reserveHeight(8.dp))
        assertEquals(84.dp, GoogleBottomNavBarDefaults.reserveHeight(12.dp))
        assertEquals(96.dp, GoogleBottomNavBarDefaults.reserveHeight(24.dp))
        assertEquals(120.dp, GoogleBottomNavBarDefaults.reserveHeight(48.dp))
    }

    @Test
    fun widthFactorSumIsConstantOneAcrossTabSwitch() {
        assertEquals(0f, gButtonWidthFactor(0f, expanding = true), 1e-5f)
        assertEquals(1f, gButtonWidthFactor(1f, expanding = true), 1e-5f)
        assertEquals(0f, gButtonWidthFactor(0f, expanding = false), 1e-5f)
        assertEquals(1f, gButtonWidthFactor(1f, expanding = false), 1e-5f)

        for (step in 0..20) {
            val u = step / 20f
            val sum = gButtonWidthFactor(u, expanding = true) + gButtonWidthFactor(1f - u, expanding = false)
            assertEquals("expanding($u) + collapsing(${1f - u}) must remain 1.0", 1f, sum, 1e-4f)
        }
    }

    @Test
    fun collapsingLabelFadesOutRapidlyLikeGButton() {
        assertEquals(0f, gButtonLabelAlpha(0f, expanding = true), 1e-5f)
        assertEquals(1f, gButtonLabelAlpha(1f, expanding = true), 1e-5f)
        assertEquals(0f, gButtonLabelAlpha(0f, expanding = false), 1e-5f)
        assertEquals(1f, gButtonLabelAlpha(1f, expanding = false), 1e-5f)

        // GButton uses pow(value, 13) when collapsing so text vanishes before the pill shrinks.
        assertTrue(gButtonLabelAlpha(0.8f, expanding = false) < 0.06f)
        assertTrue(gButtonLabelAlpha(0.5f, expanding = false) < 0.001f)
        // Expanding uses easeIn: still below linear at midpoint.
        assertTrue(gButtonLabelAlpha(0.5f, expanding = true) < 0.5f)
    }

    @Test
    fun secondaryAnimationCurvesRespectEndpoints() {
        assertEquals(0f, gButtonIconColorFraction(0f, expanding = true), 1e-5f)
        assertEquals(1f, gButtonIconColorFraction(1f, expanding = true), 1e-5f)
        assertEquals(0f, gButtonIconColorFraction(0f, expanding = false), 1e-5f)
        assertEquals(1f, gButtonIconColorFraction(1f, expanding = false), 1e-5f)
        assertEquals(0f, gButtonBackgroundFraction(0f), 1e-5f)
        assertEquals(1f, gButtonBackgroundFraction(1f), 1e-5f)
        assertEquals(0f, gButtonLabelSlideFraction(0f), 1e-5f)
        assertEquals(1f, gButtonLabelSlideFraction(1f), 1e-5f)
    }
}
