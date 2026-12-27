package ie.klatt.vesta

import java.time.Instant
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class HestiaAlarmApiTest {
    private val origin = checkNotNull(HestiaOrigin.parse("https://hestia.example.test"))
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
              {"id":"e1","node":1,"kind":"door","occurred_at":10,"state":"fired","acked_by":null,"acked_at":null,"fire_at":12.5},
              {"id":"e2","node":2,"kind":"motion","occurred_at":9,"state":"pending"},
              {"id":"e3","node":"x","kind":"door","occurred_at":8,"state":"cancelled","acked_by":"m","acked_at":11},
              {"kind":"door"}
            ],"next_cursor":"9.0:e2"}
        """))
        assertEquals(listOf("e1", "e2", "e3"), page.events.map { it.id })
        assertEquals("9.0:e2", page.nextCursor)
        assertTrue(page.events[0].canAcknowledge)
        assertEquals(listOf(12.5, null, null), page.events.map { it.fireAt })
        assertEquals(AlarmEventKind.Motion, page.events[1].kind)
        assertEquals(AlarmEventState.Pending, page.events[1].state)
        assertFalse(page.events[1].canAcknowledge)
        assertNull(page.events[2].node)
        assertTrue(page.events[2].isAcknowledged)
        assertEquals(AlarmEventState.Cancelled, page.events[2].state)
    }

    @Test
    fun readsUseTheSessionAndNameTheirContract() = runTest {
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
        assertTrue(sent.all { it.bearerToken == "fixture-session" && it.method == "GET" })
        // The versions only add fields; an older server ignores them.
        assertEquals(listOf("0.104.0", "0.103.0"), sent.map { it.contractVersion })
        status = 404
        assertEquals(HestiaAlarmRead.Unavailable, api.status(session))
        assertEquals(HestiaAlarmRead.Unavailable, api.events(session))
        status = 403
        assertEquals(HestiaFailureKind.Forbidden, assertThrows(HestiaFailure::class.java) {
            kotlinx.coroutines.runBlocking { api.status(session) }
        }.kind)
    }

    private fun status(fields: String = "", mode: String = "auto", members: String = """{"username":"owner","presence":"home"}""") =
        decodeAlarmStatus(json("""{"mode":"$mode","effective_armed":false,"household":"unknown","members":[$members]$fields}"""))

    @Test
    fun uncountedMembersAndTheIdleReasonMatterOnlyInAuto() {
        val listed = ""","auto_idle_reason":"member_not_counted","uncounted_members":[{"username":"gone","status":"missing"},
            {"username":"kept","status":"held"},{"username":"excused","status":"left_out"},{"username":"phoneless","status":"never_counted"},
            {"username":"future","status":"on_holiday"},{"username":"silent"},{"status":"missing"},7]"""
        val uncounted = listOf(
            AlarmUncountedMember("gone", AlarmUncountedStatus.Missing), AlarmUncountedMember("kept", AlarmUncountedStatus.Held),
            AlarmUncountedMember("excused", AlarmUncountedStatus.LeftOut),
            AlarmUncountedMember("phoneless", AlarmUncountedStatus.NeverCounted),
            AlarmUncountedMember("future", AlarmUncountedStatus.Unknown), AlarmUncountedMember("silent", AlarmUncountedStatus.Unknown),
        )
        val auto = status(listed)
        assertEquals(AlarmIdleReason.MemberNotCounted, auto.idleReason)
        assertEquals("An unknown status still means not counted", uncounted, auto.uncountedInAuto)
        assertFalse(auto.isNobodyCounted)
        assertTrue(auto.canStartAfresh)

        for (mode in listOf("armed", "disarmed", "vacation")) {
            val other = status(listed, mode)
            assertNull(mode, other.idleReason)
            assertTrue(mode, other.uncountedInAuto.isEmpty())
            assertFalse(mode, other.canStartAfresh)
        }
        assertFalse("With nobody counted there is nothing to wait for", status(listed, members = "").canStartAfresh)
        assertFalse(
            "Only a hold ends with the mode",
            status(""","uncounted_members":[{"username":"gone","status":"missing"}]""").canStartAfresh,
        )
        val reasons = mapOf(
            "no_device" to AlarmIdleReason.NoDevice, "silent_devices" to AlarmIdleReason.SilentDevices,
            "location_unknown" to AlarmIdleReason.LocationUnknown, "something_new" to AlarmIdleReason.Unknown,
        )
        for ((wire, reason) in reasons) assertEquals(reason, status(""","auto_idle_reason":"$wire"""").idleReason)
        for (fields in listOf("", ""","auto_idle_reason":null,"uncounted_members":null""")) {
            assertNull(status(fields).idleReason)
            assertTrue(status(fields).uncountedInAuto.isEmpty())
        }
    }

    @Test
    fun leavingAMemberOutSendsTheChoiceAndChecksTheAnswer() = runTest {
        val sent = mutableListOf<HestiaRequest>()
        val saved = """{"ok":true,"username":"gone","left_out":true,"effective_armed":true}"""
        var reply = HestiaResponse(200, saved)
        val api = HestiaAlarmApi { request -> sent += request; reply }
        val choice = AlarmLeaveOut("gone", leftOut = true)
        assertEquals(HestiaAlarmWrite.Done(true), api.leaveOut(session, choice))
        val request = sent.single()
        assertEquals(listOf("POST", "/api/alarm/members/leave-out", "0.104.0", "fixture-session"),
            listOf(request.method, request.path, request.contractVersion, request.bearerToken))
        assertEquals("""{"username":"gone","left_out":true}""", request.body)

        for (wrong in listOf(saved.replace("gone", "other"), saved.replace("\"left_out\":true", "\"left_out\":false"),
            saved.replace("\"ok\":true", "\"ok\":false"), saved.replace("effective_armed", "armed"), "{}")) {
            reply = HestiaResponse(200, wrong)
            assertEquals(wrong, HestiaFailureKind.InvalidResponse, leaveOutFailure(api, choice))
        }
        val refusals = listOf(
            HestiaResponse(404, """{"ok":false,"error":"alarm_member_missing"}""") to HestiaAlarmWrite.Stale,
            HestiaResponse(409, """{"ok":false,"error":"alarm_member_counted"}""") to HestiaAlarmWrite.Stale,
            HestiaResponse(409, """{"ok":false,"error":"alarm_member_never_counted"}""") to HestiaAlarmWrite.Stale,
            // An older hestia has no such route or doesn't know the contract.
            HestiaResponse(404, """{"ok":false,"error":"not_found"}""") to HestiaAlarmWrite.Failed,
            HestiaResponse(404, "<html>") to HestiaAlarmWrite.Failed,
            HestiaResponse(400, """{"ok":false,"error":"contract_version_invalid"}""") to HestiaAlarmWrite.Failed,
            HestiaResponse(429, retryAfter = "5") to HestiaAlarmWrite.RateLimited,
            HestiaResponse(503) to HestiaAlarmWrite.Failed,
        )
        for ((response, expected) in refusals) {
            reply = response
            assertEquals("${response.status} ${response.body}", expected, api.leaveOut(session, choice))
        }
        reply = HestiaResponse(401)
        assertEquals(HestiaFailureKind.Unauthorized, leaveOutFailure(api, choice))
        reply = HestiaResponse(403)
        assertEquals(HestiaFailureKind.Forbidden, leaveOutFailure(api, choice))
    }

    @Test
    fun theTransportKeepsWhyAMemberCannotBeLeftOut() = runBlocking {
        var status = 404
        var body = """{"ok":false,"error":"alarm_member_missing"}"""
        val transport = HttpsHestiaTransport(
            HttpsHestiaTransport.defaultClient.newBuilder().addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(status)
                    .message("Synthetic response")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }.build(),
        )
        val api = HestiaAlarmApi(transport)
        val choice = AlarmLeaveOut("gone", leftOut = true)
        assertEquals(HestiaAlarmWrite.Stale, api.leaveOut(session, choice))
        body = """{"ok":false,"error":"not_found"}"""
        assertEquals(HestiaAlarmWrite.Failed, api.leaveOut(session, choice))
        status = 409
        assertEquals(HestiaAlarmWrite.Stale, api.leaveOut(session, choice))
        // Nothing else reads a refusal's body.
        fun send(path: String, contract: String?) = runBlocking {
            transport.execute(HestiaRequest(origin, "POST", path, "fixture-session", "{}", contractVersion = contract)).body
        }
        assertEquals("", send(HestiaAlarmLeaveOutPath, HestiaAlarmMembersContract))
        status = 404
        assertEquals("", send(HestiaAlarmLeaveOutPath, null))
        assertEquals("", send(HestiaAlarmModePath, HestiaAlarmMembersContract))
    }

    private fun leaveOutFailure(api: HestiaAlarmApi, choice: AlarmLeaveOut) = assertThrows(HestiaFailure::class.java) {
        kotlinx.coroutines.runBlocking { api.leaveOut(session, choice) }
    }.kind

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
        fun decode(permissions: String, supportsAlarm0103: Boolean? = null) =
            if (supportsAlarm0103 == null) {
                HestiaDeviceAuthorization.decode(
                    session,
                    json("""{"user":"fixture-manager","installation_permissions":$permissions,"own_budget":null,"delegated_receipts":null}"""),
                    budgetReadAdvertised = false,
                )
            } else {
                HestiaDeviceAuthorization.decode(
                    session,
                    json("""{"user":"fixture-manager","installation_permissions":$permissions,"own_budget":null,"delegated_receipts":null}"""),
                    budgetReadAdvertised = false,
                    supportsAlarm0103 = supportsAlarm0103,
                )
            }

        // Unknown server version (default) and below 0.103.0 use the old rule: alarm.view + system.manage_users.
        for (supported in listOf(null, false)) {
            val older = decode("""["ioc.view"]""", supported)
            assertFalse(older.canViewAlarm)
            assertFalse(older.canControlAlarm)
            assertTrue(older.alarmResolved)
            val viewerAdmin = decode("""["alarm.view","system.manage_users"]""", supported)
            assertTrue(viewerAdmin.canViewAlarm)
            assertFalse(viewerAdmin.canControlAlarm)
            assertTrue(viewerAdmin.alarmResolved)
            val controllerAdmin = decode("""["alarm.view","alarm.control","system.manage_users"]""", supported)
            assertTrue(controllerAdmin.canViewAlarm)
            assertTrue(controllerAdmin.canControlAlarm)
            assertFalse(decode("""["alarm.control","system.manage_users"]""", supported).canControlAlarm)
            assertFalse(decode("""["system.manage_users","alarm.control"]""", supported).canViewAlarm)
            val memberViewOnly = decode("""["alarm.view"]""", supported)
            assertFalse(memberViewOnly.canViewAlarm)
            assertFalse(memberViewOnly.canControlAlarm)
            assertEquals(supported == false, memberViewOnly.alarmResolved)
            val memberControl = decode("""["alarm.view","alarm.control"]""", supported)
            assertFalse(memberControl.canViewAlarm)
            assertFalse(memberControl.canControlAlarm)
        }

        // On 0.103.0 or later, alarm.view alone gives view access and alarm.control gives control.
        val memberView = decode("""["alarm.view"]""", true)
        assertTrue(memberView.canViewAlarm)
        assertFalse(memberView.canControlAlarm)
        val memberControl = decode("""["alarm.view","alarm.control"]""", true)
        assertTrue(memberControl.canViewAlarm)
        assertTrue(memberControl.canControlAlarm)
        assertFalse(decode("""["alarm.control"]""", true).canViewAlarm)
        assertFalse(decode("""["alarm.control"]""", true).canControlAlarm)
        assertFalse(decode("""["system.manage_users","alarm.control"]""", true).canViewAlarm)
        assertFalse(decode("\"alarm.view\"", true).alarmResolved)
        assertFalse(decode("""["presence.report"]""").canReportPresence)
        assertTrue(
            HestiaDeviceAuthorization.decode(
                session,
                json("""{"user":"fixture-manager","installation_permissions":["presence.report"],"own_budget":null,"delegated_receipts":null}"""),
                budgetReadAdvertised = false,
                presenceOnlySupport = HestiaPresenceOnlySupport.Supported,
            ).canReportPresence,
        )
    }

    @Test
    fun acknowledgeAllSendsThe0103ContractAndMapsEveryOutcome() = runTest {
        val now = Instant.parse("2026-12-14T20:00:00Z")
        val sent = mutableListOf<HestiaRequest>()
        var reply: () -> HestiaResponse = { HestiaResponse(200, """{"ok":true,"acknowledged":3}""") }
        val api = HestiaAlarmApi(HestiaTransport { request -> sent += request; reply() }, now = { now })

        assertEquals(HestiaAlarmAckAll.Done(3), api.acknowledgeAll(session, "e-latest"))
        val request = sent.single()
        assertEquals("POST", request.method)
        assertEquals(HestiaAlarmAckAllPath, request.path)
        assertEquals("fixture-session", request.bearerToken)
        assertEquals(HestiaAlarmAckAllContract, request.contractVersion)
        assertEquals("""{"through":"e-latest"}""", request.body)

        reply = { HestiaResponse(200, """{"ok":true,"acknowledged":0}""") }
        assertEquals(HestiaAlarmAckAll.Done(0), api.acknowledgeAll(session, "e-latest"))

        val outcomes = listOf(
            HestiaResponse(200, """{"ok":false,"acknowledged":1}""") to HestiaAlarmAckAll.Failed,
            HestiaResponse(200, """{"ok":true}""") to HestiaAlarmAckAll.Failed,
            HestiaResponse(200, """{"ok":true,"acknowledged":-1}""") to HestiaAlarmAckAll.Failed,
            HestiaResponse(200, """{"ok":true,"acknowledged":"2"}""") to HestiaAlarmAckAll.Failed,
            HestiaResponse(200, "<html>") to HestiaAlarmAckAll.Failed,
            HestiaResponse(400, """{"ok":false,"error":"contract_version_invalid"}""") to HestiaAlarmAckAll.Unsupported,
            HestiaResponse(400, """{"ok":false,"error":"alarm_invalid_request"}""") to HestiaAlarmAckAll.InvalidRequest,
            HestiaResponse(400) to HestiaAlarmAckAll.InvalidRequest,
            HestiaResponse(401) to HestiaAlarmAckAll.Unauthorized,
            HestiaResponse(403) to HestiaAlarmAckAll.Forbidden,
            HestiaResponse(404, """{"ok":false,"error":"alarm_event_missing"}""") to HestiaAlarmAckAll.BoundaryMissing,
            HestiaResponse(404) to HestiaAlarmAckAll.Unsupported,
            HestiaResponse(404, """{"ok":false,"error":"other"}""") to HestiaAlarmAckAll.Unsupported,
            HestiaResponse(405) to HestiaAlarmAckAll.Unsupported,
            HestiaResponse(410) to HestiaAlarmAckAll.Unsupported,
            HestiaResponse(501) to HestiaAlarmAckAll.Unsupported,
            HestiaResponse(409, """{"ok":false,"error":"alarm_event_not_fired"}""") to HestiaAlarmAckAll.NotFired,
            HestiaResponse(409) to HestiaAlarmAckAll.NotFired,
            HestiaResponse(429, retryAfter = "12") to HestiaAlarmAckAll.RateLimited(12),
            HestiaResponse(429, retryAfter = " 45\t") to HestiaAlarmAckAll.RateLimited(45),
            HestiaResponse(429, retryAfter = "Mon, 14 Dec 2026 20:00:25 GMT") to HestiaAlarmAckAll.RateLimited(25),
            HestiaResponse(429, retryAfter = "0") to HestiaAlarmAckAll.RateLimited(null),
            HestiaResponse(429, retryAfter = "soon") to HestiaAlarmAckAll.RateLimited(null),
            HestiaResponse(429) to HestiaAlarmAckAll.RateLimited(null),
            HestiaResponse(503) to HestiaAlarmAckAll.Unavailable,
            HestiaResponse(500) to HestiaAlarmAckAll.Failed,
            HestiaResponse(302) to HestiaAlarmAckAll.Failed,
        )
        for ((response, expected) in outcomes) {
            reply = { response }
            assertEquals(expected, api.acknowledgeAll(session, "e-latest"))
        }
        reply = { throw HestiaFailure(HestiaFailureKind.Network) }
        assertEquals(HestiaAlarmAckAll.Failed, api.acknowledgeAll(session, "e-latest"))
    }

    @Test
    fun supportsAckAllProbesFeaturesAt0103() = runTest {
        val sent = mutableListOf<HestiaRequest>()
        var reply: () -> HestiaResponse = {
            HestiaResponse(
                200,
                """{"auth_contract":2,"features":["capabilities"],"qr_origin":null,"budget_native_edit":false,"budget_delegated_read":false,"receipt_device_group_detail":false,"receipt_device_evidence":false,"receipt_device_transaction_search":false}""",
            )
        }
        val api = HestiaAlarmApi { request -> sent += request; reply() }

        assertTrue(api.supportsAckAll(origin))
        val probe = sent.single()
        assertEquals("GET", probe.method)
        assertEquals(HestiaAuthFeaturesPath, probe.path)
        assertNull(probe.bearerToken)
        assertEquals(HestiaAlarmAckAllContract, probe.contractVersion)

        // Older hestia drops versioned flags when asked for 0.103.0.
        reply = { HestiaResponse(200, """{"auth_contract":2,"features":["capabilities"],"qr_origin":null}""") }
        assertFalse(api.supportsAckAll(origin))

        for (response in listOf(
            HestiaResponse(404),
            HestiaResponse(401),
            HestiaResponse(500),
            HestiaResponse(200, "not-json"),
            HestiaResponse(200, """{"auth_contract":1,"features":[],"budget_native_edit":true}"""),
        )) {
            reply = { response }
            assertFalse(api.supportsAckAll(origin))
        }
        reply = { throw HestiaFailure(HestiaFailureKind.Network) }
        assertFalse(api.supportsAckAll(origin))
    }

    @Test
    fun transportCapturesAckAllErrorBodiesAndRetryAfter() = runBlocking {
        var nextStatus = 404
        var nextBody = """{"ok":false,"error":"alarm_event_missing"}"""
        var nextType = "application/json"
        var nextRetryAfter: String? = null
        var capturedHeader: String? = null
        val transport = HttpsHestiaTransport(
            HttpsHestiaTransport.defaultClient.newBuilder().addInterceptor { chain ->
                capturedHeader = chain.request().header("X-Hestia-Contract-Version")
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(nextStatus)
                    .message("Synthetic response")
                    .apply { nextRetryAfter?.let { header("Retry-After", it) } }
                    .body(nextBody.toResponseBody(nextType.toMediaType()))
                    .build()
            }.build(),
        )
        val api = HestiaAlarmApi(transport)

        assertEquals(HestiaAlarmAckAll.BoundaryMissing, api.acknowledgeAll(session, "e1"))
        assertEquals(HestiaAlarmAckAllContract, capturedHeader)

        nextStatus = 404
        nextBody = ""
        nextType = "text/plain"
        assertEquals(HestiaAlarmAckAll.Unsupported, api.acknowledgeAll(session, "e1"))

        nextStatus = 400
        nextBody = """{"ok":false,"error":"contract_version_invalid"}"""
        nextType = "application/json"
        assertEquals(HestiaAlarmAckAll.Unsupported, api.acknowledgeAll(session, "e1"))

        nextStatus = 409
        nextBody = """{"ok":false,"error":"alarm_event_not_fired"}"""
        assertEquals(HestiaAlarmAckAll.NotFired, api.acknowledgeAll(session, "e1"))

        nextStatus = 429
        nextBody = """{"ok":false,"error":"alarm_rate_limited"}"""
        nextRetryAfter = "17"
        assertEquals(HestiaAlarmAckAll.RateLimited(17), api.acknowledgeAll(session, "e1"))
    }

    private fun json(text: String): JsonObject = Json.parseToJsonElement(text.trimIndent()) as JsonObject
}
