package ie.klatt.vesta

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofencingEvent
import com.google.android.gms.location.GeofencingRequest
import com.google.android.gms.location.LocationServices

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

internal class PlayAlarmGeofence(private val context: Context) : AlarmGeofenceMonitor {
    @SuppressLint("MissingPermission")
    override fun replace(home: AlarmHome, requestId: String, onFailed: () -> Unit): Boolean = try {
        val client = LocationServices.getGeofencingClient(context)
        // Drop the earlier home's geofence; a late event from it is also ignored by its request id.
        client.removeGeofences(pendingIntent())
        client.addGeofences(homeGeofenceRequest(home, requestId), pendingIntent())
            .addOnFailureListener { onFailed() }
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
        if (event.hasError()) return
        val place = when (event.geofenceTransition) {
            Geofence.GEOFENCE_TRANSITION_ENTER -> AlarmPlace.Home
            Geofence.GEOFENCE_TRANSITION_EXIT -> AlarmPlace.Away
            else -> return
        }
        val host = context.applicationContext as? AlarmPresenceHost ?: return
        val ids = event.triggeringGeofences.orEmpty().map { it.requestId }
        host.alarm.onPlace(place, ids)
    }
}

private const val GEOFENCE_RESPONSIVENESS_MS = 60_000
