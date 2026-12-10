package moe.flinty.oamail.debug

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalResources
import java.util.concurrent.ConcurrentHashMap
import moe.flinty.oamail.ui.OAMailApp
import moe.flinty.oamail.ui.installColorOsPredictiveBackWorkaround

/**
 * Debug-only launcher entry backed by in-memory mock data so all connected screens
 * (mail list, search, reader, and every settings page) can be inspected without a live server.
 *
 * Pass `--es locale en` to launch with English mock fixtures and English UI labels.
 */
class DebugMockActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        installColorOsPredictiveBackWorkaround()
        val locale = DebugMockLocale.fromExtra(intent?.getStringExtra(EXTRA_LOCALE))
        val dependencies = dependenciesFor(locale)
        setContent {
            if (locale == DebugMockLocale.EN) {
                val baseResources = LocalResources.current
                val englishResources = remember(baseResources) { DebugMockEnglishResources(baseResources) }
                CompositionLocalProvider(LocalResources provides englishResources) {
                    OAMailApp(dependencies = dependencies)
                }
            } else {
                OAMailApp(dependencies = dependencies)
            }
        }
    }

    companion object {
        const val EXTRA_LOCALE = "locale"
        private val dependenciesByLocale = ConcurrentHashMap<DebugMockLocale, DebugMockDependencies>()

        private fun dependenciesFor(locale: DebugMockLocale): DebugMockDependencies =
            dependenciesByLocale.computeIfAbsent(locale) { DebugMockDependencies(it) }
    }
}
