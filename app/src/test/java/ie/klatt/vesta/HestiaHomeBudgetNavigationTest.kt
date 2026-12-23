package ie.klatt.vesta

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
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
import org.junit.Assert.assertFalse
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
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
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
    fun comingBackFromACategoryFindsTheBudgetWhereItWas() {
        categorySpend = List(40) {
            """{"category_id":"fixture-$it","name":"Category $it","net_spending":"1.00","limit":null}"""
        }.joinToString()
        actorName = Delegate
        delegatedGrant = true
        showHome(budgetViewToken())
        awaitAction("Budget")
        compose.onNodeWithContentDescription("Budget").performClick()
        awaitText("Category 39")
        for (back in listOf("arrow", "system")) {
            compose.onNodeWithText("Category 39").performScrollTo().performClick()
            compose.waitUntil(5_000) {
                compose.onAllNodesWithContentDescription("Back").fetchSemanticsNodes().isNotEmpty()
            }
            if (back == "arrow") {
                compose.onNodeWithContentDescription("Back").performClick()
            } else {
                compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
            }
            awaitText("Category 39")
            compose.onNodeWithText("Category 39").assertIsDisplayed()
        }
    }

    @Test
    fun aNarrowTokenShowsThePairAgainNoticeAndSettingsWithoutBudgetOrExchange() {
        actorName = Delegate
        delegatedGrant = true
        showHome(narrowToken())
        awaitText(Notice)
        compose.onNodeWithText(Notice).assertIsDisplayed()
        compose.onNodeWithText(PairNotice).assertDoesNotExist()
        compose.onNodeWithContentDescription("Budget").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(0, requests.count { it.path == Exchange })
            assertEquals(0, requests.count { it.path.startsWith("/api/budget/") })
        }
        compose.onNodeWithContentDescription("Settings").performClick()
        awaitText("Paired")
        compose.onNodeWithText("Paired").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Pair again").assertDoesNotExist()
        compose.onNodeWithText("Unpair phone").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun anUnpairedDelegateSeesThePairNoticeWithoutAnUnpairInstruction() {
        actorName = Delegate
        delegatedGrant = true
        showHome()
        awaitText(PairNotice)
        compose.onNodeWithText(PairNotice).assertIsDisplayed()
        compose.onNodeWithText(Notice).assertDoesNotExist()
        compose.onNodeWithContentDescription("Budget").assertDoesNotExist()
        compose.onNodeWithContentDescription("Settings").performClick()
        awaitText("Not paired")
        compose.onNodeWithText("Pair device").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Unpair phone").assertDoesNotExist()
    }

    @Test
    fun unpairingANarrowTokenThenPairingOpensBudget() {
        actorName = Delegate
        delegatedGrant = true
        showHome(narrowToken(), onAddReceipt = {})
        awaitText(Notice)
        compose.onNodeWithContentDescription("Budget").assertDoesNotExist()
        compose.onNodeWithContentDescription("Settings").performClick()
        awaitText("Paired")
        compose.onNodeWithText("Pair again").assertDoesNotExist()
        compose.onNodeWithText("Unpair phone").performScrollTo().performClick()
        compose.onNode(hasText("Unpair phone") and hasAnyAncestor(isDialog())).performClick()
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
        compose.runOnIdle {
            val exchange = requests.single { it.path == Exchange }
            assertFalse(requireNotNull(exchange.body).contains("prior_token"))
            assertEquals(1, requests.count { it.path == Revoke })
        }
    }

    @Test
    fun aReceiptGrantWithABoundTokenThatCannotAddReceiptsDoesNotOfferScan() {
        actorName = Delegate
        delegatedGrant = true
        showHome(budgetViewToken(), onAddReceipt = {})
        awaitAction("Budget")
        compose.onNodeWithContentDescription("Add receipt").assertDoesNotExist()
        compose.onNodeWithContentDescription("Review receipts").assertDoesNotExist()
        compose.onNodeWithContentDescription("Pair device").assertDoesNotExist()
        compose.onNodeWithContentDescription("Settings").performClick()
        awaitText("Paired")
        compose.onNodeWithText("Paired").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Unpair phone").performScrollTo().assertIsDisplayed()
    }

    private var actorName = Actor
    private var delegatedGrant = false
    private var categorySpend = ""

    private fun showHome(deviceToken: String? = null, onAddReceipt: (() -> Unit)? = null) {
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
            HestiaDevicePairingController(scope, storage, attempts, exchange, scheduleRevocations = {})
        }
        compose.setContent {
            MaterialTheme { HestiaConnectionScreen(viewModel, onReceipts = {}, onAddReceipt = onAddReceipt) }
        }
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
                    """{"auth_contract":2,"features":["capabilities","device_exchange","budget_native_read"],"qr_origin":null,"budget_delegated_read":true}"""
                } else {
                    """{"auth_contract":2,"features":["capabilities","device_exchange","budget_native_read"],"qr_origin":null}"""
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
            Exchange -> HestiaResponse(200, if (delegatedGrant) {
                """{"token":"$DeviceBearer","token_id":"fresh-slot","scope":"device","actor":"$actorName",
                  "owner":"$Actor","owner_key":"${"A".repeat(43)}","issued_permissions":["budget.view"],
                  "expires_at":"2099-01-03T00:00:00Z"}"""
            } else {
                """{"token":"$DeviceBearer","token_id":"test-slot","scope":"device","actor":"$Actor",
                  "owner":"$Actor","owner_key":"${"A".repeat(43)}","issued_permissions":["budget.view"],
                  "expires_at":"2099-01-03T00:00:00Z"}"""
            })
            Revoke -> HestiaResponse(200, """{"ok":true}""")
            "/api/budget/analytics/categories" -> HestiaResponse(200, """{"categories":[]}""")
            "/api/budget/analytics/monthly-budget" -> HestiaResponse(200, """
                {"period":"2030-07","current_month":"2030-07","currency":"EUR","available_currencies":["EUR"],
                 "summary":null,"pace":null,"category_spend":[$categorySpend]}
            """.trimIndent())
            "/api/budget/analytics/transactions" -> HestiaResponse(200, """
                {"period":"2030-07","transactions":[],"filtered_total":0,"next_cursor":null}
            """.trimIndent())
            // How hestia answers before it has the balances. The budget must stay open.
            "/api/budget/analytics/money" -> HestiaResponse(403)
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
        const val Revoke = "/api/budget/receipts/device-token/revoke"
        const val Notice = "To see the shared budget, unpair this device and pair it again in Settings."
        const val PairNotice = "To see the shared budget, pair this device in Settings."

        fun narrowToken() = """
            {"token":"hdt1.${"n".repeat(40)}","token_id":"narrow-slot","scope":"receipts","actor":"$Delegate",
             "owner":"$Actor","owner_key":"${"B".repeat(43)}",
             "issued_permissions":["budget.receipts.add","budget.receipts.view","budget.receipts.edit"],
             "expires_at":"2099-01-03T00:00:00Z"}
        """.trimIndent()

        fun budgetViewToken() = """
            {"token":"hdt1.${"v".repeat(40)}","token_id":"view-slot","scope":"device","actor":"$Delegate",
             "owner":"$Actor","owner_key":"${"C".repeat(43)}",
             "issued_permissions":["budget.view"],
             "expires_at":"2099-01-03T00:00:00Z"}
        """.trimIndent()
    }
}
