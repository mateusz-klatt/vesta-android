package ie.klatt.vesta

import androidx.annotation.StringRes
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.AnnotatedString
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json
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
@Config(sdk = [37], qualifiers = "en-w480dp-h1000dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HestiaConnectionScreenTest {
    @get:Rule val compose = createComposeRule()

    private val requestScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val requests = mutableListOf<HestiaRequest>()

    @After
    fun cancelRequests() = requestScope.cancel()

    @Test
    fun invalidAddressCanBeCorrectedAndConnectionDisablesSubmitWhilePending() {
        val identity = CompletableDeferred<HestiaResponse>()
        showScreen { request ->
            check(request.path == "/api/whoami")
            identity.await()
        }

        node(R.string.hestia_connect).assertIsNotEnabled()
        field(R.string.hestia_server_address).performTextReplacement("http://hestia.example")
        node(R.string.hestia_connect).performClick()
        node(R.string.hestia_invalid_address).assertIsDisplayed()
        compose.runOnIdle { assertTrue(requests.isEmpty()) }

        enterServer()
        node(R.string.hestia_invalid_address).assertDoesNotExist()
        node(R.string.hestia_connect).performClick()
        node(R.string.hestia_connect).assertIsNotEnabled()
        node(R.string.hestia_connecting).assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(listOf("/api/whoami"), requests.map { it.path })
            identity.complete(HestiaResponse(401))
        }

        field(R.string.hestia_username).assertIsDisplayed()
        node(R.string.hestia_connecting).assertDoesNotExist()
    }

    @Test
    fun failedSignInClearsPasswordAndSuccessfulRetryShowsOverviewAndSignsOut() {
        val rejectedLogin = CompletableDeferred<HestiaResponse>()
        var loginAttempts = 0
        showScreen { request ->
            when (request.path) {
                "/api/whoami" -> if (request.bearerToken == null) {
                    HestiaResponse(401)
                } else {
                    HestiaResponse(200, """{"user":"viewer","role":"viewer"}""")
                }
                "/api/login" -> if (++loginAttempts == 1) {
                    rejectedLogin.await()
                } else {
                    HestiaResponse(200, """{"ok":true,"user":"viewer","token":"fake-session-token"}""")
                }
                "/api/discovery" -> HestiaResponse(
                    200, """{"summary":{"total":3,"confirmed":2,"unknown":1},"mode":"home"}""",
                )
                "/api/logout" -> HestiaResponse(200, """{"ok":true}""")
                else -> error("Unexpected route ${request.path}")
            }
        }

        enterServer()
        node(R.string.hestia_connect).performClick()
        field(R.string.hestia_username).performTextInput("viewer")
        node(R.string.hestia_sign_in).assertIsNotEnabled()
        field(R.string.hestia_password).performTextInput("fake-incorrect-password")
        field(R.string.hestia_password)
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
            .assert(
                SemanticsMatcher.expectValue(
                    SemanticsProperties.EditableText,
                    AnnotatedString(SecretMaskCharacter.toString().repeat("fake-incorrect-password".length)),
                ),
            )
        node(R.string.hestia_sign_in).performClick()
        node(R.string.hestia_connecting).assertIsDisplayed()
        node(R.string.hestia_sign_in).assertIsNotEnabled()
        compose.runOnIdle { rejectedLogin.complete(HestiaResponse(401)) }

        node(R.string.hestia_unauthorized).assertIsDisplayed()
        node(R.string.hestia_sign_in).assertIsNotEnabled()
        field(R.string.hestia_password).performTextInput("fake-correct-password")
        node(R.string.hestia_sign_in).performClick()

        node(R.string.hestia_summary).assertIsDisplayed()
        // Home shows one "Signed in as …" line and no server URL; Settings shows the server.
        compose.onNodeWithText(Server, substring = true).assertDoesNotExist()
        compose.onAllNodesWithText(string(R.string.hestia_signed_in_as, "viewer")).assertCountEquals(1)
        node(R.string.hestia_signed_in_as, "viewer").assertIsDisplayed()
        node(R.string.hestia_device_total, 3).assertIsDisplayed()
        node(R.string.hestia_confirmed, 2).assertIsDisplayed()
        node(R.string.hestia_unknown, 1).assertIsDisplayed()
        node(R.string.hestia_mode, "home").assertIsDisplayed()
        node(R.string.hestia_unauthorized).assertDoesNotExist()
        action(R.string.display_settings_title).performClick()
        node(R.string.hestia_sign_out).performScrollTo().performClick()

        field(R.string.hestia_username).assertIsDisplayed()
        node(R.string.hestia_sign_in).assertIsNotEnabled()
        compose.runOnIdle {
            val logout = requests.single { it.path == "/api/logout" }
            assertEquals(Server, logout.origin.address)
            assertEquals("fake-session-token", logout.bearerToken)
        }
    }

    @Test
    fun authenticationOffCanDisconnectAndReconnectForANewOverview() {
        val snapshots = ArrayDeque(listOf(
            HestiaResponse(200, """{"summary":{"total":1,"confirmed":1,"unknown":0},"mode":"home"}"""),
            HestiaResponse(200, """{"summary":{"total":2,"confirmed":1,"unknown":1}}"""),
        ))
        showScreen { request ->
            when (request.path) {
                "/api/whoami" -> HestiaResponse(200, """{"user":null,"role":null}""")
                "/api/discovery" -> snapshots.removeFirst()
                else -> error("Unexpected route ${request.path}")
            }
        }

        enterServer()
        node(R.string.hestia_connect).performClick()
        node(R.string.hestia_device_total, 1).assertIsDisplayed()
        compose.onNodeWithText(Server, substring = true).assertDoesNotExist()
        compose.onNodeWithText("Signed in as", substring = true).assertDoesNotExist()
        node(R.string.hestia_mode, "home").assertIsDisplayed()
        action(R.string.display_settings_title).performClick()
        node(R.string.hestia_disconnect).performScrollTo().performClick()

        field(R.string.hestia_server_address).assertIsDisplayed()
        node(R.string.hestia_connect).performClick()
        node(R.string.hestia_device_total, 2).assertIsDisplayed()
        node(R.string.hestia_mode, "home").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(
                listOf("/api/whoami", "/api/discovery", "/api/whoami", "/api/discovery"),
                requests.map { it.path },
            )
            assertTrue(requests.all { it.bearerToken == null })
        }
    }

    @Test
    fun signedInWithoutRoomsCanOpenCalendarAndSettingsAndRefreshRoomAccess() {
        var discovery = HestiaResponse(403)
        var streamsOpened = 0
        var streamsClosed = 0
        val source = HestiaEventSource { _, bearer ->
            assertEquals("fake-session-token", bearer)
            flow {
                streamsOpened++
                try {
                    awaitCancellation()
                } finally {
                    streamsClosed++
                }
            }
        }
        showScreen(
            features = HestiaResponse(200, """{"auth_contract":2,"features":["capabilities","calendar_instances"]}"""),
            events = source,
        ) { request ->
            when (request.path) {
                "/api/whoami" -> if (request.bearerToken == null) HestiaResponse(401)
                    else HestiaResponse(200, """{"user":"viewer","role":"viewer"}""")
                "/api/login" -> HestiaResponse(200, """{"ok":true,"user":"viewer","token":"fake-session-token"}""")
                "/api/discovery" -> discovery
                "/api/me/capabilities" ->
                    HestiaResponse(200, """{"user":"viewer","installation_permissions":["calendar.view"]}""")
                "/api/calendars/instances" ->
                    HestiaResponse(200, """{"enabled":true,"groups":[],"truncated":false,"instances":[]}""")
                else -> error("Unexpected route ${request.path}")
            }
        }

        enterServer()
        node(R.string.hestia_connect).performClick()
        field(R.string.hestia_username).performTextInput("viewer")
        field(R.string.hestia_password).performTextInput("fake-password")
        node(R.string.hestia_sign_in).performClick()
        node(R.string.hestia_signed_in_as, "viewer").assertIsDisplayed()
        compose.onNodeWithText(Server, substring = true).assertDoesNotExist()
        node(R.string.hestia_no_room_access).assertIsDisplayed()
        node(R.string.hestia_summary).assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, streamsOpened) }

        action(R.string.hestia_calendar_open).performClick()
        node(R.string.hestia_calendar_empty).assertIsDisplayed()
        node(R.string.display_settings_done).performClick()
        action(R.string.display_settings_title).performClick()
        node(R.string.hestia_sign_out).performScrollTo().assertIsDisplayed()
        node(R.string.display_settings_done).performClick()

        compose.runOnIdle {
            discovery = HestiaResponse(200, """
                {"summary":{"total":1,"confirmed":1,"unknown":0},
                 "devices":{"7":{"name":"Fixture light","type":"light","switch":false,"endpoints":null}}}
            """.trimIndent())
        }
        node(R.string.hestia_refresh_home).performClick()
        node(R.string.hestia_device_total, 1).assertIsDisplayed()
        node(R.string.hestia_scene_all_lights).performScrollTo().assertIsDisplayed()
        node(R.string.hestia_no_room_access).assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(1, streamsOpened)
            discovery = HestiaResponse(403)
        }
        node(R.string.hestia_refresh_home).performScrollTo().performClick()
        node(R.string.hestia_signed_in_as, "viewer").assertIsDisplayed()
        compose.onNodeWithText(Server, substring = true).assertDoesNotExist()
        node(R.string.hestia_no_room_access).assertIsDisplayed()
        node(R.string.hestia_device_total, 1).assertDoesNotExist()
        node(R.string.hestia_scene_all_lights).assertDoesNotExist()
        action(R.string.hestia_calendar_open).assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(1, streamsClosed)
            assertTrue(requests.none { it.path in setOf("/api/logout", "/api/control", "/api/scene") })
            assertTrue(requests.filter { it.path == "/api/discovery" }.all { it.bearerToken == "fake-session-token" })
        }
    }

    @Test
    @Config(qualifiers = "en-w360dp-h160dp")
    fun aFailedSignInScrollsItsMessageIntoView() {
        showScreen { request ->
            when (request.path) {
                "/api/whoami" -> HestiaResponse(401)
                "/api/login" -> HestiaResponse(200, """{"ok":true,"user":"viewer","token":"fake-session-token"}""")
                "/api/logout" -> HestiaResponse(200, """{"ok":true}""")
                else -> error("Unexpected route ${request.path}")
            }
        }
        field(R.string.hestia_server_address).performScrollTo()
        enterServer()
        node(R.string.hestia_connect).performScrollTo().performClick()
        field(R.string.hestia_username).performScrollTo().performTextInput("viewer")
        field(R.string.hestia_password).performScrollTo().performTextInput("fake-correct-password")
        node(R.string.hestia_sign_in).performScrollTo()
        node(R.string.hestia_title).assertIsNotDisplayed()
        node(R.string.hestia_sign_in).performClick()
        val message = node(R.string.hestia_session_ended).assertIsDisplayed().fetchSemanticsNode()
        assertEquals(message.size.height.toFloat(), message.boundsInRoot.height)
    }

    @Test
    fun aSessionRefusedRightAfterSigningInDoesNotBlameThePassword() {
        showScreen { request ->
            when (request.path) {
                "/api/whoami" -> HestiaResponse(401)
                "/api/login" -> HestiaResponse(200, """{"ok":true,"user":"viewer","token":"fake-session-token"}""")
                "/api/logout" -> HestiaResponse(200, """{"ok":true}""")
                else -> error("Unexpected route ${request.path}")
            }
        }
        enterServer()
        node(R.string.hestia_connect).performClick()
        field(R.string.hestia_username).performTextInput("viewer")
        field(R.string.hestia_password).performTextInput("fake-correct-password")
        node(R.string.hestia_sign_in).performClick()

        val message = node(R.string.hestia_session_ended).assertIsDisplayed()
        node(R.string.hestia_unauthorized).assertDoesNotExist()
        // Above the fields, so a short screen or large text does not push it out of sight.
        val username = field(R.string.hestia_username).assertIsDisplayed()
        assertTrue(message.getBoundsInRoot().bottom <= username.getBoundsInRoot().top)
        compose.runOnIdle { assertEquals(1, requests.count { it.path == "/api/logout" }) }
    }

    @Test
    @Config(qualifiers = "en-w360dp-h480dp")
    fun aSessionThatEndsFarDownHomeSaysSoAtTheTopOfSignIn() {
        val devices = List(40) { """"$it":{"type":"light","name":"Light $it","switch":false,"endpoints":null}""" }
        showScreen { request ->
            when (request.path) {
                "/api/whoami" -> if (request.bearerToken == null) HestiaResponse(401)
                else HestiaResponse(200, """{"user":"viewer","role":"admin"}""")
                "/api/login" -> HestiaResponse(200, """{"ok":true,"user":"viewer","token":"fake-session-token"}""")
                "/api/discovery" -> HestiaResponse(
                    200, """{"summary":{"total":40,"confirmed":40,"unknown":0},"devices":{${devices.joinToString()}}}""",
                )
                "/api/control" -> HestiaResponse(401)
                else -> error("Unexpected route ${request.path}")
            }
        }
        enterServer()
        node(R.string.hestia_connect).performClick()
        field(R.string.hestia_username).performTextInput("viewer")
        field(R.string.hestia_password).performTextInput("fake-password")
        node(R.string.hestia_sign_in).performClick()
        node(R.string.hestia_summary).assertIsDisplayed()

        val lights = compose.onAllNodes(isToggleable())
        lights[lights.fetchSemanticsNodes().lastIndex].performScrollTo().performClick()
        node(R.string.hestia_session_ended).assertIsDisplayed()
        node(R.string.hestia_title).assertIsDisplayed()
    }

    @Test
    fun rendersRoomLabelsAndRefreshesWithNoLiveEvents() {
        var refreshes = 0
        showScreen { request ->
            when (request.path) {
                "/api/whoami" -> HestiaResponse(200, """{"user":null,"role":null}""")
                "/api/discovery" -> {
                    val device = if (++refreshes == 1) "Desk light" else "Window light"
                    HestiaResponse(200, """
                        {
                            "summary":{"total":2,"confirmed":2,"unknown":0},
                            "devices":{"8":{"room":"Study","name":"$device"},"7":{}}
                        }
                    """.trimIndent())
                }
                else -> error("Unexpected route ${request.path}")
            }
        }

        enterServer()
        node(R.string.hestia_connect).performClick()
        node(R.string.hestia_scene_whole_home).assertDoesNotExist()
        compose.onAllNodesWithText(string(R.string.hestia_rooms)).assertCountEquals(1)
        node(R.string.hestia_no_room).assertIsDisplayed()
        node(R.string.hestia_node, "7").assertIsDisplayed()
        compose.onNodeWithText("Study").assertIsDisplayed()
        compose.onNodeWithText("Desk light").assertIsDisplayed()

        node(R.string.hestia_refresh_home).performClick()
        compose.onNodeWithText("Desk light").assertDoesNotExist()
        compose.onNodeWithText("Window light").assertIsDisplayed()
    }

    @Test
    fun failedRefreshShowsAnErrorCardAboveTheKeptContentAndKeepsCalendar() {
        var serverDown = false
        var failedProbes = 0
        showScreen(
            features = HestiaResponse(200, """{"auth_contract":2,"features":["capabilities","calendar_instances"]}"""),
        ) { request ->
            if (serverDown) {
                if (request.path == "/api/me/capabilities") failedProbes++
                throw HestiaFailure(HestiaFailureKind.Network)
            }
            when (request.path) {
                "/api/whoami" -> HestiaResponse(200, """{"user":null,"role":null}""")
                "/api/discovery" -> HestiaResponse(200, """
                    {"summary":{"total":1,"confirmed":1,"unknown":0},
                     "devices":{"7":{"room":"Study","name":"Desk light"}}}
                """.trimIndent())
                "/api/me/capabilities" -> HestiaResponse(200, """{"user":null,"installation_permissions":[]}""")
                else -> error("Unexpected route ${request.path}")
            }
        }

        enterServer()
        node(R.string.hestia_connect).performClick()
        compose.onNodeWithText("Desk light").assertIsDisplayed()
        action(R.string.hestia_calendar_open).assertIsDisplayed()
        node(R.string.hestia_network_unavailable).assertDoesNotExist()

        compose.runOnIdle { serverDown = true }
        node(R.string.hestia_refresh_home).performClick()

        val error = node(R.string.hestia_network_unavailable).assertIsDisplayed()
        val overview = node(R.string.hestia_summary).assertIsDisplayed()
        assertTrue(error.getBoundsInRoot().bottom <= overview.getBoundsInRoot().top)
        compose.onNodeWithText("Desk light").assertIsDisplayed()
        node(R.string.hestia_device_total, 1).assertIsDisplayed()
        action(R.string.hestia_calendar_open).assertIsDisplayed()
        compose.runOnIdle {
            assertTrue(failedProbes > 0)
            assertEquals(2, requests.count { it.path == "/api/discovery" })
        }

        compose.runOnIdle { serverDown = false }
        node(R.string.hestia_refresh_home).performClick()
        node(R.string.hestia_network_unavailable).assertDoesNotExist()
        action(R.string.hestia_calendar_open).assertIsDisplayed()
    }

    @Test
    fun switchesAReportedOffDeviceAndLeavesUnknownStateWithoutAToggle() {
        val command = CompletableDeferred<HestiaResponse>()
        var reportedOn = false
        showScreen { request ->
            when (request.path) {
                "/api/whoami" -> HestiaResponse(200, """{"user":null,"role":null}""")
                "/api/discovery" -> HestiaResponse(200, """
                    {"summary":{"total":3,"confirmed":3,"unknown":0},"devices":{
                      "7":{"type":"light","name":"Desk light","switch":$reportedOn,"endpoints":null},
                      "8":{"type":"light","name":"Unknown light","switch":null,"endpoints":null},
                      "9":{"type":"light","name":"Partial light","switch":false}}}
                """.trimIndent())
                "/api/control" -> command.await().also { reportedOn = true }
                else -> error("Unexpected route ${request.path}")
            }
        }

        enterServer()
        node(R.string.hestia_connect).performClick()
        for (name in listOf("Unknown light", "Partial light")) {
            compose.onNodeWithText(name).assertIsDisplayed()
            compose.onNode(hasText(name) and isToggleable()).assertDoesNotExist()
        }

        val toggle = compose.onNode(hasText("Desk light") and isToggleable())
        toggle.assertIsOff().performClick()
        toggle.assertIsOff().assertIsNotEnabled()
        compose.runOnIdle {
            val write = requests.single { it.path == "/api/control" }
            assertEquals("POST", write.method)
            assertEquals(Server, write.origin.address)
            assertEquals(
                Json.parseToJsonElement("""{"op":"switch","node":7,"on":true}"""),
                Json.parseToJsonElement(requireNotNull(write.body)),
            )
            command.complete(HestiaResponse(200, """{"ok":true,"sent":"7e00"}"""))
        }
        toggle.assertIsOn()
    }

    @Test
    fun offersBothSceneCategoriesAndRunsOneSceneFromHome() {
        val command = CompletableDeferred<HestiaResponse>()
        showScreen { request ->
            when (request.path) {
                "/api/whoami" -> HestiaResponse(200, """{"user":null,"role":null}""")
                "/api/discovery" -> HestiaResponse(200, """
                    {"summary":{"total":2,"confirmed":2,"unknown":0},"devices":{
                      "7":{"type":"light","name":"Desk light","switch":false,"endpoints":null},
                      "8":{"type":"blind","name":"Study blind","level":null}}}
                """.trimIndent())
                "/api/scene" -> command.await()
                else -> error("Unexpected route ${request.path}")
            }
        }

        enterServer()
        node(R.string.hestia_connect).performClick()
        node(R.string.hestia_scene_all_lights).performScrollTo().assertIsDisplayed()
        node(R.string.hestia_scene_all_blinds).performScrollTo().assertIsDisplayed()
        node(R.string.hestia_scene_blinds_up).performScrollTo().performClick()
        node(R.string.hestia_scene_lights_on).assertIsNotEnabled()
        node(R.string.hestia_scene_blinds_down).assertIsNotEnabled()

        compose.runOnIdle {
            val write = requests.single { it.path == "/api/scene" }
            assertEquals("POST", write.method)
            assertEquals(
                Json.parseToJsonElement("""{"op":"blinds_up"}"""),
                Json.parseToJsonElement(requireNotNull(write.body)),
            )
            command.complete(HestiaResponse(200, """{"ok":true,"sent":1,"total":1}"""))
        }
        compose.onNode(hasText("Desk light") and isToggleable()).assertIsOff()
    }

    private fun showScreen(
        features: HestiaResponse = HestiaResponse(404),
        events: HestiaEventSource = HestiaEventSource { _, _ -> flow { awaitCancellation() } },
        reply: suspend (HestiaRequest) -> HestiaResponse,
    ) {
        val api = HestiaApi(HestiaTransport {
            if (it.path == "/api/auth/features") {
                features
            } else {
                requests += it
                reply(it)
            }
        }, events)
        val viewModel = HestiaConnectionViewModel(api, requestScope)
        compose.setContent {
            MaterialTheme { HestiaConnectionScreen(viewModel, onReceipts = {}) }
        }
    }

    private fun enterServer() = field(R.string.hestia_server_address).performTextReplacement(Server)

    private fun action(@StringRes res: Int) = compose.onNodeWithContentDescription(string(res))

    private fun node(@StringRes res: Int, vararg args: Any) = compose.onNodeWithText(string(res, *args))

    private fun field(@StringRes res: Int) = hasText(string(res)).let { label ->
        compose.onNode(hasSetTextAction() and (label or hasAnyDescendant(label)))
    }

    private fun string(@StringRes res: Int, vararg args: Any) =
        RuntimeEnvironment.getApplication().getString(res, *args)

    private companion object {
        const val Server = "https://hestia.example"
    }
}
