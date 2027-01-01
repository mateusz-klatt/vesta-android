package ie.klatt.vesta

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HestiaThermostatControlTest {
    private val first = requireNotNull(HestiaOrigin.parse("https://hestia.example"))
    private val second = requireNotNull(HestiaOrigin.parse("https://other.example"))

    @Test
    fun thermostatProjectionUsesStrictNullableWireFields() {
        val devices = json("""{"devices":{
            "1":{"type":"thermostat","thermostat_on":false,"setpoint":21.5,"temperature":-1.25},
            "2":{"type":"thermostat","thermostat_on":"true","setpoint":"22","temperature":"22"},
            "3":{"type":"thermostat","thermostat_on":1,"setpoint":1e309,"temperature":1e309},
            "4":{"type":"thermostat","thermostat_on":true,"setpoint":31,"temperature":null},
            "5":{"type":"thermostat","setpoint":4,"temperature":0},
            "6":{"type":"light","thermostat_on":true,"setpoint":22,"temperature":18},
            "7":{"type":"thermostat"}}}""",
        ).hestiaRooms().single().devices
        assertEquals(
            listOf(
                HestiaThermostat(false, 22, -1.25),
                HestiaThermostat(null, null, null),
                HestiaThermostat(null, null, null),
                HestiaThermostat(true, null, null),
                HestiaThermostat(null, 4, 0.0),
                null,
                HestiaThermostat(null, null, null),
            ),
            devices.map { it.thermostat },
        )
    }

    @Test
    fun usesReleasedCommandOrderAndRefreshesOncePerGesture() = runTest {
        val server = ThermostatServer()
        val model = connect(server)
        server.requests.clear()

        model.setThermostatTemperature("7", 28)
        runCurrent()
        model.setThermostatPower("7", false)
        runCurrent()
        model.setThermostatPower("7", true)
        runCurrent()

        assertEquals(
            listOf(
                "/api/control", "/api/control", "/api/discovery",
                "/api/control", "/api/control", "/api/discovery",
                "/api/control", "/api/discovery",
            ),
            server.requests.map { it.path },
        )
        assertControls(server, power(true), target(28), target(4), power(false), power(true))
        assertTrue(server.requests.all { it.origin == first && it.bearerToken == SessionToken })
    }

    @Test
    fun anUnrelatedFeatureRefreshDoesNotInterruptThermostatPowerOff() = runTest {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<HestiaResponse>()
        val server = ThermostatServer()
        server.control = { count ->
            if (count == 1) {
                started.complete(Unit)
                release.await()
            } else {
                accepted
            }
        }
        val model = connect(server)
        model.setThermostatPower("7", false)
        started.await()
        model.refreshCalendarBinding()
        runCurrent()
        assertTrue(server.requests.any { it.path == "/api/auth/features" })
        release.complete(accepted)
        runCurrent()
        assertControls(server, target(4), power(false))
        assertFalse(model.ui.value.isBusy)
    }

    @Test
    fun blocksReadOnlyRolesAndUnaddressableOrWrongDeviceTypes() = runTest {
        for (role in listOf("viewer", "future")) {
            val server = ThermostatServer(role)
            val model = connect(server)
            model.setThermostatTemperature("7", 22)
            model.setThermostatPower("7", false)
            runCurrent()
            assertControls(server)
        }

        val server = ThermostatServer()
        val model = connect(server)
        for (node in listOf("8", "9", "07", "256")) {
            model.setThermostatTemperature(node, 22)
            model.setThermostatPower(node, true)
        }
        model.setThermostatTemperature("7", 3)
        model.setThermostatTemperature("7", 29)
        runCurrent()
        assertControls(server)
    }

    @Test
    fun waitsForAnAcknowledgementAndAppliesOnlyDiscoveredState() = runTest {
        val response = CompletableDeferred<HestiaResponse>()
        val server = ThermostatServer(role = null)
        server.control = { index -> if (index == 1) response.await() else accepted }
        val model = connect(server)
        server.requests.clear()

        model.setThermostatTemperature("7", 22)
        model.setThermostatPower("7", false)
        runCurrent()
        assertTrue(model.ui.value.isBusy)
        assertControls(server, power(true))
        assertEquals(HestiaThermostat(false, 20, 19.25), model.thermostat())

        server.snapshot = discovery(on = true, setpoint = 22)
        response.complete(accepted)
        runCurrent()
        assertControls(server, power(true), target(22))
        assertEquals("/api/discovery", server.requests.last().path)
        assertTrue(server.requests.all { it.bearerToken == null })
        assertEquals(HestiaThermostat(true, 22, 19.25), model.thermostat())
        assertFalse(model.ui.value.isBusy)
    }

    @Test
    fun rejectsNonBooleanOrNegativeAcknowledgementWithoutSendingFollowUp() = runTest {
        for (body in listOf("""{"ok":"true"}""", """{"ok":false}""")) {
            val server = ThermostatServer()
            server.control = { HestiaResponse(200, body) }
            val model = connect(server)
            server.requests.clear()

            model.setThermostatPower("7", false)
            runCurrent()

            assertControls(server, target(4))
            assertEquals(listOf("/api/control", "/api/discovery"), server.requests.map { it.path })
            assertEquals(R.string.hestia_invalid_response, model.ui.value.message)
            assertFalse(model.ui.value.isBusy)
        }
    }

    @Test
    fun partialFailureRefreshesOnceWithoutRetryingEitherWrite() = runTest {
        val server = ThermostatServer()
        server.control = { index ->
            if (index == 1) {
                server.snapshot = discovery(on = true, setpoint = 20)
                accepted
            } else {
                HestiaResponse(503)
            }
        }
        val model = connect(server)
        server.requests.clear()

        model.setThermostatTemperature("7", 22)
        runCurrent()

        assertControls(server, power(true), target(22))
        assertEquals(listOf("/api/control", "/api/control", "/api/discovery"), server.requests.map { it.path })
        assertEquals(HestiaThermostat(true, 20, 19.25), model.thermostat())
        assertEquals(R.string.hestia_control_unavailable, model.ui.value.message)
        assertFalse(model.ui.value.isBusy)
    }

    @Test
    fun aRefusedStepStopsThereAndReloadsOnce() = runTest {
        for (refusedStep in 1..2) {
            val server = ThermostatServer()
            server.control = { index ->
                if (index < refusedStep) accepted else HestiaResponse(400, """{"ok":false,"error":"device_inactive"}""")
            }
            val model = connect(server)
            server.requests.clear()

            model.setThermostatTemperature("7", 22)
            runCurrent()

            assertControls(server, *listOf(power(true), target(22)).take(refusedStep).toTypedArray())
            assertEquals(1, server.requests.count { it.path == "/api/discovery" })
            assertEquals(R.string.hestia_alarm_refused, model.ui.value.message)
            assertFalse(model.ui.value.isBusy)
        }
    }

    @Test
    fun changingOriginWhileFirstCommandIsPendingPreventsFollowUp() = runTest {
        val response = CompletableDeferred<HestiaResponse>()
        val server = ThermostatServer()
        server.control = { withContext(NonCancellable) { response.await() } }
        val model = connect(server)
        server.requests.clear()

        model.setThermostatTemperature("7", 22)
        runCurrent()
        try {
            assertControls(server, power(true))
            model.changeServer()
            model.editAddress(second.address)
            model.connect()
            runCurrent()
        } finally {
            response.complete(accepted)
        }
        runCurrent()

        assertControls(server, power(true))
        assertFalse(server.requests.any { it.path == "/api/discovery" && it.origin == first })
        assertTrue(server.requests.filter { it.origin == second }.all { it.bearerToken == null && it.body == null })
        assertEquals(second, (model.ui.value.page as HestiaConnectionPage.Home).origin)
    }

    @Test
    fun liveDiscoveryWithdrawalWhileFirstCommandIsPendingPreventsFollowUp() = runTest {
        val changes = listOf(
            HestiaResponse(200, """{"summary":{"total":0,"confirmed":0,"unknown":0},"devices":{}}"""),
            HestiaResponse(200, """
                {"summary":{"total":1,"confirmed":1,"unknown":0},"devices":{"7":{"type":"blind","level":0}}}
            """.trimIndent()),
            HestiaResponse(403),
        )
        for (discoveryChange in changes) {
            val response = CompletableDeferred<HestiaResponse>()
            val deviceChanged = CompletableDeferred<Unit>()
            val server = ThermostatServer()
            server.control = { index -> if (index == 1) response.await() else accepted }
            val model = connect(server, HestiaEventSource { origin, token ->
                assertEquals(first, origin)
                assertEquals(SessionToken, token)
                flow {
                    deviceChanged.await()
                    emit(emptySet())
                    awaitCancellation()
                }
            })
            server.requests.clear()
            val watcher = backgroundScope.launch { model.watchHome() }

            try {
                model.setThermostatTemperature("7", 22)
                runCurrent()
                assertControls(server, power(true))

                server.snapshot = discoveryChange
                deviceChanged.complete(Unit)
                runCurrent()
                assertEquals(listOf("/api/control", "/api/discovery"), server.requests.map { it.path })
                assertTrue(model.ui.value.isBusy)
                val latest = (model.ui.value.page as HestiaConnectionPage.Home).summary
                assertEquals(discoveryChange.status != 403, latest != null)
                assertTrue(latest?.rooms.orEmpty().flatMap { it.devices }.none { it.thermostat != null })
            } finally {
                response.complete(accepted)
                watcher.cancel()
            }
            runCurrent()

            assertControls(server, power(true))
            assertTrue(server.requests.all { it.origin == first && it.bearerToken == SessionToken })
            assertEquals(
                HestiaIdentity.User("operator", HestiaRole.Operator),
                (model.ui.value.page as HestiaConnectionPage.Home).identity,
            )
            val expectedMessage = if (discoveryChange.status == 403) null else R.string.hestia_control_unavailable
            assertEquals(expectedMessage, model.ui.value.message)
            assertFalse(model.ui.value.isBusy)
        }
    }

    private fun TestScope.connect(
        server: ThermostatServer,
        events: HestiaEventSource = HestiaEventSource { _, _ -> emptyFlow() },
    ): HestiaConnectionViewModel {
        val model = HestiaConnectionViewModel(HestiaApi(server, events), requestScope = backgroundScope)
        model.editAddress(first.address)
        model.connect()
        runCurrent()
        if (model.ui.value.page is HestiaConnectionPage.SignIn) {
            model.signIn("operator", "fake-password")
            runCurrent()
        }
        return model
    }

    private fun HestiaConnectionViewModel.thermostat(): HestiaThermostat? =
        requireNotNull((ui.value.page as HestiaConnectionPage.Home).summary).rooms.single().devices
            .single { it.node == "7" }.thermostat

    private fun assertControls(server: ThermostatServer, vararg bodies: String) {
        val requests = server.requests.filter { it.path == "/api/control" }
        assertTrue(requests.all { it.method == "POST" && it.origin == first })
        assertEquals(bodies.map(::json), requests.map { json(requireNotNull(it.body)) })
    }

    private fun json(body: String) = Json.parseToJsonElement(body).jsonObject

    private inner class ThermostatServer(private val role: String? = "operator") : HestiaTransport {
        val requests = mutableListOf<HestiaRequest>()
        var control: suspend (Int) -> HestiaResponse = { accepted }
        var snapshot = discovery()
        private var commandCount = 0

        override suspend fun execute(request: HestiaRequest): HestiaResponse {
            requests += request
            return when (request.path) {
                "/api/whoami" -> when {
                    role == null || request.origin == second -> HestiaResponse(200, """{"user":null,"role":null}""")
                    request.bearerToken == null -> HestiaResponse(401)
                    else -> HestiaResponse(200, """{"user":"operator","role":"$role"}""")
                }
                "/api/login" -> HestiaResponse(200, """{"ok":true,"user":"operator","token":"$SessionToken"}""")
                "/api/discovery" -> snapshot
                "/api/control" -> control(++commandCount)
                "/api/logout" -> HestiaResponse(200, """{"ok":true}""")
                "/api/auth/features" -> HestiaResponse(200, """{"auth_contract":2,"features":["future_flag"]}""")
                else -> error("Unexpected route")
            }
        }
    }

    private companion object {
        const val SessionToken = "fake-session-token"
        val accepted = HestiaResponse(200, """{"ok":true,"sent":"7e00"}""")

        fun power(on: Boolean) = """{"node":7,"op":"thermostat_power","on":$on}"""

        fun target(celsius: Int) = """{"node":7,"op":"thermostat","celsius":$celsius}"""

        fun discovery(on: Boolean = false, setpoint: Int = 20) = HestiaResponse(200, """
            {"summary":{"total":4,"confirmed":4,"unknown":0},"devices":{
              "7":{"type":"thermostat","thermostat_on":$on,"setpoint":$setpoint,"temperature":19.25},
              "8":{"type":"blind","level":0},
              "07":{"type":"thermostat","thermostat_on":true},
              "256":{"type":"thermostat","thermostat_on":false}}}
        """.trimIndent())
    }
}
