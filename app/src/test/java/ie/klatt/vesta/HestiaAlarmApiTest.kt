package ie.klatt.vesta

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class HestiaAlarmApiTest {
    private val origin = checkNotNull(HestiaOrigin.parse("https://hestia.example"))
    private val session = HestiaSession(origin, "fixture-manager", "fixture-session")

    @Test
    fun statusDecodesAndUnknownFutureValuesDegrade() {
        val status = decodeAlarmStatus(json("""
            {"mode":"vacation","mode_set_by":null,"mode_set_at":1.5,"effective_armed":true,"household":"partial",
             "members":[{"username":"a","presence":"home"},{"username":"b","presence":"away"},
                        {"username":"c","presence":"teleported"},{"presence":"home"},7],
             "last_event":{"id":"e1","node":3,"kind":"window","occurred_at":2.0,"state":"silenced","acked_by":null,"acked_at":null}}
        """))
        assertEquals(AlarmMode.Unknown, status.mode)
        assertTrue(status.effectiveArmed)
        assertEquals(AlarmHousehold.Unknown, status.household)
        assertEquals(
            listOf(AlarmMemberPlace.Home, AlarmMemberPlace.Away, AlarmMemberPlace.Unknown),
            status.members.map { it.place },
        )
        val last = checkNotNull(status.lastEvent)
        assertEquals(AlarmEventKind.Unknown, last.kind)
        assertEquals(AlarmEventState.Unknown, last.state)
        assertFalse(last.canAcknowledge)
    }

    @Test
    fun knownValuesDecodeAndAMissingRequiredFieldFails() {
        val status = decodeAlarmStatus(json(
            """{"mode":"armed","effective_armed":false,"household":"empty","members":[],"last_event":null}""",
        ))
        assertEquals(AlarmMode.Armed, status.mode)
        assertEquals(AlarmHousehold.Empty, status.household)
        assertEquals(AlarmHousehold.Occupied, decodeAlarmStatus(json("""{"mode":"auto","effective_armed":true,"household":"occupied"}""")).household)
        assertThrows(HestiaFailure::class.java) { decodeAlarmStatus(json("""{"mode":"auto"}""")) }
        assertThrows(HestiaFailure::class.java) { decodeAlarmStatus(json("""{"effective_armed":true}""")) }
        assertThrows(HestiaFailure::class.java) { decodeAlarmEvents(json("""{"next_cursor":null}""")) }
        assertThrows(HestiaFailure::class.java) { decodeAlarmEvent(json("""{"id":"x"}""")) }
    }

    @Test
    fun eventsKeepValidRecordsAndTheCursor() {
        val page = decodeAlarmEvents(json("""
            {"events":[
              {"id":"e1","node":1,"kind":"door","occurred_at":10,"state":"fired","acked_by":null,"acked_at":null},
              {"id":"e2","node":2,"kind":"motion","occurred_at":9,"state":"pending"},
              {"id":"e3","node":"x","kind":"door","occurred_at":8,"state":"cancelled","acked_by":"m","acked_at":11},
              {"kind":"door"}
            ],"next_cursor":"9.0:e2"}
        """))
        assertEquals(listOf("e1", "e2", "e3"), page.events.map { it.id })
        assertEquals("9.0:e2", page.nextCursor)
        assertTrue(page.events[0].canAcknowledge)
        assertEquals(AlarmEventKind.Motion, page.events[1].kind)
        assertEquals(AlarmEventState.Pending, page.events[1].state)
        assertFalse(page.events[1].canAcknowledge)
        assertNull(page.events[2].node)
        assertTrue(page.events[2].isAcknowledged)
        assertEquals(AlarmEventState.Cancelled, page.events[2].state)
    }

    @Test
    fun readsUseTheSessionWithoutAContractAndAnOlderServerIsUnavailable() = runTest {
        val sent = mutableListOf<HestiaRequest>()
        var status = 200
        val api = HestiaAlarmApi { request ->
            sent += request
            when (request.path) {
                HestiaAlarmStatusPath -> HestiaResponse(status, """{"mode":"auto","effective_armed":false,"household":"unknown"}""")
                else -> HestiaResponse(status, """{"events":[],"next_cursor":null}""")
            }
        }
        assertTrue(api.status(session) is HestiaAlarmRead.Loaded)
        assertTrue(api.events(session, cursor = "1.0:e") is HestiaAlarmRead.Loaded)
        assertEquals(mapOf("limit" to "50", "cursor" to "1.0:e"), sent.last().query)
        assertTrue(sent.all { it.bearerToken == "fixture-session" && it.contractVersion == null && it.method == "GET" })
        status = 404
        assertEquals(HestiaAlarmRead.Unavailable, api.status(session))
        assertEquals(HestiaAlarmRead.Unavailable, api.events(session))
        status = 403
        assertEquals(HestiaFailureKind.Forbidden, assertThrows(HestiaFailure::class.java) {
            kotlinx.coroutines.runBlocking { api.status(session) }
        }.kind)
    }

    @Test
    fun modeAndAcknowledgeSendTheSchemaBodiesAndMapRefusals() = runTest {
        val sent = mutableListOf<HestiaRequest>()
        var reply = HestiaResponse(200, """{"ok":true,"mode":"armed","effective_armed":true,"household":"empty"}""")
        val api = HestiaAlarmApi { request -> sent += request; reply }
        val change = (api.setMode(session, AlarmMode.Armed) as HestiaAlarmWrite.Done).value
        assertEquals(AlarmModeChange(AlarmMode.Armed, true, AlarmHousehold.Empty), change)
        assertEquals("PUT", sent.last().method)
        assertEquals(HestiaAlarmModePath, sent.last().path)
        assertEquals("""{"mode":"armed"}""", sent.last().body)

        reply = HestiaResponse(200, """{"ok":true,"event":{"id":"e1","node":1,"kind":"door","occurred_at":1,
            "state":"fired","acked_by":"fixture-manager","acked_at":2}}""")
        val event = (api.acknowledge(session, "e1") as HestiaAlarmWrite.Done).value
        assertTrue(event.isAcknowledged)
        assertEquals("""{"id":"e1"}""", sent.last().body)
        assertEquals("POST", sent.last().method)

        reply = HestiaResponse(409)
        assertEquals(HestiaAlarmWrite.Stale, api.acknowledge(session, "e1"))
        reply = HestiaResponse(404)
        assertEquals(HestiaAlarmWrite.Stale, api.acknowledge(session, "e1"))
        reply = HestiaResponse(429, retryAfter = "5")
        assertEquals(HestiaAlarmWrite.RateLimited, api.setMode(session, AlarmMode.Auto))
        reply = HestiaResponse(500)
        assertEquals(HestiaAlarmWrite.Failed, api.setMode(session, AlarmMode.Disarmed))
        reply = HestiaResponse(200, """{"ok":false}""")
        assertThrows(HestiaFailure::class.java) { kotlinx.coroutines.runBlocking { api.setMode(session, AlarmMode.Auto) } }
        for ((code, kind) in listOf(
            401 to HestiaFailureKind.Unauthorized,
            403 to HestiaFailureKind.Forbidden,
            302 to HestiaFailureKind.Redirect,
        )) {
            reply = HestiaResponse(code)
            assertEquals(kind, assertThrows(HestiaFailure::class.java) {
                kotlinx.coroutines.runBlocking { api.acknowledge(session, "e1") }
            }.kind)
        }
        assertThrows(IllegalStateException::class.java) { kotlinx.coroutines.runBlocking { api.setMode(session, AlarmMode.Unknown) } }
    }

    @Test
    fun pushTokenUsesTheFcmBranchWithThe091Contract() = runTest {
        val sent = mutableListOf<HestiaRequest>()
        var reply: () -> HestiaResponse = { HestiaResponse(200, """{"ok":true}""") }
        val api = HestiaAlarmPushApi { request -> sent += request; reply() }
        val install = "0b7c2f7e-1d2a-4b4e-9c55-3a1f0e2d4c6b"
        assertEquals(AlarmPushResult.Done, api.register(session, install, "fixture-fcm-token"))
        val post = Json.parseToJsonElement(checkNotNull(sent.last().body)).jsonObject
        assertEquals("fcm", post["provider"]?.jsonPrimitive?.content)
        assertEquals(install, post["device_install_id"]?.jsonPrimitive?.content)
        assertEquals("fixture-fcm-token", post["token"]?.jsonPrimitive?.content)
        assertEquals(setOf("provider", "device_install_id", "token"), post.keys)
        assertEquals(AlarmPushResult.Done, api.unregister(session, install))
        assertEquals("""{"device_install_id":"$install"}""", sent.last().body)
        assertEquals(listOf("POST", "DELETE"), sent.map { it.method })
        assertTrue(sent.all {
            it.path == HestiaAlarmPushTokenPath && it.contractVersion == HestiaAlarmPushContract &&
                it.bearerToken == "fixture-session"
        })
        val statuses = mapOf(
            401 to AlarmPushResult.SignedOut, 403 to AlarmPushResult.Rejected, 404 to AlarmPushResult.Unavailable,
            409 to AlarmPushResult.Rejected, 429 to AlarmPushResult.Retry, 503 to AlarmPushResult.Retry,
        )
        for ((code, expected) in statuses) {
            reply = { HestiaResponse(code) }
            assertEquals(expected, api.register(session, install, "t"))
        }
        reply = { throw HestiaFailure(HestiaFailureKind.Network) }
        assertEquals(AlarmPushResult.Retry, api.unregister(session, install))
        reply = { throw HestiaFailure(HestiaFailureKind.Redirect) }
        assertEquals(AlarmPushResult.Rejected, api.unregister(session, install))
        assertTrue(Regex("^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$").matches(newAlarmInstallId()))
    }

    @Test
    fun onlyAlarmFramesAndAlarmNotificationLaunchesMatch() {
        assertTrue(isAlarmLiveEvent("""{"type":"alarm","id":"e1","kind":"door","node":1,"ts":1,"state":"fired"}"""))
        assertFalse(isAlarmLiveEvent("""{"type":"state","node":1}"""))
        assertFalse(isAlarmLiveEvent("not json"))
        assertFalse(isAlarmLiveEvent("[1]"))
        assertTrue(isAlarmNotificationLaunch(AlarmOpenAction, emptySet()))
        assertTrue(isAlarmNotificationLaunch("android.intent.action.MAIN", setOf("google.message_id", "from")))
        assertFalse(isAlarmNotificationLaunch("android.intent.action.MAIN", emptySet()))
        assertFalse(isAlarmNotificationLaunch(null, setOf("other")))
    }

    @Test
    fun fcmOptionsNeedEveryValueAndNeverPrintThem() {
        assertNull(AlarmFcmOptions.of("", "app", "key", "1"))
        assertNull(AlarmFcmOptions.of("p", "app", " ", "1"))
        val options = checkNotNull(AlarmFcmOptions.of("fixture-project", "1:2:android:3", "fixture-key", "12"))
        assertFalse(options.toString().contains("fixture"))
    }

    @Test
    fun capabilitiesGateTheAlarmOnViewAndControl() {
        fun decode(permissions: String) = HestiaDeviceAuthorization.decode(
            session,
            json("""{"user":"fixture-manager","installation_permissions":$permissions,"own_budget":null,"delegated_receipts":null}"""),
            budgetReadAdvertised = false,
        )
        val older = decode("""["ioc.view"]""")
        assertFalse(older.canViewAlarm)
        assertFalse(older.canControlAlarm)
        val viewer = decode("""["alarm.view","system.manage_users"]""")
        assertTrue(viewer.canViewAlarm)
        assertFalse(viewer.canControlAlarm)
        val controller = decode("""["alarm.view","alarm.control","system.manage_users"]""")
        assertTrue(controller.canControlAlarm)
        assertFalse(decode("""["alarm.control"]""").canControlAlarm)
        // hestia lists each grant alone but refuses the routes without both.
        for (partial in listOf("""["alarm.view","alarm.control"]""", """["system.manage_users","alarm.control"]""")) {
            assertFalse(decode(partial).canViewAlarm)
            assertFalse(decode(partial).canControlAlarm)
        }
        assertTrue(decode("""["presence.report"]""").canReportPresence)
    }

    private fun json(text: String): JsonObject = Json.parseToJsonElement(text.trimIndent()) as JsonObject
}
