package ie.klatt.vesta

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "en-rUS")
class HestiaDevicePairingNavigationTest {
    @get:Rule val compose = createComposeRule()
    @get:Rule val files = TemporaryFolder()

    private val requestScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val requests = mutableListOf<HestiaRequest>()
    private val origin = checkNotNull(HestiaOrigin.parse("https://house.example.test"))

    @After
    fun cancelRequests() = requestScope.cancel()

    @Test
    fun delegatedAccountWithoutRoomsPairsFromSettingsAndUsesDistinctBearers() {
        val keys = object : HestiaDeviceCredentialKeys {
            private val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
            override fun current(): SecretKey = key
            override fun getOrCreate(): SecretKey = key
        }
        val storage = HestiaDeviceCredentialStore(files.newFolder(), keys)
        val attempts = FileHestiaDevicePairingAttemptStore(files.newFolder())
        val api = HestiaApi(HestiaTransport(::reply), HestiaEventSource { _, _ -> flow { awaitCancellation() } })
        val viewModel = HestiaConnectionViewModel(api, requestScope) { scope, exchange ->
            HestiaDevicePairingController(scope, storage, attempts, exchange)
        }

        compose.setContent { MaterialTheme { HestiaConnectionScreen(viewModel, onReceipts = {}) } }
        compose.runOnIdle {
            viewModel.editAddress(origin.address)
            viewModel.connect()
        }
        compose.onNodeWithText("Username").assertIsDisplayed()
        compose.runOnIdle { viewModel.signIn(Actor, "synthetic-password") }
        compose.onNodeWithText("You don’t have access to rooms.").assertIsDisplayed()
        compose.onNodeWithText("Settings").performClick()

        awaitText("Not paired")
        compose.onNodeWithText("Pair device").performScrollTo().performClick()
        compose.runOnIdle { assertFalse(requests.any { it.path == Exchange }) }
        confirmation("Pair device").performClick()
        awaitText("Paired")
        compose.onNodeWithText("Pair again").assertDoesNotExist()
        val credential = runBlocking { storage.read(origin, Actor) } as HestiaDeviceCredentialRead.Found
        assertEquals(DeviceBearer, credential.credential.token)

        compose.onNodeWithText("Unpair device").performScrollTo().performClick()
        compose.runOnIdle { assertFalse(requests.any { it.path == Revoke }) }
        confirmation("Unpair device").performClick()
        awaitText("Not paired")
        assertEquals(HestiaDeviceCredentialRead.Missing, runBlocking { storage.read(origin, Actor) })

        compose.runOnIdle {
            val mint = requests.single { it.path == Exchange }
            assertEquals(InstallationBearer, mint.bearerToken)
            assertEquals(origin, mint.origin)
            assertEquals(
                Json.parseToJsonElement("""{"device_name":"Vesta Android"}"""),
                Json.parseToJsonElement(checkNotNull(mint.body)),
            )
            val revoke = requests.single { it.path == Revoke }
            assertEquals(DeviceBearer, revoke.bearerToken)
            assertEquals(origin, revoke.origin)
            assertEquals(
                Json.parseToJsonElement("""{"token_id":"test-slot"}"""),
                Json.parseToJsonElement(checkNotNull(revoke.body)),
            )
            assertTrue(requests.filter { it.path == "/api/auth/features" }.all { it.bearerToken == null })
        }
    }

    private fun reply(request: HestiaRequest): HestiaResponse {
        requests += request
        return when (request.path) {
            "/api/whoami" -> if (request.bearerToken == null) HestiaResponse(401)
            else HestiaResponse(200, """{"user":"$Actor","role":"viewer"}""")
            "/api/login" -> HestiaResponse(200, """{"ok":true,"user":"$Actor","token":"$InstallationBearer"}""")
            "/api/discovery" -> HestiaResponse(403)
            "/api/auth/features" -> HestiaResponse(200, """{"auth_contract":2,"features":["capabilities","device_exchange"]}""")
            "/api/me/capabilities" -> HestiaResponse(200, """
                {"user":"$Actor","own_budget":null,"delegated_receipts":
                   {"can_use":true,"permissions":["budget.receipts.add"]}}
            """.trimIndent())
            Exchange -> HestiaResponse(200, """
                {"token":"$DeviceBearer","token_id":"test-slot","scope":"receipts","actor":"$Actor","owner":"fixture-owner",
                   "owner_key":"${"a".repeat(43)}","issued_permissions":["budget.receipts.add"],
                   "expires_at":"2099-01-02T00:00:00Z"}
            """.trimIndent())
            Revoke -> HestiaResponse(200, """{"ok":true}""")
            else -> error("Unexpected route ${request.path}")
        }
    }

    private fun confirmation(label: String) = compose.onNode(hasText(label) and hasAnyAncestor(isDialog()))

    private fun awaitText(label: String) {
        compose.waitUntil(5_000) { compose.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
    }

    private companion object {
        const val Actor = "fixture-delegate"
        const val InstallationBearer = "fixture-installation-token"
        const val DeviceBearer = "fixture-device-token"
        const val Exchange = "/api/auth/device-token"
        const val Revoke = "/api/budget/receipts/device-token/revoke"
    }
}
