package ie.klatt.vesta

import java.io.File
import java.io.IOException
import java.util.ArrayDeque
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.time.Duration.Companion.seconds

class HestiaAlarmPresenceTest {
    @get:Rule val folder = TemporaryFolder()

    private val origin = checkNotNull(HestiaOrigin.parse("https://hestia.example.test"))
    private val account = alarmAccountKey(origin, "synthetic-user")
    private val credential = AlarmReporterCredential(origin, "hdt1.synthetic-device-token", account)
    private val home = checkNotNull(AlarmHome.of(10.0, 20.0))

    @Test
    fun optInOffInstallsNoGeofenceAndSendsNoReports() = runTest {
        val harness = harness()
        harness.coordinator.onAccess(true, credential, paired = false)
        harness.coordinator.onPlace(AlarmPlace.Away)
        harness.coordinator.onForeground()
        advanceUntilIdle()
        assertNull(harness.geofence.installed)
        assertEquals(0, harness.geofence.replacements)
        assertTrue(harness.requests.isEmpty())
    }

    @Test
    fun enterAndExitPostOnlyThePresenceState() = runTest {
        val harness = harness()
        harness.arm()
        harness.coordinator.onPlace(AlarmPlace.Home)
        assertEquals(1, harness.scheduler.delivered)
        assertTrue(harness.requests.isEmpty())
        assertTrue(harness.coordinator.refreshFromWorker())
        harness.coordinator.onPlace(AlarmPlace.Away)
        assertTrue(harness.coordinator.refreshFromWorker())
        advanceUntilIdle()
        assertEquals(2, harness.scheduler.delivered)
        assertEquals(listOf("""{"state":"home"}""", """{"state":"away"}"""), harness.bodies())
        assertTrue(harness.requests.all { it.contractVersion == null && it.path == HestiaAlarmPresencePath })
        assertTrue(harness.requests.all { it.bearerToken == credential.token && it.method == "POST" })
    }

    @Test
    fun foregroundRefreshResendsTheLatestPlace() = runTest {
        val harness = harness()
        harness.arm()
        harness.coordinator.onPlace(AlarmPlace.Away)
        harness.coordinator.refreshFromWorker()
        harness.coordinator.onForeground()
        advanceUntilIdle()
        assertEquals(listOf("""{"state":"away"}""", """{"state":"away"}"""), harness.bodies())
    }

    @Test
    fun aSupersededReportIsNeverSent() = runTest {
        val harness = harness()
        harness.arm()
        val entered = CompletableDeferred<Unit>()
        harness.coordinator.beforeSend = {
            if (!entered.isCompleted) {
                entered.complete(Unit)
                awaitCancellation()
            }
        }
        harness.coordinator.onPlace(AlarmPlace.Home)
        val stale = async { harness.coordinator.refreshFromWorker() }
        withTimeout(2.seconds) { entered.await() }
        harness.coordinator.onPlace(AlarmPlace.Away)
        // The newer place is not sent yet, so the job is not done.
        assertFalse(withTimeout(2.seconds) { stale.await() })
        assertTrue(harness.coordinator.refreshFromWorker())
        advanceUntilIdle()
        assertEquals(listOf("""{"state":"away"}"""), harness.bodies())
    }

    @Test
    fun toggleOffRotatesAwayPresenceAndRetriesAFailedRotationOnForeground() = runTest {
        val harness = harness()
        harness.arm()
        var attempts = 0
        val answers = ArrayDeque(listOf(false, true))
        harness.coordinator.withdrawPresence = {
            attempts++
            answers.removeFirst()
        }
        harness.coordinator.onToggle(false, fineGranted = true, backgroundGranted = true)
        advanceUntilIdle()
        assertEquals(1, attempts)
        assertTrue(harness.store.read().withdrawPending)
        assertFalse(harness.coordinator.reportingIntent)
        assertNull(harness.store.read().home)
        harness.coordinator.onPlace(AlarmPlace.Away)
        assertTrue(harness.coordinator.refreshFromWorker())
        assertTrue(harness.requests.isEmpty())

        harness.coordinator.onForeground()
        advanceUntilIdle()
        assertEquals(2, attempts)
        assertFalse(harness.store.read().withdrawPending)
        harness.coordinator.onForeground()
        advanceUntilIdle()
        assertEquals(2, attempts)
        assertTrue(harness.requests.isEmpty())
    }

    @Test
    fun aPendingWithdrawalWaitsWhileThePersonIsReEnabling() = runTest {
        val harness = harness()
        harness.arm()
        var attempts = 0
        harness.coordinator.withdrawPresence = { attempts++; false }
        harness.coordinator.onToggle(false, fineGranted = true, backgroundGranted = true)
        advanceUntilIdle()
        assertEquals(1, attempts)
        harness.coordinator.onToggle(true, fineGranted = false, backgroundGranted = false)
        harness.coordinator.onForeground()
        advanceUntilIdle()
        assertEquals(1, attempts)
        harness.coordinator.onRationaleDismiss()
        harness.coordinator.onForeground()
        advanceUntilIdle()
        assertEquals(2, attempts)
    }

    @Test
    fun aRotationThatThrowsStaysPendingAndAccessRetriesIt() = runTest {
        val harness = harness()
        harness.arm()
        var fail = true
        harness.coordinator.withdrawPresence = { if (fail) error("synthetic rotation fault") else true }
        harness.coordinator.onToggle(false, fineGranted = true, backgroundGranted = true)
        advanceUntilIdle()
        assertTrue(harness.store.read().withdrawPending)
        fail = false
        harness.coordinator.onAccess(true, credential, paired = true, grantKnown = true)
        advanceUntilIdle()
        assertFalse(harness.store.read().withdrawPending)
    }

    @Test
    fun toggleOffWithoutAPresenceTokenNeedsNoRotation() = runTest {
        val harness = harness()
        harness.coordinator.onAccess(true, null, paired = true)
        harness.coordinator.onToggle(true, fineGranted = true, backgroundGranted = true)
        var attempts = 0
        harness.coordinator.withdrawPresence = { attempts++; true }
        harness.coordinator.onToggle(false, fineGranted = true, backgroundGranted = true)
        advanceUntilIdle()
        assertEquals(0, attempts)
        assertFalse(harness.store.read().withdrawPending)
    }

    @Test
    fun unpairKeepsTheIntentButLogoutAndALostGrantClearIt() = runTest {
        val harness = harness()
        harness.arm()
        harness.coordinator.onPlace(AlarmPlace.Away)
        val fence = harness.store.read().homeId
        harness.coordinator.onUnpaired()
        assertTrue(harness.coordinator.reportingIntent)
        // Home stays, so pairing again needs one slot; the place and the fence that saw it do not.
        assertEquals(home, harness.store.read().home)
        assertNull(harness.store.read().lastPlace)
        assertTrue(harness.store.read().homeId != fence)
        assertNull(harness.geofence.installed)
        assertEquals(AlarmRepair.Pair, harness.coordinator.ui.value.repair)

        // An unresolved check does not count as losing the grant.
        harness.coordinator.onAccess(false, null, paired = false)
        assertTrue(harness.coordinator.reportingIntent)
        harness.coordinator.onAccess(false, null, paired = false, grantKnown = true)
        assertFalse(harness.coordinator.reportingIntent)

        harness.coordinator.onAccess(true, null, paired = false)
        harness.coordinator.onToggle(true, fineGranted = true, backgroundGranted = true)
        harness.coordinator.clearEnrollment()
        assertFalse(harness.coordinator.reportingIntent)
    }

    @Test
    fun aMissingGrantAlwaysShowsTheDeniedHint() = runTest {
        val harness = harness(enrolledStore(), granted = false)
        harness.coordinator.onAccess(true, credential, paired = true)
        assertEquals(AlarmPermissionPhase.Idle, harness.coordinator.ui.value.phase)
        harness.coordinator.refreshPermissions(fineGranted = true, backgroundGranted = false)
        assertEquals(AlarmPermissionPhase.Denied, harness.coordinator.ui.value.phase)
    }

    @Test
    fun aLateEventFromAnEarlierHomesGeofenceIsIgnored() = runTest {
        val harness = harness()
        harness.arm()
        val first = checkNotNull(harness.geofence.requestId)
        harness.coordinator.setHomeHere()
        val second = checkNotNull(harness.geofence.requestId)
        assertFalse(first == second)
        assertEquals(2, harness.geofence.replacements)
        assertEquals(second, harness.store.read().homeId)

        harness.coordinator.onPlace(AlarmPlace.Away, listOf(first))
        assertEquals(0, harness.scheduler.delivered)
        assertNull(harness.store.read().lastPlace)
        harness.coordinator.onPlace(AlarmPlace.Away, emptyList())
        assertEquals(0, harness.scheduler.delivered)
        harness.coordinator.onPlace(AlarmPlace.Away, listOf(second))
        assertEquals(1, harness.scheduler.delivered)
        assertTrue(harness.coordinator.refreshFromWorker())
        assertEquals(listOf("""{"state":"away"}"""), harness.bodies())
    }

    @Test
    fun anotherAccountOnThisPhoneStartsWithoutTheIntentOrHome() = runTest {
        val harness = harness(enrolledStore(AlarmPlace.Home))
        harness.coordinator.onAccess(true, credential, paired = true, account = account)
        assertTrue(harness.coordinator.reportingIntent)
        assertEquals(home, harness.store.read().home)

        val other = alarmAccountKey(origin, "synthetic-other")
        harness.coordinator.onAccess(true, null, paired = false, account = other)
        assertFalse(harness.coordinator.reportingIntent)
        assertNull(harness.store.read().home)
        assertEquals(1, harness.geofence.clears)

        harness.coordinator.onToggle(true, fineGranted = true, backgroundGranted = true)
        assertEquals(other, harness.store.read().account)
    }

    @Test
    fun anUnownedIntentIsAdoptedAndAStoredTokenForAnotherAccountNeverReports() = runTest {
        val unowned = harness(MemoryAlarmEnrollmentStore().apply { update { AlarmEnrollment(reporting = true) } })
        unowned.coordinator.onAccess(true, null, paired = false, account = account)
        assertEquals(account, unowned.store.read().account)

        val foreign = AlarmReporterCredential(origin, "hdt1.synthetic-other", alarmAccountKey(origin, "synthetic-other"))
        val harness = harness(enrolledStore(AlarmPlace.Away), headless = { foreign })
        // Not this account's token: nothing is sent, and the capped worker retry waits for the app's access.
        assertFalse(harness.coordinator.refreshFromWorker())
        assertTrue(harness.requests.isEmpty())
    }

    @Test
    fun aStaleBearersRefusalResendsThePlaceWithTheNewToken() = runTest {
        val rotated = AlarmReporterCredential(origin, "hdt1.synthetic-rotated", account)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<AlarmReportResult>()
        val bearers = mutableListOf<String>()
        val harness = harness(enrolledStore(AlarmPlace.Away), reporter = AlarmPresenceReporter { sent, _, _ ->
            bearers += sent.token
            if (bearers.size == 1) {
                entered.complete(Unit)
                release.await()
            } else {
                AlarmReportResult.Recorded
            }
        })
        harness.coordinator.onAccess(true, credential, paired = true)
        harness.coordinator.onPlace(AlarmPlace.Away, listOf("synthetic-home"))
        val delivery = async { harness.coordinator.refreshFromWorker() }
        withTimeout(2.seconds) { entered.await() }
        harness.coordinator.onAccess(true, rotated, paired = true)
        release.complete(AlarmReportResult.Rejected)
        assertTrue(withTimeout(2.seconds) { delivery.await() })
        assertEquals(listOf(credential.token, rotated.token), bearers)
        assertEquals(AlarmPlace.Away, harness.store.read().lastPlace)
    }

    @Test
    fun aTokenHestiaRefusesAsksToPairAgainUntilAnotherReplacesIt() = runTest {
        val rotated = AlarmReporterCredential(origin, "hdt1.synthetic-rotated", account)
        for ((status, code) in listOf(401 to "device_token_revoked", 403 to "budget_forbidden")) {
            val harness = harness()
            harness.errorCode = code
            harness.arm()
            harness.coordinator.onPlace(AlarmPlace.Away)
            harness.statuses.add(status)
            assertTrue(harness.coordinator.refreshFromWorker())
            assertEquals(AlarmRepair.PairAgain, harness.coordinator.ui.value.repair)
            assertTrue(harness.coordinator.reportingIntent)

            // The same token is not tried again, and no worker keeps retrying it.
            harness.coordinator.onAccess(true, credential, paired = true)
            harness.coordinator.onForeground()
            assertTrue(harness.coordinator.refreshFromWorker())
            assertEquals(1, harness.requests.size)
            assertEquals(AlarmRepair.PairAgain, harness.coordinator.ui.value.repair)

            harness.coordinator.onAccess(true, rotated, paired = true)
            assertEquals(AlarmRepair.None, harness.coordinator.ui.value.repair)
            // What the refused token's fence saw is gone; the new fence observes again.
            assertNull(harness.store.read().lastPlace)
            harness.coordinator.onPlace(AlarmPlace.Away, listOf(checkNotNull(harness.store.read().homeId)))
            assertTrue(harness.coordinator.refreshFromWorker())
            assertEquals(rotated.token, harness.requests.last().bearerToken)
        }
    }

    @Test
    fun aRefusedStoredTokenIsNotTriedAgainInTheBackground() = runTest {
        var stored = credential
        val harness = harness(enrolledStore(), headless = { stored })
        harness.errorCode = "alarm_device_forbidden"
        harness.statuses.add(403)
        // A transition woke this process; its worker sends the place.
        harness.coordinator.onTransition(AlarmPlace.Away, listOf("synthetic-home"))
        assertTrue(harness.coordinator.refreshFromWorker())
        assertTrue(harness.coordinator.refreshFromWorker())
        assertEquals(1, harness.requests.size)
        stored = AlarmReporterCredential(origin, "hdt1.synthetic-rotated", account)
        assertTrue(harness.coordinator.refreshFromWorker())
        assertEquals(1, harness.requests.size)
        harness.coordinator.onPlace(AlarmPlace.Away, listOf(checkNotNull(harness.store.read().homeId)))
        assertTrue(harness.coordinator.refreshFromWorker())
        assertEquals(stored.token, harness.requests.last().bearerToken)
    }

    @Test
    fun removingThisPhonesEnrollmentStopsClaimingThatItReports() = runTest {
        val harness = harness()
        harness.arm()
        harness.coordinator.onPlace(AlarmPlace.Away)
        assertEquals(AlarmRepair.None, harness.coordinator.ui.value.repair)
        harness.coordinator.onReportingWithdrawn(credential)
        harness.coordinator.onReportingWithdrawn(credential)
        assertEquals(AlarmRepair.PairAgain, harness.coordinator.ui.value.repair)
        assertTrue(harness.coordinator.refreshFromWorker())
        harness.coordinator.onForeground()
        assertTrue(harness.requests.isEmpty())
    }

    @Test
    fun aBareRefusalFromAProxyIsTriedAgain() = runTest {
        val harness = harness()
        harness.arm()
        harness.coordinator.onPlace(AlarmPlace.Away)
        harness.statuses.addAll(listOf(403, 401, 403, 401))
        // Every try fails, so the job stays and the place is still owed.
        assertFalse(harness.coordinator.refreshFromWorker())
        assertEquals(4, harness.requests.size)
        assertTrue(harness.store.read().undelivered)
        assertEquals(AlarmRepair.None, harness.coordinator.ui.value.repair)
        assertTrue(harness.coordinator.ui.value.reporting)
        assertTrue(harness.coordinator.refreshFromWorker())
        assertEquals(5, harness.requests.size)
        assertFalse(harness.store.read().undelivered)
    }

    @Test
    fun aReportHestiaRejectsTwiceIsNotSentAgainAndShownUntilItTakesOne() = runTest {
        val harness = harness()
        harness.arm()
        harness.statuses.addAll(listOf(400, 400))
        harness.errorCode = "alarm_invalid_request"
        harness.coordinator.onPlace(AlarmPlace.Away)
        assertTrue(harness.coordinator.refreshFromWorker())
        advanceUntilIdle()
        assertEquals(2, harness.requests.size)
        assertTrue(harness.coordinator.ui.value.reportRejected)
        // Another token would change nothing, so none is asked for.
        assertEquals(AlarmRepair.None, harness.coordinator.ui.value.repair)

        harness.coordinator.onForeground()
        advanceUntilIdle()
        assertEquals(3, harness.requests.size)
        assertFalse(harness.coordinator.ui.value.reportRejected)
    }

    @Test
    fun aReportWhoseBodyWasLostOnTheWayGoesAgainAtOnce() = runTest {
        val harness = harness()
        harness.arm()
        harness.statuses.add(400)
        harness.errorCode = "alarm_invalid_request"
        harness.coordinator.onPlace(AlarmPlace.Away)
        assertTrue(harness.coordinator.refreshFromWorker())
        assertEquals(2, harness.requests.size)
        assertEquals(harness.bodies()[0], harness.bodies()[1])
        assertFalse(harness.coordinator.ui.value.reportRejected)
        assertFalse(harness.store.read().undelivered)
    }

    @Test
    fun anOldRefusalThatCannotBeClearedDoesNotStopANewToken() = runTest {
        val store = RefusingStore(enrolledStore().apply { update { it.copy(refusedToken = "synthetic-refused") } })
        val harness = harness(store)
        store.refuse = true
        harness.coordinator.onAccess(true, credential, paired = true, account = account)
        assertEquals("synthetic-refused", store.read().refusedToken)
        assertEquals(home, harness.geofence.installed)
        store.refuse = false
        harness.coordinator.onPlace(AlarmPlace.Away)
        assertTrue(harness.coordinator.refreshFromWorker())
        assertEquals(1, harness.requests.size)
    }

    @Test
    fun anUnpairThatFailedWhileTheRecordWasOutOfReachLetsMonitoringResume() = runTest {
        val outages = listOf<Pair<String, RefusingStore.(Boolean) -> Unit>>(
            "read" to { readable = !it },
            "write" to { refuse = it },
        )
        for ((name, outage) in outages) {
            val store = RefusingStore(enrolledStore())
            val harness = harness(store)
            harness.coordinator.onAccess(true, credential, paired = true, account = account)
            assertTrue(name, harness.coordinator.onUnpairing())
            assertNull(name, harness.geofence.installed)
            store.outage(true)
            harness.coordinator.onUnpairAbandoned()
            assertTrue(name, store.read().unpairing)
            store.outage(false)
            harness.coordinator.onForeground()
            assertFalse(name, store.read().unpairing)
            assertEquals(name, home, harness.geofence.installed)
        }
    }

    @Test
    fun aNewUnpairIsNotTakenBackByAnEarlierOneThatFailed() = runTest {
        val store = RefusingStore(enrolledStore())
        val harness = harness(store)
        harness.coordinator.onAccess(true, credential, paired = true, account = account)
        harness.coordinator.onUnpairing()
        store.readable = false
        harness.coordinator.onUnpairAbandoned()
        store.readable = true
        // The first look at the record fails, so the mark of the earlier unpair is still there when the new one starts.
        store.failRead = 1
        assertTrue(harness.coordinator.onUnpairing())
        harness.coordinator.onForeground()
        assertTrue(store.read().unpairing)
        assertNull(harness.geofence.installed)
    }

    @Test
    fun anotherTapOnUnpairThatCannotBeStoredKeepsTheEarlierOneTakenBack() = runTest {
        val store = RefusingStore(enrolledStore())
        val harness = harness(store)
        harness.coordinator.onAccess(true, credential, paired = true, account = account)
        harness.coordinator.onUnpairing()
        store.refuse = true
        harness.coordinator.onUnpairAbandoned()
        // The pairing controller stops here, so nobody calls onUnpairAbandoned for this one.
        assertFalse(harness.coordinator.onUnpairing())
        store.refuse = false
        harness.coordinator.onForeground()
        assertFalse(store.read().unpairing)
        assertEquals(home, harness.geofence.installed)
    }

    @Test
    fun oneFailedReadNeverMakesAnUnsentPlaceLookDone() = runTest {
        for (read in 1..60) {
            val store = RefusingStore(enrolledStore())
            val harness = harness(store)
            harness.coordinator.onAccess(true, credential, paired = true, account = account)
            harness.coordinator.onPlace(AlarmPlace.Away)
            store.failRead = read
            val done = harness.coordinator.refreshFromWorker()
            assertTrue("read $read", !done || harness.requests.isNotEmpty() || store.read().lastPlace == null)
        }
    }

    @Test
    fun aRejectedReportSaysNothingAboutAnotherTokenOrAPhoneThatDoesNotReport() = runTest {
        val harness = harness()
        harness.arm()
        harness.statuses.addAll(listOf(400, 400, 400, 400))
        harness.errorCode = "alarm_invalid_request"
        harness.coordinator.onPlace(AlarmPlace.Away)
        harness.coordinator.refreshFromWorker()
        assertTrue(harness.coordinator.ui.value.reportRejected)
        harness.coordinator.onAccess(true, credential.copy(token = "hdt1.synthetic-other-token"), paired = true)
        assertFalse(harness.coordinator.ui.value.reportRejected)

        harness.coordinator.refreshFromWorker()
        assertTrue(harness.coordinator.ui.value.reportRejected)
        harness.coordinator.onToggle(false, fineGranted = true, backgroundGranted = true)
        advanceUntilIdle()
        assertFalse(harness.coordinator.ui.value.reportRejected)
    }

    @Test
    fun anInvalidTokenThenAMissingRouteLeavesPeriodicRecoveryScheduled() = runTest {
        val harness = harness()
        harness.arm()
        harness.coordinator.onPlace(AlarmPlace.Away)
        harness.errorCode = "device_token_invalid"
        harness.statuses.addAll(listOf(401, 404, 404, 404, 404))
        assertTrue(harness.coordinator.refreshFromWorker())
        assertFalse(harness.coordinator.refreshFromWorker())

        assertEquals(0, harness.scheduler.cancelled)
        assertEquals(AlarmRepair.PairAgain, harness.coordinator.ui.value.repair)
        assertTrue(harness.coordinator.refreshFromWorker())
        assertEquals(6, harness.requests.size)
        assertEquals(AlarmRepair.None, harness.coordinator.ui.value.repair)
    }

    @Test
    fun anInvalidTokenSurvivesRestartAndOpeningTheAppProbesAfterTheFenceObserves() = runTest {
        invalidTokenOnColdOpen(sessionRestored = true)
    }

    @Test
    fun openingTheAppWithoutASessionCanProbeTheStoredInvalidToken() = runTest {
        invalidTokenOnColdOpen(sessionRestored = false)
    }

    private suspend fun TestScope.invalidTokenOnColdOpen(sessionRestored: Boolean) {
        val gate = MemoryAlarmClearGate()
        val before = harness(gate = gate)
        before.arm()
        before.coordinator.onAccess(true, credential, paired = true, account = account)
        before.coordinator.onPlace(AlarmPlace.Home)
        before.errorCode = "device_token_invalid"
        before.statuses.add(401)
        assertTrue(before.coordinator.refreshFromWorker())

        val after = harness(before.store, headless = { credential.takeUnless { sessionRestored } }, gate = gate)
        after.coordinator.onForeground()
        if (sessionRestored) after.coordinator.onAccess(true, credential, paired = true, account = account)
        assertEquals(AlarmRepair.PairAgain, after.coordinator.ui.value.repair)
        assertFalse(after.coordinator.ui.value.reporting)
        assertTrue(after.coordinator.ui.value.optedIn)
        assertTrue(after.requests.isEmpty())
        after.coordinator.onTransition(AlarmPlace.Away, listOf(checkNotNull(after.geofence.requestId)))
        assertEquals(1, after.scheduler.delivered)
        assertTrue(after.coordinator.refreshFromWorker())

        assertEquals(listOf("""{"state":"away"}"""), after.bodies())
        assertEquals(AlarmRepair.None, after.coordinator.ui.value.repair)
        assertTrue(after.coordinator.ui.value.reporting)
    }

    @Test
    fun anInvalidTokenIsRememberedEvenWhenTheVaultCannotWrite() = runTest {
        val gate = MemoryAlarmClearGate()
        val store = RefusingStore(MemoryAlarmEnrollmentStore())
        val before = harness(store, gate = gate)
        before.arm()
        before.coordinator.onPlace(AlarmPlace.Away)
        before.errorCode = "device_token_invalid"
        before.statuses.add(401)
        store.refuse = true
        assertTrue(before.coordinator.refreshFromWorker())
        assertEquals(AlarmRepair.PairAgain, before.coordinator.ui.value.repair)

        val after = harness(store, gate = gate)
        after.coordinator.onAccess(true, credential, paired = true)
        assertEquals(AlarmRepair.PairAgain, after.coordinator.ui.value.repair)
    }

    @Test
    fun acceptingAnInvalidTokenClearsThePromptEvenWhenTheVaultCannotWrite() = runTest {
        val gate = MemoryAlarmClearGate()
        val store = RefusingStore(MemoryAlarmEnrollmentStore())
        val before = harness(store, gate = gate)
        before.arm()
        before.coordinator.onPlace(AlarmPlace.Away)
        before.errorCode = "device_token_invalid"
        before.statuses.add(401)
        assertTrue(before.coordinator.refreshFromWorker())
        assertEquals(AlarmRepair.PairAgain, before.coordinator.ui.value.repair)

        store.refuse = true
        before.coordinator.onForeground()
        advanceUntilIdle()
        assertEquals(2, before.requests.size)
        assertEquals(AlarmRepair.None, before.coordinator.ui.value.repair)
        val after = harness(store, gate = gate)
        after.coordinator.onAccess(true, credential, paired = true)
        assertEquals(AlarmRepair.None, after.coordinator.ui.value.repair)
    }

    @Test
    fun replacingAnInvalidTokenClearsThePromptBeforeAnotherReportIsSent() = runTest {
        val harness = harness()
        harness.arm()
        harness.coordinator.onPlace(AlarmPlace.Away)
        harness.errorCode = "device_token_invalid"
        harness.statuses.add(401)
        assertTrue(harness.coordinator.refreshFromWorker())
        assertEquals(AlarmRepair.PairAgain, harness.coordinator.ui.value.repair)

        val delivered = harness.scheduler.delivered
        harness.coordinator.onAccess(true, credential.copy(token = "hdt1.synthetic-replacement"), paired = true)
        assertEquals(AlarmRepair.None, harness.coordinator.ui.value.repair)
        assertTrue(harness.coordinator.ui.value.reporting)
        assertEquals(1, harness.requests.size)

        // Hestia never took the place that the earlier token reported, so the replacement reports it.
        assertEquals(delivered + 1, harness.scheduler.delivered)
        assertTrue(harness.coordinator.refreshFromWorker())
        assertEquals(List(2) { """{"state":"away"}""" }, harness.bodies())
        assertEquals("hdt1.synthetic-replacement", harness.requests.last().bearerToken)
        assertFalse(harness.store.read().undelivered)
    }

    @Test
    fun replacingAnInvalidTokenOwesNoPlaceThatWasNeverObserved() = runTest {
        val gate = MemoryAlarmClearGate().apply { unrecognizedToken = alarmAccountKey(origin, "hdt1.synthetic-old") }
        val harness = harness(enrolledStore(), gate = gate)
        harness.coordinator.onAccess(true, credential, paired = true, account = account)
        assertNull(gate.unrecognizedToken)
        assertFalse(harness.store.read().undelivered)
        assertEquals(0, harness.scheduler.delivered)
    }

    @Test
    fun aTransitionAfterAnInvalidTokenImmediatelyQueuesAReportOfTheNewPlace() = runTest {
        val harness = harness()
        harness.arm()
        val fence = listOf(checkNotNull(harness.geofence.requestId))
        harness.coordinator.onTransition(AlarmPlace.Away, fence)
        harness.errorCode = "device_token_invalid"
        harness.statuses.add(401)
        assertTrue(harness.coordinator.refreshFromWorker())
        assertEquals(AlarmRepair.PairAgain, harness.coordinator.ui.value.repair)
        val refusalSettled = !harness.store.read().undelivered

        harness.coordinator.onTransition(AlarmPlace.Home, fence)
        assertEquals(2, harness.scheduler.delivered)
        assertTrue(refusalSettled)
        assertEquals(1, harness.requests.size)
        assertTrue(harness.coordinator.refreshFromWorker())
        assertEquals(listOf("""{"state":"away"}""", """{"state":"home"}"""), harness.bodies())
        assertEquals(AlarmRepair.None, harness.coordinator.ui.value.repair)
    }

    @Test
    fun aColdPeriodicWakeQueuesTheFirstFreshObservationForAnInvalidToken() = runTest {
        val store = enrolledStore(AlarmPlace.Away)
        val gate = MemoryAlarmClearGate().apply {
            unrecognizedToken = alarmAccountKey(origin, credential.token)
        }
        val cold = harness(store, headless = { credential }, gate = gate)
        assertTrue(cold.coordinator.refreshFromWorker())
        assertTrue(cold.requests.isEmpty())
        assertNull(store.read().lastPlace)
        assertEquals(AlarmRepair.PairAgain, cold.coordinator.ui.value.repair)

        cold.coordinator.onTransition(AlarmPlace.Home, listOf(checkNotNull(cold.geofence.requestId)))
        assertEquals(1, cold.scheduler.delivered)
        assertTrue(cold.coordinator.refreshFromWorker())
        assertEquals(listOf("""{"state":"home"}"""), cold.bodies())
        assertEquals(AlarmRepair.None, cold.coordinator.ui.value.repair)
    }

    @Test
    fun anotherPhoneTakingOverDoesNotAskForPairing() = runTest {
        val harness = harness()
        harness.arm()
        harness.coordinator.onPlace(AlarmPlace.Away)
        harness.errorCode = "alarm_presence_replaced"
        harness.statuses.add(403)

        assertTrue(harness.coordinator.refreshFromWorker())
        assertEquals(AlarmRepair.None, harness.coordinator.ui.value.repair)
        assertTrue(harness.coordinator.ui.value.reporting)
        assertTrue(harness.coordinator.refreshFromWorker())
        assertEquals(2, harness.requests.size)
    }

    @Test
    fun anotherPhoneTakingOverClearsAnEarlierInvalidTokenWarning() = runTest {
        val gate = MemoryAlarmClearGate()
        val harness = harness(gate = gate)
        harness.arm()
        harness.coordinator.onPlace(AlarmPlace.Away)
        harness.errorCode = "device_token_invalid"
        harness.statuses.add(401)
        assertTrue(harness.coordinator.refreshFromWorker())
        assertEquals(AlarmRepair.PairAgain, harness.coordinator.ui.value.repair)

        harness.errorCode = "alarm_presence_replaced"
        harness.statuses.add(403)
        assertTrue(harness.coordinator.refreshFromWorker())
        assertEquals(2, harness.requests.size)
        assertNull(gate.unrecognizedToken)
        assertEquals(AlarmRepair.None, harness.coordinator.ui.value.repair)
        assertTrue(harness.coordinator.ui.value.reporting)
    }

    @Test
    fun aWithdrawnEnrollmentSurvivesARestartUntilANewTokenReplacesIt() = runTest {
        val store = MemoryAlarmEnrollmentStore()
        val before = harness(store)
        before.arm()
        before.coordinator.onPlace(AlarmPlace.Away)
        before.coordinator.onReportingWithdrawn(credential)
        assertFalse(before.coordinator.ui.value.reporting)
        assertTrue(before.coordinator.reportingIntent)
        val record = checkNotNull(decodeAlarmEnrollment(encodeAlarmEnrollment(store.read())))
        assertEquals(store.read(), record)
        assertFalse(encodeAlarmEnrollment(record).contains(credential.token))

        val after = harness(store)
        after.coordinator.onAccess(true, credential, paired = true)
        assertFalse(after.coordinator.ui.value.reporting)
        assertEquals(AlarmRepair.PairAgain, after.coordinator.ui.value.repair)
        assertTrue(after.coordinator.refreshFromWorker())
        assertTrue(after.requests.isEmpty())

        // The opt-in is kept for a fresh pairing, and can be turned off; hestia already unenrolled this token.
        assertTrue(after.coordinator.ui.value.optedIn)
        var rotations = 0
        after.coordinator.withdrawPresence = { rotations++; true }
        // Off and on again does not bring hestia's permission back.
        after.coordinator.onToggle(false, fineGranted = true, backgroundGranted = true)
        assertFalse(after.coordinator.ui.value.optedIn)
        assertFalse(after.coordinator.reportingIntent)
        assertEquals(0, rotations)
        after.coordinator.onToggle(true, fineGranted = true, backgroundGranted = true)
        assertFalse(after.coordinator.ui.value.reporting)
        val later = harness(store)
        later.coordinator.onAccess(true, credential, paired = true)
        assertFalse(later.coordinator.ui.value.reporting)

        // Unpairing drops the refused token with the marker; the fresh pairing reports again.
        val rotated = AlarmReporterCredential(origin, "hdt1.synthetic-rotated", account)
        later.coordinator.onAccess(true, rotated, paired = true)
        assertTrue(later.coordinator.ui.value.reporting)
        assertEquals(AlarmRepair.None, later.coordinator.ui.value.repair)
        assertNull(store.read().refusedToken)
        later.coordinator.onReportingWithdrawn(rotated)
        later.coordinator.onUnpaired()
        assertTrue(later.coordinator.ui.value.reporting)
        assertEquals(AlarmRepair.Pair, later.coordinator.ui.value.repair)
        assertNull(store.read().refusedToken)
    }

    @Test
    fun aMarkerForAnotherTokenSaysNothingAboutItsReplacement() = runTest {
        val old = alarmAccountKey(origin, "hdt1.synthetic-old")
        val store = enrolledStore()
        store.update { it.copy(refusedToken = old) }
        // Even where storage refuses to drop the marker.
        val stuck = harness(RefusingStore(store).apply { refuse = true })
        stuck.coordinator.onAccess(true, credential, paired = true, account = account)
        assertTrue(stuck.coordinator.ui.value.reporting)
        assertEquals(AlarmRepair.None, stuck.coordinator.ui.value.repair)

        val harness = harness(store)
        harness.coordinator.onAccess(true, credential, paired = true, account = account)
        assertTrue(harness.coordinator.ui.value.reporting)
        assertNull(store.read().refusedToken)
    }

    @Test
    fun aWithdrawalLearnedAfterTheLoginExpiredHoldsForThatTokenOnly() = runTest {
        val harness = harness(enrolledStore())
        harness.coordinator.onAccess(true, credential, paired = true, account = account)
        harness.coordinator.onSessionEnded()
        harness.coordinator.onReportingWithdrawn(credential)
        harness.coordinator.onAccess(true, credential, paired = true, account = account)
        assertFalse(harness.coordinator.ui.value.reporting)
        assertEquals(AlarmRepair.PairAgain, harness.coordinator.ui.value.repair)

        val rotated = AlarmReporterCredential(origin, "hdt1.synthetic-rotated", account)
        harness.coordinator.onAccess(true, rotated, paired = true, account = account)
        harness.coordinator.onReportingWithdrawn(credential)
        assertTrue(harness.coordinator.ui.value.reporting)
        assertNull(harness.store.read().refusedToken)

        // Nor does it reach another account that has no token yet.
        val other = harness(enrolledStore())
        other.coordinator.onAccess(true, null, paired = false, account = alarmAccountKey(origin, "synthetic-other"))
        other.coordinator.onReportingWithdrawn(credential)
        assertNull(other.store.read().refusedToken)
    }

    @Test
    fun removingAnExpiredEnrollmentIsRememberedToo() = runTest {
        val store = enrolledStore()
        val harness = harness(store)
        harness.coordinator.onAccess(true, null, paired = false, account = account, deviceExpired = true)
        harness.coordinator.onReportingWithdrawn(credential)
        assertFalse(harness.coordinator.ui.value.reporting)

        val restarted = harness(store)
        restarted.coordinator.onAccess(true, null, paired = false, account = account, deviceExpired = true)
        assertFalse(restarted.coordinator.ui.value.reporting)
        assertTrue(restarted.coordinator.ui.value.optedIn)
        assertEquals(AlarmRepair.Expired, restarted.coordinator.ui.value.repair)
        // Off and on again does not forget it.
        restarted.coordinator.onToggle(false, fineGranted = true, backgroundGranted = true)
        restarted.coordinator.onToggle(true, fineGranted = true, backgroundGranted = true)
        assertFalse(restarted.coordinator.ui.value.reporting)
        assertTrue(restarted.coordinator.ui.value.optedIn)
        val fresh = AlarmReporterCredential(origin, "hdt1.synthetic-fresh", account)
        restarted.coordinator.onAccess(true, fresh, paired = true, account = account)
        assertTrue(restarted.coordinator.ui.value.reporting)
    }

    @Test
    fun aLostSessionKeepsTheGeofenceAndReportsWithTheDeviceToken() = runTest {
        val harness = harness(enrolledStore(), headless = { credential })
        harness.coordinator.onAccess(true, credential, paired = true, account = account)
        assertEquals(home, harness.geofence.installed)
        harness.coordinator.onSessionEnded()
        harness.coordinator.onPlace(AlarmPlace.Away, listOf("synthetic-home"))
        assertTrue(harness.coordinator.refreshFromWorker())
        assertEquals(listOf("""{"state":"away"}"""), harness.bodies())
        assertEquals(home, harness.geofence.installed)
        assertEquals(0, harness.scheduler.cancelled)
        assertTrue(harness.coordinator.reportingIntent)
    }

    @Test
    fun aPresenceTokenWithoutTheIntentIsRotatedAwayButNotWhileEnabling() = runTest {
        val harness = harness()
        var attempts = 0
        harness.coordinator.withdrawPresence = { attempts++; true }
        harness.coordinator.onAccess(true, null, paired = true)
        harness.coordinator.onToggle(true, fineGranted = false, backgroundGranted = false)
        harness.coordinator.onAccess(true, credential, paired = true)
        advanceUntilIdle()
        assertEquals(0, attempts)

        harness.coordinator.onRationaleDismiss()
        harness.coordinator.onAccess(true, credential, paired = true)
        advanceUntilIdle()
        assertEquals(1, attempts)
        assertFalse(harness.store.read().withdrawPending)

        harness.coordinator.onToggle(true, fineGranted = true, backgroundGranted = true)
        harness.coordinator.onAccess(true, credential, paired = true)
        advanceUntilIdle()
        assertEquals(1, attempts)
    }

    @Test
    fun disableUnpairAndLogoutRemoveTheGeofenceAndDeleteHome() = runTest {
        val harness = harness()
        harness.arm()
        assertEquals(home, harness.geofence.installed)
        harness.coordinator.onToggle(false, fineGranted = true, backgroundGranted = true)
        assertNull(harness.store.read().home)
        assertFalse(harness.store.read().reporting)
        assertNull(harness.geofence.installed)
        assertTrue(harness.scheduler.cancelled > 0)

        harness.arm()
        harness.coordinator.clearEnrollment()
        assertNull(harness.store.read().home)
        assertNull(harness.geofence.installed)
        val sent = harness.requests.size
        harness.coordinator.onPlace(AlarmPlace.Home)
        harness.coordinator.onForeground()
        advanceUntilIdle()
        assertEquals(sent, harness.requests.size)
    }

    @Test
    fun aMissingPresencePermissionStaysHiddenAndSilent() = runTest {
        val harness = harness()
        harness.coordinator.onAccess(allowed = false, credential = credential, paired = true)
        harness.coordinator.onToggle(true, fineGranted = true, backgroundGranted = true)
        harness.coordinator.setHomeHere()
        harness.coordinator.onPlace(AlarmPlace.Away)
        harness.coordinator.onForeground()
        harness.coordinator.refreshFromWorker()
        advanceUntilIdle()
        assertFalse(harness.coordinator.ui.value.visible)
        assertNull(harness.geofence.installed)
        assertTrue(harness.requests.isEmpty())
    }

    @Test
    fun aMissingRouteKeepsMonitoringAndTheWorkerSendsThePlaceWithoutTheApp() = runTest {
        for (status in listOf(404, 405, 410, 501)) {
            val store = MemoryAlarmEnrollmentStore()
            val warm = harness(store)
            warm.arm()
            warm.coordinator.onAccess(true, credential, paired = true, account = account)
            warm.coordinator.onPlace(AlarmPlace.Away)
            repeat(4) { warm.statuses.add(status) }
            assertFalse("$status", warm.coordinator.refreshFromWorker())
            assertEquals("$status", home, warm.geofence.installed)
            assertEquals("$status", 0, warm.scheduler.cancelled)
            assertTrue("$status", warm.coordinator.ui.value.visible)
            assertTrue("$status", warm.coordinator.ui.value.reporting)
            assertTrue("$status", store.read().undelivered)
            assertEquals("$status", AlarmPlace.Away, store.read().lastPlace)

            // Hestia is back, and nobody opens the app.
            assertTrue("$status", warm.coordinator.refreshFromWorker())
            assertEquals("$status", 5, warm.requests.size)
            assertTrue("$status", warm.bodies().all { "away" in it })
            assertFalse("$status", store.read().undelivered)
        }
    }

    @Test
    fun aMissingRouteFollowedByARestartStillReportsWithoutTheApp() = runTest {
        val store = MemoryAlarmEnrollmentStore()
        val before = harness(store)
        before.arm()
        before.coordinator.onAccess(true, credential, paired = true, account = account)
        before.coordinator.onPlace(AlarmPlace.Away)
        repeat(4) { before.statuses.add(404) }
        assertFalse(before.coordinator.refreshFromWorker())

        val next = harness(store, headless = { credential })
        assertTrue(next.coordinator.refreshFromWorker())
        assertEquals(home, next.geofence.installed)
        assertTrue(next.requests.isEmpty())
        next.coordinator.onTransition(AlarmPlace.Home, listOf(checkNotNull(next.geofence.requestId)))
        assertTrue(next.coordinator.refreshFromWorker())
        assertEquals(listOf("""{"state":"home"}"""), next.bodies())
    }

    @Test
    fun aPlaceFromBeforeMonitoringStoppedIsNotSentOnceItResumes() = runTest {
        val harness = harness()
        harness.arm()
        harness.coordinator.onPlace(AlarmPlace.Away)
        assertTrue(harness.coordinator.refreshFromWorker())
        assertEquals(1, harness.requests.size)

        // Nothing is watched without access, so a return home in between goes unnoticed.
        harness.coordinator.onAccess(allowed = false, credential = credential, paired = true)
        assertNull(harness.geofence.installed)
        harness.coordinator.onAccess(allowed = true, credential = credential, paired = true)
        harness.coordinator.onForeground()
        assertTrue(harness.coordinator.refreshFromWorker())
        advanceUntilIdle()
        assertEquals(home, harness.geofence.installed)
        assertNull(harness.store.read().lastPlace)
        assertEquals(1, harness.requests.size)

        harness.coordinator.onTransition(AlarmPlace.Home, listOf(checkNotNull(harness.geofence.requestId)))
        assertTrue(harness.coordinator.refreshFromWorker())
        assertTrue("home" in harness.bodies().last())
    }

    @Test
    fun openingTheAppDuringARetryLeavesAJobThatStillDeliversThePlace() = runTest {
        val harness = harness()
        harness.arm()
        harness.coordinator.onPlace(AlarmPlace.Away)
        val queued = harness.scheduler.delivered
        repeat(5) { harness.statuses.add(503) }
        val worker = async { harness.coordinator.refreshFromWorker() }
        runCurrent()
        assertEquals(1, harness.requests.size)

        // The app's own report of the same place takes over while the job waits for its next try.
        harness.coordinator.onForeground()
        assertFalse(worker.await())
        advanceUntilIdle()
        assertEquals(5, harness.requests.size)
        assertEquals(queued + 1, harness.scheduler.delivered)
        assertTrue(harness.store.read().undelivered)

        assertTrue(harness.coordinator.refreshFromWorker())
        assertFalse(harness.store.read().undelivered)
        assertTrue(harness.bodies().all { "away" in it })
    }

    @Test
    fun aReportThatWaitsForItsNextTryEndsWithThePlaceItCarries() = runTest {
        val harness = harness()
        harness.arm()
        harness.coordinator.onPlace(AlarmPlace.Away)
        harness.statuses.add(503)
        val worker = async { harness.coordinator.refreshFromWorker() }
        runCurrent()
        assertEquals(1, harness.requests.size)

        // Monitoring stops and resumes before the next try, so the place is no longer known to be right.
        harness.coordinator.onAccess(true, credential, paired = false)
        assertNull(harness.geofence.installed)
        harness.coordinator.onAccess(true, credential, paired = true)
        assertTrue(worker.await())
        advanceUntilIdle()
        assertEquals(home, harness.geofence.installed)
        assertNull(harness.store.read().lastPlace)
        assertEquals(1, harness.requests.size)
    }

    @Test
    fun anEventFromAClearedFenceIsNotSentOnceMonitoringResumes() = runTest {
        val harness = harness()
        harness.arm()
        harness.coordinator.onPlace(AlarmPlace.Away)
        assertTrue(harness.coordinator.refreshFromWorker())
        val fence = listOf(checkNotNull(harness.geofence.requestId))

        harness.coordinator.onAccess(true, credential, paired = false)
        assertNull(harness.geofence.installed)
        harness.coordinator.onTransition(AlarmPlace.Away, fence)
        assertFalse(harness.store.read().undelivered)

        harness.coordinator.onAccess(true, credential, paired = true)
        assertTrue(harness.coordinator.refreshFromWorker())
        advanceUntilIdle()
        assertNull(harness.store.read().lastPlace)
        assertEquals(1, harness.requests.size)

        // Android may deliver it only now, when a new fence is registered.
        harness.coordinator.onTransition(AlarmPlace.Away, fence)
        assertNull(harness.store.read().lastPlace)

        // The new fence counts.
        harness.coordinator.onTransition(AlarmPlace.Home, listOf(checkNotNull(harness.geofence.requestId)))
        assertTrue(harness.coordinator.refreshFromWorker())
        assertTrue("home" in harness.bodies().last())
    }

    @Test
    fun anEventFromAFenceClearedByAnEarlierProcessIsIgnored() = runTest {
        val before = harness()
        before.arm()
        val fence = listOf(checkNotNull(before.geofence.requestId))
        before.coordinator.onAccess(true, credential, paired = false)

        val next = harness(before.store, headless = { credential })
        next.coordinator.onTransition(AlarmPlace.Away, fence)
        assertNull(next.store.read().lastPlace)
        assertFalse(next.store.read().undelivered)
        // Nobody may open the app, so a job registers the new fence.
        assertEquals(1, next.scheduler.reconciles)
    }

    @Test
    fun openingTheAppRegistersAFenceWhoseNewIdStorageRefused() = runTest {
        val store = RefusingStore(MemoryAlarmEnrollmentStore())
        val harness = harness(store)
        harness.arm()
        val cleared = harness.geofence.requestId
        store.refuse = true
        harness.coordinator.onAccess(true, credential, paired = false)
        harness.coordinator.onAccess(true, credential, paired = true)
        assertNull(harness.geofence.installed)
        // The refused fence's late event counts for nothing.
        harness.coordinator.onTransition(AlarmPlace.Away, listOf(checkNotNull(cleared)))
        assertNull(store.read().lastPlace)

        store.refuse = false
        harness.coordinator.onForeground()
        assertEquals(home, harness.geofence.installed)
        assertTrue(harness.geofence.requestId != cleared)
    }

    @Test
    fun aWorkerSupersededByAPlaceWithoutAStoredJobRunsAgain() = runTest {
        val harness = harness()
        harness.arm()
        harness.coordinator.onPlace(AlarmPlace.Away)
        harness.statuses.add(503)
        val worker = async { harness.coordinator.refreshFromWorker() }
        runCurrent()
        assertEquals(1, harness.requests.size)

        harness.scheduler.stores = false
        harness.coordinator.onTransition(AlarmPlace.Home, listOf(checkNotNull(harness.geofence.requestId)))
        assertFalse(worker.await())
        assertTrue(harness.coordinator.refreshFromWorker())
        assertTrue("home" in harness.bodies().last())
        assertFalse(harness.store.read().undelivered)
    }

    @Test
    fun aReportFromTheAppSupersededByAPlaceWithoutAStoredJobLeavesAJob() = runTest {
        val harness = harness()
        harness.arm()
        harness.coordinator.onPlace(AlarmPlace.Away)
        harness.statuses.add(503)
        harness.coordinator.onForeground()
        runCurrent()
        assertEquals(1, harness.requests.size)

        harness.scheduler.stores = false
        harness.coordinator.onPlace(AlarmPlace.Home)
        harness.scheduler.stores = true
        val queued = harness.scheduler.delivered
        advanceUntilIdle()
        assertEquals(queued + 1, harness.scheduler.delivered)
        assertTrue(harness.store.read().undelivered)
    }

    @Test
    fun aReportFromTheAppThatLosesSightOfTheRecordLeavesAJob() = runTest {
        val store = RefusingStore(MemoryAlarmEnrollmentStore())
        val harness = harness(store)
        harness.arm()
        harness.coordinator.onPlace(AlarmPlace.Away)
        harness.statuses.add(503)
        harness.coordinator.onForeground()
        runCurrent()
        val queued = harness.scheduler.delivered
        store.readable = false
        advanceUntilIdle()
        assertEquals(1, harness.requests.size)
        assertEquals(queued + 1, harness.scheduler.delivered)
    }

    @Test
    fun aReportThatWasNeverSentStaysUndelivered() = runTest {
        var result = AlarmReportResult.Skipped
        val harness = harness(reporter = AlarmPresenceReporter { _, _, _ -> result })
        harness.arm()
        harness.coordinator.onPlace(AlarmPlace.Away)
        assertFalse(harness.coordinator.refreshFromWorker())
        assertTrue(harness.store.read().undelivered)
        result = AlarmReportResult.Recorded
        assertTrue(harness.coordinator.refreshFromWorker())
        assertFalse(harness.store.read().undelivered)
    }

    @Test
    fun theAppBacksUpItsReportOnlyWhileAPlaceIsUndelivered() = runTest {
        val harness = harness()
        harness.arm()
        harness.coordinator.onPlace(AlarmPlace.Away)
        harness.coordinator.onForeground()
        assertEquals(1, harness.scheduler.backups)
        advanceUntilIdle()
        assertFalse(harness.store.read().undelivered)
        harness.coordinator.onForeground()
        advanceUntilIdle()
        assertEquals(1, harness.scheduler.backups)
    }

    @Test
    fun aClearedFencesIdIsReplacedBeforeTheFenceGoes() = runTest {
        val harness = harness()
        harness.arm()
        val fence = checkNotNull(harness.store.read().homeId)
        val stored = mutableListOf<String?>()
        harness.geofence.onClear = { stored += harness.store.read().homeId }
        harness.coordinator.onAccess(true, credential, paired = false)
        assertNotEquals(fence, stored.first())
        assertEquals(harness.store.read().homeId, stored.last())
        assertNull(harness.geofence.installed)
    }

    @Test
    fun aProcessThatFindsMonitoringInterruptedRetiresTheEarlierFenceOnce() = runTest {
        val before = harness(enrolledStore(), headless = { credential })
        assertTrue(before.coordinator.refreshFromWorker())
        val fence = checkNotNull(before.geofence.requestId)

        val interrupted = harness(before.store, headless = { credential }, granted = false)
        interrupted.coordinator.refreshFromWorker()
        val resting = interrupted.store.read().homeId
        assertNotEquals(fence, resting)
        interrupted.coordinator.refreshFromWorker()
        assertEquals(resting, interrupted.store.read().homeId)

        val next = harness(before.store, headless = { credential })
        next.coordinator.onTransition(AlarmPlace.Away, listOf(fence))
        assertNull(next.store.read().lastPlace)
        assertTrue(next.coordinator.refreshFromWorker())
        assertEquals(resting, next.geofence.requestId)
    }

    @Test
    fun aPhoneThatIsNotPairedAnyMoreEndsWhatAnEarlierProcessLeft() = runTest {
        val wakes = listOf<Pair<String, suspend (AlarmPresenceCoordinator) -> Unit>>(
            "app" to { it.onAccess(true, null, paired = false, account = account, credentialMissing = true) },
            "foreground" to { it.onForeground() },
            "refresh" to { assertTrue(it.refreshFromWorker()) },
            "broadcast" to { assertTrue(it.recoverGeofence(replace = false)) },
        )
        for ((name, wake) in wakes) {
            val harness = harness(enrolledStore(AlarmPlace.Home))
            wake(harness.coordinator)
            advanceUntilIdle()
            assertEquals(name, 1, harness.geofence.clears)
            assertEquals(name, 1, harness.scheduler.cancelled)
            val left = harness.store.read()
            assertNull(name, left.lastPlace)
            // What a new pairing needs stays, while an event of the old fence counts no more.
            assertEquals(name, home, left.home)
            assertTrue(name, left.reporting)
            assertNotEquals(name, "synthetic-home", left.homeId)

            harness.coordinator.onTransition(AlarmPlace.Away, listOf("synthetic-home"))
            assertTrue(harness.coordinator.refreshFromWorker())
            assertEquals(name, left, harness.store.read())
            assertEquals(name, 1, harness.geofence.clears)
            assertTrue(name, harness.requests.isEmpty())

            harness.coordinator.onAccess(true, credential, paired = true, account = account)
            assertEquals(name, left.homeId, harness.geofence.requestId)
            assertEquals(name, 1, harness.scheduler.ensured)
        }
    }

    @Test
    fun aVaultThatOpensAndHoldsNoTokenEndsMonitoring() = runTest {
        var locked = true
        val harness = harness(enrolledStore(), headless = {
            if (locked) throw IOException("Synthetic locked vault")
            null
        })
        harness.coordinator.onAccess(true, null, paired = false, account = account, credentialUnreadable = true)
        assertEquals(home, harness.geofence.installed)
        harness.coordinator.refreshFromWorker()
        assertFalse(harness.coordinator.recoverGeofence(replace = false))
        assertEquals(home, harness.geofence.installed)
        assertEquals(0, harness.scheduler.cancelled)

        locked = false
        assertTrue(harness.coordinator.refreshFromWorker())
        assertNull(harness.geofence.installed)
        assertEquals(1, harness.scheduler.cancelled)
        // A later look that fails says nothing new.
        locked = true
        harness.coordinator.refreshFromWorker()
        assertNull(harness.geofence.installed)
        assertEquals(1, harness.scheduler.ensured)
    }

    @Test
    fun theWorkOfAnEarlierProcessOutlivesMissingLocationAccessButNotAMissingToken() = runTest {
        val harness = harness(enrolledStore(), granted = false)
        harness.coordinator.onAccess(true, null, paired = false, account = account, credentialUnreadable = true)
        assertEquals(1, harness.geofence.clears)
        assertEquals(0, harness.scheduler.cancelled)
        repeat(2) { harness.coordinator.onAccess(true, null, paired = false, account = account) }
        assertEquals(1, harness.geofence.clears)
        assertEquals(1, harness.scheduler.cancelled)
    }

    @Test
    fun anUnpairEndsMonitoringOnce() = runTest {
        val harness = harness()
        harness.arm()
        harness.coordinator.onUnpairing()
        harness.coordinator.onUnpaired()
        val clears = harness.geofence.clears
        val left = harness.store.read().homeId
        harness.coordinator.onAccess(true, null, paired = false, credentialMissing = true)
        harness.coordinator.refreshFromWorker()
        assertEquals(clears, harness.geofence.clears)
        assertEquals(left, harness.store.read().homeId)
    }

    @Test
    fun aFenceLeftByAProcessThatDiedWhileItClearedOneGoesWithTheNextProcess() = runTest {
        val before = harness(enrolledStore())
        var noted: String? = null
        before.geofence.onClear = {
            noted = before.store.read().homeId
            throw IllegalStateException("Synthetic process death")
        }
        assertTrue(runCatching { before.coordinator.onAccess(true, null, paired = false, account = account) }.isFailure)
        assertNotEquals("synthetic-home", noted)

        val next = harness(before.store)
        next.coordinator.onTransition(AlarmPlace.Away, listOf("synthetic-home"))
        assertEquals(1, next.scheduler.reconciles)
        assertEquals(0, next.geofence.clears)
        assertTrue(next.coordinator.recoverGeofence(replace = false))
        assertEquals(1, next.geofence.clears)
        assertEquals(1, next.scheduler.cancelled)
    }

    @Test
    fun aLostSessionDoesNotBringMonitoringBackToAPhoneThatIsNotPaired() = runTest {
        var locked = false
        val harness = harness(enrolledStore(), headless = {
            if (locked) throw IOException("Synthetic locked vault")
            null
        })
        harness.coordinator.onAccess(true, null, paired = false, account = account)
        harness.coordinator.onSessionEnded()
        locked = true
        harness.coordinator.onForeground()
        harness.coordinator.refreshFromWorker()
        advanceUntilIdle()
        assertEquals(0, harness.geofence.replacements)
        assertEquals(0, harness.scheduler.ensured)
    }

    @Test
    fun aLateEventOfAClearedFenceWhoseNewIdStorageRefusedIsIgnoredByTheNextProcess() = runTest {
        val store = RefusingStore(MemoryAlarmEnrollmentStore())
        val gate = MemoryAlarmClearGate()
        val before = harness(store, gate = gate)
        before.arm()
        val fence = checkNotNull(store.read().homeId)
        store.refuse = true
        before.coordinator.onAccess(true, credential, paired = false)
        assertEquals(fence, store.read().homeId)
        store.refuse = false

        val next = harness(store, headless = { credential }, gate = gate)
        next.coordinator.onTransition(AlarmPlace.Away, listOf(fence))
        assertNull(store.read().lastPlace)
        assertFalse(store.read().undelivered)
        assertNotEquals(fence, store.read().homeId)
        assertEquals(1, next.scheduler.reconciles)
    }

    @Test
    fun aTokenThatCannotBeReadKeepsMonitoringAndIsReadAgain() = runTest {
        var readable = false
        val harness = harness(enrolledStore(), headless = { if (readable) credential else error("synthetic lock") })
        harness.coordinator.onAccess(true, credential, paired = true, account = account)
        val fence = checkNotNull(harness.geofence.requestId)
        val cancelled = harness.scheduler.cancelled

        harness.coordinator.onAccess(true, null, paired = false, account = account, credentialUnreadable = true)
        assertEquals(home, harness.geofence.installed)
        assertEquals(fence, harness.store.read().homeId)
        assertEquals(cancelled, harness.scheduler.cancelled)
        assertEquals(AlarmRepair.None, harness.coordinator.ui.value.repair)
        assertTrue(harness.coordinator.ui.value.pairingUnreadable)
        harness.coordinator.onTransition(AlarmPlace.Away, listOf(fence))
        assertFalse(harness.coordinator.refreshFromWorker())
        assertTrue(harness.requests.isEmpty())
        assertTrue(harness.store.read().undelivered)

        readable = true
        assertTrue(harness.coordinator.refreshFromWorker())
        assertEquals(listOf("""{"state":"away"}"""), harness.bodies())
        assertFalse(harness.coordinator.ui.value.pairingUnreadable)

        // Again unreadable: the token may be fine, so nothing asks to pair again.
        readable = false
        assertFalse(harness.coordinator.recoverGeofence(replace = false))
        assertTrue(harness.coordinator.ui.value.pairingUnreadable)
        assertEquals(AlarmRepair.None, harness.coordinator.ui.value.repair)

        // Known not to be paired: nothing is watched any more.
        harness.coordinator.onAccess(true, null, paired = false, account = account)
        assertNull(harness.geofence.installed)
        assertFalse(harness.coordinator.ui.value.pairingUnreadable)
        assertEquals(AlarmRepair.Pair, harness.coordinator.ui.value.repair)
    }

    @Test
    fun aVaultThatWasReadAndHoldsNoTokenIsNotUnreadable() = runTest {
        // Not paired, and then the login ends.
        val unpaired = harness(enrolledStore())
        unpaired.coordinator.onAccess(true, null, paired = false, account = account)
        unpaired.coordinator.onSessionEnded()
        unpaired.coordinator.onForeground()
        assertFalse(unpaired.coordinator.ui.value.pairingUnreadable)
        assertEquals(AlarmRepair.Pair, unpaired.coordinator.ui.value.repair)

        // Unreadable first, and then read without finding a token.
        val emptied = harness(enrolledStore())
        emptied.coordinator.onAccess(true, null, paired = false, account = account, credentialUnreadable = true)
        assertTrue(emptied.coordinator.ui.value.pairingUnreadable)
        emptied.coordinator.recoverGeofence(replace = false)
        assertFalse(emptied.coordinator.ui.value.pairingUnreadable)
        assertEquals(AlarmRepair.Pair, emptied.coordinator.ui.value.repair)
    }

    @Test
    fun aRefusedTokenThatCannotBeReadStillNeedsANewPairing() = runTest {
        val store = enrolledStore().apply { update { it.copy(refusedToken = "synthetic-refused") } }
        val harness = harness(store, headless = { error("synthetic lock") })
        harness.coordinator.onAccess(true, null, paired = false, account = account, credentialUnreadable = true)
        assertEquals(AlarmRepair.PairAgain, harness.coordinator.ui.value.repair)
        assertFalse(harness.coordinator.ui.value.pairingUnreadable)

        // Without a home, setting it comes first: it may enroll the phone by itself.
        store.update { it.copy(home = null, homeId = null) }
        harness.coordinator.onAccess(true, null, paired = false, account = account, credentialUnreadable = true)
        assertEquals(AlarmRepair.None, harness.coordinator.ui.value.repair)
    }

    @Test
    fun anUnreadableVaultDoesNotForgetThatTheTokenExpired() = runTest {
        val harness = harness(enrolledStore(), headless = { error("synthetic lock") })
        harness.coordinator.onAccess(true, null, paired = true, account = account, deviceExpired = true)
        assertEquals(AlarmRepair.Expired, harness.coordinator.ui.value.repair)
        harness.coordinator.onAccess(true, null, paired = false, account = account, credentialUnreadable = true)
        assertEquals(AlarmRepair.Expired, harness.coordinator.ui.value.repair)
        assertFalse(harness.coordinator.ui.value.pairingUnreadable)
        assertNull(harness.geofence.installed)

        harness.coordinator.onAccess(true, credential, paired = true, account = account)
        assertEquals(AlarmRepair.None, harness.coordinator.ui.value.repair)
    }

    @Test
    fun aRetryThatFindsTheTokenBeingReadIsNotDone() = runTest {
        var vault: CompletableDeferred<Unit>? = null
        val harness = harness(enrolledStore(), headless = {
            vault?.await()
            credential
        })
        harness.coordinator.onTransition(AlarmPlace.Away, listOf("synthetic-home"))
        harness.statuses.add(503)
        val worker = async { harness.coordinator.refreshFromWorker() }
        runCurrent()
        assertEquals(1, harness.requests.size)

        val reading = CompletableDeferred<Unit>()
        vault = reading
        val recovery = async { harness.coordinator.recoverGeofence(replace = false) }
        runCurrent()
        assertFalse(worker.await())
        assertEquals(1, harness.requests.size)
        reading.complete(Unit)
        assertTrue(recovery.await())
        assertTrue(harness.coordinator.refreshFromWorker())
        assertFalse(harness.store.read().undelivered)
    }

    @Test
    fun aReportFromTheAppThatBreaksLeavesAJob() = runTest {
        val harness = harness(reporter = AlarmPresenceReporter { _, _, _ -> error("synthetic failure") })
        harness.arm()
        harness.coordinator.onPlace(AlarmPlace.Away)
        val queued = harness.scheduler.delivered
        harness.coordinator.onForeground()
        advanceUntilIdle()
        assertEquals(queued + 1, harness.scheduler.delivered)
        assertTrue(harness.store.read().undelivered)
    }

    @Test
    fun aColdProcessTransitionWaitsForWorkManagerAndSendsOnlyTheLatestPlace() = runTest {
        val store = enrolledStore()
        val harness = harness(store, headless = { credential })
        harness.coordinator.onPlace(AlarmPlace.Home)
        harness.coordinator.onPlace(AlarmPlace.Away)
        advanceUntilIdle()
        assertTrue(harness.requests.isEmpty())
        assertEquals(2, harness.scheduler.delivered)
        assertEquals(AlarmPlace.Away, store.read().lastPlace)

        harness.coordinator.refreshFromWorker()
        advanceUntilIdle()
        assertEquals(listOf("""{"state":"away"}"""), harness.bodies())
        assertEquals(home, harness.geofence.installed)
    }

    @Test
    fun aColdProcessWithoutAPresenceTokenOrLocationSendsNothing() = runTest {
        val withoutToken = harness(enrolledStore(AlarmPlace.Away))
        withoutToken.coordinator.refreshFromWorker()
        val withoutLocation = harness(enrolledStore(AlarmPlace.Away), headless = { credential }, granted = false)
        withoutLocation.coordinator.refreshFromWorker()
        val notEnrolled = harness(MemoryAlarmEnrollmentStore(), headless = { credential })
        notEnrolled.coordinator.onPlace(AlarmPlace.Away)
        notEnrolled.coordinator.refreshFromWorker()
        advanceUntilIdle()
        assertTrue(withoutToken.requests.isEmpty() && withoutLocation.requests.isEmpty() && notEnrolled.requests.isEmpty())
        assertEquals(0, notEnrolled.scheduler.delivered)
        assertNull(withoutLocation.geofence.installed)
    }

    @Test
    fun anOptOutWhileTheStoredTokenIsReadSendsNothing() = runTest {
        val reading = CompletableDeferred<Unit>()
        val release = CompletableDeferred<AlarmReporterCredential?>()
        val harness = harness(enrolledStore(AlarmPlace.Home), headless = {
            reading.complete(Unit)
            release.await()
        })
        val worker = launch { harness.coordinator.refreshFromWorker() }
        withTimeout(2.seconds) { reading.await() }
        harness.coordinator.clearEnrollment()
        release.complete(credential)
        withTimeout(2.seconds) { worker.join() }
        assertTrue(harness.requests.isEmpty())
        assertNull(harness.store.read().home)
    }

    @Test
    fun theAppTakesOverFromABackgroundWakeWithItsOwnAccess() = runTest {
        val harness = harness(enrolledStore(AlarmPlace.Home), headless = { credential })
        harness.coordinator.onAccess(allowed = false, credential = null, paired = false)
        harness.coordinator.onPlace(AlarmPlace.Away)
        harness.coordinator.refreshFromWorker()
        advanceUntilIdle()
        // The app said no access, so the stored token is not used; the place waits for access to return.
        assertTrue(harness.requests.isEmpty())
        assertEquals(AlarmPlace.Away, harness.store.read().lastPlace)
    }

    @Test
    fun aTransitionWhileMonitoringIsBrieflyOffIsKeptAndDeliveredLater() = runTest {
        val harness = harness()
        harness.arm()
        harness.coordinator.onAccess(allowed = true, credential = null, paired = true)
        harness.coordinator.onPlace(AlarmPlace.Away)
        // Not sendable yet, but not opted out: WorkManager is asked to retry.
        assertFalse(harness.coordinator.refreshFromWorker())
        assertTrue(harness.requests.isEmpty())
        assertEquals(1, harness.scheduler.delivered)
        assertEquals(AlarmPlace.Away, harness.store.read().lastPlace)

        harness.coordinator.onAccess(allowed = true, credential = credential, paired = true)
        assertEquals(2, harness.scheduler.delivered)
        assertTrue(harness.coordinator.refreshFromWorker())
        advanceUntilIdle()
        assertEquals(listOf("""{"state":"away"}"""), harness.bodies())
    }

    @Test
    fun exhaustedRetriesLeaveThePlaceForWorkManagerToRetry() = runTest {
        val harness = harness()
        harness.arm()
        repeat(4) { harness.statuses.add(503) }
        harness.coordinator.onPlace(AlarmPlace.Away)
        val first = async { harness.coordinator.refreshFromWorker() }
        advanceUntilIdle()
        assertFalse(first.await())
        assertEquals(4, harness.requests.size)
        assertEquals(AlarmPlace.Away, harness.store.read().lastPlace)
        assertTrue(harness.coordinator.refreshFromWorker())
        assertEquals(5, harness.requests.size)
    }

    @Test
    fun aWarmProcessWithoutSettingsSeedsLocationAndRetriesUntilTheTokenArrives() = runTest {
        val harness = harness(enrolledStore())
        // The app resolves access on another screen; Settings, and its permission refresh, never open.
        harness.coordinator.onAccess(allowed = true, credential = null, paired = true)
        harness.coordinator.onPlace(AlarmPlace.Away)
        assertEquals(1, harness.scheduler.delivered)
        assertFalse(harness.coordinator.refreshFromWorker())
        assertTrue(harness.requests.isEmpty())

        harness.coordinator.onAccess(allowed = true, credential = credential, paired = true)
        assertEquals(2, harness.scheduler.delivered)
        assertTrue(harness.coordinator.refreshFromWorker())
        assertEquals(listOf("""{"state":"away"}"""), harness.bodies())
        assertEquals(home, harness.geofence.installed)

        harness.coordinator.onAccess(allowed = true, credential = credential, paired = true)
        assertEquals(2, harness.scheduler.delivered)
    }

    @Test
    fun aRevokedLocationOrAnOptOutDoesNotRetryAndAGrantWaitsForANewObservation() = runTest {
        val store = enrolledStore(AlarmPlace.Away)
        val harness = harness(store, granted = false)
        harness.coordinator.onAccess(allowed = true, credential = credential, paired = true)
        assertTrue(harness.coordinator.refreshFromWorker())
        assertTrue(harness.requests.isEmpty())
        // The place from before the interruption is gone, and with it the fence that saw it.
        assertNull(store.read().lastPlace)
        assertTrue(store.read().homeId != "synthetic-home")
        harness.coordinator.onPlace(AlarmPlace.Away, listOf(checkNotNull(store.read().homeId)))
        assertNull(store.read().lastPlace)

        // Access comes back, here in a new process, as it would after the grant in system settings.
        val restored = harness(store)
        restored.coordinator.onAccess(allowed = true, credential = credential, paired = true)
        restored.coordinator.refreshPermissions(fineGranted = true, backgroundGranted = true)
        assertEquals(0, restored.scheduler.delivered)
        assertTrue(restored.coordinator.refreshFromWorker())
        assertTrue(restored.requests.isEmpty())
        assertEquals(home, restored.geofence.installed)
        restored.coordinator.onPlace(AlarmPlace.Home, listOf(checkNotNull(restored.geofence.requestId)))
        assertTrue(restored.coordinator.refreshFromWorker())
        assertEquals(listOf("""{"state":"home"}"""), restored.bodies())

        restored.coordinator.onAccess(allowed = false, credential = credential, paired = true)
        assertTrue(restored.coordinator.refreshFromWorker())
        assertEquals(1, restored.requests.size)
    }

    @Test
    fun locationLostWhileRunningDropsThePlaceAndTheFence() = runTest {
        var granted = true
        val store = enrolledStore(AlarmPlace.Away)
        val clears = intArrayOf(0)
        val harness = harness(store)
        harness.coordinator.onAccess(allowed = true, credential = credential, paired = true)
        val coordinator = AlarmPresenceCoordinator(
            store = store,
            geofence = object : AlarmGeofenceMonitor {
                override fun replace(home: AlarmHome, requestId: String, onSettled: (AlarmFenceResult) -> Unit) = true
                override fun clear() { clears[0]++ }
            },
            scheduler = harness.scheduler,
            locator = AlarmLocator { home },
            reporter = AlarmPresenceReporter { _, _, _ -> AlarmReportResult.Recorded },
            scope = backgroundScope,
            locationGranted = { granted },
        )
        coordinator.onAccess(allowed = true, credential = credential, paired = true)
        granted = false
        coordinator.refreshPermissions(fineGranted = false, backgroundGranted = false)
        assertEquals(1, clears[0])
        assertNull(store.read().lastPlace)
        granted = true
        val delivered = harness.scheduler.delivered
        coordinator.refreshPermissions(fineGranted = true, backgroundGranted = true)
        assertEquals(delivered, harness.scheduler.delivered)
    }

    @Test
    fun aPlaceThatCouldNotBeStoredIsNotDeliveredSoAnOlderOneIsNeverResent() = runTest {
        val store = RefusingStore(enrolledStore())
        val harness = harness(store)
        harness.coordinator.onAccess(true, credential, paired = true)
        harness.coordinator.onPlace(AlarmPlace.Home, listOf("synthetic-home"))
        val before = harness.scheduler.delivered
        store.refuse = true
        harness.coordinator.onPlace(AlarmPlace.Away)
        assertEquals(before, harness.scheduler.delivered)
        assertEquals(AlarmPlace.Home, store.read().lastPlace)
        assertTrue(harness.requests.isEmpty())
    }

    @Test
    fun anExplicitTokenExpiryStopsPresenceAndSurfacesPairAgain() = runTest {
        val requests = mutableListOf<HestiaRequest>()
        val api = HestiaAlarmPresenceApi(HestiaTransport { request ->
            requests += request
            HestiaResponse(401, """{"error":{"code":"device_token_expired"}}""")
        })
        val harness = harness(reporter = api)
        harness.arm()
        harness.coordinator.onPlace(AlarmPlace.Away)
        assertTrue(harness.coordinator.refreshFromWorker())
        assertEquals(AlarmRepair.Expired, harness.coordinator.ui.value.repair)
        assertNull(harness.store.read().lastPlace)
        harness.coordinator.onAccess(true, credential, paired = true)
        harness.coordinator.onPlace(AlarmPlace.Home)
        harness.coordinator.onForeground()
        assertTrue(harness.coordinator.refreshFromWorker())
        assertEquals(1, requests.size)
    }

    @Test
    fun aReporterExpiryIsRecordedThenTellsThePairingController() = runTest {
        val events = mutableListOf<String>()
        val api = HestiaAlarmPresenceApi(HestiaTransport {
            HestiaResponse(401, """{"error":{"code":"device_token_expired"}}""")
        })
        val harness = harness(reporter = api, markExpired = { events += "marked:${it.token}" })
        harness.coordinator.onCredentialExpired = { events += "notified" }
        harness.arm()
        harness.coordinator.onPlace(AlarmPlace.Away)
        assertTrue(harness.coordinator.refreshFromWorker())
        assertEquals(listOf("marked:${credential.token}", "notified"), events)
    }

    @Test
    fun aFenceLostWithoutAnActivitySchedulesAReconcileThatRegistersItAgain() = runTest {
        val store = enrolledStore(AlarmPlace.Away)
        val live = harness(store, headless = { credential })
        live.arm()
        val lostId = checkNotNull(store.read().homeId)

        // Play services reports the loss to a process that has no Activity to reconcile it.
        val cold = harness(store, headless = { credential })
        cold.coordinator.onGeofenceLost()
        assertEquals(1, cold.scheduler.reconciles)
        assertNull(store.read().lastPlace)
        assertEquals(0, cold.geofence.replacements)

        // The one-time job runs the reconcile, which registers the new fence id now rather than at the periodic refresh.
        cold.coordinator.recoverGeofence(replace = false)
        assertEquals(1, cold.geofence.replacements)
        assertEquals(home, cold.geofence.installed)
        assertTrue(cold.geofence.requestId != lostId)
        assertEquals(store.read().homeId, cold.geofence.requestId)

        // A registration that fails in-process waits for the next reconcile instead of rescheduling at once.
        checkNotNull(cold.geofence.settle).invoke(AlarmFenceResult.Failed)
        assertEquals(1, cold.scheduler.reconciles)
    }

    @Test
    fun aSignOutWhoseHomeCannotBeClearedStillStopsSending() = runTest {
        val store = RefusingStore(MemoryAlarmEnrollmentStore())
        val harness = harness(store)
        harness.arm()
        store.refuse = true
        harness.coordinator.clearEnrollment()
        assertTrue(store.read().reporting)
        assertNull(harness.geofence.installed)
        assertFalse(harness.coordinator.reportingIntent)

        // Neither resolved access, a transition, the foreground nor the worker resumes it.
        harness.coordinator.onAccess(true, credential, paired = true)
        harness.coordinator.onPlace(AlarmPlace.Away)
        harness.coordinator.onForeground()
        harness.coordinator.recoverGeofence(replace = true)
        assertTrue(harness.coordinator.refreshFromWorker())
        assertTrue(harness.requests.isEmpty())
        assertNull(harness.geofence.installed)
        assertFalse(harness.coordinator.ui.value.reporting)

        store.refuse = false
        harness.coordinator.onAccess(true, credential, paired = true)
        assertFalse(store.read().reporting)
        assertNull(store.read().home)
        // Opting in afterwards starts clean and works again.
        harness.arm()
        harness.coordinator.onPlace(AlarmPlace.Away)
        assertTrue(harness.coordinator.refreshFromWorker())
        assertEquals(listOf("""{"state":"away"}"""), harness.bodies())
    }

    @Test
    fun aHomeThatCouldNotBeClearedIsNotUsedByTheNextProcess() = runTest {
        val store = RefusingStore(enrolledStore(AlarmPlace.Away))
        val gate = MemoryAlarmClearGate()
        store.refuse = true
        harness(store, gate = gate).coordinator.clearEnrollment()
        assertTrue(store.read().reporting)

        // The process died before the device token was queued for revocation, so it can still be read.
        store.refuse = false
        val cold = harness(store, headless = { credential }, gate = gate)
        cold.coordinator.onPlace(AlarmPlace.Away)
        assertTrue(cold.coordinator.recoverGeofence(replace = false))
        assertTrue(cold.coordinator.refreshFromWorker())
        advanceUntilIdle()
        assertTrue(cold.requests.isEmpty())
        assertNull(cold.geofence.installed)
        assertFalse(cold.coordinator.reportingIntent)

        cold.coordinator.onAccess(true, credential, paired = true)
        assertFalse(gate.pending)
        assertNull(store.read().home)
    }

    @Test
    fun anOptInDoesNotCountUntilTheNextProcessCannotDiscardIt() = runTest {
        val store = MemoryAlarmEnrollmentStore()
        var onDisk = false
        var resetFails = true
        val gate = object : AlarmClearGate by MemoryAlarmClearGate() {
            override val pending get() = onDisk
            override fun intent() = AlarmClearIntent.Clear.takeIf { onDisk }
            override fun record(intent: AlarmClearIntent) = record(true)
            override fun record(pending: Boolean): Boolean {
                if (!pending && resetFails) return false
                onDisk = pending
                return true
            }
        }
        val harness = harness(store, gate = gate)
        harness.arm()
        harness.coordinator.clearEnrollment()
        harness.arm()
        assertTrue(onDisk)
        assertFalse(harness.coordinator.reportingIntent)
        assertFalse(harness.coordinator.ui.value.reporting)
        assertNull(harness.geofence.installed)

        resetFails = false
        harness.arm()
        assertFalse(onDisk)
        val restarted = harness(store, gate = gate)
        restarted.coordinator.onAccess(true, credential, paired = true)
        assertTrue(restarted.coordinator.reportingIntent)
        assertEquals(home, store.read().home)
    }

    @Test
    fun aLockedVaultLeavesTheFenceRecoveryUnsettledUntilItOpens() = runTest {
        var locked = true
        val harness = harness(enrolledStore(), headless = {
            storedPresenceCredential(
                if (locked) HestiaDeviceCredentialRead.Unavailable else HestiaDeviceCredentialRead.Missing,
            ) ?: credential
        })
        assertFalse(harness.coordinator.recoverGeofence(replace = false))
        assertEquals(0, harness.geofence.replacements)
        locked = false
        assertTrue(harness.coordinator.recoverGeofence(replace = false))
        assertEquals(1, harness.geofence.replacements)
    }

    @Test
    fun aLostFenceIsSettledOnlyOnceItsReconcileIsStored() = runTest {
        val harness = harness(enrolledStore(AlarmPlace.Away))
        val stored = CompletableDeferred<Unit>()
        harness.scheduler.enqueue = { stored.await() }
        val lost = launch(UnconfinedTestDispatcher(testScheduler)) { harness.coordinator.onGeofenceLost() }
        // The stale place is dropped at once, but the caller waits for the job.
        assertNull(harness.store.read().lastPlace)
        assertFalse(lost.isCompleted)
        stored.complete(Unit)
        lost.join()
    }

    @Test
    fun aLostFenceThatCannotBeRenewedIsShownBeforeItsReconcileRuns() = runTest {
        val store = RefusingStore(enrolledStore())
        val harness = harness(store)
        harness.coordinator.onAccess(true, credential, paired = true, account = account)
        checkNotNull(harness.geofence.settle).invoke(AlarmFenceResult.Registered)
        assertFalse(harness.coordinator.ui.value.homeUnwatched)
        store.refuse = true
        harness.coordinator.onGeofenceLost()
        assertTrue(harness.coordinator.ui.value.homeUnwatched)
    }

    @Test
    fun aLostFenceWithoutAnEnrollmentSchedulesNothingAndItsReconcileRegistersNothing() = runTest {
        val noIntent = enrolledStore().apply { update { it.copy(reporting = false) } }
        val harness = harness(noIntent, headless = { credential })
        harness.coordinator.onGeofenceLost()
        assertEquals(0, harness.scheduler.reconciles)

        val noLocation = harness(enrolledStore(), headless = { credential }, granted = false)
        noLocation.coordinator.onGeofenceLost()
        assertEquals(1, noLocation.scheduler.reconciles)
        noLocation.coordinator.recoverGeofence(replace = false)
        assertEquals(0, noLocation.geofence.replacements)
    }

    @Test
    fun fenceLossCancelsPendingAwayAndRecoveryWaitsForANewTransition() = runTest {
        val harness = harness()
        harness.arm()
        val lostId = checkNotNull(harness.geofence.requestId)
        harness.coordinator.onPlace(AlarmPlace.Away, listOf(lostId))
        val queued = CompletableDeferred<Unit>()
        harness.coordinator.beforeSend = { queued.complete(Unit); awaitCancellation() }
        val refresh = launch { harness.coordinator.refreshFromWorker() }
        queued.await()

        harness.coordinator.onGeofenceLost()
        refresh.join()
        assertNull(harness.store.read().lastPlace)
        harness.coordinator.recoverGeofence(replace = true)
        val recoveredId = checkNotNull(harness.geofence.requestId)
        assertTrue(recoveredId != lostId)
        harness.coordinator.onPlace(AlarmPlace.Away, listOf(lostId))
        assertTrue(harness.coordinator.refreshFromWorker())
        assertTrue(harness.requests.isEmpty())

        harness.coordinator.beforeSend = {}
        harness.coordinator.onPlace(AlarmPlace.Home, listOf(recoveredId))
        assertTrue(harness.coordinator.refreshFromWorker())
        assertEquals(listOf("""{"state":"home"}"""), harness.bodies())
    }

    @Test
    fun aFenceLossThatCouldNotBeStoredKeepsTheNextProcessFromSendingItsPlace() = runTest {
        val store = RefusingStore(enrolledStore(AlarmPlace.Away))
        store.refuse = true
        harness(store, headless = { credential }).coordinator.onGeofenceLost()
        // The process died with the loss in memory only; the next one, in the same boot, reads the old record.
        assertEquals(AlarmPlace.Away, store.read().lastPlace)
        store.refuse = false

        val next = harness(store, headless = { credential })
        assertTrue(next.coordinator.refreshFromWorker())
        assertTrue(next.requests.isEmpty())
        assertEquals(1, next.geofence.replacements)
        next.coordinator.onTransition(AlarmPlace.Home, listOf(checkNotNull(next.geofence.requestId)))
        assertTrue(next.coordinator.refreshFromWorker())
        assertEquals(listOf("""{"state":"home"}"""), next.bodies())
    }

    @Test
    fun aTransitionQueuedByTheLostFenceIsIgnoredWhenItReachesTheNextProcessFirst() = runTest {
        val store = RefusingStore(enrolledStore(AlarmPlace.Away))
        val lost = checkNotNull(store.read().homeId)
        val gate = MemoryAlarmClearGate()
        store.refuse = true
        harness(store, headless = { credential }, gate = gate).coordinator.onGeofenceLost()
        store.refuse = false

        val next = harness(store, headless = { credential }, gate = gate)
        // Before any refresh, so the record still names the lost fence.
        next.coordinator.onTransition(AlarmPlace.Away, listOf(lost))
        assertTrue(next.coordinator.refreshFromWorker())
        assertTrue(next.requests.isEmpty())
        val current = checkNotNull(next.geofence.requestId)
        assertNotEquals(lost, current)
        next.coordinator.onTransition(AlarmPlace.Home, listOf(current))
        assertTrue(next.coordinator.refreshFromWorker())
        assertEquals(listOf("""{"state":"home"}"""), next.bodies())
        assertNull(gate.lostFence)
    }

    @Test
    fun aLostFenceRememberedAcrossARestartIsShownUntilItsReplacementIsRegistered() = runTest {
        lostFenceAcrossARestart(broadcastFirst = false)
    }

    @Test
    fun aLostFenceRememberedAcrossARestartIsShownAlsoWhenABroadcastComesFirst() = runTest {
        lostFenceAcrossARestart(broadcastFirst = true)
    }

    private suspend fun TestScope.lostFenceAcrossARestart(broadcastFirst: Boolean) {
        val store = RefusingStore(enrolledStore())
        val gate = MemoryAlarmClearGate()
        store.refuse = true
        harness(store, headless = { credential }, gate = gate).coordinator.onGeofenceLost()
        store.refuse = false

        val next = harness(store, gate = gate)
        // An app update's broadcast can come before the account is known.
        if (broadcastFirst) next.coordinator.recoverGeofence(replace = true)
        next.coordinator.onAccess(true, credential, paired = true, account = account)
        assertNull(gate.lostFence)
        assertTrue(next.coordinator.ui.value.homeUnwatched)
        checkNotNull(next.geofence.settle).invoke(AlarmFenceResult.Registered)
        assertFalse(next.coordinator.ui.value.homeUnwatched)
    }

    @Test
    fun aLostFenceIsNotedBeforeTheRecordChangesAndAgainAfterAFailedWrite() = runTest {
        val stored = enrolledStore(AlarmPlace.Away)
        val lost = checkNotNull(stored.read().homeId)
        val steps = mutableListOf<String>()
        var gateFails = true
        val gate = object : AlarmClearGate by MemoryAlarmClearGate() {
            override fun recordLostFence(id: String?): Boolean {
                steps += "note $id"
                return !gateFails
            }
        }
        var refuse = true
        val store = object : AlarmEnrollmentStore {
            override fun read() = stored.read()
            override fun update(block: (AlarmEnrollment) -> AlarmEnrollment): Boolean {
                if (block(stored.read()).homeId != stored.read().homeId) steps += "record"
                return !refuse && stored.update(block)
            }
        }
        val harness = harness(store, headless = { credential }, gate = gate)
        harness.coordinator.onGeofenceLost()
        assertEquals(listOf("note $lost", "record"), steps.take(2))

        // A worker that finds storage still refusing tries again.
        assertFalse(harness.coordinator.recoverGeofence(replace = false))
        steps.clear()
        gateFails = false
        refuse = false
        assertTrue(harness.coordinator.recoverGeofence(replace = false))
        assertEquals(listOf("note $lost", "record", "note null"), steps)
        assertEquals(stored.read().homeId, harness.geofence.requestId)

        // Without a Home there is nothing left to recover.
        refuse = true
        harness.coordinator.onGeofenceLost()
        stored.update { AlarmEnrollment() }
        assertTrue(harness.coordinator.recoverGeofence(replace = false))
        assertTrue(harness.requests.isEmpty())
    }

    @Test
    fun workThatWakesBeforeTheBootReceiverCannotRefreshThePriorBootsAway() = runTest {
        val store = enrolledStore(AlarmPlace.Away)
        store.update { it.copy(fenceBoot = 7) }
        val harness = harness(store, headless = { credential }, bootCount = { 8 })

        assertTrue(harness.coordinator.refreshFromWorker())
        assertNull(store.read().lastPlace)
        assertEquals(8, store.read().fenceBoot)
        assertEquals(1, harness.geofence.replacements)
        assertTrue(harness.requests.isEmpty())
        harness.coordinator.recoverGeofence(replace = false)
        assertEquals(1, harness.geofence.replacements)

        harness.coordinator.onPlace(AlarmPlace.Away, listOf(checkNotNull(harness.geofence.requestId)))
        assertTrue(harness.coordinator.refreshFromWorker())
        assertEquals(listOf("""{"state":"away"}"""), harness.bodies())
    }

    @Test
    fun bootRecoveryRequiresTheIntentHomeDeviceGrantAndLocationGrants() = runTest {
        val noIntent = enrolledStore(AlarmPlace.Away).apply { update { it.copy(reporting = false) } }
        val noHome = enrolledStore(AlarmPlace.Away).apply { update { it.copy(home = null) } }
        val cases = listOf(
            harness(noIntent, headless = { credential }),
            harness(noHome, headless = { credential }),
            harness(enrolledStore()),
            harness(enrolledStore(), headless = { credential }, granted = false),
        )
        for (harness in cases) {
            harness.coordinator.recoverGeofence(replace = false)
            assertEquals(0, harness.geofence.replacements)
            assertTrue(harness.requests.isEmpty())
        }
    }

    @Test
    fun aFailedGeofenceRegistrationIsRetriedByTheNextReconcile() = runTest {
        val harness = harness()
        harness.geofence.refuseNext = true
        harness.arm()
        assertNull(harness.geofence.installed)
        harness.coordinator.refreshFromWorker()
        assertEquals(home, harness.geofence.installed)
        assertEquals(2, harness.geofence.replacements)
        harness.coordinator.refreshFromWorker()
        assertEquals(2, harness.geofence.replacements)
        checkNotNull(harness.geofence.settle).invoke(AlarmFenceResult.Failed)
        harness.coordinator.refreshFromWorker()
        assertEquals(3, harness.geofence.replacements)
    }

    @Test
    fun aRefusedGeofenceIsShownUntilOneIsRegistered() = runTest {
        val harness = harness()
        harness.arm()
        assertFalse(harness.coordinator.ui.value.homeUnwatched)
        val first = checkNotNull(harness.geofence.settle)
        first(AlarmFenceResult.AccuracyOff)
        assertTrue(harness.coordinator.ui.value.homeSaved)
        assertTrue(harness.coordinator.ui.value.homeUnwatched)
        assertTrue(harness.coordinator.ui.value.accuracyOff)

        // Back from the phone's settings it registers again, once. That alone does not hide the warning: only
        // the answer to this registration does.
        harness.coordinator.refreshPermissions(fineGranted = true, backgroundGranted = true)
        harness.coordinator.refreshPermissions(fineGranted = true, backgroundGranted = true)
        assertEquals(2, harness.geofence.replacements)
        first(AlarmFenceResult.Registered)
        assertTrue(harness.coordinator.ui.value.homeUnwatched)
        val second = checkNotNull(harness.geofence.settle)
        second(AlarmFenceResult.Registered)
        assertFalse(harness.coordinator.ui.value.homeUnwatched)
        assertFalse(harness.coordinator.ui.value.accuracyOff)

        // Another home: a late answer for the old one changes nothing.
        harness.coordinator.setHomeHere()
        advanceUntilIdle()
        assertEquals(3, harness.geofence.replacements)
        second(AlarmFenceResult.AccuracyOff)
        assertFalse(harness.coordinator.ui.value.homeUnwatched)
        harness.coordinator.refreshPermissions(fineGranted = true, backgroundGranted = true)
        assertEquals(3, harness.geofence.replacements)
    }

    @Test
    fun aReturnFromSettingsDuringARegistrationTriesOnceMoreIfItFails() = runTest {
        val harness = harness()
        harness.arm()
        checkNotNull(harness.geofence.settle).invoke(AlarmFenceResult.AccuracyOff)
        harness.coordinator.refreshFromWorker()
        assertEquals(2, harness.geofence.replacements)
        // Location Accuracy is turned on while the worker's registration, refused a moment ago, has not answered yet.
        harness.coordinator.refreshPermissions(fineGranted = true, backgroundGranted = true)
        assertEquals(2, harness.geofence.replacements)
        checkNotNull(harness.geofence.settle).invoke(AlarmFenceResult.AccuracyOff)
        assertEquals(3, harness.geofence.replacements)
        // Only once: this one was asked for after the return.
        checkNotNull(harness.geofence.settle).invoke(AlarmFenceResult.AccuracyOff)
        assertEquals(3, harness.geofence.replacements)
        assertTrue(harness.coordinator.ui.value.homeUnwatched)
    }

    @Test
    fun theWarningStaysWhileAnotherHomeCannotBeSaved() = runTest {
        val store = RefusingStore(enrolledStore())
        val harness = harness(store)
        harness.coordinator.onAccess(true, credential, paired = true, account = account)
        checkNotNull(harness.geofence.settle).invoke(AlarmFenceResult.LocationOff)
        assertTrue(harness.coordinator.ui.value.homeUnwatched)
        assertFalse(harness.coordinator.ui.value.accuracyOff)
        assertTrue(harness.coordinator.ui.value.locationSettings)
        store.refuse = true
        harness.coordinator.setHomeHere()
        advanceUntilIdle()
        assertTrue(harness.coordinator.ui.value.homeUnwatched)
    }

    @Test
    fun aGeofenceRefusedAtOnceIsShownOnlyForItsEnrollment() = runTest {
        val harness = harness()
        harness.geofence.refuseNext = true
        harness.arm()
        assertTrue(harness.coordinator.ui.value.homeUnwatched)
        assertFalse("The reason is not known", harness.coordinator.ui.value.accuracyOff)
        harness.coordinator.onToggle(false, fineGranted = true, backgroundGranted = true)
        assertFalse(harness.coordinator.ui.value.homeUnwatched)
        harness.coordinator.onToggle(true, fineGranted = true, backgroundGranted = true)
        harness.coordinator.setHomeHere()
        advanceUntilIdle()
        assertEquals(home, harness.geofence.installed)
        assertFalse(harness.coordinator.ui.value.homeUnwatched)
    }

    @Test
    fun aCrashedReportIsRetriedButASupersededOneIsSettled() = runTest {
        var crash = true
        val harness = harness(enrolledStore(AlarmPlace.Away), reporter = AlarmPresenceReporter { _, _, _ ->
            if (crash) error("synthetic reporter fault") else AlarmReportResult.Recorded
        })
        harness.coordinator.onAccess(true, credential, paired = true)
        harness.coordinator.onPlace(AlarmPlace.Away, listOf("synthetic-home"))
        assertFalse(harness.coordinator.refreshFromWorker())
        crash = false
        assertTrue(harness.coordinator.refreshFromWorker())
    }

    @Test
    fun aColdStartLogoutRemovesTheGeofenceAndWorkEvenBeforeAccessResolves() = runTest {
        val harness = harness(enrolledStore(AlarmPlace.Home))
        harness.coordinator.clearEnrollment()
        assertEquals(1, harness.geofence.clears)
        assertEquals(1, harness.scheduler.cancelled)
        assertNull(harness.store.read().home)
        assertNull(harness.store.read().lastPlace)
    }

    @Test
    fun theGeofenceIsRegisteredOnlyWhenHomeOrMonitoringChanges() = runTest {
        val harness = harness()
        harness.arm()
        repeat(3) { harness.coordinator.refreshFromWorker() }
        harness.coordinator.onAccess(true, credential, paired = true)
        harness.coordinator.refreshPermissions(fineGranted = true, backgroundGranted = true)
        assertEquals(1, harness.geofence.replacements)
        assertEquals(1, harness.scheduler.ensured)
        harness.coordinator.refreshPermissions(fineGranted = false, backgroundGranted = true)
        harness.coordinator.refreshPermissions(fineGranted = true, backgroundGranted = true)
        assertEquals(2, harness.geofence.replacements)
    }

    @Test
    fun theStoredTokenCountsOnlyWithAPresenceGrant() {
        val session = HestiaSession(origin, "synthetic-user", "installer-synthetic")
        fun stored(vararg permissions: String): HestiaDeviceCredentialRead {
            val reply = buildJsonObject {
                put("scope", "receipts")
                put("token", "hdt1.synthetic-device-token")
                put("token_id", "synthetic-slot")
                put("actor", "synthetic-user")
                put("owner", "synthetic-user")
                put("owner_key", "a".repeat(43))
                put("expires_at", "2035-01-02T03:04:05Z")
                put("issued_permissions", JsonArray(permissions.map(::JsonPrimitive)))
            }
            return HestiaDeviceCredentialRead.Found(checkNotNull(HestiaDeviceCredential.fromExchange(session, reply)))
        }
        assertEquals(credential, storedPresenceCredential(stored("budget.receipts.add", HestiaPresenceReportPermission)))
        assertEquals(account, credential.account)
        assertNull(storedPresenceCredential(stored("budget.receipts.add")))
        assertNull(storedPresenceCredential(HestiaDeviceCredentialRead.Missing))
    }

    @Test
    fun aFailedReportRetriesWithBackoffUntilItIsRecorded() = runTest {
        val harness = harness()
        harness.arm()
        harness.statuses.add(503)
        harness.coordinator.onPlace(AlarmPlace.Home)
        val delivered = async { harness.coordinator.refreshFromWorker() }
        advanceUntilIdle()
        assertTrue(delivered.await())
        assertEquals(listOf("""{"state":"home"}""", """{"state":"home"}"""), harness.bodies())
    }

    @Test
    fun permissionRationaleThenASavedHomeDoesNotExposeTheCoordinate() = runTest {
        val harness = harness()
        harness.coordinator.onAccess(true, null, paired = false)
        harness.coordinator.onToggle(true, fineGranted = false, backgroundGranted = false)
        assertEquals(AlarmPermissionPhase.FineRationale, harness.coordinator.ui.value.phase)
        harness.coordinator.onRationaleContinue()
        assertEquals(AlarmPermissionPhase.RequestFine, harness.coordinator.ui.value.phase)
        harness.coordinator.onPermissionLaunchStarted()
        harness.coordinator.onFineResult(granted = true, backgroundGranted = false)
        assertEquals(AlarmPermissionPhase.BackgroundRationale, harness.coordinator.ui.value.phase)
        harness.coordinator.onRationaleDismiss()
        assertEquals(AlarmPermissionPhase.Idle, harness.coordinator.ui.value.phase)
        assertFalse(harness.store.read().reporting)

        harness.coordinator.onToggle(true, fineGranted = true, backgroundGranted = true)
        harness.coordinator.setHomeHere()
        val saved = checkNotNull(harness.store.read().home)
        assertEquals(home, saved)
        assertEquals("AlarmHome", saved.toString())
        assertEquals(AlarmRepair.Pair, harness.coordinator.ui.value.repair)
        // Nothing is watched until the phone is paired.
        assertNull(harness.geofence.installed)
        assertEquals(0, harness.scheduler.ensured)
        harness.coordinator.onPlace(AlarmPlace.Home)
        advanceUntilIdle()
        assertTrue(harness.requests.isEmpty())
        harness.coordinator.onAccess(true, credential, paired = true)
        assertEquals(home, harness.geofence.installed)
        assertTrue(harness.scheduler.ensured > 0)
    }

    @Test
    fun unknownPresenceStateDegradesAndAKnownReportDecodes() {
        val unknown = checkNotNull(decodeAlarmPresence(
            """{"ok":true,"device_id":"synthetic","state":"travelling","reported_at":1,"effective_armed":false}""",
        ))
        assertEquals(AlarmPresenceValue.Unknown, unknown.state)
        val known = checkNotNull(decodeAlarmPresence(
            """{"ok":true,"device_id":"synthetic","state":"away","reported_at":1.5,"effective_armed":true}""",
        ))
        assertEquals(AlarmPresenceValue.Away, known.state)
        assertEquals(1.5, known.reportedAt, 0.0)
        assertTrue(known.effectiveArmed)
        assertNull(decodeAlarmPresence("""{"ok":true}"""))
        assertNull(decodeAlarmPresence("not-json"))
    }

    @Test
    fun presenceRequestOmitsTheContractHeaderAndSkipsWhenSuperseded() = runTest {
        val calls = mutableListOf<HestiaRequest>()
        val api = HestiaAlarmPresenceApi(HestiaTransport { request ->
            calls += request
            HestiaResponse(
                200,
                """{"ok":true,"device_id":"synthetic","state":"home","reported_at":1,"effective_armed":false}""",
            )
        })
        assertEquals(AlarmReportResult.Skipped, api.report(credential, AlarmPlace.Home) { false })
        assertTrue(calls.isEmpty())
        val gate = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        var current = true
        val held = HestiaAlarmPresenceApi(HestiaTransport { request ->
            entered.complete(Unit)
            gate.await()
            if (current) {
                calls += request
                HestiaResponse(200, """{"ok":true,"device_id":"synthetic","state":"home","reported_at":1,"effective_armed":true}""")
            } else {
                HestiaResponse(500)
            }
        })
        val pending = launch { held.report(credential, AlarmPlace.Home) { current } }
        withTimeout(2.seconds) { entered.await() }
        current = false
        gate.complete(Unit)
        withTimeout(2.seconds) { pending.join() }
        assertTrue(calls.isEmpty())
        assertEquals(AlarmReportResult.Recorded, api.report(credential, AlarmPlace.Home) { true })
        assertNull(calls.single().contractVersion)
        assertEquals("POST", calls.single().method)
        assertEquals(HestiaAlarmPresencePath, calls.single().path)
        assertEquals(credential.token, calls.single().bearerToken)
        assertEquals(Json.parseToJsonElement("""{"state":"home"}"""), Json.parseToJsonElement(calls.single().body!!))
    }

    @Test
    fun homeRecordRoundTripHidesCoordinatesAndDropsAnUnknownPlace() {
        val restored = checkNotNull(decodeAlarmEnrollment(
            encodeAlarmEnrollment(AlarmEnrollment(reporting = true, home = home, lastPlace = AlarmPlace.Home)),
        ))
        assertEquals(home, restored.home)
        assertEquals(AlarmPlace.Home, restored.lastPlace)
        val degraded = checkNotNull(decodeAlarmEnrollment("""{"reporting":true,"last":"visiting"}"""))
        assertTrue(degraded.reporting)
        assertNull(degraded.home)
        assertNull(degraded.lastPlace)
        assertEquals("AlarmHome", home.toString())
        val pending = checkNotNull(decodeAlarmEnrollment(encodeAlarmEnrollment(AlarmEnrollment(withdrawPending = true))))
        assertTrue(pending.withdrawPending)
    }

    @Test
    fun encryptedHomeFileDoesNotContainTheCoordinate() {
        val file = File(folder.root, "home")
        val vault = AlarmHomeVault(file, File(folder.root, "home.tmp"), object : AlarmHomeCipher {
            override fun encrypt(plain: ByteArray) = plain.map { (it.toInt() xor 0x5a).toByte() }.toByteArray()
            override fun decrypt(sealed: ByteArray) = encrypt(sealed)
        })
        vault.update { AlarmEnrollment(reporting = true, home = home, lastPlace = AlarmPlace.Away) }
        val stored = file.readBytes().decodeToString()
        assertFalse(stored.contains("10"))
        assertFalse(stored.contains("20"))
        assertEquals(home, vault.read().home)
        assertEquals(AlarmPlace.Away, vault.read().lastPlace)
    }

    @Test
    fun presenceGrantIsReadFromInstallationPermissionsWithoutFailingTheRest() {
        val session = HestiaSession(origin, "fixture-user", "synthetic-installation-bearer")
        assertTrue(authorization(session, listOf("ioc.view", HestiaPresenceReportPermission)).canReportPresence)
        assertFalse(authorization(session, listOf("ioc.view")).canReportPresence)
        val malformed = authorization(session, null)
        assertFalse(malformed.canReportPresence)
        assertTrue(malformed.canAddReceipt)
    }

    @Test
    fun aPairedPhoneEnrollsItselfOnceHomeAndLocationAreThere() = runTest {
        val store = MemoryAlarmEnrollmentStore()
        val harness = harness(store)
        val begun = mutableListOf<Boolean>()
        harness.coordinator.enrollPresence = { begin -> begun += (begin.allows(credential) && begin.commit(credential)); AlarmEnrollOutcome.Refused }
        harness.coordinator.onAccess(true, null, paired = true, account = account)
        harness.coordinator.onToggle(true, fineGranted = true, backgroundGranted = true)
        assertTrue(begun.isEmpty())
        assertFalse(harness.coordinator.enrollmentReady)
        // Set home is what is missing, not a new pairing.
        assertEquals(AlarmRepair.None, harness.coordinator.ui.value.repair)
        harness.coordinator.setHomeHere()
        assertEquals(listOf(true), begun)
        assertTrue(harness.coordinator.enrollmentReady)
        assertEquals(AlarmRepair.PairAgain, harness.coordinator.ui.value.repair)
        // Not again for this token, even in a later process, until the person asks.
        harness.coordinator.onAccess(true, null, paired = true, account = account)
        assertEquals(listOf(true, false), begun)
        assertEquals(store.read(), decodeAlarmEnrollment(encodeAlarmEnrollment(store.read())))
        harness.coordinator.setHomeHere()
        assertEquals(listOf(true, false, true), begun)
        assertEquals(AlarmRepair.PairAgain, harness.coordinator.ui.value.repair)
    }

    @Test
    fun locationAccessMayComeLastWithoutSettingsOpen() = runTest {
        val store = enrolledStore()
        for (granted in listOf(false, true)) {
            val harness = harness(store, granted = granted)
            val begun = mutableListOf<Boolean>()
            harness.coordinator.enrollPresence = { begin -> begun += (begin.allows(credential) && begin.commit(credential)); AlarmEnrollOutcome.Refused }
            harness.coordinator.onAccess(true, null, paired = true, account = account)
            assertEquals(if (granted) listOf(true) else emptyList<Boolean>(), begun)
            assertEquals(granted, harness.coordinator.enrollmentReady)
        }
        // Once enrolled, losing location access does not unenroll: a rotation keeps the opt-in.
        assertTrue(harness(store, granted = false).coordinator.reportingIntent)
    }

    @Test
    fun aFailedEnrollmentIsNotRepeatedAndOneThatCannotBeRecordedIsNotSent() = runTest {
        val store = RefusingStore(enrolledStore())
        val harness = harness(store)
        val begun = mutableListOf<Boolean>()
        harness.coordinator.enrollPresence = { begin ->
            begun += (begin.allows(credential) && begin.commit(credential))
            error("Synthetic failure")
        }
        store.refuse = true
        harness.coordinator.onAccess(true, null, paired = true, account = account)
        store.refuse = false
        harness.coordinator.onAccess(true, null, paired = true, account = account)
        harness.coordinator.onAccess(true, null, paired = true, account = account)
        assertEquals(listOf(false, true, false), begun)
        assertEquals(AlarmRepair.PairAgain, harness.coordinator.ui.value.repair)
    }

    @Test
    fun aRemovedPhoneEnrollsAgainOnlyWhenThePersonAsks() = runTest {
        for (toggle in listOf(false, true)) {
            val store = enrolledStore()
            val before = harness(store)
            before.coordinator.onAccess(true, credential, paired = true, account = account)
            // Turned on earlier, so this is no reason to come back after the removal.
            before.coordinator.onToggle(true, fineGranted = true, backgroundGranted = true)
            val begun = mutableListOf<Boolean>()
            before.coordinator.enrollPresence = { begin -> begun += (begin.allows(credential) && begin.commit(credential)); AlarmEnrollOutcome.Refused }
            before.coordinator.onReportingWithdrawn(credential)
            before.coordinator.onAccess(true, credential, paired = true, account = account)

            val after = harness(store)
            after.coordinator.enrollPresence = { begin -> begun += (begin.allows(credential) && begin.commit(credential)); AlarmEnrollOutcome.Refused }
            after.coordinator.onAccess(true, credential, paired = true, account = account)
            after.coordinator.refreshPermissions(fineGranted = false, backgroundGranted = false)
            after.coordinator.refreshPermissions(fineGranted = true, backgroundGranted = true)
            after.coordinator.onBackgroundResult(true)
            assertTrue(begun.isNotEmpty() && begun.none { it })
            if (toggle) {
                after.coordinator.onToggle(false, fineGranted = true, backgroundGranted = true)
                after.coordinator.onToggle(true, fineGranted = true, backgroundGranted = true)
                assertTrue(begun.none { it })
            }
            after.coordinator.setHomeHere()
            assertTrue(begun.last())
        }
    }

    @Test
    fun aRemovedPhoneStaysOutWithTheTokenThatReplacedItsOwn() = runTest {
        val store = enrolledStore()
        val before = harness(store)
        before.coordinator.onAccess(true, credential, paired = true, account = account)
        assertFalse(before.coordinator.removed)
        before.coordinator.onReportingWithdrawn(credential)
        assertTrue(before.coordinator.removed)

        // Pairing again brought a token that cannot report. Enrolling it would undo what the manager did.
        val replacement = AlarmReporterCredential(origin, "hdt1.synthetic-replacement", account)
        val begun = mutableListOf<Boolean>()
        val after = harness(store)
        after.coordinator.enrollPresence = { begin -> begun += begin.allows(replacement); AlarmEnrollOutcome.NotStarted }
        after.coordinator.onAccess(true, null, paired = true, account = account)
        assertTrue(begun.isNotEmpty() && begun.none { it })
        assertTrue(after.coordinator.removed)
        // Only the person can.
        after.coordinator.setHomeHere()
        assertTrue(begun.last())
        assertFalse(after.coordinator.removed)
    }

    @Test
    fun anUnresolvedCheckKeepsReportingButAnotherAccountStartsClean() = runTest {
        val harness = harness(enrolledStore())
        harness.coordinator.onAccess(true, credential, paired = true, account = account)
        harness.coordinator.onAccessUnresolved(account)
        assertEquals(home, harness.geofence.installed)
        harness.coordinator.onAccessUnresolved(alarmAccountKey(origin, "synthetic-other"))
        assertNull(harness.geofence.installed)
        assertNull(harness.store.read().home)
        assertFalse(harness.coordinator.ui.value.visible)
    }

    @Test
    fun aTransitionIsSettledOnlyOnceItsDeliveryIsStored() = runTest {
        val harness = harness(enrolledStore())
        harness.coordinator.onAccess(true, credential, paired = true, account = account)
        val stored = CompletableDeferred<Unit>()
        harness.scheduler.enqueue = { stored.await() }
        val settled = launch { harness.coordinator.onTransition(AlarmPlace.Away, listOf("synthetic-home")) }
        testScheduler.runCurrent()
        assertEquals(AlarmPlace.Away, harness.store.read().lastPlace)
        assertFalse(settled.isCompleted)
        stored.complete(Unit)
        settled.join()
        harness.coordinator.onTransition(AlarmPlace.Home, listOf("synthetic-earlier-home"))
        assertEquals(1, harness.scheduler.delivered)
    }

    @Test
    fun unpairReplacesTheWholeRecordInOneWrite() = runTest {
        val inner = enrolledStore(AlarmPlace.Away)
        val written = mutableListOf<AlarmEnrollment>()
        val harness = harness(object : AlarmEnrollmentStore {
            override fun read() = inner.read()
            override fun update(block: (AlarmEnrollment) -> AlarmEnrollment) = inner.update { block(it).also(written::add) }
        })
        harness.coordinator.onUnpaired()
        val kept = written.single()
        assertEquals(
            AlarmEnrollment(reporting = true, home = home, homeId = kept.homeId, account = account),
            kept,
        )
        assertTrue(kept.homeId != "synthetic-home")
    }

    @Test
    fun anUnpairThatCannotBeStoredNeverLeavesTheOldHomeToALaterPairing() = runTest {
        val inner = enrolledStore(AlarmPlace.Away)
        val store = RefusingStore(inner).apply { refuse = true }
        val gate = MemoryAlarmClearGate()
        val harness = harness(store, gate = gate)
        harness.coordinator.onAccess(true, credential, paired = true, account = account)
        harness.coordinator.onUnpaired()
        assertEquals(home, inner.read().home)
        assertTrue(gate.pending)
        assertFalse(harness.coordinator.reportingIntent)
        assertFalse(harness.coordinator.enrollmentReady)

        // The next process, and the next pairing.
        store.refuse = false
        val next = harness(store, gate = gate)
        next.coordinator.onAccess(true, credential, paired = true, account = account)
        assertEquals(AlarmEnrollment(withdrawPending = true), inner.read())
        assertNull(next.geofence.installed)
        assertFalse(gate.pending)
    }

    @Test
    fun anUnpairWhoseRecordCannotBeRewrittenDeletesIt() = runTest {
        val inner = enrolledStore(AlarmPlace.Away)
        // Like a vault without its key: it can only delete.
        val harness = harness(object : AlarmEnrollmentStore {
            override fun read() = inner.read()
            override fun update(block: (AlarmEnrollment) -> AlarmEnrollment): Boolean {
                val next = block(inner.read())
                return next == AlarmEnrollment() && inner.update { next }
            }
        })
        harness.coordinator.onUnpaired()
        assertEquals(AlarmEnrollment(), inner.read())
        assertFalse(harness.coordinator.reportingIntent)
    }

    @Test
    fun aRevokedTokenStopsTheFenceAndItsPlaces() = runTest {
        val harness = harness()
        harness.errorCode = "device_token_revoked"
        harness.arm()
        harness.coordinator.onPlace(AlarmPlace.Away)
        harness.statuses.add(401)
        assertTrue(harness.coordinator.refreshFromWorker())
        assertNull(harness.geofence.installed)
        assertNull(harness.store.read().lastPlace)
        assertTrue(harness.store.read().refusedToken != null)
        val delivered = harness.scheduler.delivered
        harness.coordinator.onPlace(AlarmPlace.Home, listOf(checkNotNull(harness.store.read().homeId)))
        harness.coordinator.onTransition(AlarmPlace.Home, listOf(checkNotNull(harness.store.read().homeId)))
        assertEquals(delivered, harness.scheduler.delivered)
        assertNull(harness.store.read().lastPlace)
        // Nor does it enroll again by itself.
        val begun = mutableListOf<Boolean>()
        harness.coordinator.enrollPresence = { begin -> begun += (begin.allows(credential) && begin.commit(credential)); AlarmEnrollOutcome.Refused }
        harness.coordinator.onAccess(true, credential, paired = true)
        assertTrue(begun.none { it })
    }

    @Test
    fun aDeliveryNotStoredIsQueuedAgainUntilWorkManagerConfirmsIt() = runTest {
        val store = enrolledStore()
        val harness = harness(store)
        harness.coordinator.onAccess(true, null, paired = true, account = account)
        harness.scheduler.stores = false
        harness.coordinator.onTransition(AlarmPlace.Away, listOf("synthetic-home"))
        assertTrue(store.read().undelivered)
        assertEquals(store.read(), decodeAlarmEnrollment(encodeAlarmEnrollment(store.read())))

        // A later wake of this process: each try that WorkManager did not confirm is followed by another.
        assertTrue(harness.coordinator.recoverGeofence(replace = false))
        assertEquals(2, harness.scheduler.delivered)
        harness.coordinator.onAccess(true, null, paired = true, account = account)
        assertEquals(3, harness.scheduler.delivered)
        harness.scheduler.stores = true
        harness.coordinator.onAccess(true, null, paired = true, account = account)
        harness.coordinator.onAccess(true, null, paired = true, account = account)
        assertEquals(4, harness.scheduler.delivered)

        harness.coordinator.onAccess(true, credential, paired = true, account = account)
        assertTrue(harness.coordinator.refreshFromWorker())
        assertEquals(listOf("""{"state":"away"}"""), harness.bodies())
        assertFalse(store.read().undelivered)
    }

    @Test
    fun aNewProcessSendsNoPlaceUntilItsFenceObservesOne() = runTest {
        // Location access may have lapsed and come back while no process ran: nothing here can show otherwise.
        val store = enrolledStore(AlarmPlace.Away)
        store.update { it.copy(undelivered = true) }
        val worker = harness(store, headless = { credential })
        assertTrue(worker.coordinator.refreshFromWorker())
        assertTrue(worker.requests.isEmpty())
        assertNull(store.read().lastPlace)
        assertEquals("synthetic-home", worker.geofence.requestId)

        // The registration's initial trigger, in this process, is a current observation.
        worker.coordinator.onTransition(AlarmPlace.Home, listOf("synthetic-home"))
        assertTrue(worker.coordinator.refreshFromWorker())
        assertEquals(listOf("""{"state":"home"}"""), worker.bodies())

        // A transition that woke a process is sent by that process's worker.
        val woken = harness(store, headless = { credential })
        woken.coordinator.onTransition(AlarmPlace.Away, listOf("synthetic-home"))
        assertTrue(woken.coordinator.refreshFromWorker())
        assertEquals(listOf("""{"state":"away"}"""), woken.bodies())
    }

    @Test
    fun anUnknownReplacementBlocksAnotherUntilThePhoneUnpairs() = runTest {
        val store = enrolledStore()
        val harness = harness(store)
        val begun = mutableListOf<Boolean>()
        harness.coordinator.enrollPresence = { begin -> begun += (begin.allows(credential) && begin.commit(credential)); AlarmEnrollOutcome.Unknown }
        harness.coordinator.onAccess(true, null, paired = true, account = account)
        assertEquals(listOf(true), begun)
        assertTrue(store.read().enrollUnsettled)
        // Not even when the person asks, nor in a later process, nor after an attempt that sent nothing.
        harness.coordinator.setHomeHere()
        val later = harness(store)
        later.coordinator.enrollPresence = { AlarmEnrollOutcome.NotStarted }
        later.coordinator.onAccess(true, null, paired = true, account = account)
        assertTrue(store.read().enrollUnsettled)
        later.coordinator.enrollPresence = harness.coordinator.enrollPresence
        later.coordinator.onToggle(true, fineGranted = true, backgroundGranted = true)
        assertEquals(listOf(true, false, false), begun)
        assertEquals(AlarmRepair.PairAgain, later.coordinator.ui.value.repair)

        // An unpair whose revoke fails keeps it; only one that succeeds clears it.
        assertTrue(later.coordinator.onUnpairing())
        later.coordinator.onUnpairAbandoned()
        assertTrue(store.read().enrollUnsettled)
        assertTrue(later.coordinator.onUnpairing())
        later.coordinator.onUnpaired()
        assertFalse(store.read().enrollUnsettled)
    }

    @Test
    fun aPlaceANewProcessCannotEraseIsNotSent() = runTest {
        val store = RefusingStore(enrolledStore(AlarmPlace.Away))
        store.update { it.copy(undelivered = true) }
        store.refuse = true
        val worker = harness(store, headless = { credential })
        assertTrue(worker.coordinator.refreshFromWorker())
        assertTrue(worker.requests.isEmpty())
        worker.coordinator.onAccess(true, credential, paired = true, account = account)
        worker.coordinator.onForeground()
        assertTrue(worker.coordinator.refreshFromWorker())
        assertTrue(worker.requests.isEmpty())
    }

    @Test
    fun turningReportingOffKeepsAnUnknownReplacementUnsettled() = runTest {
        val store = enrolledStore()
        val harness = harness(store)
        val begun = mutableListOf<Boolean>()
        harness.coordinator.enrollPresence = { begin -> begun += (begin.allows(credential) && begin.commit(credential)); AlarmEnrollOutcome.Unknown }
        harness.coordinator.onAccess(true, null, paired = true, account = account)
        assertEquals(listOf(true), begun)
        harness.coordinator.onToggle(false, fineGranted = true, backgroundGranted = true)
        assertTrue(store.read().enrollUnsettled)
        harness.coordinator.onToggle(true, fineGranted = true, backgroundGranted = true)
        harness.coordinator.setHomeHere()
        advanceUntilIdle()
        assertEquals(home, store.read().home)
        harness.coordinator.onAccess(true, null, paired = true, account = account)
        assertTrue(begun.drop(1).none { it })
        assertTrue(store.read().enrollUnsettled)
    }

    @Test
    fun aTransitionThatCannotBeStoredStopsTheOlderPlaceFromBeingSent() = runTest {
        val store = RefusingStore(enrolledStore())
        val harness = harness(store)
        harness.coordinator.onAccess(true, credential, paired = true, account = account)
        harness.coordinator.onTransition(AlarmPlace.Away, listOf("synthetic-home"))
        assertTrue(harness.coordinator.refreshFromWorker())
        assertEquals(1, harness.requests.size)
        val fences = harness.geofence.replacements
        // The person comes home, and the ENTER cannot be stored.
        store.refuse = true
        harness.coordinator.onTransition(AlarmPlace.Home, listOf("synthetic-home"))
        harness.coordinator.onForeground()
        assertTrue(harness.coordinator.refreshFromWorker())
        assertEquals(1, harness.requests.size)
        // Once storage works again, a new fence observes the place.
        store.refuse = false
        harness.coordinator.onAccess(true, credential, paired = true, account = account)
        assertTrue(harness.geofence.replacements > fences)
        assertNull(store.read().lastPlace)
        assertTrue(harness.coordinator.refreshFromWorker())
        assertEquals(1, harness.requests.size)
    }

    @Test
    fun aFenceThatCouldNotBeRenewedIsRenewedInTheBackground() = runTest {
        val store = RefusingStore(enrolledStore())
        val harness = harness(store)
        harness.coordinator.onAccess(true, credential, paired = true, account = account)
        harness.coordinator.onTransition(AlarmPlace.Away, listOf("synthetic-home"))
        assertTrue(harness.coordinator.refreshFromWorker())
        assertEquals(1, harness.requests.size)
        // Neither the ENTER nor the new fence id can be stored.
        store.refuse = true
        harness.coordinator.onTransition(AlarmPlace.Home, listOf("synthetic-home"))
        assertEquals(0, harness.scheduler.cancelled)
        assertTrue(harness.coordinator.ui.value.homeUnwatched)

        // Storage recovers; the periodic work, not the app, registers a new fence.
        store.refuse = false
        assertTrue(harness.coordinator.refreshFromWorker())
        val renewed = checkNotNull(store.read().homeId)
        assertTrue(renewed != "synthetic-home")
        assertEquals(renewed, harness.geofence.requestId)
        assertEquals(1, harness.requests.size)
        // Play services has yet to answer.
        assertTrue(harness.coordinator.ui.value.homeUnwatched)
        checkNotNull(harness.geofence.settle).invoke(AlarmFenceResult.Registered)
        assertFalse(harness.coordinator.ui.value.homeUnwatched)
        harness.coordinator.onTransition(AlarmPlace.Home, listOf(renewed))
        assertTrue(harness.coordinator.refreshFromWorker())
        assertEquals(listOf("""{"state":"away"}""", """{"state":"home"}"""), harness.bodies())
    }

    @Test
    fun aStaleFenceEventInAColdProcessQueuesARegistration() = runTest {
        val store = enrolledStore()
        // A process woken only for the broadcast, after a reboot made the stored fence stale.
        store.update { it.copy(fenceBoot = 7) }
        val woken = harness(store, bootCount = { 8 })
        woken.coordinator.onTransition(AlarmPlace.Away, listOf("synthetic-home"))
        assertTrue(store.read().homeId != "synthetic-home")
        assertNull(store.read().lastPlace)
        assertEquals(1, woken.scheduler.reconciles)
    }

    @Test
    fun anUnpairInProgressOutlivesARetriedClear() = runTest {
        val store = RefusingStore(enrolledStore())
        val harness = harness(store)
        val begun = mutableListOf<Boolean>()
        harness.coordinator.enrollPresence = { begin -> begun += (begin.allows(credential) && begin.commit(credential)); AlarmEnrollOutcome.Unknown }
        harness.coordinator.onAccess(true, credential, paired = true, account = account)
        assertTrue(harness.coordinator.onUnpairing())
        // The person turns reporting off, and that write fails; the next access retries the clear.
        store.refuse = true
        harness.coordinator.onToggle(false, fineGranted = true, backgroundGranted = true)
        store.refuse = false
        harness.coordinator.onAccess(true, null, paired = true, account = account)
        assertTrue(store.read().unpairing)
        harness.coordinator.onToggle(true, fineGranted = true, backgroundGranted = true)
        harness.coordinator.setHomeHere()
        advanceUntilIdle()
        harness.coordinator.onAccess(true, null, paired = true, account = account)
        assertTrue(begun.none { it })
        harness.coordinator.onAccess(true, credential, paired = true, account = account)
        harness.coordinator.onTransition(AlarmPlace.Away, listOfNotNull(store.read().homeId))
        assertTrue(harness.coordinator.refreshFromWorker())
        assertTrue(harness.requests.isEmpty())
        assertTrue(store.read().unpairing)
    }

    @Test
    fun anOptOutWhoseWriteFailedKeepsAnUnknownReplacementUnsettled() = runTest {
        val store = RefusingStore(enrolledStore())
        val harness = harness(store)
        val begun = mutableListOf<Boolean>()
        harness.coordinator.enrollPresence = { begin -> begun += (begin.allows(credential) && begin.commit(credential)); AlarmEnrollOutcome.Unknown }
        harness.coordinator.onAccess(true, null, paired = true, account = account)
        assertEquals(listOf(true), begun)
        store.refuse = true
        harness.coordinator.onToggle(false, fineGranted = true, backgroundGranted = true)
        store.refuse = false
        harness.coordinator.onToggle(true, fineGranted = true, backgroundGranted = true)
        harness.coordinator.setHomeHere()
        advanceUntilIdle()
        assertEquals(home, store.read().home)
        harness.coordinator.onAccess(true, null, paired = true, account = account)
        assertTrue(begun.drop(1).none { it })
        assertTrue(store.read().enrollUnsettled)
    }

    @Test
    fun aRequestToEnrollOutlivesTheProcessUntilAReplacementIsSent() = runTest {
        val store = enrolledStore()
        val gate = mutableListOf<AlarmEnrollmentGate>()
        val first = harness(store)
        first.coordinator.enrollPresence = { begin -> gate += begin; AlarmEnrollOutcome.NotStarted }
        first.coordinator.onAccess(true, null, paired = true, account = account)
        // An earlier try for this token, then the person asks again, and the app dies before it is sent.
        store.update { it.copy(replacedToken = alarmAccountKey(origin, credential.token)) }
        first.coordinator.setHomeHere()
        assertTrue(store.read().enrollAsked)

        val next = harness(store)
        val begun = mutableListOf<Boolean>()
        next.coordinator.enrollPresence = { begin -> begun += (begin.allows(credential) && begin.commit(credential)); AlarmEnrollOutcome.Refused }
        next.coordinator.onAccess(true, null, paired = true, account = account)
        assertEquals(listOf(true), begun)
        assertFalse(store.read().enrollAsked)
        next.coordinator.onAccess(true, null, paired = true, account = account)
        assertEquals(listOf(true, false), begun)
    }

    @Test
    fun reportingTurnedOffBeforeTheSendStopsIt() = runTest {
        val harness = harness(enrolledStore())
        var committed: Boolean? = null
        harness.coordinator.enrollPresence = { begin ->
            check(begin.allows(credential))
            // The journal write, say, during which the person turns reporting off.
            harness.coordinator.onToggle(false, fineGranted = true, backgroundGranted = true)
            committed = begin.commit(credential)
            AlarmEnrollOutcome.NotStarted
        }
        harness.coordinator.onAccess(true, null, paired = true, account = account)
        assertEquals(false, committed)
        assertFalse(harness.store.read().enrollUnsettled)
    }

    @Test
    fun nothingIsWatchedRecordedOrSentWhileAnUnpairRevokes() = runTest {
        val store = enrolledStore()
        val harness = harness(store)
        harness.coordinator.onAccess(true, credential, paired = true, account = account)
        val replacements = harness.geofence.replacements
        assertTrue(harness.coordinator.onUnpairing())
        assertTrue(store.read().unpairing)
        assertNull(harness.geofence.installed)
        // A transition during the revoke, from the old fence or any other.
        harness.coordinator.onTransition(AlarmPlace.Away, listOf("synthetic-home", checkNotNull(store.read().homeId)))
        harness.coordinator.onPlace(AlarmPlace.Away)
        assertNull(store.read().lastPlace)
        harness.coordinator.onAccess(true, credential, paired = true, account = account)
        assertEquals(replacements, harness.geofence.replacements)
        assertTrue(harness.coordinator.refreshFromWorker())
        assertTrue(harness.requests.isEmpty())

        // Died after the revoke: the next process finds no token and finishes the unpair.
        val next = harness(store, headless = { credential })
        assertTrue(next.coordinator.refreshFromWorker())
        assertTrue(next.requests.isEmpty())
        // Not paired, but the vault was not shown to be empty: the unpair stays.
        next.coordinator.onAccess(true, null, paired = false, account = account)
        assertTrue(store.read().unpairing)
        next.coordinator.onAccess(true, null, paired = false, account = account, credentialMissing = true)
        assertFalse(store.read().unpairing)
        assertEquals(home, store.read().home)
        assertNull(store.read().lastPlace)

        // A failed revoke resumes monitoring with a new fence.
        val failed = harness(enrolledStore())
        failed.coordinator.onAccess(true, credential, paired = true, account = account)
        assertTrue(failed.coordinator.onUnpairing())
        failed.coordinator.onUnpairAbandoned()
        assertEquals(home, failed.geofence.installed)
        assertTrue(failed.geofence.requestId != "synthetic-home")
    }

    @Test
    fun theStoredPlaceGoesBeforeTheUnpairRevokes() = runTest {
        val store = enrolledStore(AlarmPlace.Away)
        val harness = harness(store)
        harness.coordinator.onAccess(true, credential, paired = true, account = account)
        assertTrue(harness.coordinator.onUnpairing())
        assertNull(store.read().lastPlace)
        assertTrue(store.read().homeId != "synthetic-home")
        // Should the process die before onUnpaired, the next pairing has no place to send.
        val next = harness(store)
        next.coordinator.onAccess(true, credential, paired = true, account = account)
        assertTrue(next.coordinator.refreshFromWorker())
        assertTrue(next.requests.isEmpty())

        val refusing = RefusingStore(enrolledStore(AlarmPlace.Away)).apply { refuse = true }
        assertFalse(harness(refusing).coordinator.onUnpairing())
    }

    @Test
    fun aRecordThatCannotBeReadIsNeitherUsedNorChangedUntilItCan() = runTest {
        val store = RefusingStore(enrolledStore(AlarmPlace.Away)).apply { readable = false }
        val before = store.read()
        val cold = harness(store, headless = { credential })
        var withdrawals = 0
        var enrollments = 0
        cold.coordinator.withdrawPresence = { withdrawals++; true }
        cold.coordinator.enrollPresence = { enrollments++; AlarmEnrollOutcome.NotStarted }
        cold.coordinator.onTransition(AlarmPlace.Home, listOf("synthetic-home"))
        cold.coordinator.onGeofenceLost()
        assertEquals(2, cold.scheduler.reconciles)
        assertFalse(cold.coordinator.refreshFromWorker())
        assertFalse(cold.coordinator.recoverGeofence(replace = true))
        cold.coordinator.onAccess(true, credential, paired = true, grantKnown = true, account = account)
        cold.coordinator.onForeground()
        advanceUntilIdle()
        // Nothing says that the person opted out, so what an earlier process registered stays.
        assertEquals(before, store.read())
        assertEquals(0, cold.geofence.clears + cold.scheduler.cancelled + cold.geofence.replacements)
        assertEquals(0, withdrawals + enrollments + cold.scheduler.delivered)
        assertTrue(cold.requests.isEmpty())
        // So a token that is replaced now keeps its presence, while a new one gets none yet.
        assertTrue(cold.coordinator.reportingIntent)
        assertFalse(cold.coordinator.enrollmentReady)

        store.readable = true
        cold.coordinator.onForeground()
        assertTrue(cold.coordinator.reportingIntent)
        assertEquals(home, cold.geofence.installed)
        assertEquals(0, withdrawals)
        cold.coordinator.onPlace(AlarmPlace.Home)
        assertTrue(cold.coordinator.refreshFromWorker())
        assertEquals(listOf("""{"state":"home"}"""), cold.bodies())
    }

    /** A process that registered the fence and reported [place]. Its record has yet to fail. */
    private suspend fun TestScope.warmHarness(store: RefusingStore, place: AlarmPlace): Harness {
        val warm = harness(store)
        warm.arm()
        warm.coordinator.onPlace(place)
        assertTrue(warm.coordinator.refreshFromWorker())
        assertEquals(1, warm.requests.size)
        assertEquals(1, warm.geofence.replacements)
        return warm
    }

    /** Whatever was lost, the place from before it is gone, and a new fence observes. */
    private suspend fun assertObservesAnew(phone: Harness, store: RefusingStore, lostFence: String?, next: AlarmPlace) {
        assertNull(store.read().lastPlace)
        assertTrue(store.read().homeId != lostFence)
        assertEquals(store.read().homeId, phone.geofence.requestId)
        assertEquals(home, phone.geofence.installed)
        assertEquals(1, phone.requests.size)
        assertEquals(0, phone.scheduler.cancelled)
        phone.coordinator.onTransition(next, listOf(checkNotNull(phone.geofence.requestId)))
        assertTrue(phone.coordinator.refreshFromWorker())
        assertEquals("""{"state":"${next.name.lowercase()}"}""", phone.bodies().last())
    }

    @Test
    fun aTransitionThatMadeTheRecordUnreadableDropsTheOldPlace() = runTest {
        for ((old, next) in listOf(AlarmPlace.Away to AlarmPlace.Home, AlarmPlace.Home to AlarmPlace.Away)) {
            for (worker in listOf(false, true)) {
                val store = RefusingStore(MemoryAlarmEnrollmentStore())
                val warm = warmHarness(store, old)
                val fence = warm.geofence.requestId
                store.breakOnWrite = true
                warm.coordinator.onTransition(next, listOf(checkNotNull(fence)))
                assertFalse(store.readable)
                // The job that reads the record again is stored, and the periodic one stays.
                assertEquals(1, warm.scheduler.reconciles)
                assertFalse(warm.coordinator.refreshFromWorker())
                warm.coordinator.onForeground()
                assertEquals(0, warm.scheduler.cancelled)
                assertEquals(1, warm.requests.size)

                store.breakOnWrite = false
                store.readable = true
                if (worker) assertTrue(warm.coordinator.refreshFromWorker()) else warm.coordinator.onForeground()
                advanceUntilIdle()
                assertObservesAnew(warm, store, fence, next)
            }
        }
    }

    @Test
    fun anEventDuringAnUnreadableRecordDropsTheOldPlace() = runTest {
        val events = listOf<suspend (Harness) -> Unit>(
            {
                it.coordinator.onTransition(AlarmPlace.Home, listOf(checkNotNull(it.geofence.requestId)))
                assertEquals(1, it.scheduler.reconciles)
            },
            {
                it.coordinator.onGeofenceLost()
                assertEquals(1, it.scheduler.reconciles)
            },
            // A location provider change: its receiver asks for the job, which no longer says to replace the fence.
            { assertFalse(it.coordinator.recoverGeofence(replace = true)) },
        )
        for (event in events) for (recovery in 0..2) {
            val store = RefusingStore(MemoryAlarmEnrollmentStore())
            val warm = warmHarness(store, AlarmPlace.Away)
            val fence = warm.geofence.requestId
            store.readable = false
            event(warm)
            assertFalse(warm.coordinator.recoverGeofence(replace = false))
            assertEquals(0, warm.scheduler.cancelled)

            store.readable = true
            when (recovery) {
                0 -> warm.coordinator.onForeground()
                1 -> assertTrue(warm.coordinator.recoverGeofence(replace = false))
                else -> warm.coordinator.onAccess(true, credential, paired = true)
            }
            advanceUntilIdle()
            assertObservesAnew(warm, store, fence, AlarmPlace.Home)
        }
    }

    @Test
    fun anEventLostWithItsProcessLeavesNoOldPlaceForTheNextOne() = runTest {
        val store = RefusingStore(MemoryAlarmEnrollmentStore())
        val warm = harness(store)
        warm.coordinator.onAccess(true, credential, paired = true, account = account)
        warm.coordinator.onToggle(true, fineGranted = true, backgroundGranted = true)
        warm.coordinator.setHomeHere()
        warm.coordinator.onPlace(AlarmPlace.Away)
        store.readable = false
        warm.coordinator.onTransition(AlarmPlace.Home, listOf(checkNotNull(warm.geofence.requestId)))
        assertEquals(AlarmPlace.Away, store.read().lastPlace)

        // The process dies before storage recovers.
        store.readable = true
        for (wake in listOf<suspend (AlarmPresenceCoordinator) -> Unit>(
            { it.refreshFromWorker() },
            { it.recoverGeofence(replace = false) },
            { it.onForeground() },
            { it.onAccess(true, credential, paired = true, account = account) },
        )) {
            val left = RefusingStore(MemoryAlarmEnrollmentStore().apply { update { store.read() } })
            val next = harness(left, headless = { credential })
            wake(next.coordinator)
            next.coordinator.onForeground()
            advanceUntilIdle()
            assertTrue(next.requests.isEmpty())
            assertNull(left.read().lastPlace)
            assertEquals(home, next.geofence.installed)
        }
    }

    @Test
    fun anUnresolvedCheckDuringAnUnreadableRecordKeepsAWarmPhoneReporting() = runTest {
        for (resolvedFirst in listOf(false, true)) {
            val store = RefusingStore(enrolledStore())
            val warm = harness(store)
            warm.coordinator.onAccess(true, credential, paired = true, account = account)
            warm.coordinator.onPlace(AlarmPlace.Away, listOf("synthetic-home"))
            store.readable = false
            if (resolvedFirst) warm.coordinator.onAccess(true, credential, paired = true, grantKnown = true, account = account)
            warm.coordinator.onAccessUnresolved(account)
            warm.coordinator.onAccessUnresolved(account)

            store.readable = true
            assertTrue(warm.coordinator.refreshFromWorker())
            assertEquals(listOf("""{"state":"away"}"""), warm.bodies())
            warm.coordinator.onTransition(AlarmPlace.Home, listOf("synthetic-home"))
            assertTrue(warm.coordinator.refreshFromWorker())
            assertEquals("""{"state":"home"}""", warm.bodies().last())
            assertEquals(home, warm.geofence.installed)
            assertEquals(1, warm.geofence.replacements)
            assertEquals(0, warm.geofence.clears + warm.scheduler.cancelled)
            assertTrue(warm.coordinator.ui.value.visible)
        }
    }

    @Test
    fun anUnresolvedCheckDuringAnUnreadableRecordLeavesAColdPhoneItsStoredToken() = runTest {
        val store = RefusingStore(enrolledStore()).apply { readable = false }
        val cold = harness(store, headless = { credential })
        cold.coordinator.onAccessUnresolved(account)
        cold.coordinator.onSessionEnded()
        store.readable = true
        assertTrue(cold.coordinator.recoverGeofence(replace = false))
        assertEquals(home, cold.geofence.installed)
        cold.coordinator.onTransition(AlarmPlace.Home, listOf("synthetic-home"))
        assertTrue(cold.coordinator.refreshFromWorker())
        assertEquals(listOf("""{"state":"home"}"""), cold.bodies())
        assertEquals(0, cold.scheduler.cancelled)
    }

    @Test
    fun anAnswerHeldBeforeAnUnresolvedCheckStillApplies() = runTest {
        // No token on disk: only the held answer brings one.
        val store = RefusingStore(enrolledStore()).apply { readable = false }
        val cold = harness(store)
        cold.coordinator.onAccess(true, credential, paired = true, grantKnown = true, account = account)
        cold.coordinator.onAccessUnresolved(account)
        store.readable = true
        cold.coordinator.onForeground()
        assertEquals(home, cold.geofence.installed)

        // A later answer replaces it, so a loss that is out of date clears nothing.
        val regained = RefusingStore(enrolledStore()).apply { readable = false }
        val phone = harness(regained)
        phone.coordinator.onAccess(false, null, paired = false, grantKnown = true, account = account)
        phone.coordinator.onAccess(true, credential, paired = true, grantKnown = true, account = account)
        regained.readable = true
        phone.coordinator.onForeground()
        assertTrue(regained.read().reporting)
        assertEquals(home, phone.geofence.installed)
    }

    @Test
    fun anotherAccountSeenWhileTheRecordIsUnreadableStillStartsClean() = runTest {
        val other = alarmAccountKey(origin, "synthetic-other")
        for (warm in listOf(false, true)) {
            val store = RefusingStore(enrolledStore(AlarmPlace.Away))
            val phone = harness(store)
            if (warm) phone.coordinator.onAccess(true, credential, paired = true, account = account)
            store.readable = false
            phone.coordinator.onAccessUnresolved(account)
            phone.coordinator.onAccessUnresolved(other)
            // Its session ends, and the first account is back: in between, the home went.
            phone.coordinator.onSessionEnded()
            phone.coordinator.onAccessUnresolved(account)
            assertEquals(home, store.read().home)

            store.readable = true
            phone.coordinator.onForeground()
            advanceUntilIdle()
            assertEquals(AlarmEnrollment(), store.read())
            assertNull(phone.geofence.installed)
            assertTrue(phone.requests.isEmpty())
        }
    }

    @Test
    fun anOptOutOrASignOutWinsOverWhatWasHeldBeforeIt() = runTest {
        for (signOut in listOf(false, true)) {
            val store = RefusingStore(MemoryAlarmEnrollmentStore())
            val warm = warmHarness(store, AlarmPlace.Away)
            store.readable = false
            store.refuse = true
            warm.coordinator.onAccess(true, credential, paired = true, grantKnown = true)
            warm.coordinator.onGeofenceLost()
            if (signOut) {
                assertTrue(warm.coordinator.clearEnrollment())
                warm.coordinator.onAccess(false, null, paired = false)
            } else {
                warm.coordinator.onToggle(false, fineGranted = true, backgroundGranted = true)
            }
            assertNull(warm.geofence.installed)
            assertTrue(warm.scheduler.cancelled > 0)
            val replacements = warm.geofence.replacements

            store.readable = true
            store.refuse = false
            warm.coordinator.onForeground()
            warm.coordinator.onTransition(AlarmPlace.Home, listOf(checkNotNull(warm.geofence.requestId)))
            assertTrue(warm.coordinator.refreshFromWorker())
            advanceUntilIdle()
            assertFalse(store.read().reporting)
            assertNull(store.read().home)
            assertEquals(replacements, warm.geofence.replacements)
            assertEquals(1, warm.requests.size)
        }
    }

    @Test
    fun aReadThatFailsOnceNeverBringsTheOldPlaceBack() = runTest {
        val events = listOf<suspend (Harness) -> Unit>(
            { it.coordinator.onTransition(AlarmPlace.Home, listOf(checkNotNull(it.geofence.requestId))) },
            {
                it.coordinator.onGeofenceLost()
                assertEquals(1, it.scheduler.reconciles)
            },
            { it.coordinator.recoverGeofence(replace = true) },
        )
        for ((index, event) in events.withIndex()) for (read in 1..60) {
            val case = "event $index, read $read"
            val store = RefusingStore(MemoryAlarmEnrollmentStore())
            val warm = warmHarness(store, AlarmPlace.Away)
            store.failRead = read
            event(warm)
            warm.coordinator.onForeground()
            warm.coordinator.refreshFromWorker()
            advanceUntilIdle()
            store.failRead = 0
            warm.coordinator.onForeground()
            assertTrue(case, warm.coordinator.refreshFromWorker())
            advanceUntilIdle()
            assertTrue(case, warm.bodies().drop(1).none { "away" in it })
            assertTrue(case, store.read().lastPlace != AlarmPlace.Away)
            assertEquals(case, home, warm.geofence.installed)
            assertEquals(case, store.read().homeId, warm.geofence.requestId)
            assertEquals(case, 0, warm.scheduler.cancelled)
        }
    }

    @Test
    fun aReadThatFailsOnceInANewProcessChangesNothingItFound() = runTest {
        // Each returns whether it says that its job is done.
        val wakes = listOf("worker", "recovery", "foreground", "access").zip(listOf<suspend (AlarmPresenceCoordinator) -> Boolean>(
            { it.refreshFromWorker() },
            { it.recoverGeofence(replace = false) },
            {
                it.onForeground()
                false
            },
            {
                it.onAccess(true, credential, paired = true, grantKnown = true, account = account)
                false
            },
        ))
        val failures = mutableListOf<String>()
        for ((name, wake) in wakes) for (read in 1..60) {
            fun check(what: String, holds: Boolean) {
                if (!holds) failures += "$name, read $read: $what"
            }
            val store = RefusingStore(enrolledStore(AlarmPlace.Away))
            val cold = harness(store, headless = { credential })
            var withdrawals = 0
            cold.coordinator.withdrawPresence = { withdrawals++; true }
            store.failRead = read
            val done = wake(cold.coordinator)
            advanceUntilIdle()
            check("done without a fence", !done || cold.geofence.installed == home)
            check("sent at once", cold.requests.isEmpty())
            cold.coordinator.refreshFromWorker()
            store.failRead = 0
            cold.coordinator.onForeground()
            check("worker not done", cold.coordinator.refreshFromWorker())
            advanceUntilIdle()
            check("sent", cold.requests.isEmpty())
            check("old place kept", store.read().lastPlace == null)
            check("opted out", store.read().reporting)
            check("no fence", cold.geofence.installed == home)
            check("withdrawn", withdrawals == 0)
            check("work cancelled", cold.scheduler.cancelled == 0)
        }

        // Nor does another account take over the home.
        for (read in 1..60) {
            val store = RefusingStore(enrolledStore(AlarmPlace.Away))
            val switched = harness(store)
            store.failRead = read
            switched.coordinator.onAccess(true, null, paired = false, account = alarmAccountKey(origin, "synthetic-other"))
            store.failRead = 0
            switched.coordinator.onForeground()
            if (store.read().home != null) failures += "another account, read $read: home kept"
        }
        assertEquals(emptyList<String>(), failures)
    }

    @Test
    fun aNewProcessSendsNoPlaceBeforeItErasedTheStoredOneOrObservedAnother() = runTest {
        val failures = mutableListOf<String>()
        for (old in AlarmPlace.entries) for (worker in listOf(true, false)) for (read in 1..20) {
            val case = "$old, worker $worker, read $read"
            val store = RefusingStore(enrolledStore(old))
            var failing = true
            // The token is in hand, and one of the reads after it fails: those of the reconcile that erases the place.
            val cold = harness(store, headless = { credential.also { if (failing) store.failRead = read } })
            if (worker) cold.coordinator.refreshFromWorker() else cold.coordinator.onForeground()
            advanceUntilIdle()
            if (cold.requests.isNotEmpty()) failures += "$case: sent ${cold.bodies()}"

            failing = false
            store.failRead = 0
            cold.coordinator.refreshFromWorker()
            if (cold.requests.isNotEmpty()) failures += "$case: sent later ${cold.bodies()}"
            // The same place counts once this process observes it.
            cold.coordinator.onTransition(old, listOf(checkNotNull(store.read().homeId)))
            cold.coordinator.refreshFromWorker()
            if (cold.bodies() != listOf("""{"state":"${old.wire}"}""")) failures += "$case: then sent ${cold.bodies()}"
        }
        assertEquals(emptyList<String>(), failures)
    }

    @Test
    fun accessDuringAnOwedClearFindsNothingEnrolledAndDropsWhatWasHeld() = runTest {
        val other = alarmAccountKey(origin, "synthetic-other")
        for (resolved in listOf(false, true)) for (finishes in listOf(false, true)) {
            val case = "resolved $resolved, finishes $finishes"
            val store = RefusingStore(enrolledStore(AlarmPlace.Away)).apply { refuse = true }
            val files = GateFiles()
            assertTrue(harness(store, gate = files.gate()).coordinator.clearEnrollment())

            // The next process cannot read the note at first, so it holds an answer that allows everything.
            files.disk.refuse(DiskStep.Read, DiskStep.Exists) { it in files.markers }
            val next = harness(store, gate = files.gate())
            next.coordinator.onAccess(true, credential, paired = true, account = if (resolved) other else account)
            assertFalse(case, next.coordinator.ui.value.visible)

            files.disk.heal()
            store.refuse = !finishes
            if (resolved) {
                next.coordinator.onAccess(false, null, paired = false, account = account)
            } else {
                next.coordinator.onAccessUnresolved(account)
            }
            assertFalse(case, next.coordinator.ui.value.visible)
            assertFalse(case, next.coordinator.reportingIntent)
            assertEquals(case, finishes, store.read().home == null)

            store.refuse = false
            next.coordinator.onForeground()
            next.coordinator.onTransition(AlarmPlace.Home, listOf("synthetic-home"))
            assertTrue(case, next.coordinator.refreshFromWorker())
            advanceUntilIdle()
            assertFalse(case, next.coordinator.ui.value.visible)
            assertNull(case, store.read().home)
            assertFalse(case, store.read().reporting)
            assertFalse(case, files.gate().pending)
            assertNull(case, next.geofence.installed)
            assertTrue(case, next.requests.isEmpty())
        }
    }

    @Test
    fun aFenceMissedWhileUnreadableIsRemovedOnceNothingMayBeWatched() = runTest {
        val store = RefusingStore(MemoryAlarmEnrollmentStore())
        val warm = warmHarness(store, AlarmPlace.Away)
        store.readable = false
        warm.coordinator.onTransition(AlarmPlace.Home, listOf(checkNotNull(warm.geofence.requestId)))
        warm.coordinator.refreshPermissions(fineGranted = false, backgroundGranted = false)
        assertEquals(0, warm.geofence.clears)

        store.readable = true
        warm.coordinator.onForeground()
        assertEquals(1, warm.geofence.clears)
        assertNull(warm.geofence.installed)
        assertEquals(1, warm.scheduler.cancelled)
        assertNull(store.read().lastPlace)
        assertEquals(1, warm.requests.size)
    }

    @Test
    fun aReconcileDueWhileTheRecordIsUnreadableHappensOnceItCanBeRead() = runTest {
        val store = RefusingStore(MemoryAlarmEnrollmentStore())
        val warm = warmHarness(store, AlarmPlace.Away)
        store.readable = false
        warm.coordinator.refreshPermissions(fineGranted = false, backgroundGranted = false)
        assertEquals(home, warm.geofence.installed)
        assertEquals(0, warm.scheduler.cancelled)

        store.readable = true
        warm.coordinator.onForeground()
        assertNull(warm.geofence.installed)
        assertEquals(1, warm.scheduler.cancelled)
        assertEquals(1, warm.requests.size)
    }

    @Test
    fun accessResolvedWhileTheRecordWasUnreadableAppliesOnceItCanBeRead() = runTest {
        // The account lost its presence grant meanwhile: the home must go.
        val lost = RefusingStore(enrolledStore(AlarmPlace.Away)).apply { readable = false }
        val refused = harness(lost)
        refused.coordinator.onAccess(false, null, paired = false, grantKnown = true, account = account)
        assertEquals(home, lost.read().home)
        lost.readable = true
        refused.coordinator.onForeground()
        assertEquals(AlarmEnrollment(), lost.read())
        assertNull(refused.geofence.installed)

        // Still granted: the token that this check brought reports, with none to find on disk.
        val kept = RefusingStore(enrolledStore()).apply { readable = false }
        val granted = harness(kept)
        granted.coordinator.onAccess(true, credential, paired = true, grantKnown = true, account = account)
        kept.readable = true
        granted.coordinator.onPlace(AlarmPlace.Home)
        assertTrue(granted.coordinator.refreshFromWorker())
        assertEquals(listOf("""{"state":"home"}"""), granted.bodies())
        assertEquals(credential.token, granted.requests.single().bearerToken)
    }

    @Test
    fun whatAccessAsksForWhileTheRecordIsUnreadableHappensAfterwards() = runTest {
        // Opted out, but the token still carries presence: hestia must drop it.
        val optedOut = RefusingStore(MemoryAlarmEnrollmentStore()).apply { readable = false }
        val withdrawing = harness(optedOut)
        var withdrawals = 0
        withdrawing.coordinator.withdrawPresence = { withdrawals++; true }
        withdrawing.coordinator.onAccess(true, credential, paired = true, grantKnown = true, account = account)
        assertEquals(0, withdrawals)
        optedOut.readable = true
        withdrawing.coordinator.onForeground()
        assertEquals(1, withdrawals)
        assertFalse(optedOut.read().withdrawPending)

        // Opted in, with a paired token that cannot report: this phone enrolls.
        val optedIn = RefusingStore(enrolledStore()).apply { readable = false }
        val enrolling = harness(optedIn)
        var enrollments = 0
        enrolling.coordinator.enrollPresence = { enrollments++; AlarmEnrollOutcome.Refused }
        enrolling.coordinator.onAccess(true, null, paired = true, grantKnown = true, account = account)
        assertEquals(0, enrollments)
        optedIn.readable = true
        enrolling.coordinator.onForeground()
        assertEquals(1, enrollments)

        // Another account signed in: the first one's home and opt-in go.
        val previous = RefusingStore(enrolledStore(AlarmPlace.Away)).apply { readable = false }
        val switched = harness(previous)
        val other = alarmAccountKey(origin, "synthetic-other")
        switched.coordinator.onAccess(true, null, paired = false, grantKnown = true, account = other)
        assertEquals(home, previous.read().home)
        previous.readable = true
        switched.coordinator.onForeground()
        assertNull(previous.read().home)
        assertFalse(previous.read().reporting)
        assertNull(switched.geofence.installed)
    }

    @Test
    fun anOptOutOverAnUnreadableRecordStopsAtOnceAndIsFinishedByTheNextProcess() = runTest {
        val store = RefusingStore(enrolledStore(AlarmPlace.Away)).apply { readable = false; refuse = true }
        val files = GateFiles()
        val cold = harness(store, gate = files.gate())
        cold.coordinator.onToggle(false, fineGranted = true, backgroundGranted = true)
        assertEquals(1, cold.geofence.clears)
        assertEquals(1, cold.scheduler.cancelled)

        store.readable = true
        store.refuse = false
        val next = harness(store, headless = { credential }, gate = files.gate())
        next.coordinator.onTransition(AlarmPlace.Home, listOf("synthetic-home"))
        assertEquals(AlarmEnrollment(), store.read())
        assertFalse(files.gate().pending)
        assertTrue(next.requests.isEmpty())
    }

    @Test
    fun eitherNoteOfAnOwedClearMasksEveryEntryPointOfTheNextProcess() = runTest {
        for (kept in 0..1) for (unavailable in listOf(false, true)) {
            val store = RefusingStore(enrolledStore(AlarmPlace.Away)).apply { refuse = true }
            val files = GateFiles()
            files.disk.refuse(DiskStep.Write) { it == files.markers[1 - kept] }
            val before = harness(store, gate = files.gate())
            before.coordinator.onAccess(true, credential, paired = true, account = account)
            assertTrue(before.coordinator.clearEnrollment())
            assertEquals(listOf(kept == 0, kept == 1), files.markers.map { it.exists() })

            files.disk.heal()
            if (unavailable) files.disk.refuse(DiskStep.Read, DiskStep.Exists) { it == files.markers[kept] }
            for (wake in listOf<suspend (AlarmPresenceCoordinator) -> Unit>(
                { it.refreshFromWorker() },
                { it.onTransition(AlarmPlace.Home, listOf("synthetic-home")) },
                { it.recoverGeofence(replace = true) },
                { it.onForeground() },
            )) {
                val next = harness(store, headless = { credential }, gate = files.gate())
                wake(next.coordinator)
                advanceUntilIdle()
                assertTrue(next.requests.isEmpty())
                assertNull(next.geofence.installed)
                assertEquals(0, next.scheduler.delivered)
                // A note that cannot be read may be of an opt-out, or of nothing.
                assertEquals(unavailable, next.coordinator.reportingIntent)
            }
            assertEquals(home, store.read().home)

            files.disk.heal()
            store.refuse = false
            val last = harness(store, headless = { credential }, gate = files.gate())
            assertTrue(last.coordinator.refreshFromWorker())
            assertEquals(AlarmEnrollment(), store.read())
            assertEquals(listOf(false, false), files.markers.map { it.exists() })
        }
    }

    @Test
    fun aClearThatOnlyTheRecordCouldStoreIsConfirmedAndOneThatNothingStoredIsNot() = runTest {
        val files = GateFiles()
        files.disk.refuse(DiskStep.Write) { it in files.markers }
        val store = RefusingStore(enrolledStore(AlarmPlace.Away))
        val stored = harness(store, gate = files.gate())
        assertTrue(stored.coordinator.clearEnrollment())
        assertEquals(AlarmEnrollment(), store.read())

        val refusing = RefusingStore(enrolledStore(AlarmPlace.Away)).apply { refuse = true }
        val lost = harness(refusing, gate = files.gate())
        lost.coordinator.onAccess(true, credential, paired = true, account = account)
        assertFalse(lost.coordinator.clearEnrollment())
        // This process still keeps its word, and a retry stores it.
        lost.coordinator.onPlace(AlarmPlace.Away)
        assertTrue(lost.coordinator.refreshFromWorker())
        assertTrue(lost.requests.isEmpty())
        assertFalse(lost.coordinator.reportingIntent)
        refusing.refuse = false
        assertTrue(lost.coordinator.clearEnrollment())
        assertEquals(AlarmEnrollment(), refusing.read())
    }

    @Test
    fun aCrashBetweenTheClearAndItsNoteRepeatsTheClear() = runTest {
        val store = enrolledStore(AlarmPlace.Away)
        store.update { it.copy(replacedToken = "synthetic-replaced", enrollUnsettled = true, refusedToken = "synthetic-refused") }
        val files = GateFiles()
        files.disk.once(DiskFault.DiesBefore, DiskStep.Remove) { it == files.markers[0] }
        val before = harness(store, gate = files.gate())
        try {
            before.coordinator.clearEnrollment()
            org.junit.Assert.fail("Expected the process to end")
        } catch (_: ProcessDeath) {
            // The record is cleared, and the note still says that it has to be.
        }
        val cleared = AlarmEnrollment(replacedToken = "synthetic-replaced", enrollUnsettled = true)
        assertEquals(cleared, store.read())
        val next = harness(store, headless = { credential }, gate = files.gate())
        assertTrue(next.coordinator.refreshFromWorker())
        assertEquals(cleared, store.read())
        assertFalse(files.gate().pending)
    }

    @Test
    fun anOptOutThatAlsoOwesAWithdrawalStillOwesItAfterARestart() = runTest {
        val store = RefusingStore(MemoryAlarmEnrollmentStore())
        val files = GateFiles()
        val before = harness(store, gate = files.gate())
        before.arm()
        var withdrawals = 0
        before.coordinator.withdrawPresence = { withdrawals++; false }
        store.refuse = true
        before.coordinator.onToggle(false, fineGranted = true, backgroundGranted = true)
        advanceUntilIdle()
        assertEquals(1, withdrawals)
        // Before the next process learns its token, the person turns it off once more.
        harness(store, gate = files.gate()).coordinator.onToggle(false, fineGranted = true, backgroundGranted = true)

        store.refuse = false
        val next = harness(store, gate = files.gate())
        next.coordinator.withdrawPresence = { withdrawals++; true }
        next.coordinator.onForeground()
        assertEquals(AlarmEnrollment(withdrawPending = true), store.read())
        next.coordinator.onAccess(true, credential, paired = true, account = account)
        advanceUntilIdle()
        assertEquals(2, withdrawals)
        assertEquals(AlarmEnrollment(), store.read())
    }

    @Test
    fun aSignOutClearsEverythingWhetherAnOptOutCameBeforeOrAfterIt() = runTest {
        for (signOutFirst in listOf(false, true)) {
            val store = RefusingStore(enrolledStore(AlarmPlace.Away))
            store.update { it.copy(refusedToken = "synthetic-refused") }
            store.refuse = true
            val files = GateFiles()
            val before = harness(store, gate = files.gate())
            // Hestia still has to forget a token that carries presence.
            before.coordinator.onAccess(true, credential, paired = true)
            val optOut = { before.coordinator.onToggle(false, fineGranted = true, backgroundGranted = true) }
            if (signOutFirst) {
                before.coordinator.clearEnrollment()
                optOut()
            } else {
                optOut()
                files.disk.refuse(DiskStep.Write) { it == files.markers[1] }
                before.coordinator.clearEnrollment()
                files.disk.heal()
            }
            assertEquals("synthetic-refused", store.read().refusedToken)

            store.refuse = false
            assertTrue(harness(store, gate = files.gate()).coordinator.refreshFromWorker())
            assertEquals("sign-out first: $signOutFirst", AlarmEnrollment(), store.read())
        }
    }

    @Test
    fun aSignOutThatDiedAfterItsNoteStillForgetsWhatHestiaSaidAboutTheToken() = runTest {
        val store = enrolledStore(AlarmPlace.Away)
        val files = GateFiles()
        files.gate().apply { unrecognizedToken = "synthetic-unrecognized" }.record(AlarmClearIntent.Clear)
        assertTrue(harness(store, gate = files.gate()).coordinator.refreshFromWorker())
        assertEquals(AlarmEnrollment(), store.read())
        assertNull(files.gate().unrecognizedToken)
    }

    @Test
    fun noOrdinaryChangeFinishesAClearThatIsStillOwed() = runTest {
        val store = RefusingStore(enrolledStore(AlarmPlace.Away)).apply { refuse = true }
        val files = GateFiles()
        val harness = harness(store, gate = files.gate())
        harness.coordinator.clearEnrollment()
        harness.arm()
        harness.coordinator.onReportingWithdrawn(credential)
        harness.coordinator.onUnpairAbandoned()
        assertTrue(files.gate().pending)
        assertFalse(harness.coordinator.onUnpairing())
        assertEquals(home, store.read().home)

        // Turning it on again starts from a cleared record.
        store.refuse = false
        harness.coordinator.onToggle(true, fineGranted = true, backgroundGranted = true)
        assertFalse(files.gate().pending)
        assertTrue(store.read().reporting)
        assertNull(store.read().home)
        assertNull(store.read().lastPlace)
    }

    @Test
    fun aRecordWhoseKeyIsLockedIsLeftAloneAndADamagedOneIsReplaced() {
        val file = File(folder.root, "home")
        val staging = File(folder.root, "home.tmp")
        val cipher = object : AlarmHomeCipher {
            var locked = false
            override fun encrypt(plain: ByteArray) = plain.map { (it.toInt() xor 0x5a).toByte() }.toByteArray()
            override fun decrypt(sealed: ByteArray) = encrypt(sealed)
            override fun open(sealed: ByteArray) =
                if (locked) DurableRead.Unavailable else if (sealed.size < 8) DurableRead.Corrupt else super.open(sealed)
        }
        val disk = FaultyDisk()
        fun vault() = AlarmHomeVault(file, staging, cipher, disk)
        val enrolled = AlarmEnrollment(reporting = true, home = home, homeId = "synthetic-home")
        assertTrue(vault().update { enrolled })
        val bytes = file.readBytes()
        for (obstruct in listOf({ cipher.locked = true }, { disk.refuse(DiskStep.Read) { it == file } })) {
            obstruct()
            val blocked = vault()
            assertNull(blocked.readOrNull())
            assertEquals(AlarmEnrollment(), blocked.read())
            assertFalse(blocked.update { AlarmEnrollment() })
            assertTrue(bytes.contentEquals(file.readBytes()))
            cipher.locked = false
            disk.heal()
            // The same instance reads it once it can.
            assertTrue(blocked.readOrNull() != null)
            assertEquals(enrolled, blocked.read())
        }

        // A write that was staged but never published is the record only where no other is left.
        assertTrue(file.renameTo(staging))
        assertEquals(enrolled, vault().read())
        assertTrue(vault().update { AlarmEnrollment() })
        assertFalse(file.exists() || staging.exists())
        assertTrue(vault().readOrNull() != null)

        // An unconfirmed write is read back, and a refused one leaves nothing behind.
        val writing = vault()
        disk.once(DiskFault.Unconfirmed, DiskStep.Write) { it == file }
        assertFalse(writing.update { enrolled })
        assertEquals(enrolled, writing.read())

        file.writeBytes(ByteArray(4))
        val damaged = vault()
        assertTrue(damaged.readOrNull() != null)
        // An attempt that it may have noted is not taken for finished.
        assertEquals(AlarmEnrollment(enrollUnsettled = true), damaged.read())
        assertTrue(damaged.update { it.copy(reporting = true) })
        assertEquals(AlarmEnrollment(reporting = true, enrollUnsettled = true), vault().read())
    }

    @Test
    fun onlyAUsableKeyProvesARecordDamaged() {
        val secret = javax.crypto.spec.SecretKeySpec(ByteArray(32) { 5 }, "AES")
        var locked = false
        val cipher = KeystoreAlarmHomeCipher { if (locked) throw java.security.KeyStoreException("Synthetic lock") else secret }
        val sealed = cipher.encrypt("not an enrollment".encodeToByteArray())
        val changed = sealed.copyOf().also { it[it.size - 1] = (it.last() + 1).toByte() }
        for (damaged in listOf(ByteArray(0), sealed.copyOf(20), changed)) {
            assertEquals(DurableRead.Corrupt, cipher.open(damaged))
            locked = true
            assertEquals(DurableRead.Unavailable, cipher.open(damaged))
            locked = false
        }

        // Sealed properly, yet not a record this version can read: it is damaged as well, and replaceable.
        val file = File(folder.root, "undecodable").apply { writeBytes(sealed) }
        val disk = FaultyDisk()
        val vault = AlarmHomeVault(file, File(folder.root, "undecodable.tmp"), cipher, disk)
        assertEquals(AlarmEnrollment(enrollUnsettled = true), vault.read())
        // With storage failing altogether the old bytes stay, and so does what they mean.
        disk.refuse(DiskStep.Write, DiskStep.Remove) { true }
        assertFalse(vault.update { AlarmEnrollment(reporting = true) })
        assertTrue(sealed.contentEquals(file.readBytes()))
        assertEquals(AlarmEnrollment(enrollUnsettled = true), vault.read())
    }

    @Test
    fun aFailedHomeSaveShowsHomeFailedAndRegistersNothing() = runTest {
        val store = RefusingStore(MemoryAlarmEnrollmentStore())
        val harness = harness(store)
        var enrolled = 0
        harness.coordinator.enrollPresence = { enrolled++; AlarmEnrollOutcome.Installed }
        harness.coordinator.onAccess(true, null, paired = true, account = account)
        harness.coordinator.onToggle(true, fineGranted = true, backgroundGranted = true)
        store.refuse = true

        harness.coordinator.setHomeHere()
        advanceUntilIdle()
        assertTrue(harness.coordinator.ui.value.homeFailed)
        assertFalse(harness.coordinator.ui.value.homeSaved)
        assertFalse(harness.coordinator.ui.value.savingHome)
        assertNull(store.read().home)
        assertNull(harness.geofence.installed)
        assertEquals(0, harness.geofence.replacements)
        assertEquals(0, harness.scheduler.ensured)
        assertEquals(0, enrolled)
        // While no home is stored, a later reconcile keeps the failure visible.
        harness.coordinator.onAccess(true, null, paired = true, account = account)
        assertTrue(harness.coordinator.ui.value.homeFailed)

        // When a previous home is already stored, a failed save at a new place reports failure once
        // without registering the unsaved location, and the next reconcile clears it.
        val otherHome = checkNotNull(AlarmHome.of(12.0, 22.0))
        val located = CompletableDeferred<AlarmHome?>()
        val withOldHome = RefusingStore(enrolledStore())
        val moved = harness(withOldHome, locator = AlarmLocator { located.await() })
        moved.coordinator.onAccess(true, credential, paired = true, account = account)
        assertEquals(1, moved.geofence.replacements)
        assertEquals(home, moved.geofence.installed)

        moved.coordinator.setHomeHere()
        withOldHome.readable = false
        located.complete(otherHome)
        advanceUntilIdle()
        assertTrue(moved.coordinator.ui.value.homeFailed)
        assertEquals(1, moved.geofence.replacements)
        assertEquals(home, withOldHome.read().home)

        withOldHome.readable = true
        withOldHome.refuse = true
        val second = CompletableDeferred<AlarmHome?>()
        val refusing = harness(withOldHome, locator = AlarmLocator { second.await() })
        refusing.coordinator.onAccess(true, credential, paired = true, account = account)
        assertEquals(1, refusing.geofence.replacements)
        refusing.coordinator.setHomeHere()
        second.complete(otherHome)
        advanceUntilIdle()
        assertTrue(refusing.coordinator.ui.value.homeFailed)
        assertTrue(refusing.coordinator.ui.value.homeSaved)
        assertEquals(1, refusing.geofence.replacements)
        assertEquals(home, withOldHome.read().home)
        refusing.coordinator.onAccess(true, credential, paired = true, account = account)
        assertFalse(refusing.coordinator.ui.value.homeFailed)
    }

    @Test
    fun anUnconfirmedHomeSaveThatLandedRegistersTheNewFenceWithoutFailure() = runTest {
        val file = File(folder.root, "unconfirmed-home")
        val staging = File(folder.root, "unconfirmed-home.tmp")
        val cipher = object : AlarmHomeCipher {
            override fun encrypt(plain: ByteArray) = plain.map { (it.toInt() xor 0x5a).toByte() }.toByteArray()
            override fun decrypt(sealed: ByteArray) = encrypt(sealed)
        }
        val disk = FaultyDisk()
        val vault = AlarmHomeVault(file, staging, cipher, disk)
        val newHome = checkNotNull(AlarmHome.of(12.0, 22.0))
        var nextHome = home
        val harness = harness(vault, locator = AlarmLocator { nextHome })
        harness.coordinator.onAccess(true, credential, paired = true, account = account)
        harness.coordinator.onToggle(true, fineGranted = true, backgroundGranted = true)
        harness.coordinator.setHomeHere()
        advanceUntilIdle()
        assertEquals(home, harness.geofence.installed)
        assertEquals(1, harness.geofence.replacements)
        assertTrue(vault.read().enrollAsked)

        nextHome = newHome
        disk.once(DiskFault.Unconfirmed, DiskStep.Write) { it == file }
        harness.coordinator.setHomeHere()
        advanceUntilIdle()
        assertFalse(harness.coordinator.ui.value.homeFailed)
        assertTrue(harness.coordinator.ui.value.homeSaved)
        assertEquals(newHome, vault.read().home)
        assertEquals(newHome, harness.geofence.installed)
        assertEquals(vault.read().homeId, harness.geofence.requestId)
        assertEquals(2, harness.geofence.replacements)
    }

    @Test
    fun aCancelledVaultReadKeepsTheHeldCredential() = runTest {
        val held = CompletableDeferred<Unit>()
        var calls = 0
        val harness = harness(
            enrolledStore(),
            headless = {
                if (++calls == 1) {
                    credential
                } else {
                    held.await()
                    credential
                }
            },
        )
        assertTrue(harness.coordinator.refreshFromWorker())
        assertEquals(1, calls)
        harness.coordinator.onPlace(AlarmPlace.Away, listOf("synthetic-home"))

        val second = launch { harness.coordinator.recoverGeofence(replace = false) }
        runCurrent()
        assertEquals(2, calls)
        second.cancel()
        runCurrent()
        held.complete(Unit)

        // If credential was restored, onForeground sends immediately without calling headlessCredential() again.
        harness.coordinator.onForeground()
        runCurrent()
        assertEquals(2, calls)
        assertEquals(1, harness.requests.size)
        assertTrue(harness.coordinator.ui.value.reporting)
    }

    @Test
    fun aCancelledVaultReadDoesNotRestoreAfterConcurrentStateChange() = runTest {
        // Case 1: unpairing completes during the suspended read.
        run {
            val held = CompletableDeferred<Unit>()
            var calls = 0
            val harness = harness(
                enrolledStore(),
                headless = { if (++calls == 1) credential else { held.await(); credential } },
            )
            assertTrue(harness.coordinator.refreshFromWorker())
            val second = launch { harness.coordinator.recoverGeofence(replace = false) }
            runCurrent()
            harness.coordinator.onUnpaired()
            second.cancel()
            runCurrent()
            held.complete(Unit)
            assertEquals(AlarmRepair.Pair, harness.coordinator.ui.value.repair)
            harness.coordinator.onPlace(AlarmPlace.Away, listOf("synthetic-home"))
            harness.coordinator.onForeground()
            runCurrent()
            assertEquals(0, harness.requests.size)
        }

        // Case 2: onReportingWithdrawn arrives for the held credential during the suspended read.
        run {
            val held = CompletableDeferred<Unit>()
            var calls = 0
            val harness = harness(
                enrolledStore(),
                headless = { if (++calls == 1) credential else { held.await(); credential } },
            )
            assertTrue(harness.coordinator.refreshFromWorker())
            val second = launch { harness.coordinator.recoverGeofence(replace = false) }
            runCurrent()
            harness.coordinator.onReportingWithdrawn(credential)
            second.cancel()
            runCurrent()
            held.complete(Unit)
            assertEquals(AlarmRepair.PairAgain, harness.coordinator.ui.value.repair)
            assertFalse(harness.coordinator.ui.value.reporting)
            harness.coordinator.onPlace(AlarmPlace.Away, listOf("synthetic-home"))
            harness.coordinator.onForeground()
            runCurrent()
            assertEquals(0, harness.requests.size)
        }

        // Case 3: account switches and session ends during the suspended read.
        run {
            val otherAccount = alarmAccountKey(origin, "synthetic-other")
            val held = CompletableDeferred<Unit>()
            var calls = 0
            val harness = harness(
                enrolledStore(),
                headless = { if (++calls == 1) credential else { held.await(); credential } },
            )
            assertTrue(harness.coordinator.refreshFromWorker())
            val second = launch { harness.coordinator.recoverGeofence(replace = false) }
            runCurrent()
            harness.coordinator.onAccess(true, null, paired = false, account = otherAccount)
            harness.coordinator.onToggle(true, fineGranted = true, backgroundGranted = true)
            harness.coordinator.setHomeHere()
            runCurrent()
            harness.coordinator.onSessionEnded()
            second.cancel()
            runCurrent()
            held.complete(Unit)
            assertEquals(AlarmRepair.Pair, harness.coordinator.ui.value.repair)
            harness.coordinator.onPlace(AlarmPlace.Away, listOfNotNull(harness.store.read().homeId))
            harness.coordinator.onForeground()
            runCurrent()
            assertEquals(0, harness.requests.size)
        }

        // Case 4: a newer read finishes with a missing token before the older read is cancelled.
        run {
            val firstHeld = CompletableDeferred<Unit>()
            var calls = 0
            val harness = harness(
                enrolledStore(),
                headless = {
                    when (++calls) {
                        1 -> credential
                        2 -> {
                            firstHeld.await()
                            credential
                        }
                        else -> null
                    }
                },
            )
            assertTrue(harness.coordinator.refreshFromWorker())
            val first = launch { harness.coordinator.recoverGeofence(replace = false) }
            runCurrent()
            assertTrue(harness.coordinator.recoverGeofence(replace = false))
            first.cancel()
            runCurrent()
            firstHeld.complete(Unit)
            assertEquals(3, calls)
            harness.coordinator.onPlace(AlarmPlace.Away, listOf("synthetic-home"))
            harness.coordinator.onForeground()
            runCurrent()
            assertEquals(4, calls)
            assertEquals(0, harness.requests.size)
        }

        // Case 5: a cold read with no held credential is cancelled (previous == null).
        run {
            val held = CompletableDeferred<Unit>()
            var calls = 0
            val harness = harness(enrolledStore(), headless = { calls++; held.await(); credential })
            val first = launch { harness.coordinator.recoverGeofence(replace = false) }
            runCurrent()
            first.cancel()
            runCurrent()
            harness.coordinator.onPlace(AlarmPlace.Away, listOf("synthetic-home"))
            harness.coordinator.onForeground()
            runCurrent()
            assertEquals(2, calls)
            assertEquals(0, harness.requests.size)
            held.complete(Unit)
        }

        // Case 6: another writer changes or breaks the enrollment record while the read is suspended.
        val mutations: List<(AlarmEnrollment) -> AlarmEnrollment> = listOf(
            { it.copy(reporting = false) },
            { it.copy(home = null) },
            { it.copy(unpairing = true) },
            { it.copy(account = alarmAccountKey(origin, "synthetic-other")) },
        )
        for (mutate in mutations) {
            val held = CompletableDeferred<Unit>()
            var calls = 0
            val store = enrolledStore()
            val harness = harness(store, headless = { if (++calls == 1) credential else { held.await(); credential } })
            assertTrue(harness.coordinator.refreshFromWorker())
            val second = launch { harness.coordinator.recoverGeofence(replace = false) }
            runCurrent()
            store.update(mutate)
            second.cancel()
            runCurrent()
            harness.coordinator.onPlace(AlarmPlace.Away, listOf("synthetic-home"))
            harness.coordinator.onForeground()
            runCurrent()
            assertEquals(0, harness.requests.size)
            held.complete(Unit)
        }

        // Case 7: the record becomes unreadable while the read is suspended.
        run {
            val held = CompletableDeferred<Unit>()
            var calls = 0
            val store = RefusingStore(enrolledStore())
            val harness = harness(store, headless = { if (++calls == 1) credential else { held.await(); credential } })
            assertTrue(harness.coordinator.refreshFromWorker())
            val second = launch { harness.coordinator.recoverGeofence(replace = false) }
            runCurrent()
            store.readable = false
            second.cancel()
            runCurrent()
            store.readable = true
            harness.coordinator.onPlace(AlarmPlace.Away, listOf("synthetic-home"))
            harness.coordinator.onForeground()
            runCurrent()
            assertEquals(3, calls)
            assertEquals(0, harness.requests.size)
            held.complete(Unit)
        }
    }

    @Test
    fun aSignOutWhoseRecordCannotBeWrittenStillClearsTheUnrecognizedTokenDigest() = runTest {
        val digest = alarmAccountKey(origin, credential.token)
        val gate = MemoryAlarmClearGate().apply { unrecognizedToken = digest }
        val store = RefusingStore(enrolledStore())
        val harness = harness(store, gate = gate)
        store.refuse = true

        harness.coordinator.clearEnrollment(AlarmClearIntent.Clear)
        assertNull(gate.unrecognizedToken)

        // When neither clearGate.record nor store.update persists the clear, keep unrecognizedToken intact.
        val failingGate = object : AlarmClearGate {
            var pendingFlag = false
            override val pending: Boolean get() = pendingFlag
            override val lostFence: String? = null
            override var unrecognizedToken: String? = digest
            override fun recordLostFence(id: String?): Boolean = false
            override fun record(pending: Boolean): Boolean {
                if (!pending) pendingFlag = false
                return false
            }
        }
        val failingStore = RefusingStore(enrolledStore()).apply { refuse = true }
        val failingHarness = harness(failingStore, gate = failingGate)
        failingHarness.coordinator.clearEnrollment(AlarmClearIntent.Clear)
        assertEquals(digest, failingGate.unrecognizedToken)

        // Once the record write succeeds via finishClear(), unrecognizedToken is cleared.
        failingStore.refuse = false
        failingHarness.coordinator.clearEnrollment(AlarmClearIntent.Clear)
        assertNull(failingGate.unrecognizedToken)
    }

    @Test
    fun publishJudgesRefusalByRefusalCountsRatherThanAnyStoredDigest() = runTest {
        val old = alarmAccountKey(origin, "hdt1.synthetic-old")
        val backing = enrolledStore().apply { update { it.copy(refusedToken = old) } }
        val store = RefusingStore(backing).apply { refuse = true }
        val harness = harness(store)

        // With a different valid token in memory, the stale refusedToken on disk must not mark reporting false.
        harness.coordinator.onAccess(true, credential, paired = true, account = account)
        assertTrue(harness.coordinator.ui.value.reporting)
        assertEquals(AlarmRepair.None, harness.coordinator.ui.value.repair)

        // When the stored refusal matches the held credential (e.g. written by another process), reporting is false.
        backing.update { it.copy(refusedToken = alarmAccountKey(origin, credential.token)) }
        harness.coordinator.onRationaleContinue()
        assertFalse(harness.coordinator.ui.value.reporting)

        // With no token in memory and a stored refusal, reporting is false.
        backing.update { it.copy(refusedToken = old) }
        harness.coordinator.onAccess(true, null, paired = false, account = account)
        assertFalse(harness.coordinator.ui.value.reporting)
    }

    @Test
    fun aColdCrossingWakeWithAStaleRefusalAdoptsTheNewTokenAndDelivers() = runTest {
        val old = alarmAccountKey(origin, "hdt1.synthetic-old")
        val store = enrolledStore().apply { update { it.copy(refusedToken = old, homeId = "synthetic-home") } }
        val harness = harness(store, headless = { credential })

        harness.coordinator.onTransition(AlarmPlace.Away, listOf("synthetic-home"))

        assertEquals(AlarmPlace.Away, store.read().lastPlace)
        assertTrue(store.read().undelivered)
        assertNull(store.read().refusedToken)
        assertEquals(1, harness.scheduler.delivered)
    }

    @Test
    fun rememberedExpiryIsClearedWhenNewValidTokenIsInstalled() = runTest {
        val store = enrolledStore()
        val harness = harness(store, reporter = { _, _, _ -> AlarmReportResult.DeviceExpired })
        val fresh = AlarmReporterCredential(origin, "hdt1.synthetic-fresh-after-expiry", account)

        harness.coordinator.onAccess(true, credential, paired = true, account = account)
        harness.coordinator.onPlace(AlarmPlace.Away)
        assertTrue(harness.coordinator.refreshFromWorker())
        assertEquals(AlarmRepair.Expired, harness.coordinator.ui.value.repair)

        // An answer without a credential or confirmed missing state does not clear remembered expiry.
        harness.coordinator.onAccess(
            true, null, paired = false, account = account, deviceExpired = false, credentialMissing = false,
        )
        harness.coordinator.onAccess(true, credential, paired = true, account = account, deviceExpired = false)
        assertEquals(AlarmRepair.Expired, harness.coordinator.ui.value.repair)

        // Pairing a new live token clears remembered expiry, even if the vault then becomes unreadable.
        harness.coordinator.onAccess(true, fresh, paired = true, account = account, deviceExpired = false)
        assertEquals(AlarmRepair.None, harness.coordinator.ui.value.repair)
        harness.coordinator.onAccess(
            true, null, paired = false, account = account, deviceExpired = false, credentialUnreadable = true,
        )
        assertEquals(AlarmRepair.None, harness.coordinator.ui.value.repair)
        harness.coordinator.onAccess(true, credential, paired = true, account = account, deviceExpired = false)
        assertEquals(AlarmRepair.None, harness.coordinator.ui.value.repair)
    }

    @Test
    fun accessHeldWhileRecordUnreadableIsClearedAndNotReplayedAfterSignOut() = runTest {
        val backing = enrolledStore()
        val store = RefusingStore(backing).apply { readable = false }
        val harness = harness(store)

        harness.coordinator.onAccess(true, credential, paired = true, grantKnown = true, account = account)
        assertTrue(harness.coordinator.clearEnrollment(AlarmClearIntent.Clear))

        store.readable = true
        harness.coordinator.onTransition(AlarmPlace.Home, listOf("synthetic-home"))
        assertFalse(backing.read().reporting)
        assertNull(backing.read().home)
        assertEquals(0, harness.requests.size)
    }

    @Test
    fun pairAgainShownOnRemovedPhoneWithUnreadableRecord() = runTest {
        val backing = enrolledStore().apply {
            update { it.copy(refusedToken = alarmAccountKey(origin, credential.token)) }
        }
        val harness = harness(backing)
        harness.coordinator.onAccess(
            true, credential, paired = true, grantKnown = true, account = account, credentialUnreadable = true,
        )
        assertEquals(AlarmRepair.PairAgain, harness.coordinator.ui.value.repair)
        assertFalse(harness.coordinator.ui.value.reporting)
    }

    /** The files of a real clear gate, which one process after another opens. */
    private inner class GateFiles {
        private val directory = folder.newFolder()
        val disk = FaultyDisk()
        val markers = listOf(File(directory, "marker"), File(directory, "independent/intent"))
        fun gate() = PersistentAlarmClearGate(
            markers[0], markers[1], File(directory, "state/state"), File(directory, "preferences/legacy.xml"), disk = disk,
        )
    }

    private fun TestScope.harness(
        store: AlarmEnrollmentStore = MemoryAlarmEnrollmentStore(),
        headless: suspend () -> AlarmReporterCredential? = { null },
        granted: Boolean = true,
        reporter: AlarmPresenceReporter? = null,
        bootCount: () -> Int? = { null },
        markExpired: suspend (AlarmReporterCredential) -> Unit = {},
        gate: AlarmClearGate = MemoryAlarmClearGate(),
        locator: AlarmLocator = AlarmLocator { home },
    ): Harness {
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        return Harness(scope, store, headless, granted, reporter, bootCount, markExpired, gate, locator)
    }

    /** A store whose next write can be refused, like a Keystore or disk failure in [AlarmHomeVault]. */
    private class RefusingStore(private val inner: AlarmEnrollmentStore) : AlarmEnrollmentStore {
        var refuse = false
        /** The Keystore fails for a write and for the read after it. */
        var breakOnWrite = false
        var readable = true
        /** Only this read from now fails, like a Keystore that recovers at once. 0 for none. */
        var failRead = 0
        /** What is stored, for the test to look at. */
        override fun read(): AlarmEnrollment = inner.read()
        override fun readOrNull(): AlarmEnrollment? {
            val fails = failRead > 0 && --failRead == 0
            return if (readable && !fails) inner.read() else null
        }
        override fun update(block: (AlarmEnrollment) -> AlarmEnrollment): Boolean =
            if (breakOnWrite) false.also { readable = false } else if (refuse) false else inner.update(block)
    }

    /** What a previous process left: opted in, home saved, possibly a last place. */
    private fun enrolledStore(place: AlarmPlace? = null) = MemoryAlarmEnrollmentStore().apply {
        update { AlarmEnrollment(reporting = true, home = home, lastPlace = place, homeId = "synthetic-home", account = account) }
    }

    private fun authorization(session: HestiaSession, installation: List<String>?): HestiaDeviceAuthorization {
        val body = buildJsonObject {
            put("user", session.user)
            if (installation == null) {
                put("installation_permissions", JsonPrimitive("nope"))
            } else {
                put("installation_permissions", JsonArray(installation.map(::JsonPrimitive)))
            }
            put("own_budget", buildJsonObject {
                put("can_view", true)
                put("can_use_receipts", true)
                put("can_manage_devices", true)
                put("permissions", JsonArray(listOf(JsonPrimitive("budget.view"), JsonPrimitive("budget.receipts.add"))))
            })
            put("delegated_receipts", JsonNull)
            put("household_available", false)
        }
        return HestiaDeviceAuthorization.decode(session, body, budgetReadAdvertised = true)
    }

    private inner class Harness(
        scope: CoroutineScope,
        val store: AlarmEnrollmentStore = MemoryAlarmEnrollmentStore(),
        headless: suspend () -> AlarmReporterCredential? = { null },
        granted: Boolean = true,
        reporter: AlarmPresenceReporter? = null,
        bootCount: () -> Int? = { null },
        markExpired: suspend (AlarmReporterCredential) -> Unit = {},
        gate: AlarmClearGate = MemoryAlarmClearGate(),
        locator: AlarmLocator = AlarmLocator { home },
    ) {
        val requests = mutableListOf<HestiaRequest>()
        val statuses = ArrayDeque<Int>()
        var errorCode: String? = null
        val geofence = FakeGeofence()
        val scheduler = FakeScheduler()
        val coordinator = AlarmPresenceCoordinator(
            store = store,
            geofence = geofence,
            scheduler = scheduler,
            locator = locator,
            reporter = reporter ?: HestiaAlarmPresenceApi(HestiaTransport { request ->
                requests += request
                val status = statuses.pollFirst() ?: 200
                val state = Json.parseToJsonElement(checkNotNull(request.body)).let { (it as kotlinx.serialization.json.JsonObject)["state"] }
                HestiaResponse(
                    status,
                    errorCode?.takeIf { status != 200 }?.let { """{"ok":false,"error":"$it"}""" }
                        ?: """{"ok":true,"device_id":"synthetic","state":${state},"reported_at":1,"effective_armed":false}""",
                )
            }),
            scope = scope,
            headlessCredential = headless,
            locationGranted = { granted },
            bootCount = bootCount,
            markCredentialExpired = markExpired,
            clearGate = gate,
        )

        fun arm() {
            coordinator.onAccess(true, credential, paired = true)
            coordinator.onToggle(true, fineGranted = true, backgroundGranted = true)
            coordinator.setHomeHere()
        }

        fun bodies(): List<String> = requests.map { checkNotNull(it.body) }
    }

    private class FakeGeofence : AlarmGeofenceMonitor {
        var installed: AlarmHome? = null
        var replacements = 0
        var refuseNext = false
        var settle: ((AlarmFenceResult) -> Unit)? = null
        var requestId: String? = null
        override fun replace(home: AlarmHome, requestId: String, onSettled: (AlarmFenceResult) -> Unit): Boolean {
            replacements++
            this.requestId = requestId
            settle = onSettled
            if (refuseNext) {
                refuseNext = false
                return false
            }
            installed = home
            return true
        }
        var clears = 0
        var onClear: () -> Unit = {}
        override fun clear() {
            onClear()
            installed = null
            clears++
        }
    }

    private class FakeScheduler : AlarmRefreshScheduler {
        var ensured = 0
        var cancelled = 0
        var delivered = 0
        var reconciles = 0
        var backups = 0
        override fun backUpDelivery() { backups++ }
        override fun ensure() { ensured++ }
        override fun cancel() { cancelled++ }
        override fun deliverSoon() { delivered++ }
        var stores = true
        override suspend fun deliverSoonStored(): Boolean {
            delivered++
            enqueue()
            return stores
        }
        var enqueue: suspend () -> Unit = {}
        override suspend fun reconcileSoon() {
            reconciles++
            enqueue()
        }
    }
}
