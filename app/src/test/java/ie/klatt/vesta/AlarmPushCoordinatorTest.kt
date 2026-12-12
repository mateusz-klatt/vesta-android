package ie.klatt.vesta

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AlarmPushCoordinatorTest {
    private val origin = checkNotNull(HestiaOrigin.parse("https://hestia.example.test"))
    private val session = HestiaSession(origin, "fixture-manager", "fixture-session")
    private enum class Slot { New, Named, Legacy, Invalidating }

    @Test
    fun registrationRepliesPreserveWorkingAlertsExceptForADefiniteRefusal() = runTest {
        val ok = HestiaResponse(200, """{"ok":true}""")
        val contract = HestiaResponse(400, """{"ok":false,"error":"contract_version_invalid"}""")
        val refusal = HestiaResponse(403, """{"ok":false,"error":"auth_forbidden"}""")
        val answers = listOf(
            listOf(ok), listOf(contract, ok), listOf(contract, HestiaResponse(404)),
            listOf(HestiaResponse(400, "<html>Bad request</html>")), listOf(HestiaResponse(403)),
            listOf(HestiaResponse(404)), listOf(HestiaResponse(401)), listOf(refusal),
            listOf(HestiaResponse(409, """{"ok":false,"error":"alarm_push_token_conflict"}""")),
            listOf(HestiaResponse(501)), listOf(HestiaResponse(521)), listOf(HestiaResponse(522)),
            listOf(HestiaResponse(530)), listOf(null),
        )
        val failures = mutableListOf<String>()
        for (enabled in listOf(true, false)) for (slot in Slot.entries) for (answer in answers) {
            val store = MemoryAlarmPushPreferences().apply {
                this.enabled = enabled
                if (slot == Slot.Named || slot == Slot.Legacy) {
                    prepareRegistration()
                    rememberRegistered("existing", legacy = slot == Slot.Legacy, probeAfter = 0)
                }
                invalidationPending = slot == Slot.Invalidating
            }
            val messaging = Messaging()
            var requests = 0
            val api = HestiaAlarmPushApi {
                answer[requests++] ?: throw HestiaFailure(HestiaFailureKind.Network)
            }
            val push = AlarmPushCoordinator(store, messaging, api, backgroundScope) { true }
            push.signIn(session, allowed = true, known = true)
            runCurrent()

            val existing = slot == Slot.Named || slot == Slot.Legacy
            val stopsFirst = answer.last()?.status in setOf(400, 403, 404, 409)
            val expectedEnabled = enabled && answer.last() !== refusal && (existing || !stopsFirst)
            val expectedDeletes = (if (slot == Slot.Invalidating) 1 else 0) + (if (enabled && !expectedEnabled) 1 else 0)
            if (store.enabled != expectedEnabled || messaging.deletes != expectedDeletes ||
                requests != if (enabled) answer.size else 0
            ) {
                failures += "enabled=$enabled slot=$slot answers=${answer.map { it?.status }} " +
                    "became enabled=${store.enabled} deletes=${messaging.deletes} requests=$requests"
            }
            if (expectedEnabled && existing && answer.last()?.status != 200 && store.registeredFingerprint != "existing") {
                failures += "$slot lost its fingerprint after ${answer.map { it?.status }}"
            }
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    @Test
    fun theHttpsTransportDistinguishesHestiaPermissionRefusalsFromProxy403s() = runBlocking {
        val install = newAlarmInstallId()
        val id = newAlarmInstallId()
        val code = """{"ok":false,"error":"auth_forbidden"}"""
        val replies = listOf(
            Triple(code, "application/json", AlarmPushResult.Forbidden),
            Triple(code, "text/html", AlarmPushResult.Rejected),
            Triple(code + " ".repeat(4096), "application/json", AlarmPushResult.Rejected),
        )
        for ((body, mediaType, expected) in replies) {
            val client = HttpsHestiaTransport.defaultClient.newBuilder().addInterceptor { chain ->
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(403).message("Fixture refusal").body(body.toResponseBody(mediaType.toMediaType())).build()
            }.build()
            val api = HestiaAlarmPushApi(HttpsHestiaTransport(client))
            assertEquals(expected, api.register(session, install, "fixture-fcm-token", id))
            assertEquals(expected, api.register(session, install, "fixture-fcm-token"))
        }
    }

    private class Messaging(override val available: Boolean = true) : AlarmPushMessaging {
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
        val posts = mutableListOf<Triple<String, String?, String>>()
        val deletes = mutableListOf<Pair<String, String?>>()
        var supportsRegistrationId = true
        var result = AlarmPushResult.Done
        var held: CompletableDeferred<AlarmPushResult>? = null
        var heldDelete: CompletableDeferred<AlarmPushResult>? = null
        override suspend fun register(session: HestiaSession, installId: String, token: String, registrationId: String?): AlarmPushResult {
            calls += "POST $token ${session.bearerToken}"
            posts += Triple(installId, registrationId, token)
            if (registrationId != null && !supportsRegistrationId) return AlarmPushResult.RegistrationIdUnsupported
            return held?.await() ?: result
        }
        override suspend fun unregister(session: HestiaSession, installId: String, registrationId: String?): AlarmPushResult {
            calls += "DELETE ${session.bearerToken}"
            deletes += installId to registrationId
            if (registrationId != null && !supportsRegistrationId) return AlarmPushResult.RegistrationIdUnsupported
            return heldDelete?.await() ?: AlarmPushResult.Done
        }
    }

    private inner class Fixture(scope: CoroutineScope, available: Boolean = true) {
        val store = MemoryAlarmPushPreferences()
        val messaging = Messaging(available)
        val registrar = Registrar()
        var permitted = true
        var scheduled = 0
        var time = 10_000L
        val push = AlarmPushCoordinator(store, messaging, registrar, scope, { scheduled++ }, { time }) { permitted }
        val ui get() = push.ui.value
    }

    private fun AlarmPushCoordinator.signIn(session: HestiaSession?, allowed: Boolean, known: Boolean) {
        onSession(session)
        onAccess(session, allowed, known)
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
        fixture.push.onAccess(session, allowed = false, known = true)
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
    fun compatibilityIsRememberedAndReprobedAfterAnUpgradeAndDowngrade() = runTest {
        val fixture = Fixture(backgroundScope)
        val registrar = fixture.registrar
        registrar.supportsRegistrationId = false
        fixture.push.signIn(session, allowed = true, known = true)
        fixture.push.setEnabled(true)
        runCurrent()
        val slot = checkNotNull(fixture.store.registration)
        val first = Triple<String, String?, String>(slot.installId, slot.id, "fcm-1")
        val legacy = first.copy(second = null)
        assertEquals(listOf(first, legacy), registrar.posts)
        assertTrue(fixture.store.legacyProtocol)
        fixture.push.refresh()
        runCurrent()
        assertEquals(2, registrar.posts.size)

        registrar.supportsRegistrationId = true
        fixture.time += AlarmPushProbeMillis
        fixture.push.refresh()
        runCurrent()
        assertEquals(listOf(first, legacy, first), registrar.posts)
        assertFalse(fixture.store.legacyProtocol)
        assertTrue(fixture.store.registrationAccepted)

        registrar.supportsRegistrationId = false
        fixture.time += AlarmPushProbeMillis
        fixture.push.refresh()
        runCurrent()
        assertEquals(listOf(first, legacy, first, first, legacy), registrar.posts)
        assertTrue(fixture.store.legacyProtocol)
        assertFalse(fixture.store.registrationAccepted)
        assertNull(fixture.ui.notice)

        fixture.messaging.token = "fcm-2"
        fixture.push.onNewToken()
        runCurrent()
        assertEquals(legacy.copy(third = "fcm-2"), registrar.posts.last())
        assertEquals(6, registrar.posts.size)
    }

    @Test
    fun evenLateWritesFromAFormerLegacySlotSpareTheNewRegistration() = runTest {
        val store = MemoryAlarmPushPreferences()
        val messaging = Messaging()
        val server = mutableMapOf<String, Pair<String?, String>>()
        val pending = mutableListOf<() -> Unit>()
        val api = object : AlarmPushRegistrar {
            override suspend fun register(session: HestiaSession, installId: String, token: String, registrationId: String?): AlarmPushResult {
                if (token == "fcm-1") {
                    if (registrationId != null) return AlarmPushResult.RegistrationIdUnsupported
                    pending += { server[installId] = registrationId to token }
                    return AlarmPushResult.Retry
                }
                server[installId] = registrationId to token
                return AlarmPushResult.Done
            }

            override suspend fun unregister(session: HestiaSession, installId: String, registrationId: String?): AlarmPushResult {
                assertNull(registrationId)
                pending += { server.remove(installId) }
                return AlarmPushResult.Retry
            }
        }
        val push = AlarmPushCoordinator(store, messaging, api, backgroundScope) { true }
        push.signIn(session, allowed = true, known = true)
        push.setEnabled(true)
        runCurrent()
        val old = checkNotNull(store.registration)
        push.stop(session)
        push.setEnabled(true)
        runCurrent()

        val current = checkNotNull(store.registration)
        assertTrue(old.id != current.id && old.installId != current.installId)
        assertEquals(1, messaging.deletes)
        assertEquals(2, pending.size)
        for (write in pending) {
            write()
            assertEquals(current.id to "fcm-after-1", server[current.installId])
        }
        assertEquals(setOf(current.installId), server.keys)
        assertEquals(old.installId, store.unregisterOwed?.installId)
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
        val posted = fixture.registrar.posts.single()
        assertEquals(listOf(posted.first to posted.second), fixture.registrar.deletes)
        assertEquals(1, fixture.messaging.deletes)
        assertFalse(fixture.store.enabled)
        assertNull(fixture.store.registeredFingerprint)
        // A token FCM hands over afterwards is not posted.
        fixture.push.onNewToken()
        runCurrent()
        assertEquals(2, fixture.registrar.calls.size)
    }

    @Test
    fun anExactDeleteRetriesWithTheLegacyBodyIfTheServerWasDowngraded() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.push.signIn(session, allowed = true, known = true)
        fixture.push.setEnabled(true)
        runCurrent()
        val slot = checkNotNull(fixture.store.registration)

        fixture.registrar.supportsRegistrationId = false
        fixture.push.stop(session)
        runCurrent()
        assertEquals(listOf(slot.installId to slot.id, slot.installId to null), fixture.registrar.deletes)
        assertEquals(1, fixture.messaging.deletes)
        assertNull(fixture.store.unregisterOwed)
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
        fixture.store.unregisterOwed = AlarmPushUnregister(alarmAccountKey(origin, "fixture-manager"), newAlarmInstallId(), null)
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
        fixture.store.unregisterOwed = AlarmPushUnregister(alarmAccountKey(origin, "fixture-manager"), newAlarmInstallId(), null)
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
        assertFalse(fixture.store.enabled)
    }
}
