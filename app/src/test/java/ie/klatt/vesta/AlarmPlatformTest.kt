package ie.klatt.vesta

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import androidx.work.CoroutineWorker
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.impl.background.systemjob.SystemJobService
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.Status
import com.google.android.gms.location.GeofenceStatusCodes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Starts, then never ends. */
class HeldWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        entered.complete(Unit)
        awaitCancellation()
    }

    companion object {
        val entered = CompletableDeferred<Unit>()
    }
}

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

    /** These jobs have no constraint to hold them, so the default test executor would run them inside enqueue. */
    private fun holdJobs() = WorkManagerTestInitHelper.initializeTestWorkManager(
        app,
        androidx.work.Configuration.Builder().setExecutor { /* Never runs the job. */ }.build(),
    )

    @Test
    fun aLostFenceQueuesOneUnconstrainedReconcileThatSignOutCancels() {
        holdJobs()
        val scheduler = WorkAlarmRefreshScheduler(app)
        runBlocking {
            scheduler.reconcileSoon()
            scheduler.reconcileSoon()
        }
        val manager = WorkManager.getInstance(app)
        val reconciles = manager.getWorkInfosForUniqueWork("alarm-geofence-reconcile").get()
        assertEquals(1, reconciles.count { !it.state.isFinished })
        // Registering a fence needs no network, so it does not wait for one.
        assertEquals(androidx.work.NetworkType.NOT_REQUIRED, alarmReconcileRequest().workSpec.constraints.requiredNetworkType)
        scheduler.cancel()
        assertTrue(manager.getWorkInfosForUniqueWork("alarm-geofence-reconcile").get().all { it.state == WorkInfo.State.CANCELLED })
    }

    @Test
    fun reconcilingDeviceRevokesAddsNothingToAWorkerStillWaiting() = runBlocking {
        val manager = WorkManager.getInstance(app)
        // Held by a constraint the test never meets, as a worker backing off would be held by its delay.
        val waiting = androidx.work.OneTimeWorkRequestBuilder<HestiaDeviceRevocationWorker>()
            .setConstraints(
                androidx.work.Constraints.Builder().setRequiredNetworkType(androidx.work.NetworkType.CONNECTED).build(),
            )
            .build()
        manager.enqueueUniqueWork("hestia-device-revocations", androidx.work.ExistingWorkPolicy.KEEP, waiting).result.get()
        scheduleHestiaDeviceRevocations(app)
        val work = manager.getWorkInfosForUniqueWork("hestia-device-revocations").get().single()
        assertEquals(waiting.id, work.id)
    }

    @Test
    fun aStartKeepsARevokeWorkerThatIsAlreadyRunning() {
        runBlocking {
            val manager = WorkManager.getInstance(app)
            val running = androidx.work.OneTimeWorkRequestBuilder<HeldWorker>().build()
            manager.enqueueUniqueWork("hestia-device-revocations", androidx.work.ExistingWorkPolicy.KEEP, running).result.get()
            withTimeout(10_000) { HeldWorker.entered.await() }
            scheduleHestiaDeviceRevocations(app, androidx.work.ExistingWorkPolicy.KEEP)
            val work = manager.getWorkInfosForUniqueWork("hestia-device-revocations").get().single()
            assertEquals(running.id, work.id)
            assertEquals(WorkInfo.State.RUNNING, work.state)
        }
    }

    @Test
    fun aClearStillOwedOutlivesTheGateThatRecordedIt() {
        assertTrue(SharedAlarmClearGate(app).record(true))
        assertTrue(SharedAlarmClearGate(app).pending)
        assertTrue(SharedAlarmClearGate(app).record(false))
        assertFalse(SharedAlarmClearGate(app).pending)
        assertTrue(SharedAlarmClearGate(app).recordLostFence("synthetic-fence"))
        assertEquals("synthetic-fence", SharedAlarmClearGate(app).lostFence)
    }

    @Test
    fun thePendingHomeClearSurvivesARefusedPreferencesWrite() {
        assertTrue(SharedAlarmClearGate(contextWithRefusedPreferenceWrites()).record(true))
        val restarted = SharedAlarmClearGate(app)
        assertTrue(restarted.pending)
        assertTrue(restarted.record(false))
        assertFalse(SharedAlarmClearGate(app).pending)
    }

    @Test
    fun aMarkerOnlyClearCanFinishWhilePreferencesRefuseWrites() {
        val prefs = app.getSharedPreferences("alarm_presence", Context.MODE_PRIVATE)
        assertTrue(prefs.edit().putBoolean("clear_pending", false).commit())
        val gate = SharedAlarmClearGate(contextWithRefusedPreferenceWrites())
        assertTrue(gate.record(true))
        assertTrue(gate.pending)
        assertTrue(gate.record(false))
        assertFalse(SharedAlarmClearGate(app).pending)
    }

    @Test
    fun aClearOwedInPreferencesStaysPendingAfterAFailedCommitChangesTheInMemoryValue() {
        val prefs = app.getSharedPreferences("alarm_presence", Context.MODE_PRIVATE)
        assertTrue(prefs.edit().putBoolean("clear_pending", true).commit())
        val gate = SharedAlarmClearGate(contextWithRefusedPreferenceWrites())

        assertTrue(gate.pending)
        repeat(2) {
            assertFalse(gate.record(false))
            assertTrue(gate.pending)
        }
        assertTrue(SharedAlarmClearGate(app).pending)
    }

    private fun contextWithRefusedPreferenceWrites(): Context {
        val prefs = app.getSharedPreferences("alarm_presence", Context.MODE_PRIVATE)
        var inMemoryPending = prefs.getBoolean("clear_pending", false)
        return object : ContextWrapper(app) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                object : SharedPreferences by prefs {
                    override fun getBoolean(key: String, defValue: Boolean): Boolean =
                        if (key == "clear_pending") inMemoryPending else prefs.getBoolean(key, defValue)

                    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor by prefs.edit() {
                        private var pending = inMemoryPending

                        override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor {
                            check(key == "clear_pending")
                            pending = value
                            return this
                        }

                        override fun commit(): Boolean {
                            inMemoryPending = pending
                            return false
                        }
                    }
                }
        }
    }

    @Test
    fun aRefusedTokenStaysRecordedForTheNextProcessUntilItIsCleared() {
        SharedAlarmClearGate(app).unrecognizedToken = "synthetic-marker"
        assertEquals("synthetic-marker", SharedAlarmClearGate(app).unrecognizedToken)
        SharedAlarmClearGate(app).unrecognizedToken = null
        assertEquals(null, SharedAlarmClearGate(app).unrecognizedToken)
    }

    @Test
    fun aRevokeNeedsNoValidatedInternetAndKeepsRetryingOften() {
        val spec = hestiaDeviceRevocationRequest().workSpec
        // A hestia on the local network is reachable while the internet is down.
        assertEquals(androidx.work.NetworkType.NOT_REQUIRED, spec.constraints.requiredNetworkType)
        assertEquals(androidx.work.BackoffPolicy.LINEAR, spec.backoffPolicy)
    }

    @Test
    fun aStartWithoutAnActivitySchedulesTheRevokesLeftOnDisk() {
        holdJobs()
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
    fun onlyAnUnavailableGeofenceServiceMeansLocationAccuracyIsOff() {
        fun result(code: Int, located: Boolean = true) = alarmFenceResult(ApiException(Status(code)), located)
        assertEquals(AlarmFenceResult.AccuracyOff, result(GeofenceStatusCodes.GEOFENCE_NOT_AVAILABLE))
        assertEquals(AlarmFenceResult.LocationOff, result(GeofenceStatusCodes.GEOFENCE_NOT_AVAILABLE, located = false))
        assertEquals(AlarmFenceResult.Failed, result(GeofenceStatusCodes.GEOFENCE_TOO_MANY_GEOFENCES))
        assertEquals(AlarmFenceResult.Failed, alarmFenceResult(SecurityException("synthetic"), true))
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
