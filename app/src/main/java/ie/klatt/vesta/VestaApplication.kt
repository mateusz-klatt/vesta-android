package ie.klatt.vesta

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** The process-wide away-alarm coordinator that the geofence receiver and the worker report to. */
internal interface AlarmPresenceHost {
    val alarm: AlarmPresenceCoordinator
}

internal class VestaApplication : Application(), AlarmPresenceHost, AlarmPushHost {
    override fun onCreate() {
        super.onCreate()
        // Before any FCM service runs. A build without app/google-services.json leaves FCM off.
        initializeAlarmFirebase(this, AlarmFcmOptions.fromBuildConfig())
        ensureAlarmNotificationChannel(this)
    }

    override val alarmPush: AlarmPushCoordinator by lazy {
        AlarmPushCoordinator(
            store = SharedAlarmPushPreferences(this),
            messaging = FirebaseAlarmPushMessaging(this),
            registrar = HestiaAlarmPushApi(),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
            notificationsAllowed = { granted(Manifest.permission.POST_NOTIFICATIONS) },
        )
    }

    override val alarm: AlarmPresenceCoordinator by lazy {
        val credentials = HestiaDeviceCredentialStore(this)
        AlarmPresenceCoordinator(
            store = AlarmHomeVault.open(this),
            geofence = PlayAlarmGeofence(this),
            scheduler = WorkAlarmRefreshScheduler(this),
            locator = FusedAlarmLocator(this),
            reporter = HestiaAlarmPresenceApi(),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
            headlessCredential = { storedPresenceCredential(credentials.readInstalled()) },
            locationGranted = {
                granted(Manifest.permission.ACCESS_FINE_LOCATION) &&
                    granted(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
            },
        )
    }

    private fun granted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
}

/** A stored device token counts only if it was issued with presence.report. */
internal fun storedPresenceCredential(read: HestiaDeviceCredentialRead): AlarmReporterCredential? {
    val credential = (read as? HestiaDeviceCredentialRead.Found)?.credential ?: return null
    if (HestiaPresenceReportPermission !in credential.issuedPermissions) return null
    return AlarmReporterCredential(
        credential.origin,
        credential.token,
        alarmAccountKey(credential.origin, credential.actor),
    )
}
