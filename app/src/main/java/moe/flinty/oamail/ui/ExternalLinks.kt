package moe.flinty.oamail.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.core.net.toUri

/** Canonical public external URLs referenced by in-app links. */
object AppLinks {
    const val PRIVACY_POLICY_URL: String = "https://flintylemming.github.io/oa-mail/privacy-policy.html"
}

/**
 * Opens an HTTPS URL in the user's system browser via [Intent.ACTION_VIEW].
 * Returns `false` safely when the URL is invalid or no browser Activity is available.
 */
fun openExternalUrl(context: Context, url: String): Boolean {
    val uri = url.toUri()
    if (uri.scheme != "https" || uri.host.isNullOrBlank()) return false
    val intent = Intent(Intent.ACTION_VIEW, uri).apply {
        addCategory(Intent.CATEGORY_BROWSABLE)
        if (context !is Activity) {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }
    return try {
        context.startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) {
        false
    }
}
