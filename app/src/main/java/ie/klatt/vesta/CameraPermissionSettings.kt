package ie.klatt.vesta

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.provider.Settings

/**
 * True when a CAMERA request just came back denied and the system will not show its prompt again, so only
 * Settings can grant it. Dismissing a prompt also returns denied, with the rationale flag unchanged, so a
 * false-to-false result counts only when the app has asked before; a first-ever dismissal is a one-time denial.
 *
 * - false before, true after: the first "Don't allow". The system asks again.
 * - true before, false after: a second "Don't allow". The system will not ask again.
 * - false before, false after: a dismissal, or a request the system denied without a prompt.
 */
internal fun isDeniedForGood(
    granted: Boolean,
    rationaleBefore: Boolean,
    rationaleAfter: Boolean,
    requestedBefore: Boolean,
): Boolean = !granted && !rationaleAfter && (rationaleBefore || requestedBefore)

/** Whether this app has had a CAMERA request answered before, on this install. */
internal class CameraPermissionHistory(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences("camera_permission", Context.MODE_PRIVATE)

    val requestedBefore: Boolean get() = preferences.getBoolean(Requested, false)

    fun markRequested() {
        preferences.edit().putBoolean(Requested, true).apply()
    }

    private companion object {
        const val Requested = "requested"
    }
}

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
