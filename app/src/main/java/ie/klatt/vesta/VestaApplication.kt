package ie.klatt.vesta

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import androidx.work.Configuration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** The process-wide away-alarm coordinator that the geofence receiver and the worker report to. */
internal interface AlarmPresenceHost {
    val alarm: AlarmPresenceCoordinator
}

/**
 * The manifest removes WorkManager's startup initializer, so WorkManager initializes on demand from
 * [workManagerConfiguration]. That includes a cold process that only SystemJobService or a WorkManager
 * receiver started, before any Vesta code has run.
 */
internal class VestaApplication : Application(), AlarmPresenceHost, Configuration.Provider {
    override val workManagerConfiguration: Configuration
        get() = vestaWorkManagerConfiguration()

    override fun onCreate() {
        super.onCreate()
        // Location providers coming back is not a manifest broadcast, so a live process listens for it here.
        registerAlarmProviderRecovery(this)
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
            bootCount = { currentBootCount(this) },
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

/** The WorkManager configuration for on-demand initialization. It matches what the scheduler used before. */
internal fun vestaWorkManagerConfiguration(): Configuration = Configuration.Builder().build()
