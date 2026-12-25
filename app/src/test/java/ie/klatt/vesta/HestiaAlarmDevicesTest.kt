package ie.klatt.vesta

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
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
class HestiaAlarmDevicesTest {
    private val origin = checkNotNull(HestiaOrigin.parse("https://hestia.example.test"))
    private val session = HestiaSession(origin, "fixture-manager", "fixture-session")

    private inner class Fixture(scope: CoroutineScope) {
        val sent = mutableListOf<HestiaRequest>()
        var access: HestiaAlarmAccess? = HestiaAlarmAccess(session, true, canManageUsers = true)
        var denied = 0
        val expired = mutableListOf<HestiaSession>()
        val removedIds = mutableListOf<String>()
        val removed: Int get() = removedIds.size

        /** A reply held back for the next request to a path. */
        val held = mutableMapOf<String, CompletableDeferred<HestiaResponse>>()
        val replies = mutableMapOf<String, () -> HestiaResponse>(
            HestiaAlarmStatusPath to { HestiaResponse(200, status(armed = false)) },
            HestiaAlarmEventsPath to { HestiaResponse(200, """{"events":[],"next_cursor":null}""") },
            HestiaAlarmDevicesPath to { HestiaResponse(200, devices(Phone, Tablet)) },
            HestiaAlarmDevicesUnenrollPath to { HestiaResponse(200, removal(armed = false)) },
        )
        val alarm = HestiaAlarmStore(
            scope,
            HestiaAlarmApi { request ->
                sent += request
                held.remove(request.path)?.await() ?: checkNotNull(replies[request.path]).invoke()
            },
            currentAccess = { access },
            events = HestiaAlarmEventSource { _, _ -> flow { awaitCancellation() } },
            checks = object : HestiaAlarmChecks {
                override fun onAlarmRefused() = Unit
                override fun recheckAlarm() {
                    denied++
                }
            },
            onSessionExpired = { expired += it },
            onRemovingDevice = { id -> { removedIds += id } },
        )
        val store: HestiaAlarmDevicesStore get() = alarm.devices
        val ui: HestiaAlarmDevicesUi get() = checkNotNull(store.ui.value)

        fun count(path: String) = sent.count { it.path == path }

        fun ids() = ui.devices?.map { it.id }

        fun open() {
            alarm.open()
            store.open()
        }

        fun confirm(id: String) {
            store.requestRemoval(id)
            store.confirmRemoval()
        }
    }

    @Test
    fun theListLoadsOnOpenOnAPullAndWithALiveAlarmUpdate() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.store.open()
        assertNull(fixture.store.ui.value)

        fixture.open()
        assertTrue(fixture.ui.isLoading)
        assertNull(fixture.ui.devices)
        runCurrent()
        assertEquals(listOf("d1", "d2"), fixture.ids())
        assertFalse(fixture.ui.isLoading)
        val read = fixture.sent.single { it.path == HestiaAlarmDevicesPath }
        assertEquals("GET", read.method)
        assertEquals("0.107.0", read.contractVersion)
        assertEquals("fixture-session", read.bearerToken)

        // A live alarm update reads the list again, without a loading sign.
        fixture.alarm.refreshLive()
        runCurrent()
        assertEquals(2, fixture.count(HestiaAlarmDevicesPath))
        assertFalse(fixture.ui.isLoading)
        // Time alone does not, and neither does opening the open screen.
        advanceTimeBy(3_600_000)
        fixture.store.open()
        runCurrent()
        assertEquals(2, fixture.count(HestiaAlarmDevicesPath))
        fixture.store.refresh()
        assertTrue(fixture.ui.isLoading)
        runCurrent()
        assertEquals(3, fixture.count(HestiaAlarmDevicesPath))

        // The other reads name their own contract.
        val others = fixture.sent.filter { it.path != HestiaAlarmDevicesPath }
        assertEquals(
            setOf(HestiaAlarmStatusPath to "0.104.0", HestiaAlarmEventsPath to "0.103.0"),
            others.map { it.path to it.contractVersion }.toSet(),
        )
    }

    @Test
    fun anAccountThatCannotControlTheAlarmOpensNothing() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.access = HestiaAlarmAccess(session, false, canManageUsers = true)
        fixture.open()
        runCurrent()
        assertNotNull(fixture.alarm.ui.value)
        assertNull(fixture.store.ui.value)
        assertEquals(0, fixture.count(HestiaAlarmDevicesPath))
    }

    @Test
    fun failedReadsAreShownAndCanBeTriedAgain() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.replies[HestiaAlarmDevicesPath] = { HestiaResponse(503, """{"ok":false,"error":"alarm_unavailable"}""") }
        fixture.open()
        runCurrent()
        assertNull(fixture.ui.devices)
        assertFalse(fixture.ui.isLoading)
        assertEquals(HestiaAlarmDevicesFailure.Load, fixture.ui.failure)
        assertTrue(fixture.ui.canRetry)

        fixture.replies[HestiaAlarmDevicesPath] = { throw HestiaFailure(HestiaFailureKind.Network) }
        fixture.store.refresh()
        assertNull(fixture.ui.failure)
        runCurrent()
        assertEquals(HestiaAlarmDevicesFailure.Load, fixture.ui.failure)

        fixture.replies[HestiaAlarmDevicesPath] = { HestiaResponse(429) }
        fixture.store.refresh()
        runCurrent()
        assertEquals(HestiaAlarmDevicesFailure.RateLimited, fixture.ui.failure)
        assertTrue(fixture.ui.canRetry)

        fixture.replies[HestiaAlarmDevicesPath] = { HestiaResponse(200, devices()) }
        fixture.store.refresh()
        runCurrent()
        assertEquals(emptyList<String>(), fixture.ids())
        assertNull(fixture.ui.failure)
        assertEquals(0, fixture.denied)
    }

    @Test
    fun anOlderServerIsUnsupportedAndTheAlarmScreenStaysAsItWas() = runTest {
        val older = listOf(
            HestiaResponse(404),
            HestiaResponse(404, """{"ok":false,"error":"not_found"}"""),
            HestiaResponse(400, """{"ok":false,"error":"contract_version_invalid"}"""),
            HestiaResponse(501),
        )
        older.forEach { reply ->
            val fixture = Fixture(backgroundScope)
            fixture.replies[HestiaAlarmDevicesPath] = { reply }
            fixture.open()
            runCurrent()
            assertEquals(HestiaAlarmDevicesFailure.Unsupported, fixture.ui.failure)
            assertFalse(fixture.ui.canRetry)
            assertNull(fixture.ui.devices)
            val alarm = checkNotNull(fixture.alarm.ui.value)
            assertEquals(AlarmMode.Auto, alarm.status?.mode)
            assertNull(alarm.failure)
            assertEquals(0, fixture.denied)
        }

        // A removal the server lacks says the same and removes nothing from the list.
        val fixture = Fixture(backgroundScope)
        fixture.replies[HestiaAlarmDevicesUnenrollPath] = { HestiaResponse(404) }
        fixture.open()
        runCurrent()
        fixture.confirm("d1")
        runCurrent()
        assertEquals(HestiaAlarmDevicesFailure.Unsupported, fixture.ui.failure)
        assertEquals(listOf("d1", "d2"), fixture.ids())
        assertEquals(0, fixture.removed)
    }

    @Test
    fun aRemovalAsksFirstSendsOnceAndReloadsTheListAndTheAlarmStatus() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.open()
        runCurrent()
        val statusReads = fixture.count(HestiaAlarmStatusPath)

        fixture.store.requestRemoval("d9")
        assertNull(fixture.ui.pendingRemoval)
        fixture.store.requestRemoval("d1")
        assertEquals("d1", fixture.ui.pendingRemoval?.id)
        fixture.store.cancelRemoval()
        fixture.store.confirmRemoval()
        runCurrent()
        assertNull(fixture.ui.pendingRemoval)
        assertEquals(0, fixture.count(HestiaAlarmDevicesUnenrollPath))

        val reply = CompletableDeferred<HestiaResponse>()
        fixture.held[HestiaAlarmDevicesUnenrollPath] = reply
        fixture.confirm("d1")
        // A double tap, and another device while this one is in flight, send nothing.
        fixture.store.confirmRemoval()
        fixture.confirm("d2")
        runCurrent()
        assertEquals(1, fixture.count(HestiaAlarmDevicesUnenrollPath))
        assertEquals("d1", fixture.ui.removing)
        assertNull(fixture.ui.pendingRemoval)
        val post = fixture.sent.single { it.path == HestiaAlarmDevicesUnenrollPath }
        assertEquals("POST", post.method)
        assertEquals("""{"device_id":"d1"}""", post.body)
        assertEquals("0.94.0", post.contractVersion)
        assertEquals("fixture-session", post.bearerToken)

        fixture.replies[HestiaAlarmDevicesPath] = { HestiaResponse(200, devices(Tablet)) }
        reply.complete(HestiaResponse(200, removal(armed = false)))
        runCurrent()
        assertNull(fixture.ui.removing)
        assertFalse(fixture.ui.nowArmed)
        assertEquals(listOf("d2"), fixture.ids())
        assertEquals(2, fixture.count(HestiaAlarmDevicesPath))
        assertEquals(statusReads + 1, fixture.count(HestiaAlarmStatusPath))
        assertEquals(listOf("d1"), fixture.removedIds)

        // The next removal can start.
        fixture.confirm("d2")
        runCurrent()
        assertEquals(2, fixture.count(HestiaAlarmDevicesUnenrollPath))
    }

    @Test
    fun aRemovalThatArmsTheAlarmSaysSo() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.open()
        runCurrent()
        fixture.replies[HestiaAlarmDevicesUnenrollPath] = { HestiaResponse(200, removal(armed = true)) }
        fixture.replies[HestiaAlarmStatusPath] = { HestiaResponse(200, status(armed = true)) }
        fixture.confirm("d1")
        runCurrent()
        assertTrue(fixture.ui.nowArmed)
        assertNull(fixture.ui.failure)
        assertEquals(true, fixture.alarm.ui.value?.status?.effectiveArmed)
        fixture.store.refresh()
        assertFalse(fixture.ui.nowArmed)
    }

    @Test
    fun aDeviceAlreadyGoneReloadsAndOtherRefusalsAreShown() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.open()
        runCurrent()

        fixture.replies[HestiaAlarmDevicesUnenrollPath] = { HestiaResponse(404, """{"ok":false,"error":"alarm_device_missing"}""") }
        fixture.replies[HestiaAlarmDevicesPath] = { HestiaResponse(200, devices(Tablet)) }
        fixture.confirm("d1")
        runCurrent()
        assertFalse(fixture.ui.nowArmed)
        assertNull(fixture.ui.failure)
        assertEquals(listOf("d2"), fixture.ids())
        assertEquals(0, fixture.removed)

        val reads = fixture.count(HestiaAlarmDevicesPath)
        val refusals = listOf(
            { HestiaResponse(429, """{"ok":false,"error":"alarm_rate_limited"}""") } to HestiaAlarmDevicesFailure.RateLimited,
            { HestiaResponse(503, """{"ok":false,"error":"alarm_unavailable"}""") } to HestiaAlarmDevicesFailure.Remove,
            { throw HestiaFailure(HestiaFailureKind.Network) } to HestiaAlarmDevicesFailure.Remove,
            { HestiaResponse(400, """{"ok":false,"error":"alarm_invalid_request"}""") } to HestiaAlarmDevicesFailure.Remove,
            { HestiaResponse(200, """{"ok":false}""") } to HestiaAlarmDevicesFailure.Remove,
        )
        refusals.forEach { (reply, failure) ->
            fixture.replies[HestiaAlarmDevicesUnenrollPath] = reply
            fixture.confirm("d2")
            runCurrent()
            assertEquals(failure, fixture.ui.failure)
            assertNull(fixture.ui.removing)
            assertFalse(fixture.ui.nowArmed)
        }
        // Nothing was removed: the list is kept as it is, and the device can be tried again.
        assertEquals(listOf("d2"), fixture.ids())
        assertEquals(reads, fixture.count(HestiaAlarmDevicesPath))
        assertEquals(0, fixture.removed)
        assertEquals(0, fixture.denied)
    }

    @Test
    fun aForbiddenCallSaysSoAndChecksAccessAgain() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.open()
        runCurrent()
        fixture.replies[HestiaAlarmDevicesUnenrollPath] = { HestiaResponse(403, """{"ok":false,"error":"auth_forbidden"}""") }
        fixture.confirm("d1")
        runCurrent()
        assertEquals(HestiaAlarmDevicesUi(failure = HestiaAlarmDevicesFailure.Forbidden), fixture.ui)
        assertFalse(fixture.ui.canRetry)
        assertEquals(1, fixture.denied)
        assertNotNull(fixture.alarm.ui.value)

        fixture.replies[HestiaAlarmDevicesPath] = { HestiaResponse(403) }
        fixture.store.refresh()
        runCurrent()
        assertEquals(HestiaAlarmDevicesFailure.Forbidden, fixture.ui.failure)
        assertEquals(2, fixture.denied)

        // The check found alarm.control gone: the screen keeps the notice and has nothing left to act on.
        val reads = fixture.count(HestiaAlarmDevicesPath)
        fixture.access = HestiaAlarmAccess(session, false, canManageUsers = true)
        fixture.alarm.bind()
        assertEquals(HestiaAlarmDevicesUi(failure = HestiaAlarmDevicesFailure.Forbidden), fixture.ui)
        fixture.store.refresh()
        fixture.confirm("d1")
        runCurrent()
        assertEquals(reads, fixture.count(HestiaAlarmDevicesPath))
        assertEquals(1, fixture.count(HestiaAlarmDevicesUnenrollPath))
        assertEquals(false, fixture.alarm.ui.value?.canControl)
    }

    @Test
    fun aRefusedSessionClosesBothScreensAndExpires() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.replies[HestiaAlarmDevicesPath] = { HestiaResponse(401) }
        fixture.open()
        runCurrent()
        assertNull(fixture.store.ui.value)
        assertNull(fixture.alarm.ui.value)
        assertEquals(listOf(session), fixture.expired)

        fixture.replies[HestiaAlarmDevicesPath] = { HestiaResponse(200, devices(Phone)) }
        fixture.replies[HestiaAlarmDevicesUnenrollPath] = { HestiaResponse(401, """{"ok":false,"error":"auth_unauthenticated"}""") }
        fixture.open()
        runCurrent()
        fixture.confirm("d1")
        runCurrent()
        assertNull(fixture.store.ui.value)
        assertNull(fixture.alarm.ui.value)
        assertEquals(listOf(session, session), fixture.expired)
        assertEquals(0, fixture.denied)
        assertEquals(0, fixture.removed)
    }

    @Test
    fun aReplyAfterCloseOrAnotherLoginChangesNothing() = runTest {
        val fixture = Fixture(backgroundScope)
        val list = CompletableDeferred<HestiaResponse>()
        fixture.held[HestiaAlarmDevicesPath] = list
        fixture.open()
        runCurrent()
        fixture.store.close()
        list.complete(HestiaResponse(200, devices(Phone)))
        runCurrent()
        assertNull(fixture.store.ui.value)
        assertNotNull(fixture.alarm.ui.value)

        // A removal outlives the screen: opened again, it still shows and blocks another, and its result arrives.
        fixture.store.open()
        runCurrent()
        val late = CompletableDeferred<HestiaResponse>()
        fixture.held[HestiaAlarmDevicesUnenrollPath] = late
        fixture.confirm("d1")
        runCurrent()
        fixture.store.close()
        fixture.store.open()
        runCurrent()
        assertEquals("d1", fixture.ui.removing)
        fixture.confirm("d2")
        runCurrent()
        assertEquals(1, fixture.count(HestiaAlarmDevicesUnenrollPath))
        fixture.replies[HestiaAlarmDevicesPath] = { HestiaResponse(200, devices(Tablet)) }
        late.complete(HestiaResponse(200, removal(armed = true)))
        runCurrent()
        assertTrue(fixture.ui.nowArmed)
        assertNull(fixture.ui.removing)
        assertEquals(listOf("d2"), fixture.ids())
        assertEquals(1, fixture.removed)

        // One that settles while both screens are closed still tells this phone, which may be the one removed.
        val closed = CompletableDeferred<HestiaResponse>()
        fixture.held[HestiaAlarmDevicesUnenrollPath] = closed
        fixture.confirm("d2")
        runCurrent()
        fixture.alarm.close()
        closed.complete(HestiaResponse(200, removal(armed = false)))
        runCurrent()
        assertEquals(listOf("d1", "d2"), fixture.removedIds)
        fixture.replies[HestiaAlarmDevicesPath] = { HestiaResponse(200, devices(Phone, Tablet)) }
        fixture.open()
        runCurrent()
        assertNull(fixture.ui.removing)

        // Another account signed in while a removal was in flight: its reply shows nothing and both screens close.
        val stale = CompletableDeferred<HestiaResponse>()
        fixture.held[HestiaAlarmDevicesUnenrollPath] = stale
        fixture.confirm("d1")
        runCurrent()
        fixture.access = HestiaAlarmAccess(
            HestiaSession(origin, "fixture-other", "fixture-other-session"), true, canManageUsers = true,
        )
        stale.complete(HestiaResponse(200, removal(armed = true)))
        runCurrent()
        assertNull(fixture.store.ui.value)
        // hestia did remove it, so the token held for it is still told.
        assertEquals(3, fixture.removed)
        fixture.alarm.bind()
        assertNull(fixture.alarm.ui.value)

        // The new login starts from its own empty screen.
        fixture.open()
        assertNull(fixture.ui.devices)
        runCurrent()
        assertEquals(listOf("d1", "d2"), fixture.ids())
        assertTrue(fixture.sent.takeLast(1).all { it.bearerToken == "fixture-other-session" })
    }

    @Test
    fun closingTheAlarmScreenClosesTheDevices() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.open()
        runCurrent()
        fixture.alarm.close()
        assertNull(fixture.store.ui.value)
        fixture.store.refresh()
        fixture.store.requestRemoval("d1")
        fixture.store.cancelRemoval()
        fixture.store.confirmRemoval()
        fixture.store.bind()
        runCurrent()
        assertNull(fixture.store.ui.value)
        assertEquals(1, fixture.count(HestiaAlarmDevicesPath))
    }

    @Test
    fun aRemovalRefusedAfterItsScreenClosedStillExpiresTheLogin() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.open()
        runCurrent()
        val late = CompletableDeferred<HestiaResponse>()
        fixture.held[HestiaAlarmDevicesUnenrollPath] = late
        fixture.confirm("d1")
        runCurrent()
        fixture.store.close()
        late.complete(HestiaResponse(401))
        runCurrent()
        assertEquals(listOf(session), fixture.expired)
        assertNull(fixture.alarm.ui.value)

        // An earlier login's refusal names that login, and leaves the new one's screens open.
        fixture.open()
        runCurrent()
        val stale = CompletableDeferred<HestiaResponse>()
        fixture.held[HestiaAlarmDevicesUnenrollPath] = stale
        fixture.confirm("d1")
        runCurrent()
        fixture.access = HestiaAlarmAccess(
            HestiaSession(origin, "fixture-other", "fixture-other-session"), true, canManageUsers = true,
        )
        fixture.alarm.bind()
        fixture.open()
        runCurrent()
        stale.complete(HestiaResponse(401))
        runCurrent()
        assertEquals(listOf(session, session), fixture.expired)
        assertEquals(listOf("d1", "d2"), fixture.ids())
    }

    @Test
    fun aRemovalThatSucceedsAfterTheLoginExpiredIsNotLost() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.open()
        runCurrent()
        val late = CompletableDeferred<HestiaResponse>()
        fixture.held[HestiaAlarmDevicesUnenrollPath] = late
        fixture.confirm("d1")
        fixture.replies[HestiaAlarmDevicesPath] = { HestiaResponse(401) }
        fixture.store.refresh()
        runCurrent()
        assertEquals(listOf(session), fixture.expired)
        fixture.access = null
        late.complete(HestiaResponse(200, removal(armed = true)))
        runCurrent()
        assertEquals(listOf("d1"), fixture.removedIds)
        assertNull(fixture.store.ui.value)
        assertNull(fixture.alarm.ui.value)
    }

    @Test
    fun aRemovedDeviceLeavesTheListEvenIfTheReloadFails() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.open()
        runCurrent()
        fixture.replies[HestiaAlarmDevicesPath] = { HestiaResponse(503) }
        fixture.confirm("d1")
        runCurrent()
        assertEquals(listOf("d2"), fixture.ids())
        assertEquals(HestiaAlarmDevicesFailure.Load, fixture.ui.failure)

        fixture.replies[HestiaAlarmDevicesUnenrollPath] = { HestiaResponse(404, """{"ok":false,"error":"alarm_device_missing"}""") }
        fixture.confirm("d2")
        runCurrent()
        assertEquals(emptyList<String>(), fixture.ids())
    }

    @Test
    fun aLiveReadClearsLoadFailuresAndKeepsRemovalFailures() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.open()
        runCurrent()

        // A failed reload after removal leaves "Couldn't load"; a later live read clears it.
        fixture.replies[HestiaAlarmDevicesPath] = { HestiaResponse(503) }
        fixture.confirm("d1")
        runCurrent()
        assertEquals(listOf("d2"), fixture.ids())
        assertEquals(HestiaAlarmDevicesFailure.Load, fixture.ui.failure)

        fixture.replies[HestiaAlarmDevicesPath] = { HestiaResponse(200, devices(Tablet)) }
        fixture.alarm.refreshLive()
        runCurrent()
        assertEquals(listOf("d2"), fixture.ids())
        assertNull(fixture.ui.failure)

        // A rate-limited load is also a load failure, so a succeeding live read clears it.
        fixture.replies[HestiaAlarmDevicesPath] = { HestiaResponse(429) }
        fixture.store.refresh()
        runCurrent()
        assertEquals(HestiaAlarmDevicesFailure.RateLimited, fixture.ui.failure)

        fixture.replies[HestiaAlarmDevicesPath] = { HestiaResponse(200, devices(Phone, Tablet)) }
        fixture.alarm.refreshLive()
        runCurrent()
        assertEquals(listOf("d1", "d2"), fixture.ids())
        assertNull(fixture.ui.failure)

        // Failures of removing a device stay after a later live read succeeds.
        val removalFailures = listOf(
            HestiaResponse(503) to HestiaAlarmDevicesFailure.Remove,
            HestiaResponse(429) to HestiaAlarmDevicesFailure.RateLimited,
            HestiaResponse(404) to HestiaAlarmDevicesFailure.Unsupported,
        )
        for ((reply, expected) in removalFailures) {
            fixture.replies[HestiaAlarmDevicesUnenrollPath] = { reply }
            fixture.confirm("d1")
            runCurrent()
            assertEquals(expected, fixture.ui.failure)

            fixture.replies[HestiaAlarmDevicesPath] = { HestiaResponse(200, devices(Tablet)) }
            fixture.alarm.refreshLive()
            runCurrent()
            assertEquals(listOf("d2"), fixture.ids())
            assertEquals(expected, fixture.ui.failure)

            fixture.replies[HestiaAlarmDevicesPath] = { HestiaResponse(200, devices(Phone, Tablet)) }
            fixture.store.refresh()
            runCurrent()
            assertNull(fixture.ui.failure)
        }
    }

    @Test
    fun anOlderReadsRefusalClearsTheRowsUntilAReadThatStartsAfterIt() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.open()
        runCurrent()
        val older = CompletableDeferred<HestiaResponse>()
        fixture.held[HestiaAlarmDevicesPath] = older
        fixture.store.refresh()
        runCurrent()
        val newer = CompletableDeferred<HestiaResponse>()
        fixture.held[HestiaAlarmDevicesPath] = newer
        fixture.store.refresh()
        runCurrent()
        older.complete(HestiaResponse(403))
        runCurrent()
        assertEquals(HestiaAlarmDevicesUi(failure = HestiaAlarmDevicesFailure.Forbidden), fixture.ui)
        assertEquals(1, fixture.denied)
        newer.complete(HestiaResponse(200, devices(Phone)))
        runCurrent()
        assertNull(fixture.ui.devices)
        assertEquals(HestiaAlarmDevicesFailure.Forbidden, fixture.ui.failure)

        fixture.store.refresh()
        runCurrent()
        assertEquals(listOf("d1", "d2"), fixture.ids())
        assertNull(fixture.ui.failure)
    }

    @Test
    fun aReadStartedBeforeARemovalCannotBringTheDeviceBack() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.open()
        runCurrent()
        val before = CompletableDeferred<HestiaResponse>()
        fixture.held[HestiaAlarmDevicesPath] = before
        fixture.store.refresh()
        runCurrent()
        fixture.replies[HestiaAlarmDevicesPath] = { HestiaResponse(200, devices(Tablet)) }
        fixture.confirm("d1")
        runCurrent()
        before.complete(HestiaResponse(200, devices(Phone, Tablet)))
        runCurrent()
        assertEquals(listOf("d2"), fixture.ids())
        assertFalse(fixture.ui.isLoading)
    }

    @Test
    fun devicesDecodeLenientlyAndUnknownValuesDegrade() {
        val devices = checkNotNull(decodeAlarmDevices(json("""
            {"devices":[
              $Phone,
              $Tablet,
              {"device_id":"d3","username":"fixture-user","device_name":"","platform":"watchos","state":"asleep",
               "credential_ends_at":1801000000,"credential_ending":true},
              {"device_id":"d4","platform":"android","state":"home","silent":"yes","last_seen_at":"soon",
               "credential_ends_at":"later","credential_ending":"yes"},
              {"username":"fixture-user","device_name":"No id"},
              7
            ],"silent_device_threshold_s":604800,"future":{"nested":true}}
        """)))
        assertEquals(listOf("d1", "d2", "d3", "d4"), devices.map { it.id })
        val phone = devices[0]
        assertEquals("Synthetic Phone", phone.title)
        assertEquals("fixture-user · iOS", phone.owner)
        assertEquals(AlarmDevicePlace.Away, phone.place)
        assertEquals(1_800_000_000.0, phone.lastSeenAt)
        assertTrue(phone.silent)
        val tablet = devices[1]
        assertEquals(AlarmDevicePlatform.Unknown, tablet.platform)
        assertEquals("fixture-other", tablet.owner)
        assertEquals(AlarmDevicePlace.NotReported, tablet.place)
        assertNull(tablet.lastSeenAt)
        assertFalse(tablet.silent)
        assertEquals(AlarmDevicePlatform.Unknown, devices[2].platform)
        assertEquals(AlarmDevicePlace.Unknown, devices[2].place)
        assertEquals("fixture-user", devices[2].title)
        assertEquals(AlarmDevicePlatform.Android, devices[3].platform)
        assertEquals(AlarmDevicePlace.Home, devices[3].place)
        assertEquals("d4", devices[3].title)
        assertEquals("Android", devices[3].owner)
        assertFalse(devices[3].silent)
        assertNull(devices[3].lastSeenAt)
        // The tablet's hestia is older and doesn't say until when a pairing is valid.
        assertEquals(listOf(1_815_552_000.0, null, 1_801_000_000.0, null), devices.map { it.pairingEndsAt })
        assertEquals(listOf(false, false, true, false), devices.map { it.needsNewPairing })
        assertEquals(AlarmDevicePlace.NotReported, checkNotNull(decodeAlarmDevices(json("""{"devices":[{"device_id":"d5"}]}"""))).single().place)

        assertNull(decodeAlarmDevices(json("""{"silent_device_threshold_s":604800}""")))
        assertEquals(AlarmDeviceRemoval(true), decodeAlarmDeviceRemoval(json(removal(armed = true))))
        assertEquals(AlarmDeviceRemoval(false), decodeAlarmDeviceRemoval(json("""{"ok":true,"device_id":"d1"}""")))
        assertNull(decodeAlarmDeviceRemoval(json("""{"ok":"true","effective_armed":true}""")))
    }

    @Test
    fun everyReplyMapsToOneOutcome() = runTest {
        var reply: () -> HestiaResponse = { HestiaResponse(200, devices(Phone)) }
        val api = HestiaAlarmDevicesApi { reply() }
        assertEquals(listOf("d1"), (api.list(session) as AlarmDevicesReply.Done).value.map { it.id })
        reply = { HestiaResponse(200, removal(armed = true)) }
        assertEquals(AlarmDevicesReply.Done(AlarmDeviceRemoval(true)), api.unenroll(session, "d1"))

        val outcomes = listOf(
            HestiaResponse(200, "<html>") to AlarmDevicesRefusal.Failed,
            HestiaResponse(200, "[]") to AlarmDevicesRefusal.Failed,
            HestiaResponse(200, "{}") to AlarmDevicesRefusal.Failed,
            HestiaResponse(400, """{"ok":false,"error":"contract_version_invalid"}""") to AlarmDevicesRefusal.Unsupported,
            HestiaResponse(400, """{"ok":false,"error":"alarm_invalid_request"}""") to AlarmDevicesRefusal.Failed,
            HestiaResponse(400) to AlarmDevicesRefusal.Failed,
            HestiaResponse(401) to AlarmDevicesRefusal.Unauthorized,
            HestiaResponse(403) to AlarmDevicesRefusal.Forbidden,
            HestiaResponse(404) to AlarmDevicesRefusal.Unsupported,
            HestiaResponse(404, """{"ok":false,"error":"alarm_device_missing"}""") to AlarmDevicesRefusal.Missing,
            HestiaResponse(404, """{"ok":false,"error":"alarm_event_missing"}""") to AlarmDevicesRefusal.Unsupported,
            HestiaResponse(404, """{"ok":false,"error":{"code":"alarm_device_missing"}}""") to AlarmDevicesRefusal.Unsupported,
            HestiaResponse(405) to AlarmDevicesRefusal.Unsupported,
            HestiaResponse(410) to AlarmDevicesRefusal.Unsupported,
            HestiaResponse(501) to AlarmDevicesRefusal.Unsupported,
            HestiaResponse(429, retryAfter = "30") to AlarmDevicesRefusal.RateLimited,
            HestiaResponse(302) to AlarmDevicesRefusal.Failed,
            HestiaResponse(500) to AlarmDevicesRefusal.Failed,
            HestiaResponse(503, """{"ok":false,"error":"authorization_bridge_incompatible"}""") to AlarmDevicesRefusal.Failed,
        )
        outcomes.forEach { (response, refusal) ->
            reply = { response }
            assertEquals(AlarmDevicesReply.Refused(refusal), api.list(session))
            assertEquals(AlarmDevicesReply.Refused(refusal), api.unenroll(session, "d1"))
        }
        reply = { throw HestiaFailure(HestiaFailureKind.Network) }
        assertEquals(AlarmDevicesReply.Refused(AlarmDevicesRefusal.Failed), api.list(session))
        assertEquals(AlarmDevicesReply.Refused(AlarmDevicesRefusal.Failed), api.unenroll(session, "d1"))
    }

    @Test
    fun anOlderServerIsAskedAgainWithTheContractThatItKnows() = runTest {
        val sent = mutableListOf<HestiaRequest>()
        val api = HestiaAlarmDevicesApi { request ->
            sent += request
            if (request.contractVersion == "0.94.0") {
                HestiaResponse(200, devices(Phone))
            } else {
                HestiaResponse(400, """{"ok":false,"error":"contract_version_invalid"}""")
            }
        }
        assertEquals(listOf("d1"), (api.list(session) as AlarmDevicesReply.Done).value.map { it.id })
        assertEquals(listOf("0.107.0", "0.94.0"), sent.map { it.contractVersion })
        assertTrue(sent.all { it.method == "GET" && it.path == HestiaAlarmDevicesPath })
    }

    @Test
    fun theTransportKeepsARefusalsCodeOnTheseCallsOnly() = runBlocking {
        val refusal = """{"ok":false,"error":"alarm_device_missing"}"""
        fun answering(status: Int) = HttpsHestiaTransport(
            HttpsHestiaTransport.defaultClient.newBuilder().addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(status)
                    .message("Synthetic response")
                    .body(refusal.toResponseBody("application/json".toMediaType()))
                    .build()
            }.build(),
        )
        val transport = answering(404)
        val api = HestiaAlarmDevicesApi(transport)
        assertEquals(AlarmDevicesReply.Refused(AlarmDevicesRefusal.Missing), api.unenroll(session, "d1"))
        val others = listOf(
            HestiaRequest(origin, "GET", HestiaAlarmDevicesPath, "fixture-session"),
            HestiaRequest(origin, "GET", HestiaAlarmDevicesPath, contractVersion = HestiaAlarmDevicesContract),
            HestiaRequest(origin, "GET", HestiaAlarmStatusPath, "fixture-session", contractVersion = HestiaAlarmDevicesContract),
        )
        others.forEach { assertEquals("", transport.execute(it).body) }
        // A refused presence report keeps its code too.
        val forbidden = answering(403)
        assertEquals("", forbidden.execute(others.first()).body)
        assertEquals(refusal, forbidden.execute(HestiaRequest(origin, "POST", HestiaAlarmPresencePath, "fixture-token", "{}")).body)
    }

    private fun json(text: String) = Json.parseToJsonElement(text) as JsonObject

    private companion object {
        const val Phone = """{"device_id":"d1","username":"fixture-user","device_name":"Synthetic Phone","platform":"ios",
            "state":"away","last_seen_at":1800000000.0,"enrolled_at":1799000000.0,"silent":true,"future":[1],
            "credential_ends_at":1815552000.0,"credential_ending":false}"""
        const val Tablet = """{"device_id":"d2","username":"fixture-other","device_name":"Synthetic Tablet","platform":null,
            "state":null,"last_seen_at":null,"enrolled_at":1799000000.0,"silent":false}"""

        fun devices(vararg devices: String) =
            """{"devices":[${devices.joinToString(",")}],"silent_device_threshold_s":604800}"""

        fun removal(armed: Boolean) =
            """{"ok":true,"device_id":"d1","username":"fixture-user","effective_armed":$armed}"""

        fun status(armed: Boolean) = """{"mode":"auto","mode_set_by":null,"mode_set_at":1,"effective_armed":$armed,
            "household":"${if (armed) "empty" else "occupied"}","members":[],"last_event":null}"""
    }
}
