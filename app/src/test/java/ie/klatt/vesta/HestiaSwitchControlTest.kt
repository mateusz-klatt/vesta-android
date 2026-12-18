package ie.klatt.vesta

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HestiaSwitchControlTest {
    private val first = requireNotNull(HestiaOrigin.parse("https://hestia.example"))
    private val second = requireNotNull(HestiaOrigin.parse("https://other.example"))
    private val session = HestiaSession(first, "viewer", "fake-session-token")

    @Test
    fun writesOnlyTheUnversionedLegacySwitchFieldsWithOriginScopedCredentials() = runTest {
        val server = SwitchServer()
        val api = HestiaApi(server)

        api.setSwitch(first, session, 7, on = true)
        api.setSwitch(first, null, 8, on = false, endpoint = 2)

        assertEquals(listOf("POST /api/control", "POST /api/control"), server.paths())
        assertEquals(listOf(first, first), server.requests.map { it.origin })
        assertEquals(listOf("fake-session-token", null), server.requests.map { it.bearerToken })
        assertEquals(
            json("""{"op":"switch","node":7,"on":true}"""),
            json(requireNotNull(server.requests[0].body)),
        )
        assertEquals(
            json("""{"op":"switch","node":8,"on":false,"endpoint":2}"""),
            json(requireNotNull(server.requests[1].body)),
        )
    }

    @Test
    fun refusesOtherOriginsAndDistinguishesUnavailableDeviceFromInvalidResponse() = runTest {
        val server = SwitchServer()
        val api = HestiaApi(server)
        val crossOrigin = runCatching { api.setSwitch(second, session, 7, on = true) }.exceptionOrNull() as HestiaFailure
        assertEquals(HestiaFailureKind.Unauthorized, crossOrigin.kind)
        assertTrue(server.requests.isEmpty())

        server.control = { HestiaResponse(503) }
        val unavailable = runCatching { api.setSwitch(first, session, 7, on = true) }.exceptionOrNull() as HestiaFailure
        assertEquals(HestiaFailureKind.DeviceUnavailable, unavailable.kind)
        server.control = { HestiaResponse(200, """{"ok":false}""") }
        val invalid = runCatching { api.setSwitch(first, session, 7, on = true) }.exceptionOrNull() as HestiaFailure
        assertEquals(HestiaFailureKind.InvalidResponse, invalid.kind)
        assertEquals(listOf("POST /api/control", "POST /api/control"), server.paths())
    }

    @Test
    fun aRefusedCommandStaysOnTheScreenAndReloadsTheDevices() = runTest {
        val server = SwitchServer()
        server.snapshot = HestiaResponse(200, """
            {"summary":{"total":2,"confirmed":2,"unknown":0},"devices":{
              "7":{"type":"light","switch":false,"endpoints":{}},
              "8":{"type":"light","switch":false,"endpoints":{}}}}
        """.trimIndent())
        val model = connect(server)
        fun nodes() = (model.ui.value.page as HestiaConnectionPage.Home).summary?.rooms
            ?.flatMap { room -> room.devices.map { it.node } }
        assertEquals(listOf("7", "8"), nodes())

        // An admin marked device 7 as inactive, so Hestia no longer lists it.
        server.control = {
            server.snapshot = HestiaResponse(200, """
                {"summary":{"total":1,"confirmed":1,"unknown":0},"devices":{
                  "8":{"type":"light","switch":false,"endpoints":{}}}}
            """.trimIndent())
            HestiaResponse(400, """{"ok":false,"error":"device_inactive"}""")
        }
        model.setSwitch("7", null, true)
        runCurrent()

        assertEquals(1, server.requests.count { it.path == "/api/control" })
        assertEquals(listOf("8"), nodes())
        assertEquals(R.string.hestia_alarm_refused, model.ui.value.message)
        assertFalse(model.ui.value.isBusy)

        server.control = { HestiaResponse(200, """{"ok":true}""") }
        model.setSwitch("8", null, true)
        runCurrent()
        assertNull(model.ui.value.message)
    }

    @Test
    fun parsesUnknownSwitchStateAndOnlyKnownChannels() {
        val room = json(
            """{"devices":{
              "7":{"type":"light","switch":null,"endpoints":null},
              "8":{"type":"plug","switch":false,"endpoints":{"2":true,"1":false,"3":true},
                   "endpoint_names":{"2":"Lamp"}},
              "9":{"type":"light","endpoints":{"3":true}},
              "10":{"type":"light","endpoint_names":{"1":"Ceiling"}},
              "11":{"type":"light","endpoints":{"1":"true"}},
              "12":{"type":"blind","switch":true},
              "013":{"type":"light","switch":true}}}""",
        ).hestiaRooms().single()
        val devices = room.devices.associateBy { it.node }
        assertNull(devices.getValue("7").switchOn)
        assertNull(devices.getValue("7").channels)
        assertEquals(false, devices.getValue("8").switchOn)
        assertEquals(
            listOf(HestiaSwitchChannel(1, null, false), HestiaSwitchChannel(2, "Lamp", true)),
            devices.getValue("8").channels,
        )
        for (node in listOf("9", "10", "11")) assertTrue(devices.getValue(node).channels?.isEmpty() == true)
        assertNull(devices.getValue("12").switchNode)
        assertNull(devices.getValue("013").switchNode)
    }

    @Test
    fun viewerUnknownRoleAndUnsupportedTargetsCannotDispatchSwitches() = runTest {
        for (role in listOf("viewer", "future")) {
            val server = SwitchServer(role)
            val model = connect(server)
            model.setSwitch("7", null, true)
            runCurrent()
            assertTrue(server.requests.none { it.path == "/api/control" })
        }
        val server = SwitchServer()
        val model = connect(server)
        for ((node, endpoint) in listOf("8" to null, "8" to 3, "9" to null, "7" to 1, "10" to null)) {
            model.setSwitch(node, endpoint, true)
        }
        runCurrent()
        assertTrue(server.requests.none { it.path == "/api/control" })
    }

    @Test
    fun aggregateRequiresKnownStateAndAnExplicitlyEmptyEndpointList() = runTest {
        val server = SwitchServer()
        server.snapshot = HestiaResponse(200, """
            {"summary":{"total":5,"confirmed":5,"unknown":0},"devices":{
              "7":{"type":"light","switch":null,"endpoints":null},
              "8":{"type":"light","switch":"false","endpoints":null},
              "9":{"type":"light","switch":false},
              "10":{"type":"light","endpoints":null},
              "11":{"type":"light","switch":false,"endpoints":{}}}}
        """.trimIndent())
        val model = connect(server)

        for (node in listOf("7", "8", "9", "10")) model.setSwitch(node, null, true)
        runCurrent()
        assertTrue(server.requests.none { it.path == "/api/control" })

        model.setSwitch("11", null, true)
        runCurrent()
        val control = server.requests.single { it.path == "/api/control" }
        assertEquals(json("""{"op":"switch","node":11,"on":true}"""), json(requireNotNull(control.body)))
        assertFalse(model.ui.value.isBusy)
    }

    @Test
    fun authOffSendsOneRequestAndOnlyDiscoveryChangesTheVisibleSwitch() = runTest {
        val server = SwitchServer(role = null)
        val response = CompletableDeferred<HestiaResponse>()
        server.control = { response.await() }
        val model = connect(server)

        model.setSwitch("7", null, true)
        model.setSwitch("7", null, true)
        runCurrent()
        assertTrue(model.ui.value.isBusy)
        assertEquals(false, model.singleSwitchState())
        assertNull(server.requests.single { it.path == "/api/control" }.bearerToken)

        response.complete(accepted)
        runCurrent()
        assertFalse(model.ui.value.isBusy)
        assertEquals(false, model.singleSwitchState())
        assertEquals(listOf("GET /api/whoami", "GET /api/discovery", "POST /api/control", "GET /api/discovery"), server.paths())

        server.snapshot = discovery(true)
        model.refreshHome()
        runCurrent()
        assertEquals(true, model.singleSwitchState())
    }

    @Test
    fun writeForbiddenKeepsDiscoveryAndStopsFurtherSwitchAttempts() = runTest {
        val server = SwitchServer()
        server.control = { HestiaResponse(403) }
        val model = connect(server)

        model.setSwitch("8", 2, false)
        runCurrent()
        assertTrue(model.ui.value.page is HestiaConnectionPage.Home)
        assertTrue(model.ui.value.switchControlDenied)
        assertEquals(R.string.hestia_control_forbidden, model.ui.value.message)
        assertFalse(model.ui.value.isBusy)
        assertEquals(
            json("""{"op":"switch","node":8,"on":false,"endpoint":2}"""),
            json(requireNotNull(server.requests.single { it.path == "/api/control" }.body)),
        )

        model.setSwitch("7", null, true)
        model.refreshHome()
        runCurrent()
        assertEquals(1, server.requests.count { it.path == "/api/control" })
        assertTrue(server.requests.none { it.path == "/api/logout" })
        assertEquals("/api/discovery", server.requests.last().path)
    }

    @Test
    fun forbiddenWriteRechecksRevokedRoomAccessWithoutReplayingTheCommand() = runTest {
        val server = SwitchServer()
        server.control = {
            server.snapshot = HestiaResponse(403)
            HestiaResponse(403)
        }
        val model = connect(server)

        model.setSwitch("7", null, true)
        runCurrent()
        val page = model.ui.value.page as HestiaConnectionPage.Home
        assertNull(page.summary)
        assertFalse(model.ui.value.isBusy)
        assertEquals(listOf("/api/control", "/api/discovery"), server.requests.takeLast(2).map { it.path })
        model.setSwitch("7", null, true)
        runCurrent()
        assertEquals(1, server.requests.count { it.path == "/api/control" })
        assertTrue(server.requests.none { it.path == "/api/logout" })
    }

    @Test
    fun unauthorizedWriteClearsTheExpiredHomeSession() = runTest {
        val server = SwitchServer()
        server.control = { HestiaResponse(401) }
        val model = connect(server)

        model.setSwitch("7", null, true)
        runCurrent()

        assertEquals(HestiaConnectionPage.SignIn(first), model.ui.value.page)
        assertEquals(R.string.hestia_session_ended, model.ui.value.message)
        assertFalse(model.ui.value.isBusy)
        assertEquals("/api/control", server.requests.last().path)
    }

    @Test
    fun aLateWriteCannotRefreshOrReplaceTheNewOrigin() = runTest {
        val server = SwitchServer()
        val response = CompletableDeferred<HestiaResponse>()
        server.control = { withContext(NonCancellable) { response.await() } }
        val model = connect(server)
        val firstDiscoveries = server.requests.count { it.path == "/api/discovery" }

        model.setSwitch("7", null, true)
        runCurrent()
        try {
            assertTrue(model.ui.value.isBusy)
            model.changeServer()
            model.editAddress(second.address)
            model.connect()
            runCurrent()
            assertEquals(second, (model.ui.value.page as HestiaConnectionPage.Home).origin)
        } finally {
            response.complete(accepted)
        }
        runCurrent()

        assertEquals(second, (model.ui.value.page as HestiaConnectionPage.Home).origin)
        assertEquals(firstDiscoveries, server.requests.count { it.origin == first && it.path == "/api/discovery" })
        assertTrue(server.requests.filter { it.origin == second }.all { it.bearerToken == null && it.body == null })
    }

    private fun TestScope.connect(server: SwitchServer): HestiaConnectionViewModel {
        val model = HestiaConnectionViewModel(HestiaApi(server), requestScope = backgroundScope)
        model.editAddress(first.address)
        model.connect()
        runCurrent()
        if (model.ui.value.page is HestiaConnectionPage.SignIn) {
            model.signIn("viewer", "fake-password")
            runCurrent()
        }
        return model
    }

    private fun HestiaConnectionViewModel.singleSwitchState(): Boolean? =
        requireNotNull((ui.value.page as HestiaConnectionPage.Home).summary).rooms.single().devices.first().switchOn

    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject

    private inner class SwitchServer(private val role: String? = "operator") : HestiaTransport {
        val requests = mutableListOf<HestiaRequest>()
        var control: suspend () -> HestiaResponse = { accepted }
        var snapshot = discovery(false)

        fun paths() = requests.map { "${it.method} ${it.path}" }

        override suspend fun execute(request: HestiaRequest): HestiaResponse {
            requests += request
            return when (request.path) {
                "/api/whoami" -> when {
                    role == null || request.origin == second -> HestiaResponse(200, """{"user":null,"role":null}""")
                    request.bearerToken == null -> HestiaResponse(401)
                    else -> HestiaResponse(200, """{"user":"viewer","role":"$role"}""")
                }
                "/api/login" -> HestiaResponse(200, """{"ok":true,"user":"viewer","token":"fake-session-token"}""")
                "/api/discovery" -> snapshot
                "/api/control" -> control()
                "/api/logout" -> HestiaResponse(200, """{"ok":true}""")
                else -> error("Unexpected route")
            }
        }
    }

    private companion object {
        val accepted = HestiaResponse(200, """{"ok":true,"sent":"7e00"}""")

        fun discovery(on: Boolean) = HestiaResponse(200, """
            {"summary":{"total":3,"confirmed":3,"unknown":0},"devices":{
              "7":{"type":"light","switch":$on,"endpoints":null},
              "8":{"type":"plug","endpoints":{"2":true}},
              "9":{"type":"light","endpoints":{"3":true}}}}
        """.trimIndent())
    }
}
