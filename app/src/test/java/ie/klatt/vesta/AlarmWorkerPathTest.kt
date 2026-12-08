package ie.klatt.vesta

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import kotlinx.coroutines.runBlocking
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** An application like [VestaApplication], but with a synthetic server and an in-memory home. */
internal class AlarmHostTestApplication : Application(), AlarmPresenceHost {
    val requests = mutableListOf<HestiaRequest>()
    val store = MemoryAlarmEnrollmentStore()
    override val alarm: AlarmPresenceCoordinator by lazy {
        AlarmPresenceCoordinator(
            store = store,
            geofence = object : AlarmGeofenceMonitor {
                override fun replace(home: AlarmHome, requestId: String, onFailed: () -> Unit) = true
                override fun clear() = Unit
            },
            scheduler = WorkAlarmRefreshScheduler(this),
            locator = AlarmLocator { null },
            reporter = HestiaAlarmPresenceApi(HestiaTransport { request ->
                synchronized(requests) { requests += request }
                HestiaResponse(
                    200,
                    """{"ok":true,"device_id":"synthetic","state":"away","reported_at":1,"effective_armed":false}""",
                )
            }),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
            locationGranted = { true },
        )
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = AlarmHostTestApplication::class)
class AlarmWorkerPathTest {
    @Test
    fun aWarmProcessTransitionIsSentByTheDeliveryWorker() {
        val app = ApplicationProvider.getApplicationContext<AlarmHostTestApplication>()
        WorkManagerTestInitHelper.initializeTestWorkManager(
            app,
            Configuration.Builder().setExecutor(SynchronousExecutor()).build(),
        )
        val origin = checkNotNull(HestiaOrigin.parse("https://hestia.example"))
        app.store.update { AlarmEnrollment(reporting = true, home = AlarmHome.of(10.0, 20.0), homeId = "synthetic-home") }
        // Opened to another screen: access resolves, Settings never does.
        app.alarm.onAccess(true, AlarmReporterCredential(origin, "hdt1.synthetic-device-token"), paired = true)

        app.alarm.onPlace(AlarmPlace.Away)

        val manager = WorkManager.getInstance(app)
        val delivery = manager.getWorkInfosForUniqueWork("alarm-presence-delivery").get().single()
        checkNotNull(WorkManagerTestInitHelper.getTestDriver(app)).setAllConstraintsMet(delivery.id)
        var state = manager.getWorkInfoById(delivery.id).get()?.state
        var rounds = 0
        while (state?.isFinished != true && rounds < 200) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
            state = manager.getWorkInfoById(delivery.id).get()?.state
            rounds++
        }
        assertEquals(WorkInfo.State.SUCCEEDED, state)
        val sent = synchronized(app.requests) { app.requests.toList() }
        assertEquals(listOf("""{"state":"away"}"""), sent.map { it.body })
        assertTrue(sent.all { it.path == HestiaAlarmPresencePath && it.contractVersion == null })
    }

    @Test
    fun aBlockedDeliveryRetriesAFewTimesThenLeavesItToTheNextAccess() {
        val app = ApplicationProvider.getApplicationContext<AlarmHostTestApplication>()
        app.store.update { AlarmEnrollment(reporting = true, home = AlarmHome.of(10.0, 20.0), homeId = "synthetic-home", lastPlace = AlarmPlace.Away) }
        // Access resolved, but this device's token cannot report presence yet.
        app.alarm.onAccess(true, null, paired = true)
        fun run(attempts: Int) = runBlocking {
            TestListenableWorkerBuilder<AlarmPresenceRefreshWorker>(app).setRunAttemptCount(attempts).build().doWork()
        }
        assertEquals(ListenableWorker.Result.retry(), run(0))
        assertEquals(ListenableWorker.Result.success(), run(8))
        assertTrue(app.requests.isEmpty())
    }
}
