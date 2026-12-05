package ie.klatt.vesta

import ie.klatt.vesta.ReceiptReviewFixtures.ConfirmPath
import ie.klatt.vesta.ReceiptReviewFixtures.ConflictingFx
import ie.klatt.vesta.ReceiptReviewFixtures.DeviceBearer
import ie.klatt.vesta.ReceiptReviewFixtures.FeaturesPath
import ie.klatt.vesta.ReceiptReviewFixtures.FirstId
import ie.klatt.vesta.ReceiptReviewFixtures.Fx
import ie.klatt.vesta.ReceiptReviewFixtures.Routes
import ie.klatt.vesta.ReceiptReviewFixtures.Unsupported
import ie.klatt.vesta.ReceiptReviewFixtures.detailReply
import ie.klatt.vesta.ReceiptReviewFixtures.json
import ie.klatt.vesta.ReceiptReviewFixtures.saved
import ie.klatt.vesta.ReceiptReviewFixtures.scope
import ie.klatt.vesta.ReceiptTransactionFixtures.page
import ie.klatt.vesta.ReceiptTransactionFixtures.row
import ie.klatt.vesta.ReceiptTransactionFixtures.transactionId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class HestiaReceiptTransactionSearchApiTest {
    @Test
    fun negotiatesTheNewestAdvertisedSearchContractLikeIos() = runTest {
        fun features(vararg replies: Pair<String, HestiaResponse>): Routes {
            val byVersion = replies.toMap()
            return Routes(detail = detailReply(), features = { byVersion[it] ?: HestiaResponse(404) })
        }
        val advertised = HestiaResponse(200, """{"auth_contract":2,"features":[],"receipt_device_transaction_search":true}""")
        val omitted = HestiaResponse(200, """{"auth_contract":2,"features":[]}""")
        val disabled = HestiaResponse(200, """{"auth_contract":2,"features":[],"receipt_device_transaction_search":false}""")

        val picker = features("0.76.0" to advertised)
        assertEquals(HestiaReceiptTransactionSearchContract.Picker, HestiaReceiptInboxApi(picker).features(scope()) { true }.transactionSearch)
        val probe = picker.requests.single()
        assertEquals(listOf(FeaturesPath, "GET", "0.76.0"), listOf(probe.path, probe.method, probe.contractVersion))
        assertNull(probe.bearerToken)

        val older = features("0.76.0" to omitted, "0.74.0" to omitted, "0.71.0" to advertised)
        assertEquals(HestiaReceiptTransactionSearchContract.Search, HestiaReceiptInboxApi(older).features(scope()) { true }.transactionSearch)
        assertEquals(listOf("0.76.0", "0.74.0", "0.71.0"), older.requests.map { it.contractVersion })

        // A false advertisement is definitive, like a failed probe or a server without the flag.
        val definitive = features("0.76.0" to disabled, "0.71.0" to advertised)
        assertNull(HestiaReceiptInboxApi(definitive).features(scope()) { true }.transactionSearch)
        assertEquals(1, definitive.requests.size)
        assertNull(HestiaReceiptInboxApi(features("0.76.0" to omitted, "0.74.0" to omitted, "0.71.0" to omitted)).features(scope()) { true }.transactionSearch)
        assertNull(HestiaReceiptInboxApi(features()).features(scope()) { true }.transactionSearch)
        val offline = HestiaReceiptInboxApi { throw HestiaFailure(HestiaFailureKind.Network) }
        assertNull(offline.features(scope()) { true }.transactionSearch)

        val withoutMatch = features("0.76.0" to advertised)
        assertNull(HestiaReceiptInboxApi(withoutMatch).features(scope(canMatch = false)) { true }.transactionSearch)
        assertTrue(withoutMatch.requests.isEmpty())
        assertThrows(CancellationException::class.java) {
            kotlinx.coroutines.runBlocking { HestiaReceiptInboxApi(features()).features(scope()) { false } }
        }
    }

    @Test
    fun searchSendsTheIosRequestAndDecodesAvailableRows() = runTest {
        val routes = Routes(detail = detailReply(), search = mutableListOf(page(listOf(row(1), row(2)), next = "cursor-2")))
        val api = HestiaReceiptInboxApi(routes)
        val query = HestiaReceiptTransactionQuery(" 14,50 ", HestiaReceiptTransactionSort.Amount, includeLinked = true)

        val result = api.searchTransactions(scope(), FirstId, query, HestiaReceiptTransactionSearchContract.Picker, null) { true }

        val request = routes.requests.single()
        assertEquals(
            listOf(HestiaReceiptTransactionSearchPath, "POST", DeviceBearer, "0.76.0"),
            listOf(request.path, request.method, request.bearerToken, request.contractVersion),
        )
        assertEquals(
            json("""{"receipt_id":"$FirstId","wide":true,"amount_min":"14.50","amount_max":"14.50","sort":"amount","include_linked":true}"""),
            json(requireNotNull(request.body)),
        )
        assertEquals(listOf(transactionId(1), transactionId(2)), result.transactions.map { it.id })
        assertEquals("cursor-2", result.nextCursor)
        val first = result.transactions.first()
        assertEquals(java.time.LocalDate.parse("2030-04-05"), first.date)
        assertEquals("14.50".toBigDecimal(), first.amount)
        assertEquals(listOf("PLN", "Fixture account", "Fixture payee", "Fixture title"),
            listOf(first.currency, first.accountLabel, first.counterparty, first.title))
        assertEquals(1, first.dateDeltaDays)
        assertNull(first.holder)
        assertNull(first.fx)
        assertTrue(first.isLinkable)
        assertEquals(buildJsonObject { put("transaction_id", transactionId(1)) }, first.encodeLink())
    }

    @Test
    fun textSearchesAnyAmountAndTheOlderContractSendsNoPickerOptions() = runTest {
        val routes = Routes(detail = detailReply(), search = MutableList(3) { page(emptyList(), next = null) })
        val api = HestiaReceiptInboxApi(routes)
        val long = "ż".repeat(130)
        val legacy = HestiaReceiptTransactionSearchContract.Search
        api.searchTransactions(scope(), FirstId, HestiaReceiptTransactionQuery("Fixture 14.50", includeLinked = true), legacy, "c1") { true }
        api.searchTransactions(scope(), FirstId, HestiaReceiptTransactionQuery(long), legacy, null) { true }
        api.searchTransactions(scope(), FirstId, HestiaReceiptTransactionQuery("1".repeat(81)), legacy, null) { true }

        val bodies = routes.requests.map { json(requireNotNull(it.body)) as JsonObject }
        assertEquals(
            json("""{"receipt_id":"$FirstId","wide":true,"amount_min":"0","query":"Fixture 14.50","cursor":"c1"}"""),
            bodies[0],
        )
        assertEquals(JsonPrimitive("ż".repeat(128)), bodies[1]["query"])
        assertEquals(JsonPrimitive("1".repeat(81)), bodies[2]["query"])
        assertEquals(listOf("0.71.0"), routes.requests.map { it.contractVersion }.distinct())
    }

    @Test
    fun malformedRowsAreDroppedAndConflictingFxIsNeverLinkable() = runTest {
        val malformed = listOf(
            row(3, extra = mapOf("id" to JsonPrimitive("0.${"c".repeat(64)}"))),
            row(4, extra = mapOf("amount" to JsonPrimitive("-1.00"))),
            row(5, extra = mapOf("currency" to JsonPrimitive("pln"))),
            row(6, extra = mapOf("date" to JsonPrimitive("2030-02-30"))),
            row(7, extra = mapOf("includes_fee" to JsonPrimitive("false"))),
            row(8, extra = mapOf("amount_delta" to JsonPrimitive(1))),
            row(9, extra = mapOf("counterparty" to JsonPrimitive(1))),
            row(10, extra = mapOf("title" to JsonPrimitive("x".repeat(513)))),
            row(11, extra = mapOf("date_delta_days" to JsonPrimitive("1"))),
            row(12, extra = mapOf("linked_to" to JsonPrimitive("receipt"))),
            row(13, extra = mapOf("linked_to" to buildJsonObject { put("kind", JsonNull) })),
            row(14, fx = JsonObject(Fx - "receipt_amount")),
            JsonObject(row(15) - "title"),
            row(16, extra = mapOf("account_label" to JsonNull)),
        )
        val held = listOf("receipt", "group", "transfer", "future").mapIndexed { index, kind ->
            row(20 + index, extra = mapOf("linked_to" to buildJsonObject { put("kind", kind) }))
        }
        val optional = row(30, extra = mapOf(
            "date" to JsonNull, "counterparty" to JsonNull, "title" to JsonNull, "amount_delta" to JsonNull,
        )) - "date_delta_days"
        val rows = malformed + held + listOf(JsonObject(optional), row(31, fx = ConflictingFx), row(32, fx = Fx), row(32))
        val routes = Routes(detail = detailReply(), search = mutableListOf(page(rows, next = null)))

        val result = HestiaReceiptInboxApi(routes).searchTransactions(
            scope(), FirstId, HestiaReceiptTransactionQuery("x"), HestiaReceiptTransactionSearchContract.Picker, null,
        ) { true }

        assertEquals((20..23).map(::transactionId) + listOf(30, 31, 32).map(::transactionId), result.transactions.map { it.id })
        assertEquals(
            listOf(HestiaReceiptTransactionHolder.Receipt, HestiaReceiptTransactionHolder.Group,
                HestiaReceiptTransactionHolder.Transfer, HestiaReceiptTransactionHolder.Unknown, null, null, null),
            result.transactions.map { it.holder },
        )
        assertFalse(result.transactions.take(4).any { it.isLinkable })
        val bare = result.transactions[4]
        assertEquals(listOf(null, null, null, null), listOf(bare.date, bare.counterparty, bare.title, bare.dateDeltaDays))
        val conflicting = result.transactions[5]
        assertTrue(requireNotNull(conflicting.fx).conflicting)
        assertFalse(conflicting.isLinkable)
        assertTrue(result.transactions[6].isLinkable)
        assertNull(result.nextCursor)
    }

    @Test
    fun malformedPagesAndRefusalsMapToReviewFailures() = runTest {
        suspend fun failure(reply: HestiaResponse, cursor: String? = null, canMatch: Boolean = true, id: String = FirstId) =
            try {
                HestiaReceiptInboxApi(Routes(detail = detailReply(), search = mutableListOf(reply))).searchTransactions(
                    scope(canMatch), id, HestiaReceiptTransactionQuery("x"), HestiaReceiptTransactionSearchContract.Picker, cursor,
                ) { true }.nextCursor
            } catch (failure: HestiaReceiptInboxFailure) {
                failure.kind
            }

        assertNull(failure(HestiaResponse(200, """{"items":[],"next_cursor":"same"}"""), cursor = "same"))
        assertNull(failure(HestiaResponse(200, """{"items":[],"next_cursor":""}""")))
        val invalid = HestiaReceiptInboxFailureKind.InvalidResponse
        assertEquals(invalid, failure(HestiaResponse(200, """{"next_cursor":null}""")))
        assertEquals(invalid, failure(HestiaResponse(200, """{"items":[],"next_cursor":1}""")))
        assertEquals(invalid, failure(HestiaResponse(200, """{"items":[]}""")))
        assertEquals(invalid, failure(HestiaResponse(200, """{"items":[],"next_cursor":{}}""")))
        assertEquals(invalid, failure(HestiaResponse(200, """{"items":[],"next_cursor":"${"c".repeat(8_193)}"}""")))
        assertEquals(invalid, failure(page(emptyList(), null), id = "not-a-receipt"))
        assertEquals(HestiaReceiptInboxFailureKind.Forbidden, failure(page(emptyList(), null), canMatch = false))
        assertEquals(HestiaReceiptInboxFailureKind.UnsupportedContract, failure(Unsupported))
        assertEquals(
            HestiaReceiptInboxFailureKind.ReceiptGone,
            failure(HestiaResponse(404, """{"error":"budget_receipt_not_found"}""")),
        )
        assertEquals(
            HestiaReceiptInboxFailureKind.DeviceRevoked,
            failure(HestiaResponse(401, """{"error":"device_token_revoked"}""")),
        )
        assertEquals(HestiaReceiptInboxFailureKind.RateLimited, failure(HestiaResponse(429)))
    }

    @Test
    fun aPickedTransactionConfirmsOnTheSearchContract() = runTest {
        val routes = Routes(detail = detailReply(), search = mutableListOf(page(listOf(row(1), row(2, linked = "receipt")), null)))
        val api = HestiaReceiptInboxApi(routes)
        val detail = api.detail(scope(), FirstId) { true }
        val (available, held) = api.searchTransactions(
            scope(), FirstId, HestiaReceiptTransactionQuery("x", includeLinked = true),
            HestiaReceiptTransactionSearchContract.Picker, null,
        ) { true }.transactions
        val plan = detail.confirmPlan as HestiaReceiptInboxConfirmPlan.Ready
        val fields = requireNotNull(detail.confirmation(plan, linking = true))

        suspend fun confirm(reply: HestiaResponse, transaction: HestiaReceiptSearchTransaction = available): Any = try {
            HestiaReceiptInboxApi(Routes(detail = detailReply(), confirm = mutableListOf(reply)).also { last = it })
                .confirm(scope(), detail, fields, transaction) { true }.version ?: 0
        } catch (failure: HestiaReceiptInboxFailure) {
            failure.kind
        }

        assertEquals(4, confirm(saved()))
        val request = last.requests.single()
        assertEquals(listOf(ConfirmPath, "0.71.0"), listOf(request.path, request.contractVersion))
        val body = json(requireNotNull(request.body)) as JsonObject
        assertEquals(buildJsonObject { put("transaction_id", transactionId(1)) }, body["link"])
        assertEquals(JsonPrimitive(3), body["expected_version"])
        assertEquals(
            HestiaReceiptInboxFailureKind.LinkTaken,
            confirm(HestiaResponse(409, """{"error":"budget_receipt_tx_already_linked"}""")),
        )
        assertEquals(
            HestiaReceiptInboxFailureKind.LinkStale,
            confirm(HestiaResponse(409, """{"error":"budget_receipt_stale_source"}""")),
        )
        assertEquals(
            HestiaReceiptInboxFailureKind.InvalidResponse,
            confirm(HestiaResponse(200, """{"ok":true,"receipt":${ReceiptReviewFixtures.receiptJson(version = 3)}}""")),
        )
        assertThrows(IllegalArgumentException::class.java) {
            kotlinx.coroutines.runBlocking { confirm(saved(), held) }
        }
    }

    private lateinit var last: Routes
}

/** Synthetic transaction-search rows. */
internal object ReceiptTransactionFixtures {
    fun transactionId(n: Int) = "$n.${"c".repeat(64)}"

    fun row(
        n: Int,
        currency: String = "PLN",
        linked: String? = null,
        fx: JsonObject? = null,
        extra: Map<String, kotlinx.serialization.json.JsonElement> = emptyMap(),
    ): JsonObject = JsonObject(buildJsonObject {
        put("id", transactionId(n))
        put("date", "2030-04-05")
        put("amount", "14.50")
        put("amount_delta", "0.00")
        put("includes_fee", false)
        put("currency", currency)
        put("account_label", "Fixture account")
        put("counterparty", "Fixture payee")
        put("title", "Fixture title")
        put("date_delta_days", 1)
        put("linked_to", linked?.let { kind -> buildJsonObject { put("kind", kind) } } ?: JsonNull)
        fx?.let { put("fx", it) }
    } + extra)

    fun page(rows: List<JsonObject>, next: String?) = HestiaResponse(200, buildJsonObject {
        put("items", kotlinx.serialization.json.JsonArray(rows))
        put("next_cursor", next?.let(::JsonPrimitive) ?: JsonNull)
    }.toString())
}
