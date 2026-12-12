package ie.klatt.vesta

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.location.LocationManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofenceStatusCodes
import com.google.android.gms.location.GeofencingEvent
import com.google.android.gms.location.GeofencingRequest
import com.google.android.gms.location.LocationServices
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal fun homeGeofenceRequest(home: AlarmHome, requestId: String): GeofencingRequest = GeofencingRequest.Builder()
    .setInitialTrigger(GeofencingRequest.INITIAL_TRIGGER_ENTER or GeofencingRequest.INITIAL_TRIGGER_EXIT)
    .addGeofence(
        Geofence.Builder()
            .setRequestId(requestId)
            .setCircularRegion(home.latitude, home.longitude, AlarmHomeRadiusMeters)
            .setExpirationDuration(Geofence.NEVER_EXPIRE)
            .setTransitionTypes(Geofence.GEOFENCE_TRANSITION_ENTER or Geofence.GEOFENCE_TRANSITION_EXIT)
            .setNotificationResponsiveness(GEOFENCE_RESPONSIVENESS_MS)
            .build(),
    )
    .build()

/** Play services gives the same answer while Location Accuracy, or location itself, is off. */
internal fun alarmFenceResult(failure: Exception, locationEnabled: Boolean): AlarmFenceResult = when {
    (failure as? ApiException)?.statusCode != GeofenceStatusCodes.GEOFENCE_NOT_AVAILABLE -> AlarmFenceResult.Failed
    locationEnabled -> AlarmFenceResult.AccuracyOff
    else -> AlarmFenceResult.LocationOff
}

internal class PlayAlarmGeofence(private val context: Context) : AlarmGeofenceMonitor {
    @SuppressLint("MissingPermission")
    override fun replace(home: AlarmHome, requestId: String, onSettled: (AlarmFenceResult) -> Unit): Boolean = try {
        val client = LocationServices.getGeofencingClient(context)
        // Drop the earlier home's geofence; a late event from it is also ignored by its request id.
        client.removeGeofences(pendingIntent())
        client.addGeofences(homeGeofenceRequest(home, requestId), pendingIntent())
            .addOnSuccessListener { onSettled(AlarmFenceResult.Registered) }
            .addOnFailureListener { onSettled(alarmFenceResult(it, locationEnabled())) }
        true
    } catch (_: Exception) {
        // Play services or a missing permission leaves monitoring off. The next reconcile tries again.
        false
    }

    override fun clear() {
        try {
            LocationServices.getGeofencingClient(context).removeGeofences(pendingIntent())
        } catch (_: Exception) {
            // Already gone, or Play services is unavailable.
        }
    }

    private fun locationEnabled(): Boolean =
        context.getSystemService(LocationManager::class.java)?.isLocationEnabled == true

    private fun pendingIntent(): PendingIntent {
        val intent = Intent(context, AlarmGeofenceReceiver::class.java)
        return PendingIntent.getBroadcast(
            context,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
        )
    }
}

/** Geofence transitions from Play services. The receiver does not read or log the coordinate. */
class AlarmGeofenceReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val event = GeofencingEvent.fromIntent(intent) ?: return
        val host = context.applicationContext as? AlarmPresenceHost ?: return
        if (event.hasError()) {
            settle { host.alarm.onGeofenceLost() }
            return
        }
        val place = when (event.geofenceTransition) {
            Geofence.GEOFENCE_TRANSITION_ENTER -> AlarmPlace.Home
            Geofence.GEOFENCE_TRANSITION_EXIT -> AlarmPlace.Away
            else -> return
        }
        val ids = event.triggeringGeofences.orEmpty().map { it.requestId }
        settle { host.alarm.onTransition(place, ids) }
    }
}

/** Location provider changes reach this receiver while the process is alive. Work also reconciles on a cold wake. */
class AlarmGeofenceRecoveryReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val host = context.applicationContext as? AlarmPresenceHost ?: return
        when (intent.action) {
            LocationManager.PROVIDERS_CHANGED_ACTION -> {
                if (context.getSystemService(LocationManager::class.java)?.isLocationEnabled != true) {
                    settle { host.alarm.onGeofenceLost() }
                    return
                }
            }
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> Unit
            else -> return
        }
        settle {
            // A vault still locked, say just after boot, is tried again by the worker.
            val readable = host.alarm.recoverGeofence(replace = intent.action != Intent.ACTION_BOOT_COMPLETED)
            if (!readable) host.alarm.reconcileSoon()
        }
    }
}

/** Keeps the broadcast, and so the process, alive until [work] is done, within its deadline. */
private fun BroadcastReceiver.settle(work: suspend () -> Unit) {
    val pending: BroadcastReceiver.PendingResult? = goAsync()
    finishAfter(finish = { pending?.finish() }, work = work)
}

/** Calls [finish] once: when [work] is done, or at the deadline if it stalls. */
internal fun finishAfter(
    finish: () -> Unit,
    deadlineMillis: Long = BroadcastDeadlineMillis,
    work: suspend () -> Unit,
) {
    val finished = AtomicBoolean()
    val finishOnce = { if (finished.compareAndSet(false, true)) finish() }
    // Off the main thread, which a vault write or WorkManager's initialization may be holding.
    val deadline = CoroutineScope(Dispatchers.Default).launch {
        delay(deadlineMillis)
        finishOnce()
    }
    CoroutineScope(Dispatchers.Main.immediate).launch {
        try {
            work()
        } finally {
            deadline.cancel()
            finishOnce()
        }
    }
}

internal fun registerAlarmProviderRecovery(context: Context) {
    ContextCompat.registerReceiver(
        context,
        AlarmGeofenceRecoveryReceiver(),
        IntentFilter(LocationManager.PROVIDERS_CHANGED_ACTION),
        ContextCompat.RECEIVER_NOT_EXPORTED,
    )
}

internal fun currentBootCount(context: Context): Int =
    Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)

private const val GEOFENCE_RESPONSIVENESS_MS = 60_000

/** Inside the ten seconds Android gives a foreground broadcast. */
private const val BroadcastDeadlineMillis = 8_000L
