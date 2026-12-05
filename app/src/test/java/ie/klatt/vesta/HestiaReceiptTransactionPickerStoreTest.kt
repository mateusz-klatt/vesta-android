package ie.klatt.vesta

import ie.klatt.vesta.ReceiptReviewFixtures.ConfirmPath
import ie.klatt.vesta.ReceiptReviewFixtures.FirstId
import ie.klatt.vesta.ReceiptReviewFixtures.Routes
import ie.klatt.vesta.ReceiptReviewFixtures.Unsupported
import ie.klatt.vesta.ReceiptReviewFixtures.access
import ie.klatt.vesta.ReceiptReviewFixtures.detailReply
import ie.klatt.vesta.ReceiptReviewFixtures.json
import ie.klatt.vesta.ReceiptReviewFixtures.receiptJson
import ie.klatt.vesta.ReceiptReviewFixtures.saved
import ie.klatt.vesta.ReceiptTransactionFixtures.page
import ie.klatt.vesta.ReceiptTransactionFixtures.row
import ie.klatt.vesta.ReceiptTransactionFixtures.transactionId
import kotlinx.coroutines.CompletableDeferred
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
import org.junit.Assert.assertNull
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
    fun aTapLinksTheTransactionAndSavesTheReceiptWithOneConfirm() = runTest {
        val rows = listOf(row(1), row(2, currency = "EUR"), row(3, linked = "transfer"))
        val routes = routes(search = mutableListOf(page(rows, null)), confirm = mutableListOf(saved()))
        val harness = Harness(this, routes)
        harness.openPicker()
        harness.store.searchTransactions(HestiaReceiptTransactionQuery("fixture", includeLinked = true))
        settle()
        val (available, otherCurrency, held) = (harness.ui.picker?.results as HestiaReceiptPickerResults.Loaded).transactions

        harness.store.pickTransaction(otherCurrency)
        harness.store.pickTransaction(held)
        assertTrue(routes.requests.none { it.path == ConfirmPath })
        harness.store.pickTransaction(available)
        harness.store.pickTransaction(available)

        assertTrue(harness.ui.selection?.saving == true)
        assertTrue(harness.ui.picker?.confirming == true)
        assertFalse(harness.ui.picker!!.canPick(available))
        // No other search, page, Save or Cancel while the confirm is in flight.
        harness.store.closePicker()
        harness.store.searchTransactions(HestiaReceiptTransactionQuery("other"))
        harness.store.save()
        assertEquals(HestiaReceiptTransactionQuery("fixture", includeLinked = true), harness.ui.picker?.query)
        settle()
        val confirm = routes.requests.single { it.path == ConfirmPath }
        assertEquals("0.71.0", confirm.contractVersion)
        assertEquals(
            buildJsonObject { put("transaction_id", transactionId(1)) },
            (json(requireNotNull(confirm.body)) as JsonObject)["link"],
        )
        assertNull(harness.ui.selection)
        assertNull(harness.ui.picker)
        assertEquals(emptyList<HestiaReceiptInboxSummary>(), (harness.ui.content as HestiaReceiptInboxContent.Loaded).receipts)
    }

    @Test
    fun aRefusedLinkKeepsThePickerOpenWithoutThatRow() = runTest {
        val taken = HestiaResponse(409, """{"error":"budget_receipt_tx_already_linked"}""")
        val stale = HestiaResponse(409, """{"error":"budget_receipt_stale_source"}""")
        val routes = routes(search = mutableListOf(page(listOf(row(1), row(2), row(3)), null)), confirm = mutableListOf(taken, stale))
        val harness = Harness(this, routes)
        harness.openPicker()
        harness.store.searchTransactions(HestiaReceiptTransactionQuery("fixture"))
        settle()
        val (first, second) = (harness.ui.picker?.results as HestiaReceiptPickerResults.Loaded).transactions

        harness.store.pickTransaction(first)
        settle()
        val refused = requireNotNull(harness.ui.picker)
        assertFalse(refused.confirming)
        assertEquals(
            HestiaReceiptPickerRefusal(
                R.string.hestia_receipt_picker_already_linked, R.string.hestia_submission_link_rejected,
                "budget_receipt_tx_already_linked",
            ),
            refused.refusal,
        )
        assertEquals(listOf(2, 3).map(::transactionId), (refused.results as HestiaReceiptPickerResults.Loaded).transactions.map { it.id })
        assertFalse(requireNotNull(harness.ui.selection).saving)

        harness.store.pickTransaction(second)
        assertNull(harness.ui.picker?.refusal)
        settle()
        assertEquals(
            HestiaReceiptPickerRefusal(
                R.string.hestia_receipt_picker_stale, R.string.hestia_receipt_inbox_match_changed, "budget_receipt_stale_source",
            ),
            harness.ui.picker?.refusal,
        )
        assertEquals(2, routes.requests.count { it.path == ConfirmPath })
    }

    @Test
    fun otherRefusalsCloseThePickerWithTheReviewIssue() = runTest {
        val conflict = HestiaResponse(409, """{"error":"budget_receipt_conflict"}""")
        val gone = HestiaResponse(404, """{"error":"budget_receipt_not_found"}""")
        val routes = routes(
            search = mutableListOf(page(listOf(row(1)), null), page(listOf(row(1)), null)),
            confirm = mutableListOf(conflict, HestiaResponse(200, """{"ok":true,"receipt":${receiptJson(status = "confirmed", version = 4)}}""")),
        )
        val harness = Harness(this, routes)
        harness.tapFirst()
        settle()
        assertNull(harness.ui.picker)
        val blocked = requireNotNull(harness.ui.selection)
        assertEquals(R.string.hestia_submission_changed, blocked.issue?.message)
        assertFalse(blocked.canSave)
        assertFalse(blocked.saving)

        // A reload clears the stale version, after which another tap can save.
        harness.store.reload()
        assertTrue(harness.ui.selection?.reloading == true)
        harness.store.openPicker()
        assertNull(harness.ui.picker)
        settle()
        assertNull(harness.ui.selection?.issue)
        harness.tapFirst(open = false)
        settle()
        assertNull(harness.ui.selection)

        val missing = Harness(this, routes(search = mutableListOf(page(listOf(row(1)), null)), confirm = mutableListOf(gone)))
        missing.tapFirst()
        settle()
        // The receipt reads back, so the transaction is the one that is gone.
        assertEquals(HestiaReceiptPickerRefusal.of(HestiaReceiptInboxFailureKind.LinkStale), missing.ui.picker?.refusal)
        assertEquals(2, missing.routes.requests.count { it.path == ReceiptReviewFixtures.DetailPath })

        val revoked = Harness(this, routes(
            search = mutableListOf(page(listOf(row(1)), null)),
            confirm = mutableListOf(HestiaResponse(401, """{"error":"device_token_revoked"}""")),
        ))
        revoked.tapFirst()
        settle()
        assertNull(revoked.store.ui.value)
        assertEquals(1, revoked.denials)
    }

    @Test
    fun aTapOnAnUnconfirmableReceiptIsRefusedWithoutARequest() = runTest {
        val noDate = detailReply(receiptJson(extra = mapOf("receipt_date" to JsonPrimitive("2030-02-30"))), emptyList())
        val routes = routes(detail = noDate, search = mutableListOf(page(listOf(row(1)), null)))
        val harness = Harness(this, routes)
        harness.tapFirst()
        assertNull(harness.ui.picker)
        assertEquals(R.string.hestia_submission_rejected, harness.ui.selection?.issue?.message)
        assertTrue(routes.requests.none { it.path == ConfirmPath })

        val withdrawn = Harness(this, routes(search = mutableListOf(page(listOf(row(1)), null))))
        withdrawn.openPicker()
        withdrawn.store.searchTransactions(HestiaReceiptTransactionQuery("x"))
        settle()
        withdrawn.canMatch = false
        withdrawn.store.pickTransaction((withdrawn.ui.picker?.results as HestiaReceiptPickerResults.Loaded).transactions.single())
        assertNull(withdrawn.ui.picker)
        assertFalse(withdrawn.ui.showsMatching)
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
        val harness = Harness(this, routes(search = mutableListOf(page(listOf(row(1)), "c2"), page(emptyList(), null), page(listOf(row(1)), null)), confirm = mutableListOf(saved())))
        harness.openFirst()
        val actions = HestiaReceiptPickerActions.of(harness.store)
        actions.onOpen()
        actions.onClose()
        assertNull(harness.ui.picker)
        actions.onOpen()
        actions.onSearch(HestiaReceiptTransactionQuery("x"))
        settle()
        actions.onLoadMore()
        settle()
        actions.onRetry()
        settle()
        val loaded = harness.ui.picker?.results as HestiaReceiptPickerResults.Loaded
        actions.onPick(loaded.transactions.single())
        settle()
        assertNull(harness.store.ui.value?.selection)
        assertEquals(3, harness.searches().size)
    }

    @Test
    fun aStaleReceiptVersionBlocksThePickerUntilAReload() = runTest {
        val conflict = HestiaResponse(409, """{"error":"budget_receipt_conflict"}""")
        val routes = routes(search = mutableListOf(page(listOf(row(1), row(2)), null)), confirm = mutableListOf(conflict))
        val harness = Harness(this, routes)
        harness.openPicker()
        harness.store.searchTransactions(HestiaReceiptTransactionQuery("fixture"))
        settle()
        val (first, second) = (harness.ui.picker?.results as HestiaReceiptPickerResults.Loaded).transactions
        harness.store.pickTransaction(first)
        settle()

        assertTrue(requireNotNull(harness.ui.selection).issue?.blocksSave == true)
        assertFalse(requireNotNull(harness.ui.selection).canPickTransaction)
        harness.store.openPicker()
        assertNull(harness.ui.picker)
        harness.store.pickTransaction(second)
        settle()
        assertEquals(1, routes.requests.count { it.path == ConfirmPath })
    }

    @Test
    fun aNewSearchDropsThePendingPageAndItsFailureOffersRetry() = runTest {
        val routes = routes(search = mutableListOf(page(listOf(row(1)), "c2"), HestiaResponse(503), page(listOf(row(4)), null)))
        val harness = Harness(this, routes)
        harness.openPicker()
        harness.store.searchTransactions(HestiaReceiptTransactionQuery("fixture"))
        settle()
        harness.store.loadMoreTransactions()
        assertTrue(requireNotNull(harness.ui.picker).loadingMore)
        harness.store.searchTransactions(HestiaReceiptTransactionQuery("other"))

        val pending = requireNotNull(harness.ui.picker)
        assertEquals(listOf(false, null, false), listOf(pending.loadingMore, pending.pageFailure, pending.canLoadMore))
        settle()
        val failed = requireNotNull(harness.ui.picker)
        assertEquals(HestiaReceiptPickerResults.Failed(R.string.hestia_receipt_inbox_unavailable), failed.results)
        assertFalse(failed.loadingMore)
        assertEquals(2, harness.searches().size)
        assertNull((json(requireNotNull(harness.searches().last().body)) as JsonObject)["cursor"])

        harness.store.retrySearch()
        settle()
        val loaded = harness.ui.picker?.results as HestiaReceiptPickerResults.Loaded
        assertEquals(listOf(transactionId(4)), loaded.transactions.map { it.id })
    }

    @Test
    fun anExpiredCursorStartsTheSearchOverWhileATransientFailureRetriesThePage() = runTest {
        val expired = HestiaResponse(400, """{"error":"budget_receipt_invalid_request"}""")
        val routes = routes(search = mutableListOf(
            page(listOf(row(1)), "c2"), expired, page(listOf(row(1)), "c3"), HestiaResponse(429), page(listOf(row(2)), null),
        ))
        val harness = Harness(this, routes)
        harness.openPicker()
        harness.store.searchTransactions(HestiaReceiptTransactionQuery("fixture"))
        settle()
        harness.store.loadMoreTransactions()
        settle()
        val refused = requireNotNull(harness.ui.picker)
        assertTrue(refused.restartsSearch)
        assertEquals(R.string.hestia_invalid_response, refused.pageFailure)

        harness.store.retrySearch()
        settle()
        val restarted = requireNotNull(harness.ui.picker)
        assertFalse(restarted.restartsSearch)
        assertNull(restarted.pageFailure)
        assertEquals(listOf(transactionId(1)), (restarted.results as HestiaReceiptPickerResults.Loaded).transactions.map { it.id })

        harness.store.loadMoreTransactions()
        settle()
        val transient = requireNotNull(harness.ui.picker)
        assertFalse(transient.restartsSearch)
        assertEquals(R.string.hestia_receipt_rate_limited, transient.pageFailure)
        harness.store.retrySearch()
        settle()
        val cursors = harness.searches().map { (json(requireNotNull(it.body)) as JsonObject)["cursor"] }
        assertEquals(listOf(null, JsonPrimitive("c2"), null, JsonPrimitive("c3"), JsonPrimitive("c3")), cursors)
        val loaded = harness.ui.picker?.results as HestiaReceiptPickerResults.Loaded
        assertEquals(listOf(1, 2).map(::transactionId), loaded.transactions.map { it.id })
    }

    @Test
    fun aSearchReplyAfterTheSessionChangedIsIgnored() = runTest {
        val routes = routes(search = mutableListOf(page(listOf(row(1)), null)))
        val release = CompletableDeferred<Unit>()
        val gated = HestiaTransport { request ->
            if (request.path == HestiaReceiptTransactionSearchPath) release.await()
            routes.execute(request)
        }
        val harness = Harness(this, routes, gated)
        harness.openPicker()
        harness.store.searchTransactions(HestiaReceiptTransactionQuery("fixture"))
        settle()
        // The request is on the wire, waiting for Hestia's reply.
        assertTrue(harness.searches().isEmpty())

        harness.available = false
        release.complete(Unit)
        settle()
        assertEquals(1, routes.requests.count { it.path == HestiaReceiptTransactionSearchPath })
        assertEquals(HestiaReceiptPickerResults.Loading, harness.ui.picker?.results)
        harness.store.bind()
        assertNull(harness.store.ui.value)
    }

    @Test
    fun aGoneTransactionOnAChangedReceiptShowsTheFreshReceiptInstead() = runTest {
        val details = Details(detailReply(candidates = emptyList()), detailReply(receiptJson(version = 5), emptyList()))
        val savedFresh = HestiaResponse(200, """{"ok":true,"receipt":${receiptJson(status = "confirmed", version = 6)}}""")
        val routes = routes(
            search = mutableListOf(page(listOf(row(1), row(2)), null), page(listOf(row(2)), null)),
            confirm = mutableListOf(notFound, savedFresh),
        )
        val harness = Harness(this, routes, details.over(routes))
        harness.tapFirst()
        settle()

        assertNull(harness.ui.picker)
        val fresh = requireNotNull(harness.ui.selection)
        assertEquals(5, fresh.detail?.summary?.version)
        assertEquals(HestiaReceiptInboxIssue(R.string.hestia_submission_changed), fresh.issue)
        assertFalse(fresh.saving)
        assertEquals(1, routes.requests.count { it.path == ConfirmPath })

        harness.tapFirst(open = false)
        settle()
        val versions = routes.requests.filter { it.path == ConfirmPath }
            .map { (json(requireNotNull(it.body)) as JsonObject)["expected_version"] }
        assertEquals(listOf(JsonPrimitive(3), JsonPrimitive(5)), versions)
        assertNull(harness.ui.selection)
    }

    @Test
    fun aGoneTransactionOnAReceiptNoLongerEditableClosesThePicker() = runTest {
        val linked = receiptJson(extra = mapOf("linked" to JsonPrimitive(true)))
        val details = Details(detailReply(candidates = emptyList()), detailReply(linked, emptyList()))
        val routes = routes(search = mutableListOf(page(listOf(row(1)), null)), confirm = mutableListOf(notFound))
        val harness = Harness(this, routes, details.over(routes))
        harness.tapFirst()
        settle()
        assertNull(harness.ui.picker)
        assertFalse(requireNotNull(harness.ui.selection).canEdit)
        harness.store.openPicker()
        assertNull(harness.ui.picker)
    }

    @Test
    fun anInconclusiveRecheckKeepsTheReceiptForTryAgain() = runTest {
        val outcomes = listOf(
            notFound to { harness: Harness ->
                assertNull(harness.ui.selection)
                assertEquals(R.string.hestia_receipt_inbox_rejected, harness.ui.notice)
            },
            detailReply(receiptJson(version = 5), emptyList()) to { harness: Harness ->
                assertEquals(5, harness.ui.selection?.detail?.summary?.version)
                assertNull(harness.ui.selection?.issue)
            },
        )
        for ((reread, check) in outcomes) {
            val details = Details(detailReply(candidates = emptyList()), HestiaResponse(503), reread)
            val routes = routes(search = mutableListOf(page(listOf(row(1)), null)), confirm = mutableListOf(notFound))
            val harness = Harness(this, routes, details.over(routes))
            harness.tapFirst()
            settle()

            assertNull(harness.ui.picker)
            val kept = requireNotNull(harness.ui.selection)
            assertFalse(kept.saving)
            assertEquals(HestiaReceiptInboxIssue(R.string.hestia_receipt_inbox_unavailable, reopens = true), kept.issue)
            harness.store.reload()
            settle()
            check(harness)
            assertEquals(1, routes.requests.count { it.path == ConfirmPath })
        }
    }

    @Test
    fun aLateRecheckReplyAfterTheSessionChangedIsIgnored() = runTest {
        val release = CompletableDeferred<Unit>()
        val details = Details(detailReply(candidates = emptyList()), notFound, gateSecond = release)
        val routes = routes(search = mutableListOf(page(listOf(row(1)), null)), confirm = mutableListOf(notFound))
        val harness = Harness(this, routes, details.over(routes))
        harness.tapFirst()
        settle()
        assertTrue(harness.ui.picker?.confirming == true)

        harness.available = false
        release.complete(Unit)
        settle()
        assertTrue(harness.ui.picker?.confirming == true)
        assertNull(harness.ui.notice)
        harness.store.bind()
        assertNull(harness.store.ui.value)
    }

    /** Detail replies in order, the second one optionally held until [gateSecond] completes. */
    private class Details(vararg replies: HestiaResponse, private val gateSecond: CompletableDeferred<Unit>? = null) {
        private val queue = ArrayDeque(replies.toList())
        private var reads = 0

        fun over(routes: Routes) = HestiaTransport { request ->
            if (request.path != ReceiptReviewFixtures.DetailPath) return@HestiaTransport routes.execute(request)
            if (++reads == 2) gateSecond?.await()
            queue.removeFirst()
        }
    }

    private val notFound = HestiaResponse(404, """{"error":"budget_receipt_not_found"}""")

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

    private class Harness(private val test: TestScope, val routes: Routes, transport: HestiaTransport = routes) {
        var canMatch = true
        var available = true
        var denials = 0
        val store = HestiaReceiptInboxStore(
            test.backgroundScope,
            HestiaReceiptInboxApi(transport),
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

        fun tapFirst(open: Boolean = true) {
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
