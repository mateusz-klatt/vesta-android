package ie.klatt.vesta

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Intent
import android.location.LocationManager
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.testing.TestListenableWorkerBuilder
import kotlinx.coroutines.runBlocking
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.google.android.gms.common.internal.safeparcel.SafeParcelable
import com.google.android.gms.common.internal.safeparcel.SafeParcelableSerializer
import com.google.android.gms.location.Geofence
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBroadcastPendingResult

/** An application like [VestaApplication], but with a synthetic server and an in-memory home. */
internal class AlarmHostTestApplication : Application(), AlarmPresenceHost {
    val requests = mutableListOf<HestiaRequest>()
    val store = MemoryAlarmEnrollmentStore()
    var vaultLocked = false
    var reportStatus = 200
    override val alarm: AlarmPresenceCoordinator by lazy {
        AlarmPresenceCoordinator(
            store = store,
            geofence = object : AlarmGeofenceMonitor {
                override fun replace(home: AlarmHome, requestId: String, onSettled: (AlarmFenceResult) -> Unit) = true
                override fun clear() = Unit
            },
            scheduler = WorkAlarmRefreshScheduler(this),
            locator = AlarmLocator { null },
            reporter = HestiaAlarmPresenceApi(HestiaTransport { request ->
                synchronized(requests) { requests += request }
                HestiaResponse(
                    reportStatus,
                    if (reportStatus == 401) """{"ok":false,"error":"device_token_invalid"}"""
                    else """{"ok":true,"device_id":"synthetic","state":"away","reported_at":1,"effective_armed":false}""",
                )
            }),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
            locationGranted = { true },
            headlessCredential = { if (vaultLocked) throw IOException("Synthetic locked vault") else null },
            clearGate = SharedAlarmClearGate(this),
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
    fun aDeliveryQueuedBeforeTheUpdateDoesNotProbeAnInvalidToken() {
        val app = enrolledApp()
        val manager = WorkManager.getInstance(app)
        val oldDelivery = OneTimeWorkRequestBuilder<AlarmPresenceRefreshWorker>().build()
        manager.enqueue(oldDelivery).result.get()
        val origin = checkNotNull(HestiaOrigin.parse("https://hestia.example.test"))
        app.alarm.onAccess(true, AlarmReporterCredential(origin, "hdt1.synthetic-device-token"), paired = true)
        app.alarm.onPlace(AlarmPlace.Away)
        app.reportStatus = 401
        app.alarm.onForeground()
        assertEquals(1, app.requests.size)
        assertEquals(
            alarmAccountKey(origin, "hdt1.synthetic-device-token"),
            SharedAlarmClearGate(app).unrecognizedToken,
        )

        app.reportStatus = 200
        val oldPeriodic = manager.getWorkInfosForUniqueWork("alarm-presence-refresh").get().single()
        val requestCounts = runBlocking {
            TestListenableWorkerBuilder<AlarmPresenceRefreshWorker>(app).setId(oldDelivery.id).build().doWork()
            val afterDelivery = app.requests.size
            TestListenableWorkerBuilder<AlarmPresenceRefreshWorker>(app).setId(oldPeriodic.id).build().doWork()
            afterDelivery to app.requests.size
        }
        assertEquals(1 to 2, requestCounts)
        assertEquals(AlarmRepair.None, app.alarm.ui.value.repair)
        assertEquals(null, SharedAlarmClearGate(app).unrecognizedToken)
    }

    @Test
    fun aReconcileThatFindsTheVaultLockedRetriesAFewTimes() {
        val app = enrolledApp()
        app.vaultLocked = true
        fun run(attempts: Int) = runBlocking {
            TestListenableWorkerBuilder<AlarmGeofenceReconcileWorker>(app).setRunAttemptCount(attempts).build().doWork()
        }
        assertEquals(ListenableWorker.Result.retry(), run(0))
        assertEquals(ListenableWorker.Result.success(), run(8))
        app.vaultLocked = false
        assertEquals(ListenableWorker.Result.success(), run(0))
    }

    @Test
    fun aFenceErrorFromPlayServicesForgetsThePlaceAndQueuesAReconcile() {
        val app = enrolledApp()
        AlarmGeofenceReceiver().onReceive(app, Intent().putExtra("gms_error_code", 1000))
        assertFenceReplaced(app)
        assertEquals(1, reconciles(app))
    }

    @Test
    fun recoveryReplacesTheFenceUnlessOnlyTheBootCompleted() {
        val app = enrolledApp()
        val receiver = AlarmGeofenceRecoveryReceiver()
        receiver.onReceive(app, Intent(Intent.ACTION_TIME_CHANGED))
        // This store already belongs to the current boot, so its fence and place stand.
        receiver.onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertEquals("synthetic-home", app.store.read().homeId)
        receiver.onReceive(app, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
        assertFenceReplaced(app)
        assertEquals(0, reconciles(app))
    }

    @Test
    fun aTransitionHoldsItsBroadcastUntilTheDeliveryIsStored() {
        val held = HeldExecutor()
        val app = enrolledApp(taskExecutor = held)
        held.holding = true
        val (receiver, finished) = deliverTransition(app)
        assertEquals(AlarmPlace.Home, app.store.read().lastPlace)
        assertTrue(app.store.read().undelivered)
        assertTrue(shadowOf(receiver).wentAsync())
        assertFalse(finished.isDone)

        held.release()
        idleMain()
        assertTrue(finished.isDone)
        assertTrue(shadowOf(receiver).wentAsync())
        assertEquals(1, WorkManager.getInstance(app).getWorkInfosForUniqueWork("alarm-presence-delivery").get().size)
    }

    @Test
    fun aDeliveryNotStoredInTimeFinishesTheBroadcastAndIsQueuedOnTheNextWake() {
        val held = HeldExecutor()
        val app = enrolledApp(taskExecutor = held)
        held.holding = true
        val (_, finished) = deliverTransition(app)
        assertFalse(finished.isDone)
        // The enqueue never completes; the broadcast still ends in time.
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(6))
        assertTrue(finished.isDone)
        assertTrue(app.store.read().undelivered)
        assertEquals(AlarmPlace.Home, app.store.read().lastPlace)
        // WorkManager's own work is not left waiting for a later test.
        held.release()
        idleMain()
    }

    /** Sends an ENTER for the stored home through the real receiver, as Play services would. */
    private fun deliverTransition(app: AlarmHostTestApplication): Pair<AlarmGeofenceReceiver, java.util.concurrent.Future<*>> {
        val fence = homeGeofenceRequest(checkNotNull(AlarmHome.of(10.0, 20.0)), "synthetic-home").geofences.single()
        val intent = Intent()
            .putExtra("com.google.android.location.intent.extra.transition", Geofence.GEOFENCE_TRANSITION_ENTER)
            .putExtra(
                "com.google.android.location.intent.extra.geofence_list",
                arrayListOf(SafeParcelableSerializer.serializeToBytes(fence as SafeParcelable)),
            )
        val receiver = AlarmGeofenceReceiver()
        val create = ShadowBroadcastPendingResult::class.java.getDeclaredMethod(
            "create", Int::class.java, String::class.java, android.os.Bundle::class.java, Boolean::class.java,
        ).apply { isAccessible = true }
        val pending = create.invoke(null, 0, null, null, false) as BroadcastReceiver.PendingResult
        BroadcastReceiver::class.java.getDeclaredMethod("setPendingResult", BroadcastReceiver.PendingResult::class.java)
            .invoke(receiver, pending)
        receiver.onReceive(app, intent)
        idleMain()
        return receiver to Shadow.extract<ShadowBroadcastPendingResult>(pending).future
    }

    private fun idleMain() = shadowOf(Looper.getMainLooper()).idle()

    /** WorkManager's own tasks, run at once unless held, as a slow disk would hold them. */
    private class HeldExecutor : java.util.concurrent.Executor {
        @Volatile var holding = false
        private val held = java.util.concurrent.ConcurrentLinkedQueue<Runnable>()
        override fun execute(command: Runnable) {
            if (holding) held.add(command) else command.run()
        }
        fun release() {
            holding = false
            while (true) (held.poll() ?: return).run()
        }
    }

    @Test
    fun aBroadcastFinishesOnlyAfterItsWork() {
        val work = CompletableDeferred<Unit>()
        var finished = false
        finishAfter(finish = { finished = true }) { work.await() }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(false, finished)
        work.complete(Unit)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(finished)
    }

    @Test
    fun aBroadcastWhoseWorkHoldsTheMainThreadFinishesAtItsDeadline() {
        val finished = CountDownLatch(1)
        val finishes = AtomicInteger()
        var finishedMeanwhile = false
        finishAfter(finish = { finishes.incrementAndGet(); finished.countDown() }, deadlineMillis = 1) {
            // On the main thread, as a stalled vault write would be. Only the deadline can end this wait in time.
            finishedMeanwhile = finished.await(10, TimeUnit.SECONDS)
        }
        assertTrue(finishedMeanwhile)
        assertEquals(1, finishes.get())
    }

    @Test
    fun aBootThatFindsTheVaultLockedQueuesAReconcile() {
        val app = enrolledApp()
        app.vaultLocked = true
        AlarmGeofenceRecoveryReceiver().onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertEquals(1, reconciles(app))
    }

    @Test
    fun switchingLocationOffLosesTheFenceAndSwitchingItOnRecoversIt() {
        val app = enrolledApp()
        val location = shadowOf(app.getSystemService(LocationManager::class.java))
        location.setLocationEnabled(false)
        AlarmGeofenceRecoveryReceiver().onReceive(app, Intent(LocationManager.PROVIDERS_CHANGED_ACTION))
        assertFenceReplaced(app)
        assertEquals(1, reconciles(app))

        val lost = app.store.read().homeId
        location.setLocationEnabled(true)
        AlarmGeofenceRecoveryReceiver().onReceive(app, Intent(LocationManager.PROVIDERS_CHANGED_ACTION))
        assertTrue(app.store.read().homeId != lost)
    }

    private fun enrolledApp(taskExecutor: java.util.concurrent.Executor? = null): AlarmHostTestApplication {
        val app = ApplicationProvider.getApplicationContext<AlarmHostTestApplication>()
        // Never runs a job, so the tests see only what was queued.
        val configuration = Configuration.Builder().setExecutor { }
        taskExecutor?.let(configuration::setTaskExecutor)
        WorkManagerTestInitHelper.initializeTestWorkManager(app, configuration.build())
        app.store.update {
            AlarmEnrollment(reporting = true, home = AlarmHome.of(10.0, 20.0), homeId = "synthetic-home", lastPlace = AlarmPlace.Away)
        }
        return app
    }

    private fun assertFenceReplaced(app: AlarmHostTestApplication) {
        assertTrue(app.store.read().homeId != "synthetic-home")
        assertEquals(null, app.store.read().lastPlace)
        assertTrue(app.store.read().reporting)
    }

    private fun reconciles(app: AlarmHostTestApplication): Int =
        WorkManager.getInstance(app).getWorkInfosForUniqueWork("alarm-geofence-reconcile").get().size

    @Test
    fun aBlockedDeliveryRetriesAFewTimesThenLeavesItToTheNextAccess() {
        val app = ApplicationProvider.getApplicationContext<AlarmHostTestApplication>()
        app.store.update { AlarmEnrollment(reporting = true, home = AlarmHome.of(10.0, 20.0), homeId = "synthetic-home", lastPlace = AlarmPlace.Away) }
        // Access resolved, but this device's token cannot report presence yet.
        app.alarm.onAccess(true, null, paired = true)
        // Observed by this process.
        app.alarm.onPlace(AlarmPlace.Away, listOf("synthetic-home"))
        fun run(attempts: Int) = runBlocking {
            TestListenableWorkerBuilder<AlarmPresenceRefreshWorker>(app).setRunAttemptCount(attempts).build().doWork()
        }
        assertEquals(ListenableWorker.Result.retry(), run(0))
        assertEquals(ListenableWorker.Result.success(), run(8))
        assertTrue(app.requests.isEmpty())
    }
}
