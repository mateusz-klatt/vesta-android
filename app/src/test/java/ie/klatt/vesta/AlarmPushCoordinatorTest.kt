package ie.klatt.vesta

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AlarmPushCoordinatorTest {
    private val origin = checkNotNull(HestiaOrigin.parse("https://hestia.example"))
    private val session = HestiaSession(origin, "fixture-manager", "fixture-session")

    private class Messaging(override val available: Boolean = true) : AlarmPushMessaging {
        var token: String? = "fcm-1"
        var tokenFailure: Exception? = null
        var deletes = 0
        override suspend fun token(): String? {
            tokenFailure?.let { throw it }
            return token
        }
        override suspend fun deleteToken() {
            deletes++
        }
    }

    private class Registrar : AlarmPushRegistrar {
        val calls = mutableListOf<String>()
        var result = AlarmPushResult.Done
        var held: CompletableDeferred<AlarmPushResult>? = null
        override suspend fun register(session: HestiaSession, installId: String, token: String): AlarmPushResult {
            calls += "POST $token ${session.bearerToken}"
            return held?.await() ?: result
        }
        override suspend fun unregister(session: HestiaSession, installId: String): AlarmPushResult {
            calls += "DELETE ${session.bearerToken}"
            return AlarmPushResult.Done
        }
    }

    private inner class Fixture(scope: CoroutineScope, available: Boolean = true) {
        val store = MemoryAlarmPushPreferences("0b7c2f7e-1d2a-4b4e-9c55-3a1f0e2d4c6b")
        val messaging = Messaging(available)
        val registrar = Registrar()
        var permitted = true
        val push = AlarmPushCoordinator(store, messaging, registrar, scope) { permitted }
        val ui get() = push.ui.value
    }

    @Test
    fun turningOnRegistersTheTokenAndANewTokenIsPostedAgain() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.push.onAccess(session, allowed = true, known = true)
        assertTrue(fixture.ui.visible)
        fixture.push.setEnabled(true)
        runCurrent()
        assertEquals(listOf("POST fcm-1 fixture-session"), fixture.registrar.calls)
        assertTrue(fixture.ui.enabled)
        assertNotNull(fixture.store.registeredFingerprint)

        // The same token on the next foreground is not posted again.
        fixture.push.refresh()
        runCurrent()
        assertEquals(1, fixture.registrar.calls.size)

        fixture.push.onNewToken("fcm-2")
        runCurrent()
        assertEquals("POST fcm-2 fixture-session", fixture.registrar.calls.last())
        assertNull(fixture.ui.notice)
    }

    @Test
    fun aDeniedPermissionSendsNothing() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.permitted = false
        fixture.push.onAccess(session, allowed = true, known = true)
        fixture.push.setEnabled(true)
        assertTrue(fixture.ui.requestPermission)
        assertTrue(fixture.ui.busy)
        fixture.push.setEnabled(true)
        fixture.push.onPermissionLaunchStarted()
        assertFalse(fixture.ui.requestPermission)
        fixture.push.onPermissionResult(false)
        runCurrent()
        assertEquals(AlarmPushNotice.PermissionDenied, fixture.ui.notice)
        assertFalse(fixture.ui.enabled)
        assertFalse(fixture.store.enabled)
        assertTrue(fixture.registrar.calls.isEmpty())

        fixture.push.setEnabled(true)
        fixture.push.onPermissionResult(true)
        runCurrent()
        assertEquals(listOf("POST fcm-1 fixture-session"), fixture.registrar.calls)
    }

    @Test
    fun withoutFcmOrAlarmViewTheToggleIsHiddenAndInert() = runTest {
        val noFcm = Fixture(backgroundScope, available = false)
        noFcm.push.onAccess(session, allowed = true, known = true)
        assertFalse(noFcm.ui.visible)
        noFcm.push.setEnabled(true)
        runCurrent()
        assertFalse(noFcm.ui.enabled)
        assertNull(noFcm.push.stop(session))
        assertTrue(noFcm.registrar.calls.isEmpty())

        val noGrant = Fixture(backgroundScope)
        noGrant.push.onAccess(session, allowed = false, known = true)
        assertFalse(noGrant.ui.visible)
        noGrant.push.setEnabled(true)
        runCurrent()
        assertTrue(noGrant.registrar.calls.isEmpty())
        noGrant.push.onAccess(null, allowed = true, known = false)
        assertFalse(noGrant.ui.visible)
    }

    @Test
    fun turningOffDeletesTheRegistrationThenTheToken() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.push.onAccess(session, allowed = true, known = true)
        fixture.push.setEnabled(true)
        runCurrent()
        fixture.push.setEnabled(false)
        runCurrent()
        assertEquals("DELETE fixture-session", fixture.registrar.calls.last())
        assertEquals(1, fixture.messaging.deletes)
        assertFalse(fixture.store.enabled)
        assertNull(fixture.store.registeredFingerprint)
        // A token FCM hands over afterwards is not posted.
        fixture.push.onNewToken("fcm-3")
        runCurrent()
        assertEquals(2, fixture.registrar.calls.size)
    }

    @Test
    fun signOutDeletesWithTheOldSessionAndALateRegistrationIsIgnored() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.push.onAccess(session, allowed = true, known = true)
        val held = CompletableDeferred<AlarmPushResult>()
        fixture.registrar.held = held
        fixture.push.setEnabled(true)
        runCurrent()
        val cleanup = checkNotNull(fixture.push.stop(session))
        held.complete(AlarmPushResult.Done)
        runCurrent()
        assertTrue(cleanup.isCompleted)
        assertEquals(listOf("POST fcm-1 fixture-session", "DELETE fixture-session"), fixture.registrar.calls)
        assertNull(fixture.store.registeredFingerprint)
        assertEquals(1, fixture.messaging.deletes)
    }

    @Test
    fun aLostGrantOrAnotherAccountStopsPushLocally() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.push.onAccess(session, allowed = true, known = true)
        fixture.push.setEnabled(true)
        runCurrent()
        fixture.push.onAccess(session, allowed = false, known = true)
        runCurrent()
        assertFalse(fixture.store.enabled)
        assertEquals(1, fixture.messaging.deletes)
        assertFalse(fixture.registrar.calls.any { it.startsWith("DELETE") })

        fixture.push.onAccess(session, allowed = true, known = true)
        fixture.push.setEnabled(true)
        runCurrent()
        fixture.push.onAccess(HestiaSession(origin, "other-manager", "other-session"), allowed = true, known = true)
        runCurrent()
        assertFalse(fixture.store.enabled)
        assertEquals(2, fixture.messaging.deletes)
    }

    @Test
    fun refusalsAndFailuresShowANotice() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.push.onAccess(session, allowed = true, known = true)
        fixture.registrar.result = AlarmPushResult.Retry
        fixture.push.setEnabled(true)
        runCurrent()
        assertEquals(AlarmPushNotice.Failed, fixture.ui.notice)
        assertTrue(fixture.store.enabled)

        fixture.registrar.result = AlarmPushResult.SignedOut
        fixture.push.refresh()
        runCurrent()
        assertTrue(fixture.store.enabled)

        fixture.messaging.tokenFailure = IllegalStateException("fixture")
        fixture.push.refresh()
        runCurrent()
        assertEquals(AlarmPushNotice.Failed, fixture.ui.notice)

        fixture.messaging.tokenFailure = null
        fixture.registrar.result = AlarmPushResult.Unavailable
        fixture.push.refresh()
        runCurrent()
        assertEquals(AlarmPushNotice.Unavailable, fixture.ui.notice)
        assertFalse(fixture.store.enabled)
    }
}
