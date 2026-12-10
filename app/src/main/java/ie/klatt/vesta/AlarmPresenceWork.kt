package ie.klatt.vesta

import android.annotation.SuppressLint
import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequest
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

private val alarmNetwork: Constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

internal fun alarmRefreshRequest(): PeriodicWorkRequest =
    PeriodicWorkRequestBuilder<AlarmPresenceRefreshWorker>(AlarmPresenceRefreshHours, TimeUnit.HOURS)
        .setConstraints(alarmNetwork)
        .build()

/** The worker reads the latest stored place when it runs, so a replaced request never sends an older one. */
internal fun alarmDeliveryRequest(): OneTimeWorkRequest =
    OneTimeWorkRequestBuilder<AlarmPresenceRefreshWorker>()
        .setConstraints(alarmNetwork)
        .build()

/** Registering a geofence needs no network, so the reconcile after a lost fence runs without constraints. */
internal fun alarmReconcileRequest(): OneTimeWorkRequest =
    OneTimeWorkRequestBuilder<AlarmGeofenceReconcileWorker>().build()

internal class WorkAlarmRefreshScheduler(private val context: Context) : AlarmRefreshScheduler {
    override fun ensure() {
        manager().enqueueUniquePeriodicWork(
            UNIQUE_WORK,
            ExistingPeriodicWorkPolicy.KEEP,
            alarmRefreshRequest(),
        )
    }

    override fun cancel() {
        manager().cancelUniqueWork(UNIQUE_WORK)
        manager().cancelUniqueWork(DELIVERY_WORK)
        manager().cancelUniqueWork(RECONCILE_WORK)
    }

    override fun deliverSoon() {
        manager().enqueueUniqueWork(DELIVERY_WORK, ExistingWorkPolicy.REPLACE, alarmDeliveryRequest())
    }

    override fun reconcileSoon() {
        manager().enqueueUniqueWork(RECONCILE_WORK, ExistingWorkPolicy.REPLACE, alarmReconcileRequest())
    }

    // The application is a Configuration.Provider, so this initializes WorkManager on demand.
    private fun manager(): WorkManager = WorkManager.getInstance(context)

    private companion object {
        const val UNIQUE_WORK = "alarm-presence-refresh"
        const val DELIVERY_WORK = "alarm-presence-delivery"
        const val RECONCILE_WORK = "alarm-geofence-reconcile"
    }
}

class AlarmPresenceRefreshWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val host = applicationContext as? AlarmPresenceHost ?: return Result.success()
        // The coordinator's state is confined to the main thread, like the receiver and the UI.
        val settled = withContext(Dispatchers.Main.immediate) { host.alarm.refreshFromWorker() }
        // onAccess schedules another delivery when access returns, so a long-blocked place need not retry forever.
        return if (settled || runAttemptCount >= MaxDeliveryAttempts) Result.success() else Result.retry()
    }
}

/** Re-registers a fence Play services dropped while the process was dead, if monitoring still holds. */
class AlarmGeofenceReconcileWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val host = applicationContext as? AlarmPresenceHost ?: return Result.success()
        val readable = withContext(Dispatchers.Main.immediate) { host.alarm.recoverGeofence(replace = false) }
        // A locked vault is retried with WorkManager's backoff, then left to the periodic refresh.
        return if (readable || runAttemptCount >= MaxDeliveryAttempts) Result.success() else Result.retry()
    }
}

/** One location fix when the person saves home. This is not continuous tracking. */
internal class FusedAlarmLocator(private val context: Context) : AlarmLocator {
    @SuppressLint("MissingPermission")
    override suspend fun current(): AlarmHome? {
        val client = LocationServices.getFusedLocationProviderClient(context)
        val cancellation = CancellationTokenSource()
        return try {
            val location = suspendCancellableCoroutine { continuation ->
                continuation.invokeOnCancellation { cancellation.cancel() }
                client.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, cancellation.token)
                    .addOnSuccessListener { continuation.resume(it) }
                    .addOnFailureListener { continuation.resume(null) }
            }
            AlarmHome.of(location?.latitude ?: return null, location.longitude)
        } catch (_: Exception) {
            null
        } finally {
            cancellation.cancel()
        }
    }
}

private const val MaxDeliveryAttempts = 8
