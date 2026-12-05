package ie.klatt.vesta

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.provider.Settings

/**
 * True when a permission request just came back denied and the system will not ask again, so only Settings can
 * grant it. The rationale flag is also false before the first request, so call this only with a request's result.
 */
internal fun isDeniedForGood(granted: Boolean, shouldShowRationale: Boolean): Boolean = !granted && !shouldShowRationale

/** Opens this app's page in system Settings, where a permission denied for good can be allowed again. */
internal fun Context.openAppSettings() {
    val app = Uri.fromParts("package", packageName, null)
    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, app))
}

internal tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
