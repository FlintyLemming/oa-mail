package moe.flinty.oamail.debug

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import moe.flinty.oamail.ui.OAMailApp
import moe.flinty.oamail.ui.installColorOsPredictiveBackWorkaround

/**
 * Debug-only launcher entry backed by in-memory mock data so all connected screens
 * (mail list, search, reader, and every settings page) can be inspected without a live server.
 */
class DebugMockActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        installColorOsPredictiveBackWorkaround()
        setContent {
            OAMailApp(dependencies = mockDependencies)
        }
    }

    companion object {
        private val mockDependencies: DebugMockDependencies by lazy { DebugMockDependencies() }
    }
}
