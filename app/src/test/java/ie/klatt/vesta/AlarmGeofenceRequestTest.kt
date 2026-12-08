package ie.klatt.vesta

import androidx.work.WorkRequest
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofencingRequest
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class AlarmGeofenceRequestTest {
    @Test
    fun homeFenceWatchesEnterAndExitAtTheSpecRadius() {
        val request = homeGeofenceRequest(checkNotNull(AlarmHome.of(10.0, 20.0)), "synthetic-home")
        val fence = request.geofences.single()
        assertEquals("synthetic-home", fence.requestId)
        assertEquals(
            Geofence.GEOFENCE_TRANSITION_ENTER or Geofence.GEOFENCE_TRANSITION_EXIT,
            fence.transitionTypes,
        )
        assertEquals(
            GeofencingRequest.INITIAL_TRIGGER_ENTER or GeofencingRequest.INITIAL_TRIGGER_EXIT,
            request.initialTrigger,
        )
        assertEquals(AlarmHomeRadiusMeters, 150f)
    }

    @Test
    fun refreshRunsAboutEverySixHours() {
        val request = alarmRefreshRequest()
        assertEquals(TimeUnit.HOURS.toMillis(AlarmPresenceRefreshHours), request.workSpec.intervalDuration)
        assertEquals(WorkRequest.DEFAULT_BACKOFF_DELAY_MILLIS, request.workSpec.backoffDelayDuration)
    }
}
