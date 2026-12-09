package moe.flinty.oamail.ui

import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.window.BackEvent
import android.window.OnBackAnimationCallback
import android.window.OnBackInvokedDispatcher
import androidx.activity.ComponentActivity
import androidx.activity.compose.PredictiveBackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CancellationException
import moe.flinty.oamail.ui.theme.OAMailTheme
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PredictiveBackDiagTest {

    @Test
    fun captureRealEdgeSwipe_predictiveBackHandler_realLooper() {
        val events = mutableListOf<String>()
        var screen by mutableStateOf("detail")
        var width = 0
        var height = 0

        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val dm = activity.resources.displayMetrics
                width = dm.widthPixels
                height = dm.heightPixels
                Log.i(TAG, "DEVICE=${Build.MANUFACTURER}/${Build.MODEL} SDK=${Build.VERSION.SDK_INT} size=${width}x${height}")
                activity.setContent {
                    OAMailTheme {
                        PredictiveBackHandler(enabled = screen == "detail") { flow ->
                            Log.i(TAG, "PBH:entered")
                            events.add("PBH:entered")
                            try {
                                flow.collect { e ->
                                    val msg = "PBH:p=${e.progress} x=${e.touchX} y=${e.touchY} edge=${e.swipeEdge}"
                                    Log.i(TAG, msg)
                                    events.add(msg)
                                }
                                Log.i(TAG, "PBH:committed")
                                events.add("PBH:committed")
                                screen = "root"
                            } catch (c: CancellationException) {
                                Log.i(TAG, "PBH:cancelled")
                                events.add("PBH:cancelled")
                                throw c
                            }
                        }
                        Box(
                            Modifier
                                .fillMaxSize()
                                .background(if (screen == "detail") Color(0xFF1565C0) else Color(0xFF2E7D32)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(screen)
                        }
                    }
                }
            }
            SystemClock.sleep(800)
            val y = height / 2
            val endX = (width * 0.55f).toInt()
            val uiAuto = InstrumentationRegistry.getInstrumentation().uiAutomation
            Log.i(TAG, "SWIPE_LEFT_START: 8 $y -> $endX $y (900ms)")
            uiAuto.executeShellCommand("input swipe 8 $y $endX $y 900").close()
            SystemClock.sleep(1200)
            Log.i(TAG, "SWIPE_LEFT_DONE screen=$screen count=${events.size} head=${events.take(8)} tail=${events.takeLast(5)}")
        }
    }

    @Test
    fun captureRealEdgeSwipe_rawPlatformCallback() {
        if (Build.VERSION.SDK_INT < 34) return
        val events = mutableListOf<String>()
        var width = 0
        var height = 0

        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            val cb = object : OnBackAnimationCallback {
                override fun onBackStarted(backEvent: BackEvent) {
                    val msg = "RAW:started p=${backEvent.progress} x=${backEvent.touchX} y=${backEvent.touchY} edge=${backEvent.swipeEdge}"
                    Log.i(TAG, msg)
                    events.add(msg)
                }

                override fun onBackProgressed(backEvent: BackEvent) {
                    val msg = "RAW:progressed p=${backEvent.progress} x=${backEvent.touchX} y=${backEvent.touchY} edge=${backEvent.swipeEdge}"
                    Log.i(TAG, msg)
                    events.add(msg)
                }

                override fun onBackInvoked() {
                    Log.i(TAG, "RAW:invoked")
                    events.add("RAW:invoked")
                }

                override fun onBackCancelled() {
                    Log.i(TAG, "RAW:cancelled")
                    events.add("RAW:cancelled")
                }
            }
            scenario.onActivity { activity ->
                val dm = activity.resources.displayMetrics
                width = dm.widthPixels
                height = dm.heightPixels
                activity.onBackInvokedDispatcher.registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                    cb,
                )
                activity.setContent {
                    OAMailTheme {
                        Box(Modifier.fillMaxSize().background(Color(0xFF6A1B9A)), contentAlignment = Alignment.Center) {
                            Text("raw")
                        }
                    }
                }
            }
            SystemClock.sleep(800)
            val y = height / 2
            val endX = (width * 0.55f).toInt()
            val uiAuto = InstrumentationRegistry.getInstrumentation().uiAutomation
            Log.i(TAG, "RAW_SWIPE_START: 8 $y -> $endX $y (900ms)")
            uiAuto.executeShellCommand("input swipe 8 $y $endX $y 900").close()
            SystemClock.sleep(1200)
            Log.i(TAG, "RAW_SWIPE_DONE count=${events.size} head=${events.take(8)} tail=${events.takeLast(5)}")
            scenario.onActivity { activity ->
                activity.onBackInvokedDispatcher.unregisterOnBackInvokedCallback(cb)
            }
        }
    }

    companion object {
        private const val TAG = "PredictiveBackDiag"
    }
}
