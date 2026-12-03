package ie.klatt.vesta

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "en-rUS-w480dp-h1000dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HestiaThermostatScreenTest {
    @get:Rule val compose = createComposeRule()

    private val requestScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val displaySettings = DisplaySettings(RuntimeEnvironment.getApplication())
    private val initialTemperature = displaySettings.temperature

    @After
    fun reset() {
        requestScope.cancel()
        displaySettings.temperature = initialTemperature
    }

    @Test
    fun thermostatShowsFahrenheitAndPowersOffOnlyAfterSettingTheCelsiusFrostFloor() {
        displaySettings.temperature = TemperatureScale.Fahrenheit
        val frostFloorResponse = CompletableDeferred<HestiaResponse>()
        val controlRequests = mutableListOf<HestiaRequest>()
        var reportedOn = true
        var reportedSetpoint = 25.0
        showScreen { request ->
            when (request.path) {
                "/api/discovery" -> discovery(reportedOn, reportedSetpoint, temperature = 20.0)
                "/api/control" -> {
                    controlRequests += request
                    if (controlRequests.size == 1) {
                        frostFloorResponse.await()
                    } else {
                        reportedSetpoint = 4.0
                        reportedOn = false
                        controlResponse
                    }
                }
                else -> error("Unexpected route ${request.path}")
            }
        }

        compose.onNodeWithText("68°F → 77°F", useUnmergedTree = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Target 77°F", useUnmergedTree = true).performScrollTo().assertIsDisplayed()
        val power = compose.onNode(hasText("Fixture radiator") and isToggleable())
        power.performScrollTo().assertIsOn().performClick()
        power.assertIsNotEnabled()
        compose.runOnIdle {
            val write = controlRequests.single()
            assertEquals("POST", write.method)
            assertNull(write.bearerToken)
            val payload = Json.parseToJsonElement(requireNotNull(write.body)).jsonObject
            assertEquals(setOf("op", "node", "celsius"), payload.keys)
            assertEquals("thermostat", payload.getValue("op").jsonPrimitive.content)
            assertEquals("7", payload.getValue("node").jsonPrimitive.content)
            val celsius = payload.getValue("celsius").jsonPrimitive
            assertFalse(celsius.isString)
            assertEquals(4.0, requireNotNull(celsius.doubleOrNull), 0.0)
            frostFloorResponse.complete(controlResponse)
        }

        power.assertIsOff()
        compose.runOnIdle {
            assertEquals(2, controlRequests.size)
            val write = controlRequests.last()
            assertEquals("POST", write.method)
            assertNull(write.bearerToken)
            assertEquals(
                Json.parseToJsonElement("""{"op":"thermostat_power","node":7,"on":false}"""),
                Json.parseToJsonElement(requireNotNull(write.body)),
            )
        }
    }

    @Test
    fun thermostatWithUnknownStateStartsAt21CAndCommitsANewTargetFromAccessibility() {
        displaySettings.temperature = TemperatureScale.Celsius
        val powerOnResponse = CompletableDeferred<HestiaResponse>()
        val requests = mutableListOf<HestiaRequest>()
        var reportedSetpoint: Double? = null
        var reportedOn: Boolean? = null
        showScreen { request ->
            requests += request
            when (request.path) {
                "/api/discovery" -> discovery(reportedOn, reportedSetpoint)
                "/api/control" -> if (requests.count { it.path == "/api/control" } == 1) {
                    powerOnResponse.await()
                } else {
                    reportedSetpoint = 23.0
                    reportedOn = true
                    controlResponse
                }
                else -> error("Unexpected route ${request.path}")
            }
        }

        val defaultTarget = compose.onNodeWithText("Target 21°", useUnmergedTree = true)
        defaultTarget.performScrollTo().assertIsDisplayed()
        val power = compose.onNode(hasText("Fixture radiator") and isToggleable())
        power.assertIsOff()
        val slider = compose.onNodeWithContentDescription("Fixture radiator, Thermostat")
        slider.performScrollTo().performSemanticsAction(SemanticsActions.SetProgress) { select ->
            assertTrue(select(23f))
        }
        slider.assertIsNotEnabled()
        defaultTarget.assertIsDisplayed()
        power.assertIsOff()
        compose.runOnIdle {
            assertEquals(listOf("GET /api/discovery", "POST /api/control"), requests.map { "${it.method} ${it.path}" })
            assertEquals(
                Json.parseToJsonElement("""{"op":"thermostat_power","node":7,"on":true}"""),
                Json.parseToJsonElement(requireNotNull(requests[1].body)),
            )
            powerOnResponse.complete(controlResponse)
        }

        compose.onNodeWithText("Target 23°", useUnmergedTree = true).assertIsDisplayed()
        power.assertIsOn()
        compose.runOnIdle {
            assertEquals(
                listOf("GET /api/discovery", "POST /api/control", "POST /api/control", "GET /api/discovery"),
                requests.map { "${it.method} ${it.path}" },
            )
            assertEquals(
                Json.parseToJsonElement("""{"op":"thermostat","node":7,"celsius":23}"""),
                Json.parseToJsonElement(requireNotNull(requests[2].body)),
            )
        }
    }

    private fun showScreen(reply: suspend (HestiaRequest) -> HestiaResponse) {
        val api = HestiaApi(HestiaTransport { request ->
            when (request.path) {
                "/api/auth/features" -> HestiaResponse(404)
                "/api/whoami" -> HestiaResponse(200, """{"user":null,"role":null}""")
                else -> reply(request)
            }
        }, HestiaEventSource { _, _ -> flow { awaitCancellation() } })
        val viewModel = HestiaConnectionViewModel(api, requestScope)
        compose.setContent {
            MaterialTheme { HestiaConnectionScreen(viewModel, onReceipts = {}) }
        }
        compose.runOnIdle {
            viewModel.editAddress("https://hestia.example")
            viewModel.connect()
        }
    }

    private fun discovery(on: Boolean?, setpoint: Double?, temperature: Double? = null) = HestiaResponse(200, """
        {"summary":{"total":1,"confirmed":1,"unknown":0},"devices":{
          "7":{"name":"Fixture radiator","room":"Study","type":"thermostat",
               "temperature":$temperature,"setpoint":$setpoint,"thermostat_on":$on}}}
    """.trimIndent())

    private companion object {
        val controlResponse = HestiaResponse(200, """{"ok":true,"sent":"7e00"}""")
    }
}
