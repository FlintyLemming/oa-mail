package moe.flinty.oamail.ui

import android.os.Build
import android.view.View
import androidx.activity.ComponentActivity

private const val COLOROS_APP_PROGRESS_BUG_MIN_SDK = 36

internal fun shouldApplyColorOsPredictiveBackWorkaround(
    sdkInt: Int,
    systemFeatureNames: Sequence<String>,
): Boolean {
    if (sdkInt < COLOROS_APP_PROGRESS_BUG_MIN_SDK) return false
    return systemFeatureNames.any { feature ->
        feature.startsWith("oplus.", ignoreCase = true) ||
            feature.startsWith("com.oplus.", ignoreCase = true) ||
            feature.startsWith("oppo.", ignoreCase = true)
    }
}

/**
 * Workaround for ColorOS (Android 16/17) breaking in-app `TYPE_CALLBACK` predictive back progress.
 *
 * `ViewRootImpl.setView` sets `PRIVATE_FLAG_APP_PROGRESS_GENERATION_ALLOWED` (`0x80`) on its own
 * `mWindowAttributes` copy while leaving `PhoneWindow.mWindowAttributes` unchanged. ColorOS's
 * `BackNavigationController` enables app-side progress generation for all such windows except
 * Google's CTS `BackNavigationActivity`, so Shell's `BackAnimationController` skips sending
 * `onBackProgressed` over Binder while ColorOS's `SideGestureDetector` intercepts edge touch
 * events before they reach the app window.
 *
 * Re-applying `window.attributes = window.attributes` via the public SDK once the decor view is
 * attached triggers `ViewRootImpl.setLayoutParams`, which copies `PhoneWindow.mWindowAttributes`
 * (without `0x80`) and relayouts the window so Shell dispatches continuous `onBackProgressed`
 * updates.
 */
internal fun ComponentActivity.installColorOsPredictiveBackWorkaround() {
    val features = runCatching {
        packageManager.systemAvailableFeatures.asSequence().mapNotNull { it.name }
    }.getOrDefault(emptySequence())
    if (!shouldApplyColorOsPredictiveBackWorkaround(Build.VERSION.SDK_INT, features)) return

    val decor = window.decorView
    val syncAttributes = Runnable {
        if (decor.isAttachedToWindow && !isFinishing && !isDestroyed) {
            window.attributes = window.attributes
        }
    }
    if (decor.isAttachedToWindow) {
        decor.post(syncAttributes)
    }
    decor.addOnAttachStateChangeListener(
        object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                v.post(syncAttributes)
            }

            override fun onViewDetachedFromWindow(v: View) = Unit
        },
    )
}
