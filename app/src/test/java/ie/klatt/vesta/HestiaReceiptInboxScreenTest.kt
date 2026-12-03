package ie.klatt.vesta

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "en-rUS-w480dp-h1000dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HestiaReceiptInboxScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun merchantGroupingUsesIssuerAndNipBeforeNormalizedShopName() {
        val first = receipt.copy(
            id = "first", chainKey = "fixture-chain", displayShopName = null, rawShopName = "Chain label",
        )
        val second = receipt.copy(id = "second", chainKey = " fixture-chain ", displayShopName = "Canonical issuer")
        val sameTaxId = listOf(
            receipt.copy(id = "tax1", rawNip = "0000000017", displayShopName = null, rawShopName = "Alpha"),
            receipt.copy(id = "tax2", rawNip = "0000000017", displayShopName = null, rawShopName = "Beta"),
        )
        val fallback = listOf(
            receipt.copy(id = "fallback1", rawNip = "0000000018", displayShopName = null, rawShopName = " Café\u00a0  Noir "),
            receipt.copy(id = "fallback2", displayShopName = null, rawShopName = "CAFÉ NOIR"),
        )
        val unknown = receipt.copy(id = "unknown", rawShopName = " ", displayShopName = null)
        val groups = groupHestiaReceiptInbox(listOf(first, second) + sameTaxId + fallback + unknown)
        assertEquals(
            listOf(listOf("first", "second"), listOf("tax1", "tax2"), listOf("fallback1", "fallback2"), listOf("unknown")),
            groups.map { group -> group.receipts.map { it.id } },
        )
        assertEquals(listOf("Canonical issuer", "Alpha", "Café Noir", null), groups.map { it.title })
        assertNull(unknown.shopName)
    }

    @Test
    fun queueShowsTheReviewSummaryAndOpensItsExactReceiptId() {
        var selected: String? = null
        var closed = 0
        val state = HestiaReceiptInboxUi(content = HestiaReceiptInboxContent.Loaded(listOf(receipt)))
        compose.setContent {
            MaterialTheme {
                HestiaReceiptInboxScreen(state, { selected = it }, {}, {}, {}, { closed++ })
            }
        }

        listOf(
            "Receipts", "Fixture shop", "Imported", "2030-04-04", "Fixture INV-17", "$14.50",
            "Payment without a document — download it from shop.example.test",
            "Bank transaction", "2030-04-05 · 14.50 USD",
        ).forEach { compose.onNodeWithText(it).assertIsDisplayed() }
        compose.onNodeWithText("Imported").performClick()
        compose.onNodeWithText("Done").performClick()
        compose.runOnIdle {
            assertEquals("fixture-17", selected)
            assertEquals(1, closed)
        }
    }

    @Test
    fun detailRejectsAnotherReceiptAndShowsFxOnlyWithMatchingAccess() {
        val old = receipt.copy(id = "older", displayShopName = "Different shop", totalAmount = "99.99")
        val selected = receipt.copy(status = HestiaReceiptInboxStatus.NeedsReview)
        val detail = HestiaReceiptInboxDetail(
            receipt,
            HestiaReceiptInboxFx("10.00", "EUR", "43.12", "PLN", HestiaReceiptInboxFxQuote("4.312", "EUR", "2030-04-04")),
        )
        val state = mutableStateOf(HestiaReceiptInboxUi(selection = HestiaReceiptInboxSelection(selected, HestiaReceiptInboxDetail(old))))
        var returned = false
        compose.setContent {
            MaterialTheme {
                HestiaReceiptInboxScreen(state.value, {}, {}, {}, { returned = true }, {})
            }
        }

        compose.onNodeWithText("Different shop").assertDoesNotExist()
        compose.onNodeWithText("99.99 USD").assertDoesNotExist()
        compose.runOnIdle { state.value = state.value.copy(selection = HestiaReceiptInboxSelection(selected, detail)) }
        compose.onNodeWithText("14.50 USD").assertIsDisplayed()
        compose.onNodeWithText("Finish this receipt on the web.").assertIsDisplayed()
        compose.onNodeWithText("NBP rate").assertDoesNotExist()

        compose.runOnIdle { state.value = state.value.copy(showsMatching = true) }
        listOf("10.00 EUR", "43.12 PLN", "4.312 PLN / EUR · 2030-04-04").forEach {
            compose.onNodeWithText(it).assertIsDisplayed()
        }
        compose.onNodeWithText("Done").performClick()
        compose.runOnIdle { assertEquals(true, returned) }
    }

    @Test
    fun queueAndDetailRespectRetryAndRefreshCallbacks() {
        val state = mutableStateOf(
            HestiaReceiptInboxUi(content = HestiaReceiptInboxContent.Failed(R.string.hestia_receipt_inbox_unavailable)),
        )
        var refreshCount = 0
        var retriedId: String? = null
        compose.setContent {
            MaterialTheme {
                HestiaReceiptInboxScreen(state.value, {}, { refreshCount++ }, { retriedId = it }, {}, {})
            }
        }

        compose.onNodeWithText("Budget unavailable").assertIsDisplayed()
        compose.onNodeWithText("Try again").performClick()
        compose.runOnIdle { state.value = HestiaReceiptInboxUi(content = HestiaReceiptInboxContent.Loaded(emptyList())) }
        compose.onNodeWithText("No receipts to review").assertIsDisplayed()
        compose.onNode(hasScrollAction()).performTouchInput { swipeDown() }

        val denied = HestiaReceiptInboxContent.Failed(R.string.hestia_forbidden, retryable = false)
        compose.runOnIdle { state.value = state.value.copy(selection = HestiaReceiptInboxSelection(receipt, failure = denied)) }
        compose.onNodeWithText("Try again").assertDoesNotExist()
        compose.runOnIdle {
            val rejected = HestiaReceiptInboxContent.Failed(R.string.hestia_receipt_inbox_rejected)
            state.value = state.value.copy(selection = HestiaReceiptInboxSelection(receipt, failure = rejected))
        }
        compose.onNodeWithText("Receipt rejected").assertIsDisplayed()
        compose.onNodeWithText("Try again").performClick()
        compose.runOnIdle {
            assertEquals(2, refreshCount)
            assertEquals(receipt.id, retriedId)
        }
    }

    private val receipt = HestiaReceiptInboxSummary(
        id = "fixture-17",
        status = HestiaReceiptInboxStatus.Imported,
        displayShopName = "Fixture shop",
        dueDate = "2030-04-04",
        totalAmount = "14.50",
        currency = "USD",
        invoiceNumber = "Fixture INV-17",
        gatewayStatus = HestiaReceiptInboxGatewayStatus.Paid,
        hasDocument = false,
        payeeHost = "shop.example.test",
        linkedTransaction = HestiaReceiptInboxTransaction("2030-04-05", "14.50", "USD"),
    )
}
