package ie.klatt.vesta

import android.annotation.SuppressLint
import android.content.Context
import androidx.work.Configuration
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequest
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

internal fun alarmRefreshRequest(): PeriodicWorkRequest =
    PeriodicWorkRequestBuilder<AlarmPresenceRefreshWorker>(AlarmPresenceRefreshHours, TimeUnit.HOURS).build()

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
    }

    private fun manager(): WorkManager = try {
        WorkManager.getInstance(context)
    } catch (_: IllegalStateException) {
        WorkManager.initialize(context, Configuration.Builder().build())
        WorkManager.getInstance(context)
    }

    private companion object {
        const val UNIQUE_WORK = "alarm-presence-refresh"
    }
}

class AlarmPresenceRefreshWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as? VestaApplication ?: return Result.success()
        app.alarm.refreshFromWorker()
        return Result.success()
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
