package ie.klatt.vesta

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import ie.klatt.vesta.ReceiptReviewFixtures.ConflictingFx
import ie.klatt.vesta.ReceiptReviewFixtures.FirstId
import ie.klatt.vesta.ReceiptTransactionFixtures.row
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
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
class HestiaReceiptTransactionPickerScreenTest {
    @get:Rule val compose = createComposeRule()

    private val transactions = HestiaReceiptSearchTransaction.decodeAll(JsonArray(listOf(
        named(1, "Available payee"),
        row(2, fx = ConflictingFx, extra = mapOf("counterparty" to JsonPrimitive("Conflicting payee"))),
        row(3, linked = "receipt", extra = mapOf("counterparty" to JsonPrimitive("Held payee"))),
        row(4, currency = "EUR", extra = mapOf("counterparty" to JsonPrimitive("Euro payee"))),
        row(5, extra = mapOf("counterparty" to JsonNull, "title" to JsonNull, "date_delta_days" to JsonPrimitive(-2))),
    )))

    @Test
    fun findAnotherTransactionOpensThePickerAndATapLinksTheRow() {
        val state = mutableStateOf(HestiaReceiptInboxUi(
            selection = selection(),
            showsMatching = true,
            transactionSearch = HestiaReceiptTransactionSearchContract.Picker,
        ))
        val searches = mutableListOf<HestiaReceiptTransactionQuery>()
        var closes = 0
        var loads = 0
        val taps = mutableListOf<HestiaReceiptSearchTransaction>()
        val picker = HestiaReceiptPickerActions(
            onOpen = { state.value = state.value.copy(picker = HestiaReceiptPickerUi(showsOptions = true, receiptCurrency = "PLN")) },
            onClose = { closes++ },
            onSearch = { query ->
                searches += query
                val results = HestiaReceiptPickerResults.Loaded(transactions)
                state.value = state.value.copy(
                    picker = state.value.picker?.copy(query = query, results = results, canLoadMore = true),
                )
            },
            onLoadMore = { loads++ },
            onPick = { tapped ->
                taps += tapped
                state.value = state.value.copy(
                    selection = state.value.selection?.copy(saving = true),
                    picker = state.value.picker?.copy(confirming = true),
                )
            },
        )
        compose.setContent {
            MaterialTheme {
                HestiaReceiptInboxScreen(state.value, {}, {}, {}, {}, {}, HestiaReceiptInboxReviewActions({}, {}, {}, picker))
            }
        }

        compose.onNodeWithText("Find another transaction…").assertIsDisplayed().performClick()
        compose.onNodeWithText("Bank transaction").assertIsDisplayed()
        compose.onNodeWithText("Search by amount or text").performTextReplacement("payee")
        assertEquals(HestiaReceiptTransactionQuery("payee"), searches.last())

        compose.onNodeWithText("Available payee", substring = true).assertIsEnabled()
        compose.onNodeWithText("Conflicting payee", substring = true).assertIsNotEnabled()
        compose.onNodeWithText("Conflicting conversion evidence").assertIsDisplayed()
        compose.onNodeWithText("Held payee", substring = true).assertIsNotEnabled()
        compose.onNodeWithText("Linked to a receipt").assertIsDisplayed()
        compose.onNodeWithText("Euro payee", substring = true).assertIsNotEnabled()
        compose.onNodeWithText("Currency differs from the receipt").assertIsDisplayed()
        compose.onNodeWithText("Apr 5, 2030 · -2 d · Fixture account").assertIsDisplayed()
        compose.onAllNodesWithText("Apr 5, 2030 · +1 d · Fixture account").assertCountEquals(4)

        compose.onNodeWithText("Closest amount").performClick()
        assertEquals(HestiaReceiptTransactionSort.Amount, searches.last().sort)
        compose.onNodeWithText("Show linked").performClick()
        assertEquals(true, searches.last().includeLinked)
        compose.onNodeWithText("Load more").performClick()
        assertEquals(1, loads)
        compose.onNodeWithText("Cancel").performClick()
        assertEquals(1, closes)

        compose.onNodeWithText("Tap a transaction to link it and save the receipt.").assertIsDisplayed()
        compose.onNodeWithText("Available payee", substring = true).performClick()
        assertEquals(listOf(transactions.first()), taps)
        compose.onNodeWithText("Linking transaction…").assertIsDisplayed()
        compose.onNodeWithText("Cancel").assertIsNotEnabled()
        compose.onNodeWithText("Available payee", substring = true).assertIsNotEnabled().performClick()
        assertEquals(1, taps.size)

        compose.runOnIdle {
            val refusal = HestiaReceiptPickerRefusal.of(HestiaReceiptInboxFailureKind.LinkTaken)
            state.value = state.value.copy(
                selection = state.value.selection?.copy(saving = false),
                picker = state.value.picker?.copy(confirming = false, refusal = refusal),
            )
        }
        compose.onNodeWithText("Transaction already has a receipt").assertIsDisplayed()
        compose.onNodeWithText("Pick a different transaction or save the receipt without one.").assertIsDisplayed()
        compose.onNodeWithText("budget_receipt_tx_already_linked").assertIsDisplayed()
        compose.onNodeWithText("Available payee", substring = true).assertIsEnabled()
        // While the receipt's issue blocks Save, Find another transaction… stays shown but disabled.
        compose.runOnIdle {
            val blocked = HestiaReceiptInboxIssue(R.string.hestia_receipt_rate_limited, reopens = true, blocksSave = true)
            state.value = state.value.copy(selection = state.value.selection?.copy(issue = blocked), picker = null)
        }
        compose.onNodeWithText("Too many receipts, try again in a minute").assertIsDisplayed()
        compose.onNodeWithText("Find another transaction…").assertIsNotEnabled()
        compose.runOnIdle { state.value = state.value.copy(selection = state.value.selection?.copy(issue = null)) }
        compose.onNodeWithText("Find another transaction…").assertIsEnabled()
    }

    @Test
    fun thePickerShowsItsSearchProgressFailuresAndEmptyResults() {
        val state = mutableStateOf(HestiaReceiptPickerUi(results = HestiaReceiptPickerResults.Loading))
        var retries = 0
        var loads = 0
        compose.setContent {
            MaterialTheme {
                HestiaReceiptTransactionPicker(
                    state.value,
                    HestiaReceiptPickerActions(onRetry = { retries++ }, onLoadMore = { loads++ }),
                )
            }
        }

        compose.onNodeWithText("Searching transactions…").assertIsDisplayed()
        compose.onNodeWithText("Sort").assertDoesNotExist()
        compose.runOnIdle {
            state.value = HestiaReceiptPickerUi(results = HestiaReceiptPickerResults.Failed(R.string.hestia_network_unavailable))
        }
        compose.onNodeWithText("Couldn’t search transactions").assertIsDisplayed()
        compose.onNodeWithText("Try again").performClick()
        assertEquals(1, retries)
        compose.runOnIdle { state.value = HestiaReceiptPickerUi(results = HestiaReceiptPickerResults.Loaded(emptyList())) }
        compose.onNodeWithText("No transactions").assertIsDisplayed()
        compose.runOnIdle {
            state.value = HestiaReceiptPickerUi(
                results = HestiaReceiptPickerResults.Loaded(transactions.take(1)),
                canLoadMore = true,
                pageFailure = R.string.hestia_network_unavailable,
            )
        }
        compose.onNodeWithText("Couldn’t search transactions").assertIsDisplayed()
        // A failed page retries through the store, which knows whether its cursor is still usable.
        compose.onNodeWithText("Try again").performClick()
        assertEquals(listOf(2, 0), listOf(retries, loads))
        compose.runOnIdle { state.value = state.value.copy(loadingMore = true) }
        compose.onNodeWithText("Searching transactions…").assertIsDisplayed()
        compose.onNodeWithText("Available payee", substring = true).assertIsNotEnabled()
    }

    @Test
    fun heldRowsNameWhatHoldsThem() {
        val held = HestiaReceiptSearchTransaction.decodeAll(JsonArray(listOf("group", "transfer", "future").mapIndexed { index, kind ->
            row(10 + index, linked = kind, extra = mapOf("counterparty" to JsonPrimitive("Payee $kind")))
        }))
        compose.setContent {
            MaterialTheme {
                HestiaReceiptTransactionPicker(
                    HestiaReceiptPickerUi(results = HestiaReceiptPickerResults.Loaded(held), receiptCurrency = "PLN"),
                    HestiaReceiptPickerActions(),
                )
            }
        }
        compose.onNodeWithText("Reserved for a receipt group").assertIsDisplayed()
        compose.onNodeWithText("Part of a transfer").assertIsDisplayed()
        compose.onNodeWithText("Linked transaction").assertIsDisplayed()
    }

    private fun named(n: Int, name: String) = row(n, extra = mapOf("counterparty" to JsonPrimitive(name)))

    private fun selection(): HestiaReceiptInboxSelection {
        val summary = HestiaReceiptInboxSummary(
            id = FirstId,
            status = HestiaReceiptInboxStatus.Imported,
            rawShopName = "Fixture shop",
            receiptDate = "2030-04-04",
            totalAmount = "14.50",
            currency = "PLN",
            version = 3,
            receiptKind = "purchase",
            paymentMethod = "card",
            knownReviewMetadata = true,
        )
        val line = HestiaReceiptStoredLine("item", "Fixture item", "1", "14.50", "0", "14.50", "A", null, null)
        return HestiaReceiptInboxSelection(summary, HestiaReceiptInboxDetail(summary, lines = listOf(line)))
    }
}
