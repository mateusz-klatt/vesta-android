package ie.klatt.vesta

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import java.time.LocalDate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "en-rUS")
class HestiaCalendarNavigationTest {
    @get:Rule val compose = createComposeRule()

    private val requestScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val requests = mutableListOf<HestiaRequest>()
    private val origin = checkNotNull(HestiaOrigin.parse("https://house.example.test"))

    @After
    fun cancelRequests() = requestScope.cancel()

    @Test
    fun legacyConnectionStillShowsHomeWhenCalendarIsNotAdvertised() {
        val viewModel = connectedWith(features = HestiaResponse(401)) { error("Legacy server was queried for Agenda") }
        showScreen(viewModel)

        compose.onNodeWithContentDescription("Settings").assertIsDisplayed()
        compose.onNodeWithContentDescription("Calendar").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(
                listOf(
                    // The sign-in page asks whether the server offers QR sign-in.
                    "/api/whoami", "/api/auth/features", "/api/login", "/api/whoami", "/api/discovery",
                    "/api/auth/features",
                ),
                requests.map { it.path },
            )
            assertTrue(requests.filter { it.path == "/api/auth/features" }.all { it.bearerToken == null })
        }
    }

    @Test
    fun calendarOpensFromHomeAndReportsExpiredInstallationSession() {
        val today = LocalDate.now()
        var loads = 0
        val viewModel = connectedWith(features = HestiaResponse(200, featureDocument)) {
            if (++loads == 1) HestiaResponse(200, """
                {"enabled":true,"groups":[{"id":"Sample"}],"truncated":false,"instances":[
                  {"instance_id":"agenda-1","event_id":"event-1","revision":1,"group":"Sample",
                   "summary":"Synthetic appointment","location":"","all_day":true,"status":"confirmed",
                   "start":{"date":"$today"},"end":{"date":"${today.plusDays(1)}"},"recurrence_id":null}
                ]}
            """.trimIndent()) else HestiaResponse(401)
        }
        showScreen(viewModel)

        compose.onNodeWithContentDescription("Calendar").performClick()
        compose.onNodeWithText("Agenda").assertIsDisplayed()
        compose.onNodeWithText("Synthetic appointment").assertIsDisplayed()
        compose.onNodeWithText("Done").performClick()
        compose.onNodeWithContentDescription("Calendar").performClick()
        compose.onNodeWithText("Username").assertIsDisplayed()
        compose.onNodeWithContentDescription("Calendar").assertDoesNotExist()
        compose.onNodeWithText("Synthetic appointment").assertDoesNotExist()
        compose.runOnIdle {
            val probes = requests.filter { it.path == "/api/auth/features" }
            assertTrue(probes.isNotEmpty() && probes.all { it.bearerToken == null })
            assertEquals("test-bearer", requests.single { it.path == "/api/me/capabilities" }.bearerToken)
            assertEquals(2, loads)
            for (request in requests.filter { it.path == "/api/calendars/instances" }) {
                assertEquals(origin, request.origin)
                assertEquals("test-bearer", request.bearerToken)
                assertEquals(today.toString(), request.query["from"])
                assertEquals(today.plusDays(30).toString(), request.query["to"])
                assertNull(request.query["group"])
            }
        }
    }

    private fun connectedWith(
        features: HestiaResponse,
        loadAgenda: () -> HestiaResponse,
    ): HestiaConnectionViewModel {
        val transport = HestiaTransport { request ->
            requests += request
            when (request.path) {
                "/api/whoami" -> if (request.bearerToken == null) HestiaResponse(401)
                else HestiaResponse(200, """{"user":"test-user","role":"viewer"}""")
                "/api/login" -> HestiaResponse(200, """{"ok":true,"user":"test-user","token":"test-bearer"}""")
                "/api/discovery" -> HestiaResponse(200, """{"summary":{"total":0,"confirmed":0,"unknown":0}}""")
                "/api/auth/features" -> features
                "/api/me/capabilities" -> HestiaResponse(200, """{"user":"test-user","installation_permissions":["calendar.view"]}""")
                "/api/calendars/instances" -> loadAgenda()
                else -> error("Unexpected route ${request.path}")
            }
        }
        val api = HestiaApi(transport, HestiaEventSource { _, _ -> flow { awaitCancellation() } })
        return HestiaConnectionViewModel(api, requestScope)
    }

    private fun showScreen(viewModel: HestiaConnectionViewModel) {
        compose.setContent { MaterialTheme { HestiaConnectionScreen(viewModel, onReceipts = {}) } }
        compose.runOnIdle {
            viewModel.editAddress(origin.address)
            viewModel.connect()
        }
        compose.onNodeWithText("Username").assertIsDisplayed()
        compose.runOnIdle { viewModel.signIn("test-user", "synthetic-password") }
    }

    private companion object {
        const val featureDocument = """{"auth_contract":2,"features":["capabilities","calendar_instances"],"qr_origin":null}"""
    }
}
