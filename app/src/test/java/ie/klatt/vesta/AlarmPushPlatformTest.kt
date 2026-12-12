package ie.klatt.vesta

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.os.Bundle
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.RemoteMessage
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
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
@OptIn(ExperimentalCoroutinesApi::class)
class AlarmPushPlatformTest {
    private val context: Application = ApplicationProvider.getApplicationContext()
    private val notifications get() = context.getSystemService(NotificationManager::class.java)
    private val rawPrefs get() = context.getSharedPreferences(AlarmPushPreferencesName, Context.MODE_PRIVATE)
    private val neutralText get() = context.getString(R.string.hestia_alarm_notification_check)

    private fun reopenPreferences(): SharedAlarmPushPreferences {
        val directory = File(context.dataDir, "shared_prefs")
        val name = "alarm-push-${newAlarmInstallId()}"
        File(directory, "$AlarmPushPreferencesName.xml").copyTo(File(directory, "$name.xml"))
        // A fresh cache entry reads the committed XML just as a new process would.
        return SharedAlarmPushPreferences(object : ContextWrapper(context) {
            override fun getSharedPreferences(ignored: String, mode: Int): SharedPreferences =
                context.getSharedPreferences(name, mode)
        })
    }

    @After
    fun tearDown() {
        FirebaseApp.getApps(context).forEach { it.delete() }
    }

    @Test
    fun preferencesPersistAndTheInstallIdIsStable() {
        val first = SharedAlarmPushPreferences(context)
        assertTrue(first.turnOn())
        first.account = "account-key"
        val slot = checkNotNull(first.prepareRegistration())
        first.rememberRegistered("fingerprint", legacy = false, probeAfter = 5000)
        first.invalidationPending = true
        val debt = AlarmPushUnregister("account-key", newAlarmInstallId(), newAlarmInstallId())
        first.unregisterOwed = debt
        val again = reopenPreferences()
        assertTrue(again.enabled)
        assertEquals("account-key", again.account)
        assertEquals("fingerprint", again.registeredFingerprint)
        assertTrue(again.invalidationPending)
        assertEquals(debt, again.unregisterOwed)
        assertEquals(slot, again.prepareRegistration())
        assertTrue(again.registrationAccepted)
        first.account = null
        assertNull(SharedAlarmPushPreferences(context).account)
    }

    @Test
    fun everyRegistrationWriteLeavesARecoverableSnapshot() {
        val prefs = SharedAlarmPushPreferences(context)
        val install = newAlarmInstallId()
        rawPrefs.edit().putString("install_id", install).putString("fingerprint", "old").putBoolean("enabled", true).commit()
        val slot = checkNotNull(prefs.prepareRegistration())
        assertEquals(install, slot.installId)
        assertEquals(slot, reopenPreferences().prepareRegistration())
        assertFalse(reopenPreferences().registrationAccepted)

        assertTrue(prefs.rememberUnsupported(5_000))
        assertTrue(reopenPreferences().legacyProtocol)
        assertEquals(5_000L, reopenPreferences().probeAfter)
        assertEquals("old", reopenPreferences().registeredFingerprint)
        prefs.rememberRegistered("legacy", legacy = true, probeAfter = 5_000)
        assertEquals("legacy", reopenPreferences().registeredFingerprint)
        assertFalse(reopenPreferences().registrationAccepted)
        prefs.rememberRegistered("named", legacy = false, probeAfter = 10_000)
        assertEquals("named", reopenPreferences().registeredFingerprint)
        assertTrue(reopenPreferences().registrationAccepted)
        assertTrue(prefs.rememberUnsupported(15_000))
        prefs.rememberRegistered("legacy-again", legacy = true, probeAfter = 15_000)
        assertFalse(reopenPreferences().registrationAccepted)

        prefs.turnOff(invalidate = true, unregisterAccount = "account-key")
        val stopped = reopenPreferences()
        val debt = AlarmPushUnregister("account-key", install, null)
        assertFalse(stopped.enabled)
        assertTrue(stopped.invalidationPending)
        assertEquals(debt, stopped.unregisterOwed)
        assertTrue(stopped.isRetired(slot.id))
        assertNull(stopped.registrationId)

        assertTrue(prefs.turnOn())
        assertTrue(reopenPreferences().enabled)
        assertTrue(reopenPreferences().invalidationPending)
        val next = checkNotNull(prefs.prepareRegistration())
        assertTrue(next.id != slot.id && next.installId != slot.installId)
        assertTrue(prefs.finishInvalidation())
        assertFalse(reopenPreferences().invalidationPending)
        assertEquals(next, reopenPreferences().prepareRegistration())
        assertEquals(debt, reopenPreferences().unregisterOwed)
        prefs.unregisterOwed = null
        assertNull(reopenPreferences().unregisterOwed)
    }

    @Test
    fun aSameAccountLegacyDebtKeepsTheWorkingInstallAndToken() {
        val install = newAlarmInstallId()
        rawPrefs.edit().putString("install_id", install).putString("unregister_owed", "account-key")
            .putString("account", "account-key").putString("fingerprint", "working").putBoolean("enabled", true).commit()
        val prefs = SharedAlarmPushPreferences(context)
        val slot = checkNotNull(prefs.prepareRegistration())
        assertEquals(install, slot.installId)
        val restored = reopenPreferences()
        assertFalse(restored.invalidationPending)
        assertNull(restored.unregisterOwed)
        assertEquals("working", restored.registeredFingerprint)
    }

    @Test
    fun aMatchingAlarmIsShownBeforeItsEchoIsRecorded() {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val service = Robolectric.buildService(VestaMessagingService::class.java).create().get()
        val prefs = SharedAlarmPushPreferences(context)
        assertTrue(prefs.turnOn())
        val slot = checkNotNull(prefs.prepareRegistration())
        var postedAtAcceptance: Boolean? = null
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "registration_accepted") {
                postedAtAcceptance = shadowOf(notifications).allNotifications.isNotEmpty()
            }
        }
        rawPrefs.registerOnSharedPreferenceChangeListener(listener)
        try {
            service.receiveAlarm(slot.id)
            assertEquals(true, postedAtAcceptance)
        } finally {
            rawPrefs.unregisterOnSharedPreferenceChangeListener(listener)
        }
    }

    @Test
    fun aDelayedNamedEchoAfterRollbackLeavesLegacyAlarmsDetailed() {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val service = Robolectric.buildService(VestaMessagingService::class.java).create().get()
        val prefs = SharedAlarmPushPreferences(context)
        assertTrue(prefs.turnOn())
        val slot = checkNotNull(prefs.prepareRegistration())
        prefs.rememberRegistered("named", legacy = false, probeAfter = 5000)
        assertTrue(prefs.rememberUnsupported(10_000))
        prefs.rememberRegistered("legacy", legacy = true, probeAfter = 10_000)

        service.receiveAlarm(slot.id)
        assertFalse(prefs.registrationAccepted)
        service.receiveAlarm(null)
        assertEquals("Fixture household", shadowOf(notifications).allNotifications.single().extras.getString("android.text"))
    }

    @Test
    fun anOldUnregisterDebtKeepsItsInstallWhenTheNextSlotIsCreated() {
        val install = newAlarmInstallId()
        rawPrefs.edit().putString("install_id", install).putString("unregister_owed", "account-key")
            .putBoolean("enabled", true).commit()
        val prefs = SharedAlarmPushPreferences(context)
        val slot = checkNotNull(prefs.prepareRegistration())
        assertTrue(slot.installId != install)
        val restored = reopenPreferences()
        assertTrue(restored.invalidationPending)
        assertTrue(restored.registrationRecoveryPending)
        assertEquals(AlarmPushUnregister("account-key", install, null), restored.unregisterOwed)
        assertEquals(slot, restored.prepareRegistration())
    }

    @Test
    fun aRetryAfterACommittedPostTimedOutReusesTheDurableIds() = runTest {
        val origin = checkNotNull(HestiaOrigin.parse("https://hestia.example.test"))
        val session = HestiaSession(origin, "fixture-manager", "fixture-session")
        val store = SharedAlarmPushPreferences(context)
        val requests = mutableListOf<String?>()
        val api = HestiaAlarmPushApi { request ->
            requests += request.body
            if (requests.size == 1) {
                val durable = reopenPreferences()
                assertTrue(request.body.orEmpty().contains(checkNotNull(durable.registrationId)))
                assertTrue(request.body.orEmpty().contains(checkNotNull(durable.installId)))
                throw HestiaFailure(HestiaFailureKind.Network)
            }
            HestiaResponse(200, """{"ok":true}""")
        }
        val messaging = object : AlarmPushMessaging {
            override val available = true
            override suspend fun token(): String = "fixture-fcm-token"
            override suspend fun deleteToken() = error("Unexpected token deletion")
        }
        fun start(prefs: AlarmPushPreferences) =
            AlarmPushCoordinator(prefs, messaging, api, backgroundScope) { true }.apply {
                onSession(session)
                onAccess(session, allowed = true, known = true)
            }
        val first = start(store)
        first.setEnabled(true)
        runCurrent()
        assertEquals(AlarmPushNotice.Failed, first.ui.value.notice)
        val restarted = reopenPreferences()
        val id = checkNotNull(restarted.registrationId)
        assertFalse(restarted.registrationAccepted)
        assertTrue(requests.single().orEmpty().contains(id))
        start(restarted)
        runCurrent()
        assertEquals(listOf(requests.first(), requests.first()), requests)
        assertTrue(restarted.registrationAccepted)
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
        val prefs = SharedAlarmPushPreferences(context)
        assertTrue(prefs.turnOn())
        assertNotNull(prefs.prepareRegistration())
        prefs.rememberRegistered("legacy", legacy = true, probeAfter = 5000)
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
    fun anAlertDuringTokenDeletionIsNeutral() {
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
        assertEquals(neutralText, shadowOf(notifications).allNotifications.single().extras.getString("android.text"))
        prefs.invalidationPending = false
        service.onMessageReceived(message)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2, shadowOf(notifications).allNotifications.size)
    }

    @Test
    fun anAlertThatArrivedBeforeTheDeletionEndedStaysNeutral() {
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
        assertEquals(neutralText, shadowOf(notifications).allNotifications.single().extras.getString("android.text"))
    }

    @Test
    fun turningAlertsOffAlsoRecordsTheTokenDeletion() {
        val prefs = SharedAlarmPushPreferences(context)
        assertTrue(prefs.turnOn())
        prefs.rememberRegistered("fingerprint", legacy = false, probeAfter = 5000)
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
            settlePush()
        }
        receive()
        assertTrue(shadowOf(notifications).allNotifications.isEmpty())
        assertEquals(1, rawPrefs.getInt("unshown_alarm_count", 0))
        assertTrue(rawPrefs.getLong("unshown_alarm_time", 0) > 0)

        SharedAlarmPushPreferences(context).enabled = true
        receive()
        assertEquals(1, shadowOf(notifications).allNotifications.size)
    }

    @Test
    fun aMatchingPushDuringRegistrationShowsDetailsAndItsEchoSurvivesProcessDeath() = runTest {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val service = Robolectric.buildService(VestaMessagingService::class.java).create().get()
        val prefs = SharedAlarmPushPreferences(context)
        val post = CompletableDeferred<HestiaResponse>()
        val api = HestiaAlarmPushApi { post.await() }
        val messaging = object : AlarmPushMessaging {
            override val available = true
            override suspend fun token(): String = "fixture-fcm-token"
            override suspend fun deleteToken() = error("Unexpected token deletion")
        }
        val push = AlarmPushCoordinator(prefs, messaging, api, backgroundScope) { true }
        val origin = checkNotNull(HestiaOrigin.parse("https://hestia.example.test"))
        val session = HestiaSession(origin, "fixture-manager", "fixture-session")
        push.onSession(session)
        push.onAccess(session, allowed = true, known = true)
        push.setEnabled(true)
        runCurrent()
        val id = checkNotNull(prefs.registrationId)
        assertFalse(prefs.registrationAccepted)
        service.receiveAlarm(id)
        val posted = shadowOf(notifications).allNotifications.single()
        assertEquals("Fixture household", posted.extras.getString("android.text"))
        assertEquals(AlarmOpenAction, shadowOf(posted.contentIntent).savedIntent.action)
        assertTrue(reopenPreferences().registrationAccepted)

        for (unverified in listOf(null, newAlarmInstallId(), "")) {
            notifications.cancelAll()
            service.receiveAlarm(unverified)
            val neutral = shadowOf(notifications).allNotifications.single()
            assertEquals(neutralText, neutral.extras.getString("android.text"))
            assertEquals("Vesta", neutral.extras.getString("android.title"))
            val tap = shadowOf(neutral.contentIntent).savedIntent
            assertEquals(MainActivity::class.java.name, tap.component?.className)
            assertFalse(isAlarmNotificationLaunch(tap.action, tap.extras?.keySet().orEmpty()))
        }
        post.complete(HestiaResponse(200, """{"ok":true}"""))
        runCurrent()
    }

    @Test
    fun retiredAndBlockedAlarmsLeaveOnlyABoundedTrace() {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val service = Robolectric.buildService(VestaMessagingService::class.java).create().get()
        val prefs = SharedAlarmPushPreferences(context)
        assertTrue(prefs.turnOn())
        val retired = checkNotNull(prefs.prepareRegistration())
        service.onMessageReceived(RemoteMessage(Bundle().apply { putString("registration_id", retired.id) }))
        prefs.turnOff(invalidate = true)
        assertTrue(prefs.turnOn())
        prefs.invalidationPending = false
        val current = checkNotNull(prefs.prepareRegistration())
        val before = rawPrefs.all.keys
        settlePush()
        assertTrue(shadowOf(notifications).allNotifications.isEmpty())
        assertEquals(setOf("unshown_alarm_count", "unshown_alarm_time"), rawPrefs.all.keys - before)
        assertEquals(1, rawPrefs.getInt("unshown_alarm_count", 0))

        rawPrefs.edit().putInt("unshown_alarm_count", 999).commit()
        shadowOf(context).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        repeat(2) { service.receiveAlarm(current.id) }
        assertTrue(shadowOf(notifications).allNotifications.isEmpty())
        assertEquals(1000, rawPrefs.getInt("unshown_alarm_count", 0))
    }

    private fun VestaMessagingService.receiveAlarm(registrationId: String?) {
        onMessageReceived(RemoteMessage(Bundle().apply {
            registrationId?.let { putString("registration_id", it) }
            putString("title", "Fixture alarm")
            putString("body", "Fixture household")
        }))
        settlePush()
    }

    private fun settlePush() {
        shadowOf(Looper.getMainLooper()).idle()
        runBlocking(AlarmPushStorage) {}
        shadowOf(Looper.getMainLooper()).idle()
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
            override suspend fun register(session: HestiaSession, installId: String, token: String, registrationId: String?): AlarmPushResult {
                posts += token
                return AlarmPushResult.Done
            }
            override suspend fun unregister(session: HestiaSession, installId: String, registrationId: String?) = AlarmPushResult.Done
        }
        // As VestaApplication builds it: nothing here suspends, so each job ends inside its own start.
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val push = AlarmPushCoordinator(MemoryAlarmPushPreferences(), messaging, registrar, scope) { true }
        val origin = checkNotNull(HestiaOrigin.parse("https://hestia.example.test"))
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
