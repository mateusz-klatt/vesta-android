package ie.klatt.vesta

import android.app.Application
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

class VestaApplication : Application() {
    internal val alarm: AlarmPresenceCoordinator by lazy {
        AlarmPresenceCoordinator(
            store = AlarmHomeVault.open(this),
            geofence = PlayAlarmGeofence(this),
            scheduler = WorkAlarmRefreshScheduler(this),
            locator = FusedAlarmLocator(this),
            reporter = HestiaAlarmPresenceApi(),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
        )
    }
}
