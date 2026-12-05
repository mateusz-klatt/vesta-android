package ie.klatt.vesta

import ie.klatt.vesta.ReceiptReviewFixtures.ConfirmPath
import ie.klatt.vesta.ReceiptReviewFixtures.DetailPath
import ie.klatt.vesta.ReceiptReviewFixtures.FeaturesPath
import ie.klatt.vesta.ReceiptReviewFixtures.FirstId
import ie.klatt.vesta.ReceiptReviewFixtures.ListPath
import ie.klatt.vesta.ReceiptReviewFixtures.access
import ie.klatt.vesta.ReceiptReviewFixtures.detailReply
import ie.klatt.vesta.ReceiptReviewFixtures.receiptJson
import ie.klatt.vesta.ReceiptTransactionFixtures.page
import ie.klatt.vesta.ReceiptTransactionFixtures.row
import ie.klatt.vesta.ReceiptTransactionFixtures.transactionId
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The picker's not-found recovery, over the production HTTPS transport and its bounded error bodies. */
class HestiaReceiptTransactionPickerTransportTest {
    private val executor = Executors.newSingleThreadExecutor()
    private val main = executor.asCoroutineDispatcher()
    private val requests = CoroutineScope(SupervisorJob() + main)
    private val missing = HestiaResponse(404, """{"ok":false,"error":"budget_receipt_not_found"}""")

    @After
    fun stop() {
        requests.cancel()
        executor.shutdownNow()
    }

    @Test
    fun aConfirmNotFoundForADeletedReceiptLeavesTheQueueWithTheNotice() = runBlocking {
        val server = Server(details = mutableListOf(detailReply(candidates = emptyList()), missing), confirm = missing)
        val store = server.tapFirst()

        val state = await(store) { it.selection == null }
        assertNull(state.picker)
        assertEquals(R.string.hestia_receipt_inbox_rejected, state.notice)
        assertEquals(emptyList<HestiaReceiptInboxSummary>(), (state.content as HestiaReceiptInboxContent.Loaded).receipts)
        assertEquals(1, server.paths.count { it == ConfirmPath })
    }

    @Test
    fun aConfirmNotFoundForAGoneTransactionKeepsThePickerWithoutThatRow() = runBlocking {
        val server = Server(details = mutableListOf(detailReply(candidates = emptyList()), detailReply(candidates = emptyList())), confirm = missing)
        val store = server.tapFirst()

        val state = await(store) { it.picker?.refusal != null }
        val picker = requireNotNull(state.picker)
        assertEquals(HestiaReceiptPickerRefusal.of(HestiaReceiptInboxFailureKind.LinkStale), picker.refusal)
        assertEquals(listOf(transactionId(2)), (picker.results as HestiaReceiptPickerResults.Loaded).transactions.map { it.id })
        assertEquals(false, state.selection?.saving)
        assertEquals(2, server.paths.count { it == DetailPath })
    }

    @Test
    fun aSearchNotFoundForADeletedReceiptLeavesTheQueue() = runBlocking {
        val server = Server(details = mutableListOf(detailReply(candidates = emptyList()), missing), searches = mutableListOf(missing))
        val store = server.openPicker()
        withContext(main) { store.searchTransactions(HestiaReceiptTransactionQuery("fixture")) }

        val state = await(store) { it.selection == null }
        assertEquals(R.string.hestia_receipt_inbox_rejected, state.notice)

        val kept = Server(
            details = mutableListOf(detailReply(candidates = emptyList()), detailReply(candidates = emptyList())),
            searches = mutableListOf(missing),
        )
        val stillThere = kept.openPicker()
        withContext(main) { stillThere.searchTransactions(HestiaReceiptTransactionQuery("fixture")) }
        val failed = await(stillThere) { it.picker?.results is HestiaReceiptPickerResults.Failed }
        assertEquals(
            HestiaReceiptPickerResults.Failed(R.string.hestia_receipt_inbox_rejected),
            failed.picker?.results,
        )
    }

    private suspend fun await(store: HestiaReceiptInboxStore, condition: (HestiaReceiptInboxUi) -> Boolean) =
        withTimeout(10_000) { requireNotNull(store.ui.first { it != null && condition(it) }) }

    private inner class Server(
        private val details: MutableList<HestiaResponse>,
        private val confirm: HestiaResponse? = null,
        private val searches: MutableList<HestiaResponse> = mutableListOf(page(listOf(row(1), row(2)), null)),
    ) {
        val paths = ConcurrentLinkedQueue<String>()
        private val transport = HttpsHestiaTransport(
            HttpsHestiaTransport.defaultClient.newBuilder().addInterceptor { chain -> reply(chain.request()) }.build(),
        )
        private val store = HestiaReceiptInboxStore(requests, HestiaReceiptInboxApi(transport), access { true }, onDenied = {})

        private fun reply(request: Request): Response {
            val path = request.url.encodedPath
            paths += path
            val response = when (path) {
                FeaturesPath -> HestiaResponse(200, """{"auth_contract":2,"features":[],"receipt_device_transaction_search":true}""")
                ListPath -> HestiaResponse(200, """{"receipts":[${receiptJson()}],"next_cursor":null}""")
                DetailPath -> synchronized(details) { details.removeAt(0) }
                HestiaReceiptTransactionSearchPath -> synchronized(searches) { searches.removeAt(0) }
                else -> requireNotNull(confirm)
            }
            return Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(response.status)
                .message("Synthetic response")
                .body(response.body.toResponseBody("application/json".toMediaType()))
                .build()
        }

        suspend fun openPicker(): HestiaReceiptInboxStore {
            withContext(main) { store.open() }
            await(store) { it.content is HestiaReceiptInboxContent.Loaded && it.transactionSearch != null }
            withContext(main) { store.select(FirstId) }
            await(store) { it.selection?.detail != null }
            withContext(main) { store.openPicker() }
            assertTrue(store.ui.value?.picker != null)
            return store
        }

        suspend fun tapFirst(): HestiaReceiptInboxStore {
            openPicker()
            withContext(main) { store.searchTransactions(HestiaReceiptTransactionQuery("fixture")) }
            val loaded = await(store) { it.picker?.results is HestiaReceiptPickerResults.Loaded }
            val first = (requireNotNull(loaded.picker).results as HestiaReceiptPickerResults.Loaded).transactions.first()
            withContext(main) { store.pickTransaction(first) }
            return store
        }
    }
}
