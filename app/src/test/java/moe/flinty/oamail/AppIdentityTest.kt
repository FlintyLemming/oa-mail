package moe.flinty.oamail

import org.junit.Assert.assertEquals
import org.junit.Test

class AppIdentityTest {
    @Test
    fun buildConfigMatchesConfiguredIdentity() {
        val expectedApplicationId = if (BuildConfig.DEBUG) {
            "moe.flinty.oamail.debug"
        } else {
            "moe.flinty.oamail"
        }
        assertEquals(expectedApplicationId, BuildConfig.APPLICATION_ID)
        assertEquals("0.1.0", BuildConfig.VERSION_NAME)
        assertEquals(1, BuildConfig.VERSION_CODE)
    }
}
