package ie.klatt.vesta

import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.impl.background.systemjob.SystemJobService
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = VestaApplication::class)
class AlarmPlatformTest {
    private val app: VestaApplication get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
    }

    @Test
    fun theSchedulerKeepsOnePeriodicRefreshAndReplacesAPendingDelivery() {
        val scheduler = WorkAlarmRefreshScheduler(app)
        scheduler.ensure()
        scheduler.ensure()
        scheduler.deliverSoon()
        scheduler.deliverSoon()
        val manager = WorkManager.getInstance(app)
        assertEquals(1, manager.getWorkInfosForUniqueWork("alarm-presence-refresh").get().size)
        val deliveries = manager.getWorkInfosForUniqueWork("alarm-presence-delivery").get()
        assertEquals(1, deliveries.count { !it.state.isFinished })
        scheduler.cancel()
        assertTrue(manager.getWorkInfosForUniqueWork("alarm-presence-refresh").get().all { it.state == WorkInfo.State.CANCELLED })
        assertTrue(manager.getWorkInfosForUniqueWork("alarm-presence-delivery").get().all { it.state.isFinished })
    }

    @Test
    fun aLostFenceQueuesOneUnconstrainedReconcileThatSignOutCancels() {
        // The job has no constraint to hold it, so the default test executor would finish it inside enqueue.
        WorkManagerTestInitHelper.initializeTestWorkManager(
            app,
            androidx.work.Configuration.Builder().setExecutor { /* Never runs the job. */ }.build(),
        )
        val scheduler = WorkAlarmRefreshScheduler(app)
        scheduler.reconcileSoon()
        scheduler.reconcileSoon()
        val manager = WorkManager.getInstance(app)
        val reconciles = manager.getWorkInfosForUniqueWork("alarm-geofence-reconcile").get()
        assertEquals(1, reconciles.count { !it.state.isFinished })
        // Registering a fence needs no network, so it does not wait for one.
        assertEquals(androidx.work.NetworkType.NOT_REQUIRED, alarmReconcileRequest().workSpec.constraints.requiredNetworkType)
        scheduler.cancel()
        assertTrue(manager.getWorkInfosForUniqueWork("alarm-geofence-reconcile").get().all { it.state == WorkInfo.State.CANCELLED })
    }

    @Test
    fun reconcilingDeviceRevokesQueuesOneWorkerThatWaitsForTheNetwork() = runBlocking {
        scheduleHestiaDeviceRevocations(app)
        scheduleHestiaDeviceRevocations(app)
        val work = WorkManager.getInstance(app).getWorkInfosForUniqueWork("hestia-device-revocations").get().single()
        assertEquals(WorkInfo.State.ENQUEUED, work.state)
        assertEquals(androidx.work.NetworkType.CONNECTED, work.constraints.requiredNetworkType)
    }

    @Test
    fun aStartWithoutAnActivitySchedulesTheRevokesLeftOnDisk() {
        // An entry that cannot be read yet still counts as owed.
        assertTrue(java.io.File(app.noBackupFilesDir, "hestia-device-revocations.v1/0.revoke").mkdirs())
        app.onCreate()
        val manager = WorkManager.getInstance(app)
        fun queued() = manager.getWorkInfosForUniqueWork("hestia-device-revocations").get().size
        var rounds = 0
        while (queued() == 0 && rounds++ < 500) Thread.sleep(10)
        assertTrue(queued() > 0)
    }

    @Test
    fun theRevokeWorkerSucceedsOnAnEmptyQueueAndRetriesAnUnreadableOne() {
        fun run() = runBlocking { TestListenableWorkerBuilder<HestiaDeviceRevocationWorker>(app).build().doWork() }
        assertEquals(ListenableWorker.Result.success(), run())
        val entry = java.io.File(app.noBackupFilesDir, "hestia-device-revocations.v1/0.revoke")
        assertTrue(entry.mkdirs())
        assertEquals(ListenableWorker.Result.retry(), run())
    }

    @Test
    fun theReconcileWorkerSucceedsWithoutAnEnrollment() {
        val worker = TestListenableWorkerBuilder<AlarmGeofenceReconcileWorker>(app).build()
        assertEquals(ListenableWorker.Result.success(), runBlocking { worker.doWork() })
        assertEquals(AlarmEnrollment(), AlarmHomeVault.open(app).read())
    }

    @Test
    fun theWorkerRunsTheRefreshAndSucceedsWithoutAnEnrollment() {
        val worker = TestListenableWorkerBuilder<AlarmPresenceRefreshWorker>(app).build()
        assertEquals(ListenableWorker.Result.success(), runBlocking { worker.doWork() })
        assertEquals(AlarmEnrollment(), AlarmHomeVault.open(app).read())
    }

    @Test
    fun aGeofenceIntentWithoutAnEventIsIgnoredAndPlayCallsNeverThrow() {
        AlarmGeofenceReceiver().onReceive(app, Intent(app, AlarmGeofenceReceiver::class.java))
        val geofence = PlayAlarmGeofence(app)
        geofence.replace(checkNotNull(AlarmHome.of(10.0, 20.0)), "synthetic-home") {}
        geofence.clear()
        app.alarm.onPlace(AlarmPlace.Home)
        assertEquals(AlarmEnrollment(), AlarmHomeVault.open(app).read())
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = VestaApplication::class)
class AlarmColdWorkManagerTest {
    @Test
    fun theSystemJobServiceInitializesWorkManagerInAColdProcess() {
        val app = ApplicationProvider.getApplicationContext<VestaApplication>()
        assertFalse(WorkManager.isInitialized())
        val service = Robolectric.buildService(SystemJobService::class.java).create()
        try {
            assertTrue(WorkManager.isInitialized())
            assertTrue(WorkManager.getInstance(app).getWorkInfosForUniqueWork("alarm-presence-refresh").get().isEmpty())
        } finally {
            service.destroy()
        }
    }
}
