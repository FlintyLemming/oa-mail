package moe.flinty.oamail

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.ViewTreeObserver
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import moe.flinty.oamail.ui.OAMailApp
import moe.flinty.oamail.ui.installColorOsPredictiveBackWorkaround

class MainActivity : ComponentActivity() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var preDrawListener: ViewTreeObserver.OnPreDrawListener? = null
    private var preDrawTimeoutRunnable: Runnable? = null
    private var startupResolved = false
    private var coldStartTimedOut = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        installColorOsPredictiveBackWorkaround()
        // No token / TLS handling here: the app container owns secrets, the UI only sees redacted state.
        val dependencies = (application as OAMailApplication).container
        if (dependencies.isColdStartInProgress()) {
            attachColdStartPreDrawGate(dependencies::isColdStartInProgress)
        }
        setContent {
            OAMailApp(
                dependencies = dependencies,
                onStartupResolved = ::onStartupResolved,
            )
        }
    }

    override fun onDestroy() {
        clearColdStartPreDrawGate()
        super.onDestroy()
    }

    private fun attachColdStartPreDrawGate(isColdStartInProgress: () -> Boolean) {
        val contentView = window.decorView
        val timeout = Runnable {
            coldStartTimedOut = true
            clearColdStartPreDrawGate()
            contentView.invalidate()
        }
        val listener = ViewTreeObserver.OnPreDrawListener {
            val ready = coldStartTimedOut || (!isColdStartInProgress() && startupResolved)
            if (ready) {
                clearColdStartPreDrawGate()
            }
            ready
        }
        preDrawTimeoutRunnable = timeout
        preDrawListener = listener
        contentView.viewTreeObserver.addOnPreDrawListener(listener)
        mainHandler.postDelayed(timeout, COLD_START_SPLASH_TIMEOUT_MILLIS)
    }

    private fun onStartupResolved() {
        if (startupResolved && preDrawListener == null) return
        startupResolved = true
        val dependencies = (application as? OAMailApplication)?.container
        if (preDrawListener != null && dependencies?.isColdStartInProgress() != true) {
            clearColdStartPreDrawGate()
            window.decorView.invalidate()
        }
    }

    private fun clearColdStartPreDrawGate() {
        preDrawTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        preDrawTimeoutRunnable = null
        val listener = preDrawListener ?: return
        preDrawListener = null
        val observer = window.decorView.viewTreeObserver
        if (observer.isAlive) {
            observer.removeOnPreDrawListener(listener)
        }
    }

    private companion object {
        const val COLD_START_SPLASH_TIMEOUT_MILLIS = 1_500L
    }
}
