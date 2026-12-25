package ie.klatt.vesta

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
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
        showHome()
        compose.onNodeWithContentDescription("Review receipts").assertDoesNotExist()
        compose.onNodeWithContentDescription("Settings").performClick()

        awaitText("Not paired")
        compose.onNodeWithText("Pair device").performScrollTo().performClick()
        compose.runOnIdle { assertFalse(requests.any { it.path == Exchange }) }
        pairOnScreen()
        awaitText("Paired")
        compose.onNodeWithText("Pair again").performScrollTo().assertIsDisplayed()
        val credential = runBlocking { storage.read(origin, Actor) } as HestiaDeviceCredentialRead.Found
        assertEquals(DeviceBearer, credential.credential.token)

        // Pair again in Settings opens the confirmation screen; Cancel sends nothing, confirming rotates in place.
        compose.onNodeWithText("Pair again").performScrollTo().performClick()
        awaitPairAgainButton()
        compose.onNodeWithText("Cancel").performClick()
        awaitText("Paired")
        compose.runOnIdle { assertEquals(1, requests.count { it.path == Exchange }) }

        compose.onNodeWithText("Pair again").performScrollTo().performClick()
        awaitPairAgainButton()
        compose.onNode(hasText("Pair again") and hasClickAction()).performClick()
        awaitText("Paired")
        val rotated = runBlocking { storage.read(origin, Actor) } as HestiaDeviceCredentialRead.Found
        assertEquals(RotatedBearer, rotated.credential.token)

        compose.onNodeWithText("Unpair phone").performScrollTo().performClick()
        compose.runOnIdle { assertFalse(requests.any { it.path == Revoke }) }
        confirmation("Unpair phone").performClick()
        awaitText("Not paired")
        assertEquals(HestiaDeviceCredentialRead.Missing, runBlocking { storage.read(origin, Actor) })

        compose.runOnIdle {
            val exchanges = requests.filter { it.path == Exchange }
            assertEquals(2, exchanges.size)
            val mint = exchanges[0]
            assertEquals(InstallationBearer, mint.bearerToken)
            assertEquals(origin, mint.origin)
            assertEquals(
                Json.parseToJsonElement("""{"device_name":"Vesta Android"}"""),
                Json.parseToJsonElement(checkNotNull(mint.body)),
            )
            val rotate = exchanges[1]
            assertEquals(InstallationBearer, rotate.bearerToken)
            assertEquals(origin, rotate.origin)
            assertEquals(
                Json.parseToJsonElement("""{"device_name":"Vesta Android","prior_token":"$DeviceBearer"}"""),
                Json.parseToJsonElement(checkNotNull(rotate.body)),
            )
            val revoke = requests.single { it.path == Revoke }
            assertEquals(RotatedBearer, revoke.bearerToken)
            assertEquals(origin, revoke.origin)
            assertEquals(
                Json.parseToJsonElement("""{"token_id":"test-slot"}"""),
                Json.parseToJsonElement(checkNotNull(revoke.body)),
            )
            assertTrue(requests.filter { it.path == "/api/auth/features" }.all { it.bearerToken == null })
        }
    }

    @Test
    fun pairedDelegateReviewsReceiptDetailsWithoutRoomsOrInstallationBearer() {
        grants = """["budget.receipts.add","budget.receipts.view","budget.receipts.edit"]"""
        val viewModel = showHome()
        compose.onNodeWithContentDescription("Review receipts").assertDoesNotExist()
        compose.onNodeWithContentDescription("Settings").performClick()
        awaitText("Not paired")
        compose.onNodeWithText("Pair device").performScrollTo().performClick()
        pairOnScreen()
        awaitText("Paired")
        compose.runOnIdle { assertTrue(viewModel.devicePairing?.state?.value?.canReviewReceipts == true) }
        compose.onNodeWithText("Done").performScrollTo().performClick()

        awaitAction("Review receipts")
        compose.onNodeWithContentDescription("Review receipts").performClick()
        awaitText("Fixture invoice")
        compose.onNodeWithText("Fixture invoice").performClick()
        awaitText("Fixture detail")
        compose.onNodeWithText("Fixture detail").assertIsDisplayed()
        compose.runOnIdle {
            val read = requests.filter { it.path == ListReceipts || it.path == DetailReceipt }
            assertEquals(listOf(ListReceipts, ListReceipts, DetailReceipt), read.map { it.path })
            assertEquals(listOf("0.65.0", "0.65.0", "0.60.0"), read.map { it.contractVersion })
            assertTrue(read.all { it.bearerToken == DeviceBearer && it.origin == origin })
            assertEquals(ReceiptId, read.last().query["receipt_id"])
            disableReceiptsOnDetail = true
        }
        compose.onNodeWithText("Done").performClick()
        awaitText("Fixture invoice")
        compose.onNodeWithText("Fixture invoice").performClick()
        awaitText("You don’t have access to rooms.")
        compose.onNodeWithText("Fixture invoice").assertDoesNotExist()
        compose.onNodeWithText("Fixture detail").assertDoesNotExist()
        compose.onNodeWithContentDescription("Review receipts").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(2, requests.count { it.path == DetailReceipt })
            viewModel.signOut()
        }
        awaitText("Username")
        compose.onNodeWithText("Username").assertIsDisplayed()
    }

    @Test
    fun homeOffersPairDeviceInTheAddReceiptSlotUntilPairedAndCancelSendsNothing() {
        val viewModel = showHome(withSubmission = true)
        awaitAction("Pair device")
        compose.onNodeWithContentDescription("Add receipt").assertDoesNotExist()

        compose.onNodeWithContentDescription("Pair device").performClick()
        awaitPairButton()
        compose.onNode(hasText("Pair device") and hasClickAction()).assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        awaitAction("Pair device")
        compose.runOnIdle { assertFalse(requests.any { it.path == Exchange }) }

        compose.onNodeWithContentDescription("Pair device").performClick()
        pairOnScreen()
        awaitAction("Add receipt")
        compose.onNodeWithContentDescription("Pair device").assertDoesNotExist()
        compose.onNodeWithText("Cancel").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(1, requests.count { it.path == Exchange })
            viewModel.openDevicePairingScreen()
            assertTrue(viewModel.devicePairingScreen.value)
            viewModel.signOut()
            assertFalse(viewModel.devicePairingScreen.value)
            viewModel.openDevicePairingScreen()
            assertFalse(viewModel.devicePairingScreen.value)
        }
    }

    @Test
    fun serverWithoutDeviceExchangeAsksForAnUpdateInsteadOfPairing() {
        legacyServer = true
        val viewModel = showHome(withSubmission = true)
        // The check reads storage, so the main looper has to run for its answer to arrive.
        compose.waitUntil(5_000) {
            compose.runOnIdle { viewModel.devicePairing?.state?.value?.requiresUpdate == true }
        }
        compose.onNodeWithContentDescription("Pair device").assertDoesNotExist()
        compose.onNodeWithContentDescription("Settings").performClick()
        awaitText("Not paired")
        compose.onNodeWithText("Pair device").performScrollTo().performClick()

        awaitText("Update Hestia to pair this device.")
        compose.onNode(hasText("Pair device") and hasClickAction()).assertDoesNotExist()
        compose.onNodeWithText("Cancel").performClick()
        awaitText("Not paired")
        compose.runOnIdle {
            assertFalse(requests.any { it.path == Exchange })
        }
    }

    @Test
    fun pairedPhoneWhenDeviceExchangeDisappearsShowsUpdateInsteadOfUnpair() {
        showHome(withSubmission = true)
        compose.onNodeWithContentDescription("Settings").performClick()
        awaitText("Not paired")
        compose.onNodeWithText("Pair device").performScrollTo().performClick()
        pairOnScreen()
        awaitText("Paired")
        compose.onNodeWithText("Unpair phone").performScrollTo().assertIsDisplayed()

        compose.runOnIdle { legacyServer = true }
        compose.onNodeWithText("Done").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Settings").performClick()
        awaitText("Update Hestia to pair this device.")
        compose.onNodeWithText("Paired").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Not paired").assertDoesNotExist()
        compose.onNodeWithText("Unpair phone").assertDoesNotExist()
        compose.onNodeWithText("Pair again").assertDoesNotExist()
        compose.onNodeWithText("Pair device").assertDoesNotExist()
        compose.runOnIdle {
            assertFalse(requests.any { it.path == Revoke })
            val stored = runBlocking { storage.read(origin, Actor) } as HestiaDeviceCredentialRead.Found
            assertEquals(DeviceBearer, stored.credential.token)
            legacyServer = false
        }

        compose.onNodeWithText("Done").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Settings").performClick()
        awaitText("Unpair phone")
        compose.onNodeWithText("Paired").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Pair again").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Update Hestia to pair this device.").assertDoesNotExist()
    }

    @Test
    fun rejectedDeviceCredentialOffersPairAgainFromAddReceipt() {
        val viewModel = showHome(withSubmission = true)
        awaitAction("Pair device")
        compose.onNodeWithContentDescription("Pair device").performClick()
        pairOnScreen()
        awaitAction("Add receipt")
        compose.runOnIdle { rejectDevice = true }
        compose.onNodeWithContentDescription("Add receipt").performClick()
        awaitText("Read receipt")
        compose.onNodeWithText("Pair again").assertDoesNotExist()
        compose.onNodeWithText("Read receipt").performClick()

        awaitText("Pair again")
        compose.onNodeWithText("Pair again").performClick()
        awaitPairAgainButton()
        compose.runOnIdle {
            assertTrue(viewModel.receiptSubmission.value == null)
            rejectDevice = false
        }
        compose.onNode(hasText("Pair again") and hasClickAction()).performClick()
        awaitAction("Add receipt")
        compose.runOnIdle {
            assertEquals(2, requests.count { it.path == Exchange })
            assertEquals(0, requests.count { it.path == Revoke })
        }
    }

    private var grants = """["budget.receipts.add"]"""
    private var disableReceiptsOnDetail = false
    private var legacyServer = false
    private var rejectDevice = false
    private var capabilitiesDenial: Int? = null
    private var editableReceipts = false
    private var confirmGate: CompletableDeferred<Unit>? = null

    @Test
    fun capabilityDenialOnScreenEntryKeepsThePairingScreenWithRecovery() {
        val viewModel = showHome()
        awaitAction("Pair device")
        compose.runOnIdle { capabilitiesDenial = 403 }
        compose.onNodeWithContentDescription("Pair device").performClick()
        awaitText("You don’t have permission to use this feature.")
        compose.onNode(hasText("Pair device") and hasClickAction()).assertDoesNotExist()
        compose.runOnIdle { assertTrue(viewModel.devicePairingScreen.value) }
        compose.onNodeWithText("Cancel").performClick()

        // After Cancel, the denial keeps the Home entry point, which reopens the explanation.
        awaitAction("Pair device")
        compose.runOnIdle { capabilitiesDenial = 401 }
        compose.onNodeWithContentDescription("Pair device").performClick()
        awaitText("Sign-in required")
        compose.onNodeWithText("Sign in").assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()

        // Settings keeps its entry point for the same denial.
        awaitAction("Pair device")
        compose.onNodeWithContentDescription("Settings").performClick()
        awaitText("Not paired")
        compose.runOnIdle { assertEquals(HestiaDevicePairingDenial.SignInRequired, viewModel.devicePairing?.state?.value?.denial) }
        compose.onNodeWithText("Pair device").performScrollTo().performClick()
        awaitText("Sign-in required")
        compose.runOnIdle { assertTrue(viewModel.devicePairingScreen.value) }
        compose.onNodeWithText("Sign in").performClick()
        // Signing out first settles the device token on disk, which Compose does not wait for.
        awaitText("Username")
        compose.onNodeWithText("Username").assertIsDisplayed()
        compose.runOnIdle {
            assertFalse(viewModel.devicePairingScreen.value)
            assertFalse(requests.any { it.path == Exchange })
        }
    }
    private lateinit var storage: HestiaDeviceCredentialStore

    @Test
    fun refreshingTheInboxWaitsForTheSaveInFlight() {
        grants = """["budget.receipts.add","budget.receipts.view","budget.receipts.edit"]"""
        editableReceipts = true
        val viewModel = showHome()
        compose.onNodeWithContentDescription("Settings").performClick()
        awaitText("Not paired")
        compose.onNodeWithText("Pair device").performScrollTo().performClick()
        pairOnScreen()
        awaitText("Paired")
        compose.onNodeWithText("Done").performScrollTo().performClick()
        awaitAction("Review receipts")
        compose.onNodeWithContentDescription("Review receipts").performClick()
        awaitText("Fixture invoice")
        compose.onNodeWithText("Fixture invoice").performClick()
        awaitText("Transaction")
        val gate = CompletableDeferred<Unit>()
        confirmGate = gate
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Save receipt"))
        compose.onNodeWithText("Save receipt").performClick()
        compose.waitForIdle()
        assertTrue(requests.any { it.path == ConfirmReceipt })
        val probes = requests.count { it.path == "/api/me/capabilities" }
        // Pull to refresh in the queue while the Save is still in flight.
        compose.runOnIdle { viewModel.openReceiptInbox() }
        compose.runOnIdle {
            assertEquals(probes, requests.count { it.path == "/api/me/capabilities" })
            gate.complete(Unit)
        }
        awaitText("No receipts to review")
        compose.runOnIdle { assertEquals(1, requests.count { it.path == ConfirmReceipt }) }
    }

    @Test
    fun delegatedAddReceiptOpensFromHomeAndSavesUsingTheCurrentDeviceOnly() {
        val viewModel = showHome(withSubmission = true)
        compose.onNodeWithContentDescription("Add receipt").assertDoesNotExist()
        compose.onNodeWithContentDescription("Settings").performClick()
        awaitText("Not paired")
        compose.onNodeWithText("Pair device").performScrollTo().performClick()
        pairOnScreen()
        awaitText("Paired")
        compose.onNodeWithText("Done").performScrollTo().performClick()

        awaitAction("Add receipt")
        compose.onNodeWithContentDescription("Review receipts").assertDoesNotExist()
        compose.onNodeWithContentDescription("Add receipt").performClick()
        awaitText("Read receipt")
        compose.runOnIdle { assertFalse(requests.any { it.path == ParseReceipt || it.path == ConfirmReceipt }) }
        compose.onNodeWithText("Read receipt").performClick()
        awaitText("Fixture receipt shop")
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Save receipt"))
        compose.onNodeWithText("Save receipt").performClick()
        awaitText("Receipt saved")
        compose.onNodeWithText("Done").performClick()
        compose.runOnIdle {
            val sent = requests.filter { it.path == ParseReceipt || it.path == ConfirmReceipt }
            assertEquals(listOf(ParseReceipt, ConfirmReceipt), sent.map { it.path })
            assertTrue(sent.all { it.bearerToken == DeviceBearer && it.origin == origin })
            assertTrue(viewModel.receiptSubmission.value == null)
        }
    }

    private fun showHome(withSubmission: Boolean = false): HestiaConnectionViewModel {
        val keys = object : HestiaDeviceCredentialKeys {
            private val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
            override fun current(): SecretKey = key
            override fun getOrCreate(): SecretKey = key
        }
        storage = HestiaDeviceCredentialStore(files.newFolder(), keys)
        val attempts = FileHestiaDevicePairingAttemptStore(files.newFolder())
        val api = HestiaApi(HestiaTransport { reply(it) }, HestiaEventSource { _, _ -> flow { awaitCancellation() } })
        val viewModel = HestiaConnectionViewModel(api, requestScope) { scope, exchange ->
            HestiaDevicePairingController(scope, storage, attempts, exchange, scheduleRevocations = {})
        }

        compose.setContent {
            MaterialTheme {
                val submission by viewModel.receiptSubmission.collectAsState()
                val current = submission?.takeIf(viewModel::isCurrentReceiptSubmission)
                if (current != null) {
                    HestiaReceiptSubmissionScreen(current.store, viewModel::closeReceiptSubmission) {
                        viewModel.closeReceiptSubmission()
                        viewModel.openDevicePairingScreen()
                    }
                } else {
                    val onAddReceipt: (() -> Unit)? = if (withSubmission) {
                        { viewModel.openReceiptSubmission("Fixture receipt text", HestiaReceiptTextSource.LocalOcr) }
                    } else {
                        null
                    }
                    HestiaConnectionScreen(viewModel, onReceipts = {}, onAddReceipt = onAddReceipt)
                }
            }
        }
        compose.runOnIdle {
            viewModel.editAddress(origin.address)
            viewModel.connect()
        }
        compose.onNodeWithText("Username").assertIsDisplayed()
        compose.runOnIdle { viewModel.signIn(Actor, "synthetic-password") }
        compose.onNodeWithText("You don’t have access to rooms.").assertIsDisplayed()
        return viewModel
    }

    private suspend fun reply(request: HestiaRequest): HestiaResponse {
        requests += request
        return when (request.path) {
            "/api/whoami" -> if (request.bearerToken == null) HestiaResponse(401)
            else HestiaResponse(200, """{"user":"$Actor","role":"viewer"}""")
            "/api/login" -> HestiaResponse(200, """{"ok":true,"user":"$Actor","token":"$InstallationBearer"}""")
            "/api/discovery" -> HestiaResponse(403)
            "/api/auth/features" -> if (legacyServer) {
                HestiaResponse(200, """{"auth_contract":2,"features":["capabilities"]}""")
            } else {
                HestiaResponse(200, """{"auth_contract":2,"features":["capabilities","device_exchange"]}""")
            }
            "/api/me/capabilities" -> capabilitiesDenial?.let { HestiaResponse(it) } ?: HestiaResponse(200, """
                {"user":"$Actor","own_budget":null,"delegated_receipts":
                   {"can_use":true,"permissions":$grants}}
            """.trimIndent())
            Exchange -> {
                val bearer = if (request.body?.contains("prior_token") == true) RotatedBearer else DeviceBearer
                HestiaResponse(200, """
                    {"token":"$bearer","token_id":"test-slot","scope":"receipts","actor":"$Actor","owner":"fixture-owner",
                       "owner_key":"${"a".repeat(43)}","issued_permissions":$grants,
                       "expires_at":"2099-01-02T00:00:00Z"}
                """.trimIndent())
            }
            Revoke, "/api/logout" -> HestiaResponse(200, """{"ok":true}""")
            ParseReceipt -> if (rejectDevice) HestiaResponse(401, """{"ok":false,"error":"device_token_revoked"}""") else HestiaResponse(200, """
                {"receipt_id":"$ReceiptId","version":1,"draft":{"receipt_id":"$ReceiptId","version":1,
                 "status":"draft","raw_shop_name":"Fixture receipt shop","receipt_date":"2030-01-03",
                 "total_amount":"4.50","currency":"PLN","receipt_kind":"purchase","payment_method":"cash",
                 "lines":[{"raw_name":"Fixture item","net_line_total":"4.50"}]}}
            """.trimIndent())
            ConfirmReceipt -> if (editableReceipts) {
                confirmGate?.await()
                val saved = ReceiptReviewFixtures.receiptJson(ReceiptId, status = "confirmed", version = 4)
                HestiaResponse(200, """{"ok":true,"receipt":$saved}""")
            } else HestiaResponse(200, """
                {"ok":true,"receipt":{"receipt_id":"$ReceiptId","version":2,"status":"confirmed"}}
            """.trimIndent())
            ListReceipts -> {
                val cursor = if (request.body?.contains("cursor") == true) "null" else "\"next-fixture\""
                HestiaResponse(200, """{"receipts":[${receipt("Fixture invoice")}],"next_cursor":$cursor}""")
            }
            DetailReceipt -> if (disableReceiptsOnDetail) {
                grants = """["budget.receipts.add"]"""
                HestiaResponse(404, """{"ok":false,"error":"budget_receipts_disabled"}""")
            } else {
                HestiaResponse(200, """{"receipt":${receipt("Fixture detail")}}""")
            }
            else -> error("Unexpected route ${request.path}")
        }
    }

    private fun receipt(invoice: String) = if (editableReceipts) {
        ReceiptReviewFixtures.receiptJson(ReceiptId, extra = mapOf("invoice_number" to JsonPrimitive(invoice))).toString()
    } else """
        {"receipt_id":"$ReceiptId","status":"imported","display_shop_name":"Fixture shop","invoice_number":"$invoice"}
    """.trimIndent()

    private fun confirmation(label: String) = compose.onNode(hasText(label) and hasAnyAncestor(isDialog()))

    /** Taps the Pair button of the full-screen flow, which only appears once Hestia has been checked. */
    private fun pairOnScreen() {
        awaitPairButton()
        compose.onNode(hasText("Pair device") and hasClickAction()).performClick()
    }

    private fun awaitPairButton() {
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasText("Pair device") and hasClickAction()).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun awaitPairAgainButton() {
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasText("Pair again") and hasClickAction()).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun awaitAction(label: String) {
        compose.waitUntil(5_000) { compose.onAllNodesWithContentDescription(label).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun awaitText(label: String) {
        compose.waitUntil(5_000) { compose.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
    }

    private companion object {
        const val Actor = "fixture-delegate"
        const val InstallationBearer = "fixture-installation-token"
        val DeviceBearer = "hdt1.${"A".repeat(43)}"
        val RotatedBearer = "hdt1.${"B".repeat(43)}"
        const val ReceiptId = "1a2b3c4d-1234-4567-89ab-cdef12345678"
        const val ListReceipts = "/api/budget/receipts/list"
        const val DetailReceipt = "/api/budget/receipts/detail"
        const val ParseReceipt = "/api/budget/receipts/parse-text"
        const val ConfirmReceipt = "/api/budget/receipts/confirm"
        const val Exchange = "/api/auth/device-token"
        const val Revoke = "/api/budget/receipts/device-token/revoke"
    }
}
