package ie.klatt.vesta

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import androidx.work.Configuration
import androidx.work.ExistingWorkPolicy
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** The process-wide away-alarm coordinator that the geofence receiver and the worker report to. */
internal interface AlarmPresenceHost {
    val alarm: AlarmPresenceCoordinator
}

/**
 * The manifest removes WorkManager's startup initializer, so WorkManager initializes on demand from
 * [workManagerConfiguration]. That includes a cold process that only SystemJobService or a WorkManager
 * receiver started, before any Vesta code has run.
 */
internal open class VestaApplication : Application(), AlarmPresenceHost, AlarmPushHost, HestiaSignOutHost, Configuration.Provider {
    /** Runs what [onCreate] resumes. */
    open val startupDispatcher: CoroutineDispatcher get() = Dispatchers.IO

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().build()

    override fun onCreate() {
        super.onCreate()
        // Before any FCM service runs. A build without app/google-services.json leaves FCM off.
        initializeAlarmFirebase(this, AlarmFcmOptions.fromBuildConfig())
        ensureAlarmNotificationChannel(this)
        // Location providers coming back is not a manifest broadcast, so a live process listens for it here.
        registerAlarmProviderRecovery(this)
        // A start without any Activity still owes hestia the revokes an earlier process left on disk, and this phone
        // the rest of a sign-out it did not finish.
        CoroutineScope(startupDispatcher).launch {
            // A worker running in a process this new has read every record. Appending one here would send refused
            // revokes again each time WorkManager wakes the app for a retry.
            val schedule = suspend { scheduleHestiaDeviceRevocations(this@VestaApplication, ExistingWorkPolicy.KEEP) }
            try {
                val recovered = try {
                    recoverSignOut()
                } finally {
                    signOutRecovered.complete(Unit)
                }
                resumeHestiaDeviceRevocations(HestiaDeviceCredentialStore(this@VestaApplication), schedule)
                if (!recovered) schedule()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // The next start or foreground tries again.
            }
        }
        // Likewise an FCM token deletion.
        CoroutineScope(startupDispatcher).launch {
            try {
                resumeAlarmTokenInvalidation(this@VestaApplication)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // The next start or foreground tries again.
            }
        }
    }

    private val signOutRecovered = CompletableDeferred<Unit>()

    override suspend fun recoverSignOut(): Boolean = recoverHestiaSignOut(
        HestiaInstallationSessionStore(this),
        HestiaDeviceCredentialStore(this),
        away = { alarm },
        alerts = { alarmPush },
    )

    override suspend fun awaitSignOutRecovery() = signOutRecovered.await()

    override fun signOutEndsAlerts(): Boolean = signOutEndsAlerts(
        HestiaInstallationSessionStore(this), HestiaDeviceCredentialStore(this), SharedAlarmPushPreferences(this),
    )

    override val alarmPush: AlarmPushCoordinator by lazy {
        AlarmPushCoordinator(
            store = SharedAlarmPushPreferences(this),
            messaging = FirebaseAlarmPushMessaging(this),
            registrar = HestiaAlarmPushApi(),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
            scheduleInvalidation = { scheduleAlarmTokenInvalidation(this) },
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
            markCredentialExpired = { credentials.markExpired(it.origin, it.token) },
            bootCount = { currentBootCount(this) },
            clearGate = SharedAlarmClearGate(this),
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
    // A locked vault may well hold a token, so it is not reported as having none.
    if (read == HestiaDeviceCredentialRead.Unavailable) throw IOException("Device credential vault is unavailable")
    val credential = (read as? HestiaDeviceCredentialRead.Found)?.credential ?: return null
    if (credential.expired || HestiaPresenceReportPermission !in credential.issuedPermissions) return null
    return AlarmReporterCredential(
        credential.origin,
        credential.token,
        alarmAccountKey(credential.origin, credential.actor),
    )
}
