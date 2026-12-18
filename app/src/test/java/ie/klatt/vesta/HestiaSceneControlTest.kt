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
class HestiaSceneControlTest {
    private val first = requireNotNull(HestiaOrigin.parse("https://hestia.example"))
    private val second = requireNotNull(HestiaOrigin.parse("https://other.example"))

    @Test
    fun usesTheFourReleasedSceneRequestsWithoutValuesOrWrongOriginCredentials() = runTest {
        val server = SceneServer()
        val api = HestiaApi(server)
        val session = HestiaSession(first, "operator", "fake-session-token")
        val gestures = mapOf(
            HestiaScene.LightsOn to "lights_on",
            HestiaScene.LightsOff to "lights_off",
            HestiaScene.BlindsUp to "blinds_up",
            HestiaScene.BlindsDown to "blinds_down",
        )

        val wrongOrigin = runCatching { api.runScene(second, session, HestiaScene.LightsOn) }.exceptionOrNull() as HestiaFailure
        assertEquals(HestiaFailureKind.Unauthorized, wrongOrigin.kind)
        assertTrue(server.requests.isEmpty())
        gestures.keys.forEach { api.runScene(first, session, it) }

        assertEquals(gestures.size, server.requests.size)
        server.requests.zip(gestures.values).forEach { (request, operation) ->
            assertEquals("POST", request.method)
            assertEquals("/api/scene", request.path)
            assertEquals(first, request.origin)
            assertEquals("fake-session-token", request.bearerToken)
            assertEquals(json("""{"op":"$operation"}"""), json(requireNotNull(request.body)))
        }
    }

    @Test
    fun sceneAvailabilityUsesActualCategoriesEvenWithoutReportedPositions() = runTest {
        val server = SceneServer(role = null)
        server.devices = """{"7":{"type":"plug","switch":false},"8":{"type":"blind","level":null}}"""
        val model = connect(server)
        val summary = requireNotNull((model.ui.value.page as HestiaConnectionPage.Home).summary)
        assertFalse(summary.hasSceneCategory(HestiaSceneCategory.Lights))
        assertTrue(summary.hasSceneCategory(HestiaSceneCategory.Blinds))

        model.runScene(HestiaScene.LightsOn)
        model.runScene(HestiaScene.BlindsUp)
        runCurrent()
        val write = server.requests.single { it.path == "/api/scene" }
        assertNull(write.bearerToken)
        assertEquals(json("""{"op":"blinds_up"}"""), json(requireNotNull(write.body)))
    }

    @Test
    fun viewersAndUnknownRolesCannotRunScenes() = runTest {
        for (role in listOf("viewer", "future")) {
            val server = SceneServer(role)
            val model = connect(server)
            HestiaScene.entries.forEach { model.runScene(it) }
            model.setAllBlindsPosition(50)
            runCurrent()
            assertTrue(server.requests.none { it.path == "/api/scene" })
        }
    }

    @Test
    fun setsThePerceptualPositionOnceEvenWhenItEqualsTheAverageOfUnequalBlinds() = runTest {
        val response = CompletableDeferred<HestiaResponse>()
        val server = SceneServer()
        server.devices = """{"7":{"type":"blind","level":0},"8":{"type":"blind","level":99}}"""
        server.scene = { response.await() }
        val model = connect(server)

        model.setAllBlindsPosition(-1)
        model.setAllBlindsPosition(101)
        runCurrent()
        assertTrue(server.requests.none { it.path == "/api/scene" })

        model.setAllBlindsPosition(50)
        model.setAllBlindsPosition(25)
        runCurrent()
        val write = server.requests.single { it.path == "/api/scene" }
        assertEquals(json("""{"op":"blinds_set","value":64}"""), json(requireNotNull(write.body)))
        assertTrue(server.requests.none { it.path == "/api/control" })
        assertTrue(model.ui.value.isBusy)

        server.devices = """{"7":{"type":"blind","level":99},"8":{"type":"blind","level":99}}"""
        response.complete(accepted)
        runCurrent()

        val summary = (model.ui.value.page as HestiaConnectionPage.Home).summary
        assertEquals(100, summary?.averageBlindPercent())
        assertFalse(model.ui.value.isBusy)
        assertEquals("/api/discovery", server.requests.last().path)
    }

    @Test
    fun usesOneRequestAndOnlyDiscoveryChangesPerDeviceState() = runTest {
        val response = CompletableDeferred<HestiaResponse>()
        val server = SceneServer()
        server.scene = { response.await() }
        val model = connect(server)

        model.runScene(HestiaScene.LightsOn)
        model.runScene(HestiaScene.BlindsUp)
        runCurrent()
        assertTrue(model.ui.value.isBusy)
        assertEquals(false, model.lightState())
        assertEquals(1, server.requests.count { it.path == "/api/scene" })
        assertTrue(server.requests.none { it.path == "/api/control" })

        response.complete(accepted)
        runCurrent()
        assertFalse(model.ui.value.isBusy)
        assertEquals(false, model.lightState())
        assertEquals("/api/discovery", server.requests.last().path)

        server.devices = devices(on = true)
        model.refreshHome()
        runCurrent()
        assertEquals(true, model.lightState())
        assertEquals(1, server.requests.count { it.path == "/api/scene" })
    }

    @Test
    fun sceneForbiddenRetainsDiscoveryAndBlocksMoreControlRequests() = runTest {
        val server = SceneServer()
        server.scene = { HestiaResponse(403) }
        val model = connect(server)

        model.runScene(HestiaScene.BlindsDown)
        runCurrent()
        assertTrue(model.ui.value.page is HestiaConnectionPage.Home)
        assertTrue(model.ui.value.switchControlDenied)
        model.runScene(HestiaScene.LightsOn)
        model.setSwitch("7", null, true)
        model.refreshHome()
        runCurrent()

        assertEquals(1, server.requests.count { it.path == "/api/scene" })
        assertTrue(server.requests.none { it.path == "/api/control" || it.path == "/api/logout" })
        assertEquals(first, server.requests.last { it.path == "/api/discovery" }.origin)
    }

    @Test
    fun ambiguousSceneFailureRefreshesDiscoveryWithoutResendingTheScene() = runTest {
        val failures = mapOf(
            HestiaFailureKind.Network to R.string.hestia_network_unavailable,
            HestiaFailureKind.InvalidResponse to R.string.hestia_invalid_response,
            HestiaFailureKind.CommandRefused to R.string.hestia_alarm_refused,
        )
        for ((failure, message) in failures) {
            val server = SceneServer()
            val model = connect(server)
            server.scene = {
                server.devices = devices(on = true)
                throw HestiaFailure(failure)
            }

            model.runScene(HestiaScene.LightsOn)
            runCurrent()

            assertEquals(listOf("/api/scene", "/api/discovery"), server.requests.takeLast(2).map { it.path })
            assertEquals(1, server.requests.count { it.path == "/api/scene" })
            assertEquals(true, model.lightState())
            assertEquals(message, model.ui.value.message)
            assertFalse(model.ui.value.isBusy)
        }
    }

    @Test
    fun aLateSceneResponseCannotRefreshAnOldSessionAfterChangingOrigin() = runTest {
        val response = CompletableDeferred<HestiaResponse>()
        val server = SceneServer()
        server.scene = { withContext(NonCancellable) { response.await() } }
        val model = connect(server)
        val previousReads = server.requests.count { it.path == "/api/discovery" }
        model.runScene(HestiaScene.LightsOff)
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
        assertEquals(previousReads, server.requests.count { it.path == "/api/discovery" && it.origin == first })
        assertTrue(server.requests.filter { it.origin == second }.all { it.bearerToken == null && it.body == null })
    }

    private fun TestScope.connect(server: SceneServer): HestiaConnectionViewModel {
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

    private fun HestiaConnectionViewModel.lightState(): Boolean? =
        requireNotNull((ui.value.page as HestiaConnectionPage.Home).summary).rooms.single().devices.first().switchOn

    private fun json(body: String) = Json.parseToJsonElement(body).jsonObject

    private inner class SceneServer(private val role: String? = "operator") : HestiaTransport {
        val requests = mutableListOf<HestiaRequest>()
        var scene: suspend () -> HestiaResponse = { accepted }
        var devices = devices(on = false)

        override suspend fun execute(request: HestiaRequest): HestiaResponse {
            requests += request
            return when (request.path) {
                "/api/auth/features" -> HestiaResponse(404)
                "/api/whoami" -> when {
                    role == null || request.origin == second -> HestiaResponse(200, """{"user":null,"role":null}""")
                    request.bearerToken == null -> HestiaResponse(401)
                    else -> HestiaResponse(200, """{"user":"operator","role":"$role"}""")
                }
                "/api/login" -> HestiaResponse(200, """{"ok":true,"user":"operator","token":"fake-session-token"}""")
                "/api/discovery" -> HestiaResponse(200, """{"summary":{"total":2,"confirmed":2,"unknown":0},"devices":$devices}""")
                "/api/scene" -> scene()
                "/api/logout" -> HestiaResponse(200, """{"ok":true}""")
                else -> error("Unexpected route")
            }
        }
    }

    private companion object {
        val accepted = HestiaResponse(200, """{"ok":true,"sent":1,"total":2}""")

        fun devices(on: Boolean) = """{
            "7":{"type":"light","switch":$on,"endpoints":null},"8":{"type":"blind","level":null}}
        """.trimIndent()
    }
}
