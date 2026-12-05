package ie.klatt.vesta

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "en-rUS-w480dp-h1000dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HestiaAirConditioningScreenTest {
    @get:Rule val compose = createComposeRule()

    private val requestScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @After
    fun cancelRequests() = requestScope.cancel()

    @Test
    fun homeShowsTheAdvertisedCardAndSendsTheSelectedProgram() {
        val requests = mutableListOf<HestiaRequest>()
        showScreen { request ->
            requests += request
            when (request.path) {
                "/api/discovery" -> HestiaResponse(200, """
                    {"summary":{"total":0,"confirmed":0,"unknown":0},"devices":{},
                     "klima":{"file":"fixture-climate.ir","power_on":{"cool":[21,23]},"presets":["off"]},
                     "klima_state":{"power":true,"mode":"cool","temp":23}}
                """.trimIndent())
                "/api/ir" -> HestiaResponse(200, """{"ok":true}""")
                else -> error("Unexpected route ${request.path}")
            }
        }

        compose.onNodeWithText("Air conditioning").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("❄️ 23°").assertIsDisplayed()
        compose.onNodeWithText("Set").performScrollTo().performClick()

        compose.runOnIdle {
            assertEquals(
                listOf("GET /api/discovery", "POST /api/ir", "GET /api/discovery"),
                requests.map { "${it.method} ${it.path}" },
            )
            assertEquals(
                Json.parseToJsonElement("""{"file":"fixture-climate.ir","button":"on_cool_23"}"""),
                Json.parseToJsonElement(requireNotNull(requests[1].body)),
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
}
