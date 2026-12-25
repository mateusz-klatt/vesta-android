package ie.klatt.vesta

import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.await
import androidx.work.impl.background.systemjob.SystemJobService
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.workDataOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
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
        var entered = CompletableDeferred<Unit>()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = VestaApplication::class)
class AlarmPlatformTest {
    private val app: VestaApplication get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        HeldWorker.entered = CompletableDeferred()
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
    fun aBackUpDeliveryLeavesTheQueuedOneAlone() {
        val scheduler = WorkAlarmRefreshScheduler(app)
        val manager = WorkManager.getInstance(app)
        fun queued() = manager.getWorkInfosForUniqueWork("alarm-presence-delivery").get().filter { !it.state.isFinished }
        scheduler.backUpDelivery()
        val backup = queued().single()
        assertTrue(backup.initialDelayMillis > 0)
        scheduler.deliverSoon()
        val delivery = queued().single()
        assertTrue(delivery.id != backup.id)
        scheduler.backUpDelivery()
        assertEquals(delivery.id, queued().single().id)
        scheduler.cancel()
        assertTrue(queued().isEmpty())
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
        // Held by a constraint before its first attempt.
        val waiting = androidx.work.OneTimeWorkRequestBuilder<HestiaDeviceRevocationWorker>()
            .setConstraints(
                androidx.work.Constraints.Builder().setRequiredNetworkType(androidx.work.NetworkType.CONNECTED).build(),
            )
            .build()
        manager.enqueueUniqueWork("hestia-device-revocations", ExistingWorkPolicy.KEEP, waiting).result.get()
        scheduleHestiaDeviceRevocations(app)
        val work = manager.getWorkInfosForUniqueWork("hestia-device-revocations").get().single()
        assertEquals(waiting.id, work.id)
    }

    private suspend fun enqueueBackedOffRevoke(attempts: Int = 1): Pair<WorkInfo, java.io.File> {
        val manager = WorkManager.getInstance(app)
        val blocker = java.io.File(app.noBackupFilesDir, "hestia-device-revocations.v1/0.revoke")
        assertTrue(blocker.mkdirs())
        scheduleHestiaDeviceRevocations(app)
        var waiting = withTimeout(10_000) {
            manager.getWorkInfosForUniqueWorkFlow("hestia-device-revocations")
                .first { infos -> infos.any { it.state == WorkInfo.State.ENQUEUED && it.runAttemptCount == 1 } }
                .single { it.state == WorkInfo.State.ENQUEUED }
        }
        val driver = checkNotNull(WorkManagerTestInitHelper.getTestDriver(app))
        for (attempt in 2..attempts) {
            driver.setInitialDelayMet(waiting.id)
            waiting = withTimeout(10_000) {
                manager.getWorkInfosForUniqueWorkFlow("hestia-device-revocations")
                    .first { infos ->
                        infos.any { it.id == waiting.id && it.state == WorkInfo.State.ENQUEUED && it.runAttemptCount == attempt }
                    }
                    .single { it.id == waiting.id }
            }
        }
        return waiting to blocker
    }

    @Test
    fun aNewRevokeAfterFailedAttemptsReplacesBackoffAndRunsAtOnce() = runBlocking {
        val manager = WorkManager.getInstance(app)
        val (backedOff, blocker) = enqueueBackedOffRevoke(attempts = 2)
        assertTrue(backedOff.nextScheduleTimeMillis > System.currentTimeMillis())

        assertTrue(blocker.delete())
        scheduleHestiaDeviceRevocations(app)

        val immediate = manager.getWorkInfosForUniqueWork("hestia-device-revocations").get()
        assertTrue(immediate.none { it.id == backedOff.id && it.state == WorkInfo.State.ENQUEUED })
        val completed = withTimeout(10_000) {
            manager.getWorkInfosForUniqueWorkFlow("hestia-device-revocations")
                .first { infos -> infos.any { it.id != backedOff.id && it.state == WorkInfo.State.SUCCEEDED } }
                .single { it.id != backedOff.id && it.state == WorkInfo.State.SUCCEEDED }
        }
        assertEquals(WorkInfo.State.SUCCEEDED, completed.state)
    }

    @Test
    fun aNewRevokeReplacesABackingOffWorkerWithABlockedFollowUp() = runBlocking {
        val manager = WorkManager.getInstance(app)
        val (backedOff, blocker) = enqueueBackedOffRevoke(attempts = 1)
        val followUp = hestiaDeviceRevocationRequest()
        manager.enqueueUniqueWork("hestia-device-revocations", ExistingWorkPolicy.APPEND_OR_REPLACE, followUp).await()
        val before = manager.getWorkInfosForUniqueWork("hestia-device-revocations").get()
        assertEquals(WorkInfo.State.ENQUEUED, before.single { it.id == backedOff.id }.state)
        assertEquals(WorkInfo.State.BLOCKED, before.single { it.id == followUp.id }.state)

        assertTrue(blocker.delete())
        scheduleHestiaDeviceRevocations(app)

        val immediate = manager.getWorkInfosForUniqueWork("hestia-device-revocations").get()
        assertTrue(immediate.none { it.id == backedOff.id && it.state == WorkInfo.State.ENQUEUED })
        val completed = withTimeout(10_000) {
            manager.getWorkInfosForUniqueWorkFlow("hestia-device-revocations")
                .first { infos ->
                    infos.any { it.id != backedOff.id && it.id != followUp.id && it.state == WorkInfo.State.SUCCEEDED }
                }
                .single { it.id != backedOff.id && it.id != followUp.id && it.state == WorkInfo.State.SUCCEEDED }
        }
        assertEquals(WorkInfo.State.SUCCEEDED, completed.state)
    }

    @Test
    fun aProcessStartKeepsABackingOffRevokeWorkerOnItsDelay() = runBlocking {
        val manager = WorkManager.getInstance(app)
        val (backedOff, _) = enqueueBackedOffRevoke(attempts = 2)
        val nextSchedule = backedOff.nextScheduleTimeMillis

        resumeHestiaDeviceRevocations(HestiaDeviceCredentialStore(app)) {
            scheduleHestiaDeviceRevocations(app, ExistingWorkPolicy.KEEP)
        }

        val work = manager.getWorkInfosForUniqueWork("hestia-device-revocations").get().single()
        assertEquals(backedOff.id, work.id)
        assertEquals(WorkInfo.State.ENQUEUED, work.state)
        assertEquals(2, work.runAttemptCount)
        assertEquals(nextSchedule, work.nextScheduleTimeMillis)
    }

    @Test
    fun aRevokeJobBeforeItsFirstAttemptIsNotReplaced() = runBlocking {
        val manager = WorkManager.getInstance(app)
        val first = androidx.work.OneTimeWorkRequestBuilder<HestiaDeviceRevocationWorker>()
            .setInitialDelay(1, java.util.concurrent.TimeUnit.HOURS)
            .build()
        manager.enqueueUniqueWork("hestia-device-revocations", ExistingWorkPolicy.KEEP, first).await()
        val before = manager.getWorkInfosForUniqueWork("hestia-device-revocations").get().single()
        assertEquals(WorkInfo.State.ENQUEUED, before.state)
        assertEquals(0, before.runAttemptCount)

        scheduleHestiaDeviceRevocations(app)
        val work = manager.getWorkInfosForUniqueWork("hestia-device-revocations").get().single()
        assertEquals(first.id, work.id)
        assertEquals(WorkInfo.State.ENQUEUED, work.state)
        assertEquals(0, work.runAttemptCount)
    }

    @Test
    fun aNewRevokeAppendsOnceToARunningWorkerWithoutReplacingIt() = runBlocking {
        val manager = WorkManager.getInstance(app)
        val running = androidx.work.OneTimeWorkRequestBuilder<HeldWorker>().build()
        manager.enqueueUniqueWork("hestia-device-revocations", ExistingWorkPolicy.KEEP, running).await()
        try {
            withTimeout(10_000) { HeldWorker.entered.await() }
            val before = manager.getWorkInfosForUniqueWork("hestia-device-revocations").get().single()
            assertEquals(running.id, before.id)
            assertEquals(WorkInfo.State.RUNNING, before.state)

            scheduleHestiaDeviceRevocations(app)
            val afterFirst = manager.getWorkInfosForUniqueWork("hestia-device-revocations").get()
            assertEquals(WorkInfo.State.RUNNING, afterFirst.single { it.id == running.id }.state)
            val blocked = afterFirst.single { it.state == WorkInfo.State.BLOCKED }
            assertEquals(0, blocked.runAttemptCount)

            scheduleHestiaDeviceRevocations(app)
            val afterSecond = manager.getWorkInfosForUniqueWork("hestia-device-revocations").get()
            assertEquals(2, afterSecond.size)
            assertEquals(WorkInfo.State.RUNNING, afterSecond.single { it.id == running.id }.state)
            assertEquals(blocked.id, afterSecond.single { it.state == WorkInfo.State.BLOCKED }.id)
        } finally {
            manager.cancelUniqueWork("hestia-device-revocations").await()
        }
    }

    @Test
    fun concurrentSchedulesAndReplacingARunningWorkerKeepAnActiveJob() = runBlocking {
        val manager = WorkManager.getInstance(app)
        val (backedOff, blocker) = enqueueBackedOffRevoke(attempts = 1)
        assertTrue(blocker.delete())

        listOf(
            async(Dispatchers.Default) { scheduleHestiaDeviceRevocations(app) },
            async(Dispatchers.Default) { scheduleHestiaDeviceRevocations(app) },
        ).awaitAll()
        val immediate = manager.getWorkInfosForUniqueWork("hestia-device-revocations").get()
        assertTrue(immediate.none { it.id == backedOff.id && it.state == WorkInfo.State.ENQUEUED })
        withTimeout(10_000) {
            manager.getWorkInfosForUniqueWorkFlow("hestia-device-revocations")
                .first { infos -> infos.any { it.id != backedOff.id && it.state == WorkInfo.State.SUCCEEDED } }
        }

        // If a backed-off worker starts between the check and REPLACE, the replacement still runs for owed records.
        HeldWorker.entered = CompletableDeferred()
        val running = androidx.work.OneTimeWorkRequestBuilder<HeldWorker>().build()
        manager.enqueueUniqueWork("hestia-device-revocations", ExistingWorkPolicy.REPLACE, running).await()
        withTimeout(10_000) { HeldWorker.entered.await() }
        assertTrue(blocker.mkdirs())

        scheduleHestiaDeviceRevocations(app, ExistingWorkPolicy.REPLACE)
        val replacement = withTimeout(10_000) {
            manager.getWorkInfosForUniqueWorkFlow("hestia-device-revocations")
                .first { infos ->
                    infos.any { it.id != running.id && it.state == WorkInfo.State.ENQUEUED && it.runAttemptCount == 1 }
                }
                .single { it.id != running.id && it.state == WorkInfo.State.ENQUEUED }
        }
        assertEquals(1, replacement.runAttemptCount)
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
        assertTrue(PersistentAlarmClearGate(app).record(true))
        assertTrue(PersistentAlarmClearGate(app).pending)
        assertTrue(PersistentAlarmClearGate(app).record(false))
        assertFalse(PersistentAlarmClearGate(app).pending)
        assertTrue(PersistentAlarmClearGate(app).recordLostFence("synthetic-fence"))
        assertEquals("synthetic-fence", PersistentAlarmClearGate(app).lostFence)
    }

    @Test
    fun anUnreadableLegacyBackupMasksPresenceUntilTheBackupCanBeImported() {
        val directory = java.io.File(app.applicationInfo.dataDir, "shared_prefs").apply { mkdirs() }
        val primary = java.io.File(directory, "alarm_presence.xml").apply {
            writeText("""<map><boolean name="clear_pending" value="false"/><string name="lost_fence">primary</string></map>""")
        }
        val backup = java.io.File(directory, "alarm_presence.xml.bak").apply { mkdir() }
        val gate = PersistentAlarmClearGate(app)
        assertTrue(gate.pending)
        assertFalse(gate.recordLostFence("blocked"))
        assertTrue(primary.isFile)
        assertTrue(backup.isDirectory)

        assertTrue(backup.delete())
        backup.writeText("""<map><boolean name="clear_pending" value="true"/><string name="lost_fence">backup</string><string name="unrecognized_token">synthetic-token</string></map>""")
        assertTrue(PersistentAlarmClearGate(app).pending)
        assertEquals("backup", PersistentAlarmClearGate(app).lostFence)
        assertEquals("synthetic-token", PersistentAlarmClearGate(app).unrecognizedToken)
        assertFalse(primary.exists())
        assertFalse(backup.exists())
    }

    @Test
    fun aRefusedTokenStaysRecordedForTheNextProcessUntilItIsCleared() {
        PersistentAlarmClearGate(app).unrecognizedToken = "synthetic-marker"
        assertEquals("synthetic-marker", PersistentAlarmClearGate(app).unrecognizedToken)
        PersistentAlarmClearGate(app).unrecognizedToken = null
        assertEquals(null, PersistentAlarmClearGate(app).unrecognizedToken)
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
    fun theRevokeWorkerDoesNotRetryWhatCanOnlyBeSetAside() {
        val archive = java.io.File(app.noBackupFilesDir, "hestia-device-revocations.v1/0.synthetic.queue.corrupt")
        checkNotNull(archive.parentFile).mkdirs()
        archive.writeBytes(ByteArray(4))
        val worker = TestListenableWorkerBuilder<HestiaDeviceRevocationWorker>(app).build()
        // Work that a sign-out appended meanwhile runs only after a success.
        val expected = ListenableWorker.Result.success(workDataOf(RevocationsSetAside to true))
        assertEquals(expected, runBlocking { worker.doWork() })
        assertTrue(archive.exists())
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
