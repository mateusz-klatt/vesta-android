package ie.klatt.vesta

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.provider.Settings

/**
 * True when a permission request just came back denied and the system shows no rationale, so it may not show its
 * prompt again. A dismissed prompt looks the same, so callers still request again on the next attempt: a
 * permanent denial then comes back at once, and a dismissed one shows the prompt. Either way access is off, so
 * pointing to Settings is accurate. Call this only with a request's result: the flag is also false before any request.
 */
internal fun isDeniedWithoutRationale(granted: Boolean, shouldShowRationale: Boolean): Boolean = !granted && !shouldShowRationale

/**
 * Opens this app's page in system Settings, where a permission denied for good can be allowed again, or the
 * Settings home if no app page can be shown. With neither, it does nothing and the on-screen hint stays.
 */
internal fun Context.openAppSettings() {
    val app = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
    listOf(app, Intent(Settings.ACTION_SETTINGS)).any { intent ->
        try {
            startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        }
    }
}

internal tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
