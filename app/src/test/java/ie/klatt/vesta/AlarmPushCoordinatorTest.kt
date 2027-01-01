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

    private class Messaging(
        override val available: Boolean = true,
        override val configured: Boolean = available,
    ) : AlarmPushMessaging {
        var token: String? = "fcm-1"
        var tokenFailure: Exception? = null
        var deletes = 0
        var deleteFailure: Exception? = null
        var heldDelete: CompletableDeferred<Unit>? = null
        var onToken: () -> Unit = {}
        override suspend fun token(): String? {
            onToken()
            tokenFailure?.let { throw it }
            return token
        }
        override suspend fun deleteToken() {
            deleteFailure?.let { throw it }
            heldDelete?.await()
            deletes++
            token = "fcm-after-$deletes"
        }
    }

    private class Registrar : AlarmPushRegistrar {
        val calls = mutableListOf<String>()
        var result = AlarmPushResult.Done
        var held: CompletableDeferred<AlarmPushResult>? = null
        var heldDelete: CompletableDeferred<AlarmPushResult>? = null
        override suspend fun register(session: HestiaSession, installId: String, token: String): AlarmPushResult {
            calls += "POST $token ${session.bearerToken}"
            return held?.await() ?: result
        }
        override suspend fun unregister(session: HestiaSession, installId: String): AlarmPushResult {
            calls += "DELETE ${session.bearerToken}"
            return heldDelete?.await() ?: AlarmPushResult.Done
        }
    }

    private inner class Fixture(scope: CoroutineScope, available: Boolean = true, configured: Boolean = available) {
        val store = MemoryAlarmPushPreferences("0b7c2f7e-1d2a-4b4e-9c55-3a1f0e2d4c6b")
        val messaging = Messaging(available, configured)
        val registrar = Registrar()
        var permitted = true
        var scheduled = 0
        val push = AlarmPushCoordinator(store, messaging, registrar, scope, { scheduled++ }) { permitted }
        val ui get() = push.ui.value
    }

    private fun AlarmPushCoordinator.signIn(session: HestiaSession?, allowed: Boolean, known: Boolean) {
        onSession(session)
        onAccess(session, allowed, known, viewLost = known && !allowed)
    }

    @Test
    fun alertsThatTheNextProcessWouldReadAsOffAreNotRegistered() = runTest {
        val store = MemoryAlarmPushPreferences()
        var saves = false
        val unsaved = object : AlarmPushPreferences by store {
            override fun turnOn(): Boolean = store.turnOn() && saves
        }
        val registrar = Registrar()
        val push = AlarmPushCoordinator(unsaved, Messaging(true), registrar, backgroundScope) { true }
        push.signIn(session, allowed = true, known = true)
        push.setEnabled(true)
        runCurrent()
        assertFalse(push.ui.value.enabled)
        assertEquals(AlarmPushNotice.Failed, push.ui.value.notice)
        assertFalse(store.enabled)
        assertTrue(registrar.calls.isEmpty())

        saves = true
        push.setEnabled(true)
        runCurrent()
        assertTrue(push.ui.value.enabled)
        assertEquals(1, registrar.calls.size)
    }

    @Test
    fun aRejectedSessionKeepsAlertsAndTheSameAccountKeepsItsRegistration() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.push.signIn(session, allowed = true, known = true)
        fixture.push.setEnabled(true)
        runCurrent()
        fixture.push.onSession(null)
        fixture.push.refresh()
        runCurrent()
        assertTrue(fixture.store.enabled)
        val again = HestiaSession(origin, "fixture-manager", "fixture-session-2")
        fixture.push.signIn(again, allowed = true, known = true)
        // A capability result of the ended session changes nothing.
        fixture.push.onAccess(session, allowed = false, known = true, viewLost = true)
        runCurrent()
        assertTrue(fixture.store.enabled)
        assertEquals(0, fixture.messaging.deletes)
        assertFalse(fixture.store.invalidationPending)
        assertEquals(listOf("POST fcm-1 fixture-session"), fixture.registrar.calls)
    }

    @Test
    fun turningOnRegistersTheTokenAndANewTokenIsPostedAgain() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.push.signIn(session, allowed = true, known = true)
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

        fixture.messaging.token = "fcm-2"
        fixture.push.onNewToken()
        runCurrent()
        assertEquals("POST fcm-2 fixture-session", fixture.registrar.calls.last())
        assertNull(fixture.ui.notice)
    }

    @Test
    fun aRefusedTokenRefreshPreservesPushUntilCurrentCapabilitiesConfirmViewLoss() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.push.signIn(session, allowed = true, known = true)
        fixture.push.setEnabled(true)
        runCurrent()
        val fingerprint = fixture.store.registeredFingerprint

        fixture.messaging.token = "synthetic-rotated-token"
        fixture.registrar.result = AlarmPushResult.Rejected
        fixture.push.onNewToken()
        runCurrent()
        fixture.push.onAccess(session, allowed = false, known = false, viewLost = false)
        // Resolved, but not by hestia's own list of grants.
        fixture.push.onAccess(session, allowed = false, known = true, viewLost = false)
        runCurrent()
        assertTrue(fixture.store.enabled)
        assertEquals(fingerprint, fixture.store.registeredFingerprint)
        assertEquals(0, fixture.messaging.deletes)
        assertEquals(2, fixture.registrar.calls.size)

        fixture.push.onAccess(session, allowed = false, known = true, viewLost = true)
        runCurrent()
        assertFalse(fixture.store.enabled)
        assertEquals(1, fixture.messaging.deletes)
    }

    @Test
    fun aDeniedPermissionSendsNothing() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.permitted = false
        fixture.push.signIn(session, allowed = true, known = true)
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
        fixture.permitted = true
        fixture.push.onPermissionResult(true)
        runCurrent()
        assertEquals(listOf("POST fcm-1 fixture-session"), fixture.registrar.calls)
    }

    @Test
    fun withoutFcmOrAlarmViewTheToggleIsHiddenAndInert() = runTest {
        val noFcm = Fixture(backgroundScope, available = false)
        noFcm.push.signIn(session, allowed = true, known = true)
        assertFalse(noFcm.ui.visible)
        assertTrue(noFcm.ui.missingFromBuild)
        noFcm.push.setEnabled(true)
        runCurrent()
        assertFalse(noFcm.ui.enabled)
        assertNull(noFcm.push.stop(session))
        assertTrue(noFcm.registrar.calls.isEmpty())

        val noGrant = Fixture(backgroundScope)
        noGrant.push.signIn(session, allowed = false, known = true)
        assertFalse(noGrant.ui.visible)
        noGrant.push.setEnabled(true)
        runCurrent()
        assertTrue(noGrant.registrar.calls.isEmpty())
        noGrant.push.signIn(null, allowed = true, known = false)
        assertFalse(noGrant.ui.visible)
        assertFalse(noGrant.ui.missingFromBuild)

        noFcm.push.signIn(session, allowed = false, known = true)
        assertFalse(noFcm.ui.missingFromBuild)
    }

    @Test
    fun aBuildWithFcmThatDidNotStartIsNotSaidToLackIt() = runTest {
        val notStarted = Fixture(backgroundScope, available = false, configured = true)
        notStarted.push.signIn(session, allowed = true, known = true)
        assertFalse(notStarted.ui.visible)
        assertFalse(notStarted.ui.missingFromBuild)
    }

    @Test
    fun turningOffDeletesTheRegistrationThenTheToken() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.push.signIn(session, allowed = true, known = true)
        fixture.push.setEnabled(true)
        runCurrent()
        fixture.push.setEnabled(false)
        runCurrent()
        assertEquals("DELETE fixture-session", fixture.registrar.calls.last())
        assertEquals(1, fixture.messaging.deletes)
        assertFalse(fixture.store.enabled)
        assertNull(fixture.store.registeredFingerprint)
        // A token FCM hands over afterwards is not posted.
        fixture.push.onNewToken()
        runCurrent()
        assertEquals(2, fixture.registrar.calls.size)
    }

    @Test
    fun signOutDeletesWithTheOldSessionAndALateRegistrationIsIgnored() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.push.signIn(session, allowed = true, known = true)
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
    fun aDeleteThatDidNotFinishIsSentAgainByASignOutInANewProcess() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.push.signIn(session, allowed = true, known = true)
        fixture.push.setEnabled(true)
        runCurrent()
        fixture.registrar.heldDelete = CompletableDeferred()
        fixture.push.stop(session)
        runCurrent()

        // The process dies with the DELETE unanswered.
        val restarted = AlarmPushCoordinator(fixture.store, fixture.messaging, fixture.registrar, backgroundScope) { true }
        fixture.registrar.calls.clear()
        assertNull(restarted.resumeUnregister(HestiaSession(origin, "other-manager", "other-session")))
        fixture.registrar.heldDelete = CompletableDeferred(AlarmPushResult.Retry)
        checkNotNull(restarted.resumeUnregister(session)).join()
        fixture.registrar.heldDelete = null
        checkNotNull(restarted.resumeUnregister(session)).join()
        assertEquals(listOf("DELETE fixture-session", "DELETE fixture-session"), fixture.registrar.calls)
        assertNull(restarted.resumeUnregister(session))
    }

    @Test
    fun anOwedDeleteDoesNotWaitForASlowTokenDeletionButARegistrationWaitsForBoth() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.store.invalidationPending = true
        fixture.store.unregisterOwed = alarmAccountKey(origin, "fixture-manager")
        val heldToken = CompletableDeferred<Unit>()
        fixture.messaging.heldDelete = heldToken
        val heldDelete = CompletableDeferred<AlarmPushResult>()
        fixture.registrar.heldDelete = heldDelete
        fixture.push.refresh()
        runCurrent()

        val cleanup = checkNotNull(fixture.push.resumeUnregister(session))
        runCurrent()
        assertEquals(listOf("DELETE fixture-session"), fixture.registrar.calls)
        // The sign-out's bound covers the token deletion as well.
        heldDelete.complete(AlarmPushResult.Done)
        runCurrent()
        assertNull(fixture.store.unregisterOwed)
        assertFalse(cleanup.isCompleted)

        fixture.push.signIn(session, allowed = true, known = true)
        fixture.push.setEnabled(true)
        runCurrent()
        assertEquals(1, fixture.registrar.calls.size)
        heldToken.complete(Unit)
        runCurrent()
        assertTrue(cleanup.isCompleted)
        assertEquals(1, fixture.messaging.deletes)
        assertEquals(listOf("DELETE fixture-session", "POST fcm-after-1 fixture-session"), fixture.registrar.calls)
    }

    @Test
    fun anOwedDeleteKeepsItsPlaceBetweenRegistrations() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.store.unregisterOwed = alarmAccountKey(origin, "fixture-manager")
        val heldPost = CompletableDeferred<AlarmPushResult>()
        fixture.registrar.held = heldPost
        fixture.push.signIn(session, allowed = true, known = true)
        fixture.push.setEnabled(true)
        runCurrent()
        val heldDelete = CompletableDeferred<AlarmPushResult>()
        fixture.registrar.heldDelete = heldDelete
        fixture.push.resumeUnregister(session)
        runCurrent()
        assertEquals(listOf("POST fcm-1 fixture-session"), fixture.registrar.calls)

        fixture.registrar.held = null
        heldPost.complete(AlarmPushResult.Done)
        runCurrent()
        fixture.messaging.token = "fcm-2"
        fixture.push.refresh()
        runCurrent()
        assertEquals(listOf("POST fcm-1 fixture-session", "DELETE fixture-session"), fixture.registrar.calls)
        heldDelete.complete(AlarmPushResult.Done)
        runCurrent()
        assertEquals("POST fcm-2 fixture-session", fixture.registrar.calls.last())
        assertEquals(3, fixture.registrar.calls.size)
    }

    @Test
    fun aLostGrantOrAnotherAccountStopsPushLocally() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.push.signIn(session, allowed = true, known = true)
        fixture.push.setEnabled(true)
        runCurrent()
        fixture.push.signIn(session, allowed = false, known = true)
        runCurrent()
        assertFalse(fixture.store.enabled)
        assertEquals(1, fixture.messaging.deletes)
        assertFalse(fixture.registrar.calls.any { it.startsWith("DELETE") })

        fixture.push.signIn(session, allowed = true, known = true)
        fixture.push.setEnabled(true)
        runCurrent()
        fixture.push.signIn(HestiaSession(origin, "other-manager", "other-session"), allowed = true, known = true)
        runCurrent()
        assertFalse(fixture.store.enabled)
        assertEquals(2, fixture.messaging.deletes)
    }

    @Test
    fun aFailedTokenDeletionIsOwedUntilItSucceedsAndBlocksAnotherAccount() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.push.signIn(session, allowed = true, known = true)
        fixture.push.setEnabled(true)
        runCurrent()
        fixture.messaging.deleteFailure = IllegalStateException("fixture")
        fixture.push.stop(session)
        runCurrent()
        assertTrue(fixture.store.invalidationPending)

        // After a restart another account turns alerts on: nothing is posted while the old token lives.
        val restarted = AlarmPushCoordinator(fixture.store, fixture.messaging, fixture.registrar, backgroundScope) { true }
        fixture.registrar.calls.clear()
        restarted.signIn(HestiaSession(origin, "other-manager", "other-session"), allowed = true, known = true)
        restarted.setEnabled(true)
        runCurrent()
        assertTrue(fixture.registrar.calls.isEmpty())
        assertEquals(AlarmPushNotice.Failed, restarted.ui.value.notice)

        fixture.messaging.deleteFailure = null
        restarted.refresh()
        runCurrent()
        assertFalse(fixture.store.invalidationPending)
        assertEquals(1, fixture.messaging.deletes)
        assertEquals(listOf("POST fcm-after-1 other-session"), fixture.registrar.calls)
    }

    @Test
    fun theForegroundRetriesAnOwedTokenDeletionWhileSignedOut() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.store.invalidationPending = true
        fixture.push.refresh()
        runCurrent()
        assertEquals(1, fixture.messaging.deletes)
        assertFalse(fixture.store.invalidationPending)
        fixture.push.refresh()
        runCurrent()
        assertEquals(1, fixture.messaging.deletes)
        assertTrue(fixture.registrar.calls.isEmpty())
    }

    @Test
    fun theBackgroundRetryLetsAWaitingRegistrationGoAhead() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.push.signIn(session, allowed = true, known = true)
        fixture.push.setEnabled(true)
        runCurrent()
        fixture.messaging.deleteFailure = IllegalStateException("fixture")
        fixture.push.signIn(HestiaSession(origin, "other-manager", "other-session"), allowed = true, known = true)
        assertEquals(1, fixture.scheduled)
        fixture.push.setEnabled(true)
        runCurrent()
        assertEquals(1, fixture.registrar.calls.size)
        assertTrue(fixture.scheduled > 1)

        // The worker's own failure is retried by the worker, not scheduled over it.
        val scheduled = fixture.scheduled
        assertFalse(fixture.push.retryInvalidation())
        assertEquals(scheduled, fixture.scheduled)
        fixture.messaging.deleteFailure = null
        assertTrue(fixture.push.retryInvalidation())
        runCurrent()
        assertEquals(1, fixture.messaging.deletes)
        assertEquals("POST fcm-after-1 other-session", fixture.registrar.calls.last())
        assertTrue(fixture.push.retryInvalidation())
        assertEquals(1, fixture.messaging.deletes)
    }

    @Test
    fun turningOffThenOnRegistersAfterTheCleanup() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.push.signIn(session, allowed = true, known = true)
        fixture.push.setEnabled(true)
        runCurrent()
        val held = CompletableDeferred<AlarmPushResult>()
        fixture.registrar.heldDelete = held
        fixture.push.setEnabled(false)
        fixture.push.setEnabled(true)
        runCurrent()
        assertEquals(listOf("POST fcm-1 fixture-session", "DELETE fixture-session"), fixture.registrar.calls)
        held.complete(AlarmPushResult.Done)
        runCurrent()
        assertEquals(1, fixture.messaging.deletes)
        assertEquals("POST fcm-after-1 fixture-session", fixture.registrar.calls.last())
        assertEquals(3, fixture.registrar.calls.size)
        assertTrue(fixture.ui.enabled)
        assertNotNull(fixture.store.registeredFingerprint)
    }

    @Test
    fun aTokenThatChangesDuringAPostIsPostedNext() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.push.signIn(session, allowed = true, known = true)
        val held = CompletableDeferred<AlarmPushResult>()
        fixture.registrar.held = held
        fixture.push.setEnabled(true)
        runCurrent()
        fixture.messaging.token = "fcm-2"
        fixture.push.onNewToken()
        runCurrent()
        assertEquals(1, fixture.registrar.calls.size)
        held.complete(AlarmPushResult.Done)
        runCurrent()
        assertEquals(listOf("POST fcm-1 fixture-session", "POST fcm-2 fixture-session"), fixture.registrar.calls)
    }

    @Test
    fun aColdStartRegistersOnceTheGrantResolvesAfterTheSession() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.store.enabled = true
        fixture.push.signIn(session, allowed = false, known = false)
        runCurrent()
        assertTrue(fixture.registrar.calls.isEmpty())
        fixture.push.signIn(session, allowed = true, known = true)
        fixture.push.signIn(session, allowed = true, known = true)
        runCurrent()
        assertEquals(listOf("POST fcm-1 fixture-session"), fixture.registrar.calls)
    }

    @Test
    fun aRevokedNotificationPermissionEndsTheRegistration() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.push.signIn(session, allowed = true, known = true)
        fixture.push.setEnabled(true)
        runCurrent()
        fixture.permitted = false
        fixture.push.refresh()
        runCurrent()
        assertFalse(fixture.ui.enabled)
        assertEquals(AlarmPushNotice.PermissionDenied, fixture.ui.notice)
        assertEquals("DELETE fixture-session", fixture.registrar.calls.last())
        assertEquals(1, fixture.messaging.deletes)
    }

    @Test
    fun aPermissionRevokedWhileFcmAnswersPostsNothing() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.push.signIn(session, allowed = true, known = true)
        fixture.messaging.onToken = { fixture.permitted = false }
        fixture.push.setEnabled(true)
        runCurrent()
        assertFalse(fixture.registrar.calls.any { it.startsWith("POST") })
        assertFalse(fixture.store.enabled)
        assertEquals(AlarmPushNotice.PermissionDenied, fixture.ui.notice)
    }

    @Test
    fun refusalsAndFailuresShowANotice() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.push.signIn(session, allowed = true, known = true)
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
        // The first POST may have counted although its reply was lost, and a 404 may be a proxy's during a deploy.
        assertTrue(fixture.store.enabled)
        assertTrue(fixture.ui.enabled)
        assertFalse(fixture.store.invalidationPending)
        assertEquals(0, fixture.messaging.deletes)

        fixture.registrar.calls.clear()
        fixture.registrar.result = AlarmPushResult.Done
        fixture.push.refresh()
        runCurrent()
        assertEquals(1, fixture.registrar.calls.size)
        assertTrue(fixture.registrar.calls.single().startsWith("POST"))
        assertNull(fixture.ui.notice)
        assertNotNull(fixture.store.registeredFingerprint)
    }
}
