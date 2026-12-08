package ie.klatt.vesta

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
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
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "en-rUS")
class HestiaHomeBudgetNavigationTest {
    @get:Rule val compose = createComposeRule()
    @get:Rule val files = TemporaryFolder()

    private lateinit var requestScope: CoroutineScope
    private val requests = mutableListOf<HestiaRequest>()
    private val origin = checkNotNull(HestiaOrigin.parse("https://budget.example.test"))

    @Before
    fun setUp() {
        requestScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    }

    @After
    fun cancelRequests() {
        actorName = Actor
        delegatedGrant = false
        requests.clear()
        requestScope.cancel()
    }

    @Test
    fun budgetActionIsHiddenUntilPairedThenOpensTheBudgetScreenAndReturnsHome() {
        showHome()
        compose.onNodeWithContentDescription("Budget").assertDoesNotExist()
        compose.onNodeWithContentDescription("Settings").performClick()
        awaitText("Not paired")
        compose.onNodeWithText("Pair device").performScrollTo().performClick()
        val pairButton = hasText("Pair device") and hasClickAction()
        compose.waitUntil(5_000) { compose.onAllNodes(pairButton).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(pairButton).performClick()
        awaitText("Paired")
        compose.onNodeWithText("Done").performScrollTo().performClick()

        awaitAction("Budget")
        compose.onNodeWithContentDescription("Budget").performClick()
        awaitText("No budget configured for this month.")
        compose.onNodeWithText("No budget configured for this month.").assertIsDisplayed()
        compose.onNodeWithContentDescription("Settings").assertDoesNotExist()
        compose.runOnIdle {
            val reads = requests.filter { it.path.startsWith("/api/budget/analytics/") }
            assertTrue(reads.isNotEmpty())
            assertTrue(reads.all { it.bearerToken == DeviceBearer && it.origin == origin })
        }

        compose.onNodeWithText("Done").performClick()
        awaitAction("Budget")
        compose.onNodeWithText("No budget configured for this month.").assertDoesNotExist()
        compose.onNodeWithText("Rooms").assertIsDisplayed()
        compose.onNodeWithContentDescription("Settings").assertIsDisplayed()
        compose.runOnIdle { assertEquals(1, requests.count { it.path == Exchange }) }
    }

    @Test
    fun aNarrowTokenShowsThePairAgainNoticeAndSettingsWithoutBudgetOrExchange() {
        actorName = Delegate
        delegatedGrant = true
        showHome(narrowToken())
        awaitText("To see the shared budget, pair this device again in Settings.")
        compose.onNodeWithText("To see the shared budget, pair this device again in Settings.").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(0, requests.count { it.path == Exchange })
            assertEquals(0, requests.count { it.path.startsWith("/api/budget/") })
        }
        compose.onNodeWithContentDescription("Budget").performClick()
        compose.runOnIdle {
            assertEquals(0, requests.count { it.path == Exchange })
            assertEquals(0, requests.count { it.path.startsWith("/api/budget/") })
        }
        compose.onNodeWithContentDescription("Settings").performClick()
        awaitText("Paired")
        compose.onNodeWithText("Paired").performScrollTo().assertIsDisplayed()
    }

    private var actorName = Actor
    private var delegatedGrant = false

    private fun showHome(deviceToken: String? = null) {
        val keys = object : HestiaDeviceCredentialKeys {
            private val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
            override fun current(): SecretKey = key
            override fun getOrCreate(): SecretKey = key
        }
        val storage = HestiaDeviceCredentialStore(files.newFolder(), keys)
        if (deviceToken != null) {
            val session = HestiaSession(origin, actorName, "fixture-installation")
            val credential = checkNotNull(
                HestiaDeviceCredential.fromExchange(session, Json.parseToJsonElement(deviceToken) as JsonObject),
            )
            runBlocking { check(storage.save(credential)) }
        }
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
        compose.runOnIdle { viewModel.signIn(actorName, "synthetic-password") }
        compose.onNodeWithText("You don’t have access to rooms.").assertIsDisplayed()
    }

    private fun reply(request: HestiaRequest): HestiaResponse {
        requests += request
        return when (request.path) {
            "/api/whoami" -> if (request.bearerToken == null) HestiaResponse(401)
            else HestiaResponse(200, """{"user":"$actorName","role":"viewer"}""")
            "/api/login" -> HestiaResponse(200, """{"ok":true,"user":"$actorName","token":"fixture-installation"}""")
            "/api/discovery" -> HestiaResponse(403)
            "/api/auth/features" -> HestiaResponse(
                200,
                if (delegatedGrant && request.contractVersion == HestiaDelegatedBudgetContract) {
                    """{"auth_contract":2,"features":["capabilities","device_exchange","budget_native_read"],"budget_delegated_read":true}"""
                } else {
                    """{"auth_contract":2,"features":["capabilities","device_exchange","budget_native_read"]}"""
                },
            )
            "/api/me/capabilities" -> HestiaResponse(200, if (delegatedGrant) {
                """{"user":"$actorName","own_budget":null,
                  "delegated_receipts":{"can_use":true,"permissions":["budget.receipts.add","budget.receipts.view","budget.receipts.edit"]},
                  "delegated_budget":{"can_view":true,"can_use_receipts":false,"permissions":["budget.view"]}}"""
            } else {
                """{"user":"$actorName","own_budget":{"can_view":true,"can_use_receipts":false,
                  "permissions":["budget.view"]},"delegated_receipts":null}"""
            })
            Exchange -> HestiaResponse(200, """
                {"token":"$DeviceBearer","token_id":"test-slot","scope":"device","actor":"$Actor",
                 "owner":"$Actor","owner_key":"${"A".repeat(43)}","issued_permissions":["budget.view"],
                 "expires_at":"2099-01-03T00:00:00Z"}
            """.trimIndent())
            "/api/budget/analytics/categories" -> HestiaResponse(200, """{"categories":[]}""")
            "/api/budget/analytics/monthly-budget" -> HestiaResponse(200, """
                {"period":"2030-07","current_month":"2030-07","currency":"EUR","available_currencies":["EUR"],
                 "summary":null,"pace":null,"category_spend":[]}
            """.trimIndent())
            "/api/budget/analytics/transactions" -> HestiaResponse(200, """
                {"period":"2030-07","transactions":[],"filtered_total":0,"next_cursor":null}
            """.trimIndent())
            // Navigation does not depend on analytics; an unavailable reply only shows the retry card.
            "/api/budget/analytics/overview", "/api/budget/analytics/monthly-budget/charts" -> HestiaResponse(503)
            "/api/logout" -> HestiaResponse(200, """{"ok":true}""")
            else -> error("Unexpected route ${request.path}")
        }
    }

    private fun awaitAction(label: String) {
        compose.waitUntil(5_000) { compose.onAllNodesWithContentDescription(label).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun awaitText(label: String) {
        compose.waitUntil(5_000) { compose.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
    }

    private companion object {
        const val Actor = "fixture-owner"
        const val Delegate = "delegate"
        val DeviceBearer = "hdt1.${"A".repeat(43)}"
        const val Exchange = "/api/auth/device-token"

        fun narrowToken() = """
            {"token":"hdt1.${"n".repeat(40)}","token_id":"narrow-slot","scope":"receipts","actor":"$Delegate",
             "owner":"$Actor","owner_key":"${"B".repeat(43)}",
             "issued_permissions":["budget.receipts.add","budget.receipts.view","budget.receipts.edit"],
             "expires_at":"2099-01-03T00:00:00Z"}
        """.trimIndent()
    }
}
