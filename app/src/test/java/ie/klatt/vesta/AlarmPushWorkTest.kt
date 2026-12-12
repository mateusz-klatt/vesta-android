package ie.klatt.vesta

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** An application like [VestaApplication], but with synthetic FCM and hestia. */
internal class AlarmPushTestApplication : Application(), AlarmPushHost {
    var deletes = 0
    var deletionFails = false
    var storageLocked = false
    val posts = mutableListOf<String>()
    private val messaging = object : AlarmPushMessaging {
        override val available = true
        override suspend fun token(): String = "fcm-after-$deletes"
        override suspend fun deleteToken() {
            if (deletionFails) throw IOException("Synthetic FCM failure")
            deletes++
        }
    }
    private val registrar = object : AlarmPushRegistrar {
        override suspend fun register(session: HestiaSession, installId: String, token: String): AlarmPushResult {
            posts += "$token ${session.user}"
            return AlarmPushResult.Done
        }
        override suspend fun unregister(session: HestiaSession, installId: String) = AlarmPushResult.Done
    }
    private val coordinator by lazy {
        AlarmPushCoordinator(
            store = SharedAlarmPushPreferences(this),
            messaging = messaging,
            registrar = registrar,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
            scheduleInvalidation = { scheduleAlarmTokenInvalidation(this) },
            notificationsAllowed = { true },
        )
    }
    override val alarmPush: AlarmPushCoordinator
        get() = if (storageLocked) throw IOException("Synthetic locked storage") else coordinator
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = AlarmPushTestApplication::class)
class AlarmPushWorkTest {
    private val app: AlarmPushTestApplication = ApplicationProvider.getApplicationContext()
    private val prefs by lazy { SharedAlarmPushPreferences(app) }
    private val origin = checkNotNull(HestiaOrigin.parse("https://hestia.example"))

    private fun initializeWork() = WorkManagerTestInitHelper.initializeTestWorkManager(
        app,
        Configuration.Builder().setExecutor(SynchronousExecutor()).build(),
    )

    private fun signIn(user: String) {
        val session = HestiaSession(origin, user, "fixture-session-$user")
        app.alarmPush.onSession(session)
        app.alarmPush.onAccess(session, allowed = true, known = true)
    }

    private fun runWorker(): ListenableWorker.Result = runBlocking {
        TestListenableWorkerBuilder<AlarmTokenInvalidationWorker>(app).build().doWork()
    }

    @Test
    fun aFailedDeletionSucceedsInTheWorkerWithoutAnyForeground() {
        initializeWork()
        signIn("fixture-owner")
        app.alarmPush.setEnabled(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("fcm-after-0 fixture-owner"), app.posts)

        // The owner's session expires and another account signs in while FCM refuses the deletion.
        app.alarmPush.onSession(null)
        app.deletionFails = true
        val other = HestiaSession(origin, "fixture-other", "fixture-session-other")
        app.alarmPush.onSession(other)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(prefs.invalidationPending)
        assertEquals(0, app.deletes)

        app.deletionFails = false
        val manager = WorkManager.getInstance(app)
        val work = manager.getWorkInfosForUniqueWork(AlarmTokenInvalidationWork).get().single { !it.state.isFinished }
        assertEquals(WorkInfo.State.ENQUEUED, work.state)
        assertEquals(NetworkType.CONNECTED, work.constraints.requiredNetworkType)
        checkNotNull(WorkManagerTestInitHelper.getTestDriver(app)).setAllConstraintsMet(work.id)
        var state = manager.getWorkInfoById(work.id).get()?.state
        var rounds = 0
        while (state?.isFinished != true && rounds < 200) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
            state = manager.getWorkInfoById(work.id).get()?.state
            rounds++
        }
        assertEquals(WorkInfo.State.SUCCEEDED, state)
        assertEquals(1, app.deletes)
        assertFalse(prefs.invalidationPending)
        assertEquals(1, app.posts.size)
    }

    @Test
    fun aStaleWorkerLeavesANewRegistrationAlone() {
        initializeWork()
        signIn("fixture-owner")
        app.alarmPush.setEnabled(true)
        app.alarmPush.stop(null)
        signIn("fixture-other")
        app.alarmPush.setEnabled(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, app.deletes)
        assertEquals("fcm-after-1 fixture-other", app.posts.last())

        assertEquals(ListenableWorker.Result.success(), runWorker())
        assertEquals(1, app.deletes)
        assertTrue(prefs.enabled)
        assertNotNull(prefs.registeredFingerprint)
        assertEquals(2, app.posts.size)
    }

    @Test
    fun aColdStartRetriesUntilStorageUnlocksAndFcmDeletes() {
        prefs.invalidationPending = true
        app.storageLocked = true
        assertEquals(ListenableWorker.Result.retry(), runWorker())
        app.storageLocked = false
        app.deletionFails = true
        assertEquals(ListenableWorker.Result.retry(), runWorker())
        assertTrue(prefs.invalidationPending)
        app.deletionFails = false
        assertEquals(ListenableWorker.Result.success(), runWorker())
        assertEquals(1, app.deletes)
        assertFalse(prefs.invalidationPending)
    }
}

/** Its starts resume nothing until the test runs [startupDispatcher]. */
internal class AlarmPushStartApplication : VestaApplication() {
    override val startupDispatcher: TestDispatcher = StandardTestDispatcher()
}

/** The process died after it recorded the deletion it owes and before WorkManager stored the job. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = AlarmPushStartApplication::class)
class AlarmPushStartTest {
    private val app: AlarmPushStartApplication = ApplicationProvider.getApplicationContext()

    private fun work() = WorkManager.getInstance(app).getWorkInfosForUniqueWork(AlarmTokenInvalidationWork).get()

    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        HestiaSignIns.account = null
        // Robolectric has already started the app once; that start ends here, with nothing owed.
        app.startupDispatcher.scheduler.runCurrent()
    }

    @Test
    fun aStartSchedulesADeletionThatHasNoStoredWork() {
        SharedAlarmPushPreferences(app).invalidationPending = true
        assertTrue(work().isEmpty())
        app.onCreate()
        app.startupDispatcher.scheduler.runCurrent()
        assertEquals(WorkInfo.State.ENQUEUED, work().single().state)
    }

    @Test
    fun anotherStartKeepsTheStoredWorkAndNothingOwedSchedulesNone() = runBlocking {
        resumeAlarmTokenInvalidation(app)
        assertTrue(work().isEmpty())
        SharedAlarmPushPreferences(app).invalidationPending = true
        resumeAlarmTokenInvalidation(app)
        val stored = work().single().id
        resumeAlarmTokenInvalidation(app)
        assertEquals(stored, work().single().id)
    }

    @Test
    fun theRevokeWorkerRecordsAnInterruptedSignOutAndRetriesWhileTheVaultIsLocked() = runBlocking<Unit> {
        // The app's own start is suspended midway for good, and the worker does not wait for it. There is no Android
        // Keystore here, so this record cannot be read.
        java.io.File(app.noBackupFilesDir, "hestia-device-credential.v1").writeBytes(byteArrayOf(1) + ByteArray(64))
        assertTrue(HestiaInstallationSessionStore(app).beginSignOut(HestiaSignOutDestination.SignIn))
        val worker = TestListenableWorkerBuilder<HestiaDeviceRevocationWorker>(app).build()
        // As WorkManager runs it, away from the main thread, which it needs for a moment.
        val result = async(Dispatchers.Default) { worker.doWork() }
        withTimeout(20_000) {
            while (!result.isCompleted) {
                shadowOf(Looper.getMainLooper()).idle()
                delay(5)
            }
        }
        assertEquals(ListenableWorker.Result.retry(), result.await())
        val owed = checkNotNull(HestiaDeviceCredentialStore(app).owedSignOut())
        assertTrue(owed.device != null)
        assertFalse(owed.local)
    }

    @Test
    fun aStartThatCannotReadTheFlagLetsTheWorkerDecide() = runBlocking {
        val locked = object : ContextWrapper(app) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                throw IllegalStateException("Synthetic locked storage")

            override fun getApplicationContext(): Context = app
        }
        resumeAlarmTokenInvalidation(locked)
        assertEquals(1, work().size)
    }
}
