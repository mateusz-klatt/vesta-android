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
class HestiaBlindControlTest {
    private val first = requireNotNull(HestiaOrigin.parse("https://hestia.example"))
    private val second = requireNotNull(HestiaOrigin.parse("https://other.example"))

    @Test
    fun usesTheReleasedPerceptualScaleInsteadOfAUniformWireRange() {
        val fromWire = mapOf(0 to 0, 5 to 1, 10 to 1, 50 to 33, 64 to 50, 99 to 100)
        val toWire = mapOf(0 to 0, 1 to 10, 50 to 64, 100 to 99)
        fromWire.forEach { (wire, percent) -> assertEquals(percent, HestiaBlindPosition.percent(wire)) }
        toWire.forEach { (percent, wire) -> assertEquals(wire, HestiaBlindPosition.wireValue(percent)) }
        val wireSequence = (0..100).map(HestiaBlindPosition::wireValue)
        assertTrue(wireSequence.zipWithNext().all { (left, right) -> left <= right })
        assertTrue(wireSequence.none { it in 1..9 })
    }

    @Test
    fun onlyAReportedBlindLevelSuppliesAControllablePosition() {
        val devices = json("""{"devices":{
            "1":{"type":"blind","level":0},"2":{"type":"blind","level":64},
            "3":{"type":"blind","level":null},"4":{"type":"blind","level":"50"},
            "5":{"type":"blind","level":100},"6":{"type":"blind"},
            "7":{"type":"blind","level":50.5},"8":{"type":"light","level":50}}}""",
        ).hestiaRooms().single().devices
        assertEquals(listOf(0, 64, null, null, null, null, null, null), devices.map { it.blindLevel })
    }

    @Test
    fun postsCoverValueOnlyToTheSessionOrigin() = runTest {
        val server = BlindServer()
        val api = HestiaApi(server)
        val session = HestiaSession(first, "operator", "fake-session-token")
        val wrongOrigin = runCatching { api.setBlindPosition(second, session, 7, 64) }.exceptionOrNull() as HestiaFailure
        assertEquals(HestiaFailureKind.Unauthorized, wrongOrigin.kind)
        assertTrue(server.requests.isEmpty())

        api.setBlindPosition(first, session, 7, 64)
        val request = server.requests.single()
        assertEquals("POST", request.method)
        assertEquals("/api/control", request.path)
        assertEquals(first, request.origin)
        assertEquals("fake-session-token", request.bearerToken)
        assertEquals(json("""{"op":"cover","node":7,"value":64}"""), json(requireNotNull(request.body)))
    }

    @Test
    fun deniesReadOnlyRolesAndDevicesWithoutAReportedBlindPosition() = runTest {
        for (role in listOf("viewer", "future")) {
            val server = BlindServer(role)
            val model = connect(server)
            model.setBlindPosition("7", 50)
            runCurrent()
            assertTrue(server.requests.none { it.path == "/api/control" })
        }
        val server = BlindServer()
        val model = connect(server)
        model.setBlindPosition("7", 0)
        model.setBlindPosition("7", 101)
        model.setBlindPosition("8", 50)
        model.setBlindPosition("9", 50)
        runCurrent()
        assertTrue(server.requests.none { it.path == "/api/control" })
    }

    @Test
    fun sendsOneCommandAndKeepsTheReportedPositionUntilDiscoveryChanges() = runTest {
        val response = CompletableDeferred<HestiaResponse>()
        val server = BlindServer(role = null)
        server.control = { response.await() }
        val model = connect(server)
        model.setBlindPosition("7", 50)
        model.setBlindPosition("7", 51)
        runCurrent()

        assertTrue(model.ui.value.isBusy)
        assertEquals(0, model.blindLevel())
        val request = server.requests.single { it.path == "/api/control" }
        assertNull(request.bearerToken)
        assertEquals(json("""{"op":"cover","node":7,"value":64}"""), json(requireNotNull(request.body)))
        response.complete(accepted)
        runCurrent()
        assertEquals(0, model.blindLevel())
        assertFalse(model.ui.value.isBusy)

        server.snapshot = discovery(64)
        model.refreshHome()
        runCurrent()
        assertEquals(64, model.blindLevel())
        assertEquals(1, server.requests.count { it.path == "/api/control" })
    }

    @Test
    fun aLateCoverResponseDoesNotRefreshAfterChangingOrigin() = runTest {
        val response = CompletableDeferred<HestiaResponse>()
        val server = BlindServer()
        server.control = { withContext(NonCancellable) { response.await() } }
        val model = connect(server)
        val before = server.requests.count { it.path == "/api/discovery" }
        model.setBlindPosition("7", 50)
        runCurrent()
        try {
            assertTrue(model.ui.value.isBusy)
            model.changeServer()
            model.editAddress(second.address)
            model.connect()
            runCurrent()
        } finally {
            response.complete(accepted)
        }
        runCurrent()

        assertEquals(second, (model.ui.value.page as HestiaConnectionPage.Home).origin)
        assertEquals(before, server.requests.count { it.path == "/api/discovery" && it.origin == first })
        assertTrue(server.requests.filter { it.origin == second }.all { it.bearerToken == null && it.body == null })
    }

    private fun TestScope.connect(server: BlindServer): HestiaConnectionViewModel {
        val model = HestiaConnectionViewModel(HestiaApi(server), requestScope = backgroundScope)
        model.editAddress(first.address)
        model.connect()
        runCurrent()
        if (model.ui.value.page is HestiaConnectionPage.SignIn) {
            model.signIn("operator", "fake-password")
            runCurrent()
        }
        return model
    }

    private fun HestiaConnectionViewModel.blindLevel(): Int? =
        requireNotNull((ui.value.page as HestiaConnectionPage.Home).summary).rooms.single().devices.first().blindLevel

    private fun json(body: String) = Json.parseToJsonElement(body).jsonObject

    private inner class BlindServer(private val role: String? = "operator") : HestiaTransport {
        val requests = mutableListOf<HestiaRequest>()
        var control: suspend () -> HestiaResponse = { accepted }
        var snapshot = discovery(0)

        override suspend fun execute(request: HestiaRequest): HestiaResponse {
            requests += request
            return when (request.path) {
                "/api/whoami" -> when {
                    role == null || request.origin == second -> HestiaResponse(200, """{"user":null,"role":null}""")
                    request.bearerToken == null -> HestiaResponse(401)
                    else -> HestiaResponse(200, """{"user":"operator","role":"$role"}""")
                }
                "/api/login" -> HestiaResponse(200, """{"ok":true,"user":"operator","token":"fake-session-token"}""")
                "/api/discovery" -> snapshot
                "/api/control" -> control()
                "/api/logout" -> HestiaResponse(200, """{"ok":true}""")
                else -> error("Unexpected route")
            }
        }
    }

    private companion object {
        val accepted = HestiaResponse(200, """{"ok":true,"sent":"7e00"}""")

        fun discovery(level: Int) = HestiaResponse(200, """
            {"summary":{"total":3,"confirmed":3,"unknown":0},"devices":{
              "7":{"type":"blind","level":$level},
              "8":{"type":"blind","level":null},
              "9":{"type":"light","level":64}}}
        """.trimIndent())
    }
}
