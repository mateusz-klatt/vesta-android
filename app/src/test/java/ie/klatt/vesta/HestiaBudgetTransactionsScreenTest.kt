package ie.klatt.vesta

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import java.math.BigDecimal
import java.time.LocalDate
import java.time.YearMonth
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "en-rUS-w450dp-h950dp")
class HestiaBudgetTransactionsScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun categoryRouteShowsPayeeEvidenceAndOnePagingAction() {
        val query = TransactionQuery.copy(category = HestiaBudgetTransactionCategory(null, null))
        val review = HestiaBudgetTransactionReceipt(
            "Fixture issuer", BigDecimal("8.20"), "USD", HestiaBudgetTransactionReceiptStatus.NeedsReview,
        )
        val state = mutableStateOf(HestiaBudgetTransactionsUi(
            query, listOf(transaction("one", receipt = review), transaction("two").copy(
                payee = null, details = null, bookingDate = null, direction = HestiaBudgetTransactionDirection.Credit,
            )), filteredTotal = 3, loading = null, hasNextPage = true,
        ))
        val actions = mutableListOf<String>()
        compose.setContent {
            MaterialTheme {
                HestiaBudgetTransactionsScreen(
                    state.value, { actions += "more" }, { actions += "retry" }, { actions += "refresh" }, { actions += "close" },
                )
            }
        }
        compose.onNodeWithText("Uncategorised").assertIsDisplayed()
        compose.onNodeWithText("By booking date").assertIsDisplayed()
        compose.onNodeWithText("Fixture payee").assertIsDisplayed()
        compose.onNodeWithText("Fixture detail").assertIsDisplayed()
        compose.onNodeWithText("2026-03-10").assertExists()
        compose.onNodeWithText("Transaction").assertIsDisplayed()
        compose.onNodeWithText("-$4.50").assertIsDisplayed()
        compose.onNodeWithText("+$4.50").assertIsDisplayed()
        compose.onNodeWithContentDescription("Receipt").assert(
            SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Fixture issuer · $8.20 · Needs review"),
        )
        compose.onNodeWithText("Load more").performClick()
        compose.runOnIdle {
            state.value = state.value.copy(hasNextPage = false, failure = HestiaBudgetFailureKind.Network)
        }
        compose.onNodeWithText("Load more").assertDoesNotExist()
        compose.onNodeWithText("Fixture payee").assertIsDisplayed()
        compose.onNodeWithText("Try again").performClick()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.runOnIdle { assertEquals(listOf("more", "retry", "close"), actions) }
    }

    @Test
    fun creditsUseTheCreditColourAndDebitsTheTextColour() {
        lateinit var colors: ColorScheme
        compose.setContent {
            VestaTheme(darkTheme = false) {
                colors = MaterialTheme.colorScheme
                HestiaBudgetTransactionsCard(
                    HestiaBudgetTransactionsUi(
                        TransactionQuery,
                        listOf(
                            transaction("one"),
                            transaction("two").copy(direction = HestiaBudgetTransactionDirection.Credit),
                        ),
                        filteredTotal = 2, loading = null, hasNextPage = false,
                    ),
                    onLoadMore = {}, onRetry = {},
                )
            }
        }

        assertEquals(colors.credit, textColor("+$4.50"))
        assertEquals(colors.onSurface, textColor("-$4.50"))
    }

    @Test
    fun monthlyCardUsesTheSharedCardPadding() {
        compose.setContent {
            VestaTheme(darkTheme = false) {
                HestiaBudgetTransactionsCard(
                    HestiaBudgetTransactionsUi(
                        TransactionQuery, listOf(transaction("one")), filteredTotal = null, loading = null, hasNextPage = false,
                    ),
                    onLoadMore = {}, onRetry = {},
                )
            }
        }

        // The card starts at the edge of the root, so the title's offset is the card's padding.
        val title = compose.onNode(isHeading()).getUnclippedBoundsInRoot()
        assertEquals(14f, title.left.value, 0.5f)
        assertEquals(14f, title.top.value, 0.5f)
    }

    private fun textColor(text: String): Color {
        val results = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(text).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
        return results.single().layoutInput.style.color
    }

    @Test
    fun monthlyCardShowsServerFilteredTotalAndEarnedEmptyState() {
        val state = mutableStateOf(HestiaBudgetTransactionsUi(TransactionQuery))
        compose.setContent {
            MaterialTheme { HestiaBudgetTransactionsCard(state.value, {}, {}) }
        }
        compose.onNodeWithText("Booked transactions").assertIsDisplayed()
        compose.onNodeWithText("By booking date").assertIsDisplayed()
        compose.onNode(SemanticsMatcher.expectValue(
            SemanticsProperties.ProgressBarRangeInfo, ProgressBarRangeInfo.Indeterminate,
        )).assertIsDisplayed()
        compose.onNodeWithText("No transactions").assertDoesNotExist()
        compose.runOnIdle {
            state.value = state.value.copy(loading = null, filteredTotal = 0)
        }
        compose.onNodeWithText("No transactions").assertIsDisplayed()
        compose.onNodeWithText("0").assertIsDisplayed()
    }

    @Test
    fun categoryListUsesBookingBasisAcrossTheMonthBoundary() {
        val query = TransactionQuery.copy(category = HestiaBudgetTransactionCategory("fixture-groceries", "Fixture category"))
        val row = transaction("boundary").copy(
            details = "Purchase: 2026-02-28",
            bookingDate = LocalDate.of(2026, 3, 1),
        )
        compose.setContent {
            MaterialTheme {
                HestiaBudgetTransactionsScreen(
                    HestiaBudgetTransactionsUi(query, listOf(row), filteredTotal = 1, loading = null),
                    onLoadMore = {}, onRetry = {}, onRefresh = {}, onClose = {},
                )
            }
        }
        compose.onNodeWithText("Fixture category").assertIsDisplayed()
        compose.onNodeWithText("By booking date").assertIsDisplayed()
        compose.onNodeWithText("2026-03-01").assertIsDisplayed()
        compose.onNodeWithText("Purchase: 2026-02-28").assertIsDisplayed()
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class HestiaBudgetTransactionsStoreTest {
    @Test
    fun retryAndPaginationKeepExactQueryOrderAndSkipDuplicateTransactions() = runTest {
        val calls = mutableListOf<HestiaBudgetTransactionsCursor?>()
        val cursor = cursor()
        val pageStarted = CompletableDeferred<Unit>()
        val response = CompletableDeferred<Unit>()
        val scope = HestiaBudgetTransactionQuery(YearMonth.of(2026, 3), "PLN", HestiaBudgetTransactionCategory(null, null))
        val store = HestiaBudgetTransactionsStore(this, { query, requested, current ->
            assertEquals("uncategorised", query.category?.wireId)
            assertEquals(scope, query)
            assertTrue(current())
            calls += requested
            when (calls.size) {
                1 -> throw HestiaBudgetFailure(HestiaBudgetFailureKind.Network)
                2 -> page(cursor, "one")
                else -> {
                    pageStarted.complete(Unit)
                    response.await()
                    page(null, "one", "two")
                }
            }
        }, { true }, {})
        store.open(scope)
        runCurrent()
        assertEquals(HestiaBudgetFailureKind.Network, store.ui.value?.failure)
        store.retry()
        runCurrent()
        assertTrue(requireNotNull(store.ui.value).hasNextPage)
        store.loadMore()
        store.loadMore()
        pageStarted.await()
        assertEquals(HestiaBudgetTransactionLoad.NextPage, store.ui.value?.loading)
        assertEquals(listOf(null, null, cursor), calls)
        response.complete(Unit)
        runCurrent()
        assertEquals(listOf("one", "two"), store.ui.value?.transactions?.map { it.entryReference })
        assertEquals(2, store.ui.value?.filteredTotal)
        assertFalse(requireNotNull(store.ui.value).hasNextPage)
    }

    @Test
    fun staleCursorRefreshesSameQueryOnceAndAnOrdinaryFailureCanRetryThePage() = runTest {
        val calls = mutableListOf<HestiaBudgetTransactionsCursor?>()
        val invalidated = mutableListOf<HestiaBudgetTransactionQuery>()
        val cursor = cursor()
        val store = HestiaBudgetTransactionsStore(this, { query, requested, _ ->
            assertEquals(TransactionQuery, query)
            calls += requested
            when (calls.size) {
                1 -> page(cursor, "old")
                2 -> throw HestiaBudgetFailure(HestiaBudgetFailureKind.Network)
                3 -> throw HestiaBudgetTransactionsStaleCursor()
                else -> page(null, "new")
            }
        }, { true }, {}, invalidated::add)
        store.open(TransactionQuery)
        runCurrent()
        store.loadMore()
        runCurrent()
        assertEquals(listOf("old"), store.ui.value?.transactions?.map { it.entryReference })
        assertEquals(HestiaBudgetFailureKind.Network, store.ui.value?.failure)
        store.retry()
        runCurrent()
        assertEquals(listOf(null, cursor, cursor, null), calls)
        assertEquals(listOf(TransactionQuery), invalidated)
        assertEquals(listOf("new"), store.ui.value?.transactions?.map { it.entryReference })
        assertNull(store.ui.value?.failure)
    }

    @Test
    fun changingCategoryOrLosingScopeErasesRowsBeforeLateReplies() = runTest {
        val entered = CompletableDeferred<Unit>()
        val result = CompletableDeferred<Unit>()
        var current = true
        val secondQuery = TransactionQuery.copy(category = HestiaBudgetTransactionCategory("fixture-groceries", "Fixture category"))
        val store = HestiaBudgetTransactionsStore(this, { query, _, isCurrent ->
            if (query == TransactionQuery) {
                entered.complete(Unit)
                withContext(NonCancellable) {
                    result.await()
                    assertFalse(isCurrent())
                }
                page(null, "superseded")
            } else {
                page(null, "current")
            }
        }, { current }, {})
        store.open(TransactionQuery)
        entered.await()
        store.open(secondQuery)
        runCurrent()
        result.complete(Unit)
        runCurrent()
        assertEquals(listOf("current"), store.ui.value?.transactions?.map { it.entryReference })
        current = false
        store.bind()
        assertNull(store.ui.value)
    }

    @Test
    fun refreshDropsOldCursorsAndDenialClearsTheRoute() = runTest {
        val cursor = cursor()
        val requested = mutableListOf<HestiaBudgetTransactionsCursor?>()
        var denied = 0
        val store = HestiaBudgetTransactionsStore(this, { _, continuation, _ ->
            requested += continuation
            if (requested.size == 1) page(cursor, "one") else throw HestiaBudgetFailure(HestiaBudgetFailureKind.Forbidden)
        }, { true }, { denied++ })
        store.open(TransactionQuery)
        runCurrent()
        store.refresh()
        runCurrent()
        assertEquals(listOf(null, null), requested)
        assertEquals(1, denied)
        assertNull(store.ui.value)
    }

    @Test
    fun repeatedStaleErrorsOnlyRestartOnceWithoutAnOldCursor() = runTest {
        val cursor = cursor()
        val calls = mutableListOf<HestiaBudgetTransactionsCursor?>()
        val store = HestiaBudgetTransactionsStore(this, { _, continuation, _ ->
            calls += continuation
            if (calls.size == 1) page(cursor, "one") else throw HestiaBudgetTransactionsStaleCursor()
        }, { true }, {})
        store.open(TransactionQuery)
        runCurrent()
        store.loadMore()
        runCurrent()
        assertEquals(listOf(null, cursor, null), calls)
        assertFalse(requireNotNull(store.ui.value).hasNextPage)
        assertEquals(HestiaBudgetFailureKind.InvalidResponse, store.ui.value?.failure)
        store.retry()
        runCurrent()
        assertEquals(listOf(null, cursor, null, null), calls)
    }
}

private val TransactionQuery = HestiaBudgetTransactionQuery(YearMonth.of(2026, 3), "USD")

private fun transaction(id: String, receipt: HestiaBudgetTransactionReceipt? = null) = HestiaBudgetTransaction(
    accountId = "fixture-account", entryReference = id, amount = BigDecimal("4.50"), currency = "USD",
    direction = HestiaBudgetTransactionDirection.Debit, bookingDate = LocalDate.of(2026, 3, 10),
    payee = "Fixture payee", details = "Fixture detail", categoryId = null, kind = "unknown", receipt = receipt,
)

private fun page(cursor: HestiaBudgetTransactionsCursor?, vararg ids: String) = HestiaBudgetTransactionPage(
    transactions = ids.map { transaction(it) }, nextCursor = cursor, filteredTotal = ids.size,
)

private fun cursor(): HestiaBudgetTransactionsCursor {
    val origin = requireNotNull(HestiaOrigin.parse("https://budget.example.test"))
    val session = HestiaSession(origin, "fixture-owner", "fixture-installation-token")
    val credential = requireNotNull(HestiaDeviceCredential.fromExchange(session, Json.parseToJsonElement("""
        {"token":"hdt1.${"a".repeat(43)}","token_id":"fixture-slot","scope":"device","actor":"fixture-owner",
         "owner":"fixture-owner","owner_key":"${"b".repeat(43)}","issued_permissions":["budget.view"],
         "expires_at":"2099-01-02T00:00:00Z"}
    """).jsonObject))
    val authorization = HestiaDeviceAuthorization.decode(session, Json.parseToJsonElement("""
        {"user":"fixture-owner","own_budget":{"can_view":true,"can_use_receipts":false,"permissions":["budget.view"]},
         "delegated_receipts":null}
    """).jsonObject, true)
    val access = requireNotNull(HestiaBudgetAccess.from(credential, authorization))
    return HestiaBudgetTransactionsCursor("fixture-cursor", access, emptyMap())
}
