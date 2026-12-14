package ie.klatt.vesta

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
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
        first.setOwner("account-key", "login-id")
        first.registeredFingerprint = "fingerprint"
        first.invalidationPending = true
        first.unregisterOwed = "account-key"
        val id = first.installId
        val again = SharedAlarmPushPreferences(context)
        assertTrue(again.enabled)
        assertEquals("account-key", again.account)
        assertEquals("login-id", again.loginId)
        assertEquals("fingerprint", again.registeredFingerprint)
        assertTrue(again.invalidationPending)
        assertEquals("account-key", again.unregisterOwed)
        assertEquals(id, again.installId)
        again.setOwner(null, null)
        val cleared = SharedAlarmPushPreferences(context)
        assertNull(cleared.account)
        assertNull(cleared.loginId)
    }

    @Test
    fun setOwnerWritesAccountAndLoginIdInOneEdit() {
        val edits = mutableListOf<Map<String, String?>>()
        val delegate = context.getSharedPreferences(AlarmPushPreferencesName, android.content.Context.MODE_PRIVATE)
        val recording = object : SharedPreferences by delegate {
            override fun edit(): SharedPreferences.Editor {
                val inner = delegate.edit()
                val batch = linkedMapOf<String, String?>()
                return object : SharedPreferences.Editor by inner {
                    override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                        if (key != null) batch[key] = value
                        inner.putString(key, value)
                        return this
                    }

                    override fun apply() {
                        edits += batch.toMap()
                        inner.apply()
                    }

                    override fun commit(): Boolean {
                        edits += batch.toMap()
                        return inner.commit()
                    }
                }
            }
        }
        val wrapped = object : ContextWrapper(context) {
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
                if (name == AlarmPushPreferencesName) recording else super.getSharedPreferences(name, mode)
        }
        val prefs = SharedAlarmPushPreferences(wrapped)
        prefs.setOwner("account-b", "login-b")
        assertEquals(listOf(mapOf("account" to "account-b", "login_id" to "login-b")), edits)
        assertEquals("account-b", prefs.account)
        assertEquals("login-b", prefs.loginId)

        prefs.setOwner(null, null)
        assertEquals(
            listOf(
                mapOf("account" to "account-b", "login_id" to "login-b"),
                mapOf("account" to null, "login_id" to null),
            ),
            edits,
        )
        assertNull(prefs.account)
        assertNull(prefs.loginId)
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
