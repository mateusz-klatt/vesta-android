package ie.klatt.vesta

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.text.AnnotatedString
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.receiveAsFlow
import org.junit.After
import org.junit.Assert.assertEquals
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
class HestiaSensorReadingsScreenTest {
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
    fun passiveReadingsIncludeBatteryOnlyWarningsAndRefreshAfterAnEvent() {
        displaySettings.temperature = TemperatureScale.Fahrenheit
        val requests = mutableListOf<HestiaRequest>()
        val snapshots = ArrayDeque(listOf(
            discovery("""{"crib_temp":20.0,"outdoor_battery_ok":false}""", motion = false),
            discovery("""{"outdoor_temp":15.0,"outdoor_humidity":0,"outdoor_battery_ok":true}""", motion = true),
        ))
        val events = Channel<Set<String>>(capacity = 1)
        val api = HestiaApi(HestiaTransport { request ->
            requests += request
            when (request.path) {
                "/api/auth/features" -> HestiaResponse(404)
                "/api/whoami" -> HestiaResponse(200, """{"user":null,"role":null}""")
                "/api/discovery" -> snapshots.removeFirst()
                else -> error("Unexpected route ${request.path}")
            }
        }, HestiaEventSource { _, _ -> events.receiveAsFlow() })
        val model = HestiaConnectionViewModel(api, requestScope)
        compose.setContent {
            MaterialTheme { HestiaConnectionScreen(model, onReceipts = {}) }
        }
        compose.runOnIdle {
            model.editAddress("https://hestia.example")
            model.connect()
        }

        listOf("68°F", "Low battery", "Fixture motion", "No motion").forEach { label ->
            compose.onNodeWithText(label).performScrollTo().assertIsDisplayed()
        }
        // The thermometer and the cloud stand for the places; their names are only for screen readers.
        for (reading in listOf(
            hasContentDescription("Crib") and hasText("68°F"),
            hasContentDescription("Outdoor") and hasText("—") and hasText("Low battery"),
        )) {
            compose.onNode(reading).performScrollTo().assertIsDisplayed()
        }
        compose.onNodeWithText("Crib").assertDoesNotExist()
        compose.onNodeWithText("Outdoor").assertDoesNotExist()
        compose.onNode(hasText("Fixture motion") and hasClickAction()).assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(1, requests.count { it.path == "/api/discovery" })
            events.trySend(emptySet()).getOrThrow()
        }

        compose.waitUntil(5_000) { compose.onAllNodesWithText("0%").fetchSemanticsNodes().isNotEmpty() }
        listOf("59°F", "0%", "Motion").forEach { label ->
            compose.onNodeWithText(label).performScrollTo().assertIsDisplayed()
        }
        compose.onNodeWithText("No motion").assertDoesNotExist()
        compose.onNodeWithText("Low battery").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(2, requests.count { it.path == "/api/discovery" })
            assertTrue(requests.all { it.method == "GET" && it.bearerToken == null })
        }
    }

    @Test
    fun passiveReadingsShowSampleAgesAndOnlyReportedDeviceStates() {
        displaySettings.temperature = TemperatureScale.Celsius
        val requests = mutableListOf<HestiaRequest>()
        val api = HestiaApi(HestiaTransport { request ->
            requests += request
            when (request.path) {
                "/api/auth/features" -> HestiaResponse(404)
                "/api/whoami" -> HestiaResponse(200, """{"user":null,"role":null}""")
                "/api/discovery" -> {
                    val now = Instant.now()
                    HestiaResponse(200, """
                        {"summary":{"total":5,"confirmed":5,"unknown":0},"globals":{
                          "crib_temp":20,"crib_temp_ts":"${now.minusSeconds(10)}",
                          "outdoor_temp":15,"outdoor_humidity":48.9,"outdoor_temp_ts":"${now.minusSeconds(5_400)}"
                        },"devices":{
                          "1":{"name":"Fixture front door","type":"door","door":"open"},
                          "2":{"name":"Fixture back door","type":"door","door":"closed"},
                          "3":{"name":"Fixture hatch","type":"door","door":"ajar"},
                          "4":{"name":"Fixture thermometer","type":"sensor","temperature":19.5},
                          "5":{"name":"Fixture smoke","type":"smoke"}
                        }}
                    """.trimIndent())
                }
                else -> error("Unexpected route ${request.path}")
            }
        }, HestiaEventSource { _, _ -> flow { awaitCancellation() } })
        val model = HestiaConnectionViewModel(api, requestScope)
        compose.setContent {
            MaterialTheme { HestiaConnectionScreen(model, onReceipts = {}) }
        }
        compose.runOnIdle {
            model.editAddress("https://hestia.example")
            model.connect()
        }

        compose.onNode(hasContentDescription("Crib") and hasText("20.0°") and hasText("now")).performScrollTo().assertIsDisplayed()
        compose.onNode(
            hasContentDescription("Outdoor") and hasText("15.0°") and hasText("48%") and
                hasText("1 hr", substring = true) and hasText("ago", substring = true),
        ).performScrollTo().assertIsDisplayed()
        for ((name, state) in listOf(
            "Fixture front door" to "Open", "Fixture back door" to "Closed", "Fixture hatch" to "ajar",
            "Fixture thermometer" to "19.5°",
        )) {
            compose.onNode(hasText(name) and hasText(state)).performScrollTo().assertIsDisplayed()
        }
        compose.onNodeWithText("Fixture smoke").performScrollTo().assertIsDisplayed().assert(
            SemanticsMatcher.expectValue(
                SemanticsProperties.Text,
                listOf(AnnotatedString("Fixture smoke"), AnnotatedString("Smoke sensor"), AnnotatedString("—")),
            ),
        )
        compose.runOnIdle {
            assertEquals(1, requests.count { it.path == "/api/discovery" })
            assertTrue(requests.all { it.method == "GET" && it.body == null })
        }
    }

    private fun discovery(globals: String, motion: Boolean) = HestiaResponse(200, """
        {"summary":{"total":1,"confirmed":1,"unknown":0},"globals":$globals,"devices":{
          "7":{"name":"Fixture motion","room":"Study","type":"motion","motion":$motion}}}
    """.trimIndent())
}
