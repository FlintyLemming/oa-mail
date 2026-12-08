package moe.flinty.oamail.core

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import moe.flinty.oamail.MainActivity
import moe.flinty.oamail.OAMailApplication
import moe.flinty.oamail.R
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ApplicationSmokeTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    @Test
    fun applicationCreatesContainer() {
        val application = ApplicationProvider.getApplicationContext<Application>()
        assertTrue(application is OAMailApplication)
        val container = (application as OAMailApplication).container
        assertSame(application, container.applicationContext)
        assertTrue(container.applicationScope.isActive)
    }

    @Test
    fun sqlCipherNativeLibraryLoads() {
        System.loadLibrary("sqlcipher")
    }

    @Test
    fun backupAndDeviceTransferAreDisabledInManifest() {
        val application = ApplicationProvider.getApplicationContext<Application>()
        val flags = application.applicationInfo.flags
        assertTrue("allowBackup must be false", (flags and android.content.pm.ApplicationInfo.FLAG_ALLOW_BACKUP) == 0)
        val rulesResId = application.resources.getIdentifier("data_extraction_rules", "xml", application.packageName)
        assertTrue("data_extraction_rules.xml must be packaged for Android 12+ D2D backup exclusion", rulesResId != 0)
    }

    @Test
    fun placeholderStillLaunchesWithApplicationContext() {
        val application = ApplicationProvider.getApplicationContext<Application>()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                assertSame(application, activity.application)
                val container = AppContainer(activity)
                try {
                    assertSame(application, container.applicationContext)
                } finally {
                    container.applicationScope.cancel()
                }
            }
            composeRule.onNodeWithText(application.getString(R.string.app_name)).assertIsDisplayed()
        }
    }
}
