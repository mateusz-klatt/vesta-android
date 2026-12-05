package ie.klatt.vesta

import ie.klatt.vesta.ReceiptReviewFixtures.ConfirmPath
import ie.klatt.vesta.ReceiptReviewFixtures.FirstId
import ie.klatt.vesta.ReceiptReviewFixtures.Routes
import ie.klatt.vesta.ReceiptReviewFixtures.Unsupported
import ie.klatt.vesta.ReceiptReviewFixtures.access
import ie.klatt.vesta.ReceiptReviewFixtures.candidate
import ie.klatt.vesta.ReceiptReviewFixtures.detailReply
import ie.klatt.vesta.ReceiptReviewFixtures.EntryA
import ie.klatt.vesta.ReceiptReviewFixtures.json
import ie.klatt.vesta.ReceiptReviewFixtures.receiptJson
import ie.klatt.vesta.ReceiptReviewFixtures.saved
import ie.klatt.vesta.ReceiptTransactionFixtures.page
import ie.klatt.vesta.ReceiptTransactionFixtures.row
import ie.klatt.vesta.ReceiptTransactionFixtures.transactionId
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HestiaReceiptTransactionPickerStoreTest {
    @Test
    fun thePickerOpensOnlyWhenHestiaAdvertisesSearchForALinkableReceipt() = runTest {
        val offered = Harness(this, routes())
        offered.openFirst()
        assertEquals(HestiaReceiptTransactionSearchContract.Picker, offered.ui.transactionSearch)
        offered.store.openPicker()
        val picker = requireNotNull(offered.ui.picker)
        assertTrue(picker.showsOptions)
        assertEquals("PLN", picker.receiptCurrency)
        assertEquals(HestiaReceiptPickerResults.Idle, picker.results)
        offered.store.closePicker()
        assertNull(offered.ui.picker)

        val unadvertised = Harness(this, Routes(detail = detailReply()))
        unadvertised.openFirst()
        unadvertised.store.openPicker()
        assertNull(unadvertised.ui.picker)

        val cash = Harness(this, routes(detail = detailReply(receiptJson(extra = mapOf("payment_method" to JsonPrimitive("cash"))))))
        cash.openFirst()
        cash.store.openPicker()
        assertNull(cash.ui.picker)

        val revoked = Harness(this, routes())
        revoked.openFirst()
        revoked.canMatch = false
        revoked.store.openPicker()
        assertNull(revoked.ui.picker)
        assertFalse(revoked.ui.showsMatching)
    }

    @Test
    fun searchWaitsForTypingToPauseAndCancelsTheStaleSearch() = runTest {
        val harness = Harness(this, routes(search = mutableListOf(page(listOf(row(1), row(2, linked = "receipt")), null))))
        harness.openPicker()

        harness.store.searchTransactions(HestiaReceiptTransactionQuery("1"))
        assertEquals(HestiaReceiptPickerResults.Loading, harness.ui.picker?.results)
        advanceTimeBy(200)
        harness.store.searchTransactions(HestiaReceiptTransactionQuery("14"))
        advanceTimeBy(349)
        runCurrent()
        assertTrue(harness.searches().isEmpty())
        advanceTimeBy(2)
        runCurrent()

        val sent = harness.searches().single()
        assertEquals(JsonPrimitive("14"), (json(requireNotNull(sent.body)) as JsonObject)["amount_min"])
        assertEquals("0.76.0", sent.contractVersion)
        // A linked row stays hidden unless Show linked asked for it.
        val loaded = harness.ui.picker?.results as HestiaReceiptPickerResults.Loaded
        assertEquals(listOf(transactionId(1)), loaded.transactions.map { it.id })
        assertFalse(requireNotNull(harness.ui.picker).canLoadMore)

        harness.store.searchTransactions(HestiaReceiptTransactionQuery("  "))
        settle()
        assertEquals(HestiaReceiptPickerResults.Idle, harness.ui.picker?.results)
        assertEquals(1, harness.searches().size)
    }

    @Test
    fun pagingAppendsNewRowsAndStopsAtARepeatedCursor() = runTest {
        val routes = routes(search = mutableListOf(
            page(listOf(row(1), row(2, linked = "group")), "c2"),
            HestiaResponse(503),
            page(listOf(row(2, linked = "group"), row(3)), "c2"),
        ))
        val harness = Harness(this, routes)
        harness.openPicker()
        harness.store.searchTransactions(HestiaReceiptTransactionQuery("fixture", includeLinked = true))
        settle()
        assertTrue(requireNotNull(harness.ui.picker).canLoadMore)

        harness.store.loadMoreTransactions()
        assertTrue(requireNotNull(harness.ui.picker).loadingMore)
        harness.store.loadMoreTransactions()
        settle()
        val failed = requireNotNull(harness.ui.picker)
        assertEquals(R.string.hestia_receipt_inbox_unavailable, failed.pageFailure)
        assertEquals(2, (failed.results as HestiaReceiptPickerResults.Loaded).transactions.size)

        harness.store.retrySearch()
        settle()
        val picker = requireNotNull(harness.ui.picker)
        assertEquals((1..3).map(::transactionId), (picker.results as HestiaReceiptPickerResults.Loaded).transactions.map { it.id })
        assertFalse(picker.canLoadMore)
        assertNull(picker.pageFailure)
        val (first, _, retried) = harness.searches().map { json(requireNotNull(it.body)) as JsonObject }
        assertNull(first["cursor"])
        assertEquals(JsonPrimitive("c2"), retried["cursor"])
        assertEquals(JsonPrimitive(true), retried["include_linked"])
    }

    @Test
    fun aPickedTransactionBecomesTheLinkAndSaveSendsIt() = runTest {
        val rows = listOf(row(1), row(2, currency = "EUR"), row(3, linked = "transfer"))
        val routes = routes(search = mutableListOf(page(rows, null)), confirm = mutableListOf(saved()))
        val harness = Harness(this, routes)
        harness.openPicker()
        harness.store.searchTransactions(HestiaReceiptTransactionQuery("fixture", includeLinked = true))
        settle()
        val (available, otherCurrency, held) = (harness.ui.picker?.results as HestiaReceiptPickerResults.Loaded).transactions

        harness.store.pickTransaction(otherCurrency)
        harness.store.pickTransaction(held)
        assertNotNull(harness.ui.picker)
        harness.store.pickTransaction(available)

        val selection = requireNotNull(harness.ui.selection)
        assertNull(harness.ui.picker)
        assertSame(available, selection.picked)
        assertNull(selection.chosen)
        assertTrue(selection.hasLinkChoice)
        assertTrue(selection.canSave)

        harness.store.save()
        assertTrue(harness.ui.selection?.saving == true)
        harness.store.openPicker()
        assertNull(harness.ui.picker)
        settle()
        val confirm = routes.requests.single { it.path == ConfirmPath }
        assertEquals("0.71.0", confirm.contractVersion)
        assertEquals(
            buildJsonObject { put("transaction_id", transactionId(1)) },
            (json(requireNotNull(confirm.body)) as JsonObject)["link"],
        )
        assertNull(harness.ui.selection)
    }

    @Test
    fun aRefusedPickedLinkIsClearedAndAnotherCanBePicked() = runTest {
        val stale = HestiaResponse(409, """{"error":"budget_receipt_stale_source"}""")
        val conflict = HestiaResponse(409, """{"error":"budget_receipt_conflict"}""")
        val routes = routes(
            search = mutableListOf(page(listOf(row(1)), null), page(listOf(row(1)), null)),
            confirm = mutableListOf(stale, conflict),
        )
        val harness = Harness(this, routes)
        harness.pickFirst()
        harness.store.save()
        settle()

        val refused = requireNotNull(harness.ui.selection)
        assertNull(refused.picked)
        assertFalse(refused.hasLinkChoice)
        assertEquals(R.string.hestia_receipt_inbox_match_changed, refused.issue?.message)
        assertTrue(refused.canPickTransaction)

        // A stale receipt version blocks Save, and a reload drops the pick.
        harness.pickFirst(open = false)
        harness.store.save()
        settle()
        val blocked = requireNotNull(harness.ui.selection)
        assertNotNull(blocked.picked)
        assertFalse(blocked.canSave)
        harness.store.openPicker()
        harness.store.reload()
        assertTrue(harness.ui.selection?.reloading == true)
        assertNull(harness.ui.picker)
        harness.store.openPicker()
        assertNull(harness.ui.picker)
        settle()
        assertNull(harness.ui.selection?.picked)
        assertNull(harness.ui.selection?.issue)
    }

    @Test
    fun choosingACandidateReplacesThePickedTransaction() = runTest {
        val routes = routes(detail = detailReply(candidates = listOf(candidate(EntryA))), search = mutableListOf(page(listOf(row(1)), null)))
        val harness = Harness(this, routes)
        harness.pickFirst()
        assertNotNull(harness.ui.selection?.picked)
        val offered = requireNotNull(harness.ui.selection).candidates.single()
        harness.store.selectCandidate(offered)
        assertNull(harness.ui.selection?.picked)
        assertSame(offered, harness.ui.selection?.chosen)
    }

    @Test
    fun anOlderHestiaRestartsTheSearchOnTheFirstSearchContract() = runTest {
        val routes = routes(search = mutableListOf(Unsupported, page(listOf(row(1)), "c2")))
        val harness = Harness(this, routes)
        harness.openPicker()
        harness.store.searchTransactions(HestiaReceiptTransactionQuery("fixture", HestiaReceiptTransactionSort.Amount, true))
        settle()

        assertEquals(listOf("0.76.0", "0.71.0"), harness.searches().map { it.contractVersion })
        val retried = json(requireNotNull(harness.searches().last().body)) as JsonObject
        assertNull(retried["sort"])
        assertNull(retried["include_linked"])
        val picker = requireNotNull(harness.ui.picker)
        assertFalse(picker.showsOptions)
        assertEquals(HestiaReceiptTransactionQuery("fixture"), picker.query)
        assertEquals(HestiaReceiptTransactionSearchContract.Search, harness.ui.transactionSearch)
        assertTrue(picker.canLoadMore)
        // Options the older contract lacks are not sent again.
        harness.store.searchTransactions(HestiaReceiptTransactionQuery("x", HestiaReceiptTransactionSort.Amount, true))
        assertEquals(HestiaReceiptTransactionQuery("x"), harness.ui.picker?.query)
    }

    @Test
    fun searchRefusalsStayInThePickerButALostSessionClosesTheReview() = runTest {
        val forbidden = Harness(this, routes(search = mutableListOf(HestiaResponse(403))))
        forbidden.openPicker()
        forbidden.store.searchTransactions(HestiaReceiptTransactionQuery("x"))
        settle()
        assertEquals(
            HestiaReceiptPickerResults.Failed(R.string.hestia_invalid_response),
            forbidden.ui.picker?.results,
        )
        assertEquals(0, forbidden.denials)

        val revoked = Harness(this, routes(search = mutableListOf(HestiaResponse(401, """{"error":"device_token_revoked"}"""))))
        revoked.openPicker()
        revoked.store.searchTransactions(HestiaReceiptTransactionQuery("x"))
        settle()
        assertNull(revoked.store.ui.value)
        assertEquals(1, revoked.denials)

        val withdrawn = Harness(this, routes(search = mutableListOf(page(listOf(row(1)), null))))
        withdrawn.openPicker()
        withdrawn.store.searchTransactions(HestiaReceiptTransactionQuery("x"))
        withdrawn.canMatch = false
        settle()
        assertNull(withdrawn.ui.picker)
        assertFalse(withdrawn.ui.showsMatching)
    }

    @Test
    fun leavingTheReceiptOrTheSessionDropsTheSearchInFlight() = runTest {
        val harness = Harness(this, routes(search = mutableListOf(page(listOf(row(1)), null), page(listOf(row(1)), null))))
        harness.openPicker()
        harness.store.searchTransactions(HestiaReceiptTransactionQuery("x"))
        harness.store.backToInbox()
        settle()
        assertTrue(harness.searches().isEmpty())
        assertNull(harness.ui.picker)

        harness.openPicker(open = false)
        harness.store.searchTransactions(HestiaReceiptTransactionQuery("x"))
        advanceTimeBy(100)
        harness.available = false
        settle()
        assertTrue(harness.searches().isEmpty())
        assertEquals(HestiaReceiptPickerResults.Loading, harness.ui.picker?.results)
        harness.store.bind()
        assertNull(harness.store.ui.value)
    }

    @Test
    fun theScreenActionsDriveTheStore() = runTest {
        val harness = Harness(this, routes(search = mutableListOf(page(listOf(row(1)), "c2"), page(emptyList(), null), page(listOf(row(1)), null))))
        harness.openFirst()
        val actions = HestiaReceiptPickerActions.of(harness.store)
        actions.onOpen()
        actions.onSearch(HestiaReceiptTransactionQuery("x"))
        settle()
        actions.onLoadMore()
        settle()
        actions.onRetry()
        settle()
        val loaded = harness.ui.picker?.results as HestiaReceiptPickerResults.Loaded
        actions.onPick(loaded.transactions.single())
        assertNotNull(harness.ui.selection?.picked)
        actions.onOpen()
        actions.onClose()
        assertNull(harness.ui.picker)
        assertEquals(3, harness.searches().size)
    }

    private fun routes(
        detail: HestiaResponse = detailReply(candidates = emptyList()),
        search: MutableList<HestiaResponse> = mutableListOf(),
        confirm: MutableList<HestiaResponse> = mutableListOf(),
    ) = Routes(
        detail = detail,
        confirm = confirm,
        features = { HestiaResponse(200, """{"auth_contract":2,"features":[],"receipt_device_transaction_search":true}""") },
        search = search,
    )

    private class Harness(private val test: TestScope, val routes: Routes) {
        var canMatch = true
        var available = true
        var denials = 0
        val store = HestiaReceiptInboxStore(
            test.backgroundScope,
            HestiaReceiptInboxApi(routes),
            currentAccess = access({ available }) { canMatch },
            onDenied = { denials++ },
        )
        val ui: HestiaReceiptInboxUi get() = requireNotNull(store.ui.value)

        fun searches() = routes.requests.filter { it.path == HestiaReceiptTransactionSearchPath }

        fun openFirst() {
            store.open()
            test.runCurrent()
            store.select(FirstId)
            test.runCurrent()
        }

        fun openPicker(open: Boolean = true) {
            if (open) openFirst() else store.select(FirstId).also { test.runCurrent() }
            store.openPicker()
        }

        fun pickFirst(open: Boolean = true) {
            if (open) openFirst()
            store.openPicker()
            store.searchTransactions(HestiaReceiptTransactionQuery("fixture"))
            test.settle()
            val loaded = requireNotNull(ui.picker).results as HestiaReceiptPickerResults.Loaded
            store.pickTransaction(loaded.transactions.first())
        }
    }
}

/** Runs the store's background work, which [kotlinx.coroutines.test.advanceUntilIdle] leaves alone. */
@OptIn(ExperimentalCoroutinesApi::class)
private fun TestScope.settle() {
    advanceTimeBy(1_000)
    runCurrent()
}
