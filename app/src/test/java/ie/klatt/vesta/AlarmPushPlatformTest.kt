package ie.klatt.vesta

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "en-rUS")
class AlarmPushPlatformTest {
    private val context: Application = ApplicationProvider.getApplicationContext()
    private val notifications get() = context.getSystemService(NotificationManager::class.java)

    @After
    fun tearDown() {
        FirebaseApp.getApps(context).forEach { it.delete() }
    }

    @Test
    fun preferencesPersistAndTheInstallIdIsStable() {
        val first = SharedAlarmPushPreferences(context)
        first.enabled = true
        first.account = "account-key"
        first.registeredFingerprint = "fingerprint"
        first.invalidationPending = true
        first.unregisterOwed = "account-key"
        val id = first.installId
        val again = SharedAlarmPushPreferences(context)
        assertTrue(again.enabled)
        assertEquals("account-key", again.account)
        assertEquals("fingerprint", again.registeredFingerprint)
        assertTrue(again.invalidationPending)
        assertEquals("account-key", again.unregisterOwed)
        assertEquals(id, again.installId)
        again.account = null
        assertNull(SharedAlarmPushPreferences(context).account)
    }

    @Test
    fun theAlarmChannelIsHighImportance() {
        ensureAlarmNotificationChannel(context)
        val channel = checkNotNull(notifications.getNotificationChannel(AlarmNotificationChannel))
        assertEquals(NotificationManager.IMPORTANCE_HIGH, channel.importance)
        assertEquals("Alarm", channel.name)
    }

    @Test
    fun aNotificationNeedsThePermissionAndItsTapOpensTheAlarm() {
        shadowOf(context).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertFalse(showAlarmNotification(context, "Hestia", "Alarm: activity at home"))
        assertTrue(shadowOf(notifications).allNotifications.isEmpty())

        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertTrue(showAlarmNotification(context, null, " "))
        val posted = shadowOf(notifications).allNotifications.single()
        assertEquals(AlarmNotificationChannel, posted.channelId)
        assertEquals("Vesta", posted.extras.getString("android.title"))
        assertEquals("Alarm: activity at home", posted.extras.getString("android.text"))
        val tap = shadowOf(posted.contentIntent).savedIntent
        assertEquals(AlarmOpenAction, tap.action)
        assertTrue(isAlarmNotificationLaunch(tap.action, emptySet()))
        assertEquals(AlarmOpenAction, alarmOpenIntent(context).action)
    }

    @Test
    fun aForegroundPushShowsHestiasCopy() {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val service = Robolectric.buildService(VestaMessagingService::class.java).create().get()
        val extras = Bundle().apply {
            putString("gcm.n.e", "1")
            putString("gcm.n.title", "Hestia")
            putString("gcm.n.body", "Alarm: activity at home")
        }
        var received = 0
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val push = (context as AlarmPushHost).alarmPush
        SharedAlarmPushPreferences(context).enabled = true
        scope.launch { push.received.collect { received++ } }
        service.onMessageReceived(RemoteMessage(extras))
        shadowOf(Looper.getMainLooper()).idle()
        scope.cancel()
        assertEquals(1, received)
        val posted = shadowOf(notifications).allNotifications.single()
        assertEquals("Hestia", posted.extras.getString("android.title"))
        // Without a session nothing is posted to hestia for a new token.
        service.onNewToken("fixture-fcm-token")
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun dataOnlyPushesShowHestiasCopyAndOnlyTheSameKindIsReplaced() {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val service = Robolectric.buildService(VestaMessagingService::class.java).create().get()
        SharedAlarmPushPreferences(context).enabled = true
        val activity = "Alarm: activity at home"
        val idle = "Alarm: Auto mode cannot arm. There is no active presence device."
        for ((kind, body) in listOf("fired" to activity, "auto_idle" to idle, null to activity)) {
            service.onMessageReceived(RemoteMessage(Bundle().apply {
                kind?.let { putString("kind", it) }
                putString("title", "Hestia")
                putString("body", body)
            }))
        }
        shadowOf(Looper.getMainLooper()).idle()
        val posted = shadowOf(notifications).allNotifications
        assertTrue(posted.all { it.extras.getString("android.title") == "Hestia" })
        assertEquals(setOf(activity, idle), posted.map { it.extras.getString("android.text") }.toSet())
        assertEquals(2, posted.size)
    }

    @Test
    fun anAlertForAnAccountThatLeftIsNotShown() {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val service = Robolectric.buildService(VestaMessagingService::class.java).create().get()
        val message = RemoteMessage(Bundle().apply {
            putString("gcm.n.e", "1")
            putString("gcm.n.title", "Hestia")
        })
        val prefs = SharedAlarmPushPreferences(context)
        prefs.enabled = true
        prefs.invalidationPending = true
        service.onMessageReceived(message)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(shadowOf(notifications).allNotifications.isEmpty())
        prefs.invalidationPending = false
        service.onMessageReceived(message)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, shadowOf(notifications).allNotifications.size)
    }

    @Test
    fun anAlertThatArrivedBeforeTheDeletionEndedIsNotShownAfterIt() {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val service = Robolectric.buildService(VestaMessagingService::class.java).create().get()
        val prefs = SharedAlarmPushPreferences(context)
        prefs.enabled = true
        prefs.invalidationPending = true
        service.onMessageReceived(RemoteMessage(Bundle().apply {
            putString("gcm.n.e", "1")
            putString("gcm.n.title", "Hestia")
        }))
        // The deletion ends before the main thread gets to the alert.
        prefs.invalidationPending = false
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(shadowOf(notifications).allNotifications.isEmpty())
    }

    @Test
    fun turningAlertsOffAlsoRecordsTheTokenDeletion() {
        val prefs = SharedAlarmPushPreferences(context)
        assertTrue(prefs.turnOn())
        prefs.registeredFingerprint = "fingerprint"
        prefs.turnOff(invalidate = false)
        assertFalse(prefs.enabled)
        assertNull(prefs.registeredFingerprint)
        assertFalse(prefs.invalidationPending)
        assertTrue(prefs.turnOn())
        prefs.turnOff(invalidate = true)
        val next = SharedAlarmPushPreferences(context)
        assertFalse(next.enabled)
        assertTrue(next.invalidationPending)
    }

    @Test
    fun restoredAccessResumesNotificationsAfterRestartOnlyForTheSameAccount() {
        val origin = checkNotNull(HestiaOrigin.parse("https://hestia.example"))
        val session = HestiaSession(origin, "fixture-manager", "fixture-session")
        val other = HestiaSession(origin, "other-manager", "other-session")
        val calls = mutableListOf<String>()
        var token = "initial"
        val messaging = object : AlarmPushMessaging {
            override val available = true
            override suspend fun token() = token
            override suspend fun deleteToken() {
                calls += "delete FCM"
                token = "replacement"
            }
        }
        val registrar = object : AlarmPushRegistrar {
            override suspend fun register(session: HestiaSession, installId: String, token: String): AlarmPushResult {
                calls += "POST $token ${session.bearerToken}"
                return AlarmPushResult.Done
            }

            override suspend fun unregister(session: HestiaSession, installId: String): AlarmPushResult {
                calls += "DELETE ${session.bearerToken}"
                return AlarmPushResult.Done
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            fun coordinator() =
                AlarmPushCoordinator(SharedAlarmPushPreferences(context), messaging, registrar, scope) { true }
            val push = coordinator()
            push.onSession(session)
            push.onAccess(session, allowed = true, known = true)
            push.setEnabled(true)
            push.onAccess(session, allowed = false, known = true)
            assertFalse(SharedAlarmPushPreferences(context).enabled)

            val restored = coordinator()
            restored.onSession(session)
            restored.onAccess(session, allowed = false, known = false)
            assertFalse(SharedAlarmPushPreferences(context).enabled)
            restored.onAccess(session, allowed = true, known = true)
            assertTrue(SharedAlarmPushPreferences(context).enabled)
            assertEquals(
                listOf("POST initial fixture-session", "DELETE fixture-session", "delete FCM", "POST replacement fixture-session"),
                calls,
            )

            restored.onAccess(session, allowed = false, known = true)
            calls.clear()
            val switched = coordinator()
            switched.onSession(other)
            switched.onAccess(other, allowed = true, known = true)
            switched.onSession(session)
            switched.onAccess(session, allowed = true, known = true)
            assertFalse(SharedAlarmPushPreferences(context).enabled)
            assertTrue(calls.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    /** The token deletion is over, but hestia had already sent this one. */
    @Test
    fun anAlertIsNotShownOnceAlertsAreOff() {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val service = Robolectric.buildService(VestaMessagingService::class.java).create().get()
        fun receive() {
            service.onMessageReceived(RemoteMessage(Bundle().apply { putString("title", "Hestia") }))
            shadowOf(Looper.getMainLooper()).idle()
        }
        receive()
        assertTrue(shadowOf(notifications).allNotifications.isEmpty())

        SharedAlarmPushPreferences(context).enabled = true
        receive()
        assertEquals(1, shadowOf(notifications).allNotifications.size)
    }

    @Test
    fun aTokenFromFcmsWorkerThreadReachesTheMainThread() {
        val threads = mutableListOf<Thread>()
        val worker = Thread { onMainLooper { threads += Thread.currentThread() } }
        worker.start()
        worker.join()
        assertTrue(threads.isEmpty())
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(Looper.getMainLooper().thread), threads)
    }

    @Test
    fun aRefreshThatFinishesInlineOnTheMainDispatcherDoesNotBlockTheNextOne() {
        var current = "fcm-1"
        val posts = mutableListOf<String>()
        val messaging = object : AlarmPushMessaging {
            override val available = true
            override suspend fun token(): String = current
            override suspend fun deleteToken() = Unit
        }
        val registrar = object : AlarmPushRegistrar {
            override suspend fun register(session: HestiaSession, installId: String, token: String): AlarmPushResult {
                posts += token
                return AlarmPushResult.Done
            }
            override suspend fun unregister(session: HestiaSession, installId: String) = AlarmPushResult.Done
        }
        // As VestaApplication builds it: nothing here suspends, so each job ends inside its own start.
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val push = AlarmPushCoordinator(MemoryAlarmPushPreferences(), messaging, registrar, scope) { true }
        val origin = checkNotNull(HestiaOrigin.parse("https://hestia.example"))
        val session = HestiaSession(origin, "fixture-manager", "fixture-session")
        push.onSession(session)
        push.onAccess(session, allowed = true, known = true)
        push.setEnabled(true)
        push.refresh()
        push.refresh()
        assertEquals(listOf("fcm-1"), posts)
        current = "fcm-2"
        push.onNewToken()
        assertEquals(listOf("fcm-1", "fcm-2"), posts)
        scope.cancel()
    }

    @Test
    fun withoutConfigurationFcmIsUnavailable() = runBlocking {
        // A local build with app/google-services.json started Firebase in VestaApplication.
        FirebaseApp.getApps(context).forEach { it.delete() }
        assertFalse(initializeAlarmFirebase(context, null))
        val messaging = FirebaseAlarmPushMessaging(context)
        assertFalse(messaging.available)
        assertNull(messaging.token())
        messaging.deleteToken()
    }

    @Test
    fun configurationInitializesFirebaseOnce() {
        FirebaseApp.getApps(context).forEach { it.delete() }
        val options = checkNotNull(AlarmFcmOptions.of("fixture-project", "1:123456789:android:abcdef", "fixture-key", "123456789"))
        assertTrue(initializeAlarmFirebase(context, options))
        assertTrue(initializeAlarmFirebase(context, null))
        assertTrue(FirebaseAlarmPushMessaging(context).available)
        assertNotNull(FirebaseApp.getInstance())
    }

    @Test
    fun anFcmTapIsRecognisedFromItsExtras() {
        val tap = Intent(Intent.ACTION_MAIN).putExtra("google.message_id", "0:1")
        assertTrue(isAlarmNotificationLaunch(tap.action, tap.extras?.keySet().orEmpty()))
    }
}
