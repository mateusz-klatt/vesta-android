package ie.klatt.vesta

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HestiaAirConditioningControlTest {
    private val first = requireNotNull(HestiaOrigin.parse("https://hestia.example"))
    private val second = requireNotNull(HestiaOrigin.parse("https://other.example"))

    @Test
    fun operatorSendsOneUnversionedCommandAndReadsDiscoveryAfterTheReply() = runTest {
        val response = CompletableDeferred<HestiaResponse>()
        val server = IrServer()
        server.ir = { response.await() }
        val model = connect(server)
        val initialRequests = server.requests.size

        model.sendAirConditioning(first, Cool21)
        model.sendAirConditioning(first, Off)
        runCurrent()

        assertTrue(model.ui.value.isBusy)
        val write = server.requests.drop(initialRequests).single()
        assertEquals(first, write.origin)
        assertEquals("POST", write.method)
        assertEquals("/api/ir", write.path)
        assertEquals("fake-session-token", write.bearerToken)
        assertNull(write.contractVersion)
        assertTrue(write.query.isEmpty())
        assertEquals(
            Json.parseToJsonElement("""{"file":"fixture-climate.ir","button":"on_cool_21"}"""),
            Json.parseToJsonElement(requireNotNull(write.body)),
        )

        server.mode = "away"
        response.complete(accepted)
        runCurrent()

        assertEquals(listOf("POST /api/ir", "GET /api/discovery"), server.requests.drop(initialRequests).routes())
        assertEquals("fake-session-token", server.requests.last().bearerToken)
        assertEquals("away", model.mode())
        assertFalse(model.ui.value.isBusy)
    }

    @Test
    fun wrongOriginAndCommandsMissingFromTheCurrentAdvertisementCannotSendIr() = runTest {
        val server = IrServer()
        val model = connect(server)
        val initialRequests = server.requests.size

        model.sendAirConditioning(second, Cool21)
        listOf(
            HestiaIrCommand("other.ir", "on_cool_21"),
            HestiaIrCommand(File, "on_cool_22"), // Advertised as an adjustment only.
            HestiaIrCommand(File, "cool_21"),
            HestiaIrCommand(File, "fan"),
            HestiaIrCommand(File, "on_cool_021"),
        ).forEach { model.sendAirConditioning(first, it) }
        runCurrent()
        assertEquals(initialRequests, server.requests.size)

        server.climate = """{"file":"$File","power_on":{"cool":[23]},"presets":["fan"]}"""
        model.refreshHome()
        runCurrent()
        model.sendAirConditioning(first, Cool21)
        model.sendAirConditioning(first, Off)
        runCurrent()

        assertEquals(listOf("GET /api/discovery"), server.requests.drop(initialRequests).routes())
        assertFalse(model.ui.value.isBusy)
    }

    @Test
    fun viewerCannotSendAnAdvertisedCommand() = runTest {
        val server = IrServer(role = "viewer")
        val model = connect(server)
        val initialRequests = server.requests.size

        model.sendAirConditioning(first, Cool21)
        model.sendAirConditioning(first, Off)
        runCurrent()

        assertEquals(initialRequests, server.requests.size)
        assertFalse(model.ui.value.isBusy)
    }

    @Test
    fun forbiddenIrRefreshesReadAccessAndBlocksFurtherCommands() = runTest {
        val server = IrServer()
        server.ir = { HestiaResponse(403) }
        val model = connect(server)
        val initialRequests = server.requests.size

        model.sendAirConditioning(first, Off)
        runCurrent()
        model.sendAirConditioning(first, Cool21)
        runCurrent()

        assertEquals(listOf("POST /api/ir", "GET /api/discovery"), server.requests.drop(initialRequests).routes())
        assertEquals(
            Json.parseToJsonElement("""{"file":"fixture-climate.ir","button":"off"}"""),
            Json.parseToJsonElement(requireNotNull(server.requests[initialRequests].body)),
        )
        assertTrue(model.ui.value.switchControlDenied)
        assertEquals("home", model.mode())
        assertFalse(model.ui.value.isBusy)
    }

    @Test
    fun ambiguousIrFailuresOnlyReconcileWithDiscovery() = runTest {
        val failures = listOf<suspend () -> HestiaResponse>(
            { throw HestiaFailure(HestiaFailureKind.Network) },
            { HestiaResponse(503, """{"ok":false,"error":"IR response timed out"}""") },
        )
        for (fail in failures) {
            val server = IrServer()
            val model = connect(server)
            val initialRequests = server.requests.size
            server.ir = {
                server.mode = "away"
                fail()
            }

            model.sendAirConditioning(first, Cool21)
            runCurrent()

            assertEquals(listOf("POST /api/ir", "GET /api/discovery"), server.requests.drop(initialRequests).routes())
            assertEquals("away", model.mode())
            assertNotNull(model.ui.value.message)
            assertFalse(model.ui.value.isBusy)
        }
    }

    @Test
    fun aRefusedIrCommandSaysSoAndReloadsTheDevices() = runTest {
        val server = IrServer()
        val model = connect(server)
        val initialRequests = server.requests.size
        server.ir = { HestiaResponse(400, """{"ok":false,"error":"device_inactive"}""") }

        model.sendAirConditioning(first, Cool21)
        runCurrent()

        assertEquals(listOf("POST /api/ir", "GET /api/discovery"), server.requests.drop(initialRequests).routes())
        assertEquals(R.string.hestia_alarm_refused, model.ui.value.message)
        assertFalse(model.ui.value.isBusy)
    }

    @Test
    fun lateIrReplyCannotRefreshTheOldSessionAfterChangingOrigin() = runTest {
        val response = CompletableDeferred<HestiaResponse>()
        val server = IrServer()
        server.ir = { withContext(NonCancellable) { response.await() } }
        val model = connect(server)
        val initialRequests = server.requests.size

        model.sendAirConditioning(first, Cool21)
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
        val requests = server.requests.drop(initialRequests)
        assertEquals(listOf("POST /api/ir", "POST /api/logout"), requests.filter { it.origin == first }.routes())
        assertTrue(requests.filter { it.origin == second }.all { it.method == "GET" && it.bearerToken == null })
        assertFalse(model.ui.value.isBusy)
    }

    private fun TestScope.connect(server: IrServer): HestiaConnectionViewModel {
        val model = HestiaConnectionViewModel(HestiaApi(server), requestScope = backgroundScope)
        model.editAddress(first.address)
        model.connect()
        runCurrent()
        model.signIn("fixture-user", "fake-password")
        runCurrent()
        assertTrue(model.ui.value.page is HestiaConnectionPage.Home)
        return model
    }

    private fun HestiaConnectionViewModel.mode() = (ui.value.page as HestiaConnectionPage.Home).summary?.mode

    private fun List<HestiaRequest>.routes() = map { "${it.method} ${it.path}" }

    private inner class IrServer(private val role: String = "operator") : HestiaTransport {
        val requests = mutableListOf<HestiaRequest>()
        var ir: suspend () -> HestiaResponse = { accepted }
        var mode = "home"
        var climate = """{"file":"$File","modes":{"cool":[21,22,23]},"power_on":{"cool":[21,23]},
            "presets":["off","fan"]}""".trimIndent()

        override suspend fun execute(request: HestiaRequest): HestiaResponse {
            requests += request
            return when (request.path) {
                "/api/auth/features" -> HestiaResponse(404)
                "/api/whoami" -> when {
                    request.origin == second -> HestiaResponse(200, """{"user":null,"role":null}""")
                    request.bearerToken == null -> HestiaResponse(401)
                    else -> HestiaResponse(200, """{"user":"fixture-user","role":"$role"}""")
                }
                "/api/login" -> HestiaResponse(200, """{"ok":true,"user":"fixture-user","token":"fake-session-token"}""")
                "/api/discovery" -> HestiaResponse(200, """
                    {"summary":{"total":0,"confirmed":0,"unknown":0},"devices":{},"mode":"$mode",
                     "klima":$climate,"klima_state":null}
                """.trimIndent())
                "/api/ir" -> ir()
                "/api/logout" -> HestiaResponse(200, """{"ok":true}""")
                else -> error("Unexpected route ${request.path}")
            }
        }
    }

    private companion object {
        const val File = "fixture-climate.ir"
        val Cool21 = HestiaIrCommand(File, "on_cool_21")
        val Off = HestiaIrCommand(File, "off")
        val accepted = HestiaResponse(200, """{"ok":true}""")
    }
}
