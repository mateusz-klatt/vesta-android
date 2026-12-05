package ie.klatt.vesta

import java.math.BigDecimal
import java.time.LocalDate
import java.time.LocalTime
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class HestiaReceiptSubmissionApiTest {
    private val origin = checkNotNull(HestiaOrigin.parse("https://hestia.example"))
    private val session = HestiaSession(origin, "fixture-actor", "fixture-installation-token")
    private val authorization = authorization(Add)
    private val receiptId = "11111111-2222-4333-8444-555555555555"
    private val cardNumber = "4111111111111111"

    @Test
    fun requestUsesScopedBearerExactLegacyRoutesAndOneShotRedactedJson() = runBlocking {
        val requests = CopyOnWriteArrayList<Request>()
        val client = HttpsHestiaTransport.defaultClient.newBuilder().addInterceptor { chain ->
            val request = chain.request()
            requests.add(request)
            val reply = when (request.url.encodedPath) {
                "/api/budget/receipts/parse-text" -> parseReply()
                "/api/budget/receipts/confirm" -> confirmReply()
                "/api/budget/receipts/delete" -> """{"ok":true,"deleted":true}"""
                else -> error("Unexpected route")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200)
                .message("OK").body(reply.toResponseBody()).build()
        }.build()
        val api = api(HttpsHestiaTransport(client))
        val draft = api.parseText("  Fixture shop\r\nCARD: $cardNumber\r\n  TOTAL 4.50 ", HestiaReceiptTextSource.LocalOcr)
        assertEquals(receiptId, draft.id)
        assertEquals(1, draft.version)
        assertEquals(JsonNull, draft.detail["raw_nip"])
        val line = HestiaReceiptLineEdit(HestiaReceiptLineKind.Item, "Fixture item $cardNumber", "1", "4.50", "0", "4.50")
        val confirmed = api.confirm(draft, review(line))
        assertEquals(JsonPrimitive(2), confirmed["version"])
        val discarded = api.parseText("Another fixture receipt", HestiaReceiptTextSource.Paste)
        api.discardDraft(discarded)

        assertEquals(listOf("parse-text", "confirm", "parse-text", "delete"), requests.map { it.url.pathSegments.last() })
        requests.forEach { request ->
            assertEquals("POST", request.method)
            assertEquals("https", request.url.scheme)
            assertEquals("hestia.example", request.url.host)
            assertEquals("Bearer fixture-receipt-device-token", request.header("Authorization"))
            assertNull(request.header("X-Hestia-Contract-Version"))
            assertNull(request.header("Cookie"))
            assertTrue(request.body!!.isOneShot())
            assertEquals("application/json", request.body!!.contentType().toString())
            assertFalse(request.jsonBody().toString().contains(cardNumber))
        }
        val parsedText = requests[0].jsonBody()
        assertEquals(JsonPrimitive("local_ocr"), parsedText["source_kind"])
        assertEquals(JsonPrimitive("Fixture shop\nCARD: [REDACTED]\nTOTAL 4.50"), parsedText["text"])
        val sent = requests[1].jsonBody()
        assertEquals(JsonPrimitive(receiptId), sent["receipt_id"])
        assertEquals(JsonPrimitive(1), sent["expected_version"])
        assertEquals(JsonPrimitive("12:34"), sent["receipt_time"])
        assertEquals(JsonPrimitive("4.50"), sent["total_amount"])
        assertEquals(JsonPrimitive("Fixture shop [REDACTED]"), sent["raw_shop_name"])
        assertEquals(JsonNull, sent["link"])
        assertFalse(sent.containsKey("raw_nip"))
        val sentLine = (sent["lines"] as JsonArray).single().jsonObject
        assertEquals(JsonPrimitive("Fixture item [REDACTED]"), sentLine["raw_name"])
        assertEquals(JsonNull, sentLine["raw_unit"])
        assertEquals(JsonNull, sentLine["unit_price_raw"])
        assertEquals(JsonNull, sentLine["ptu_code"])
        assertEquals(JsonPrimitive("paste"), requests[2].jsonBody()["source_kind"])
        assertEquals(json("""{"receipt_id":"$receiptId","expected_version":1}"""), requests[3].jsonBody())
    }

    @Test
    fun duplicateConfirmationKeepsSameDraftVersionAndConflictStaysUncertain() = runTest {
        val requests = mutableListOf<HestiaRequest>()
        val api = api { request ->
            requests.add(request)
            when (requests.size) {
                1 -> HestiaResponse(200, parseReply())
                2 -> HestiaResponse(200, confirmReply())
                else -> HestiaResponse(409)
            }
        }
        val draft = api.parseText("Fixture receipt", HestiaReceiptTextSource.Paste)
        api.confirm(draft, review())
        val failure = runCatching { api.confirm(draft, review()) }.exceptionOrNull() as HestiaReceiptWriteFailure
        assertEquals(409, failure.status)
        assertEquals(3, requests.size)
        assertEquals(requests[1].body, requests[2].body)
        assertFalse(json(requests[1].body!!).containsKey("lines"))
    }

    @Test
    fun missingLiveGrantsAndSupersededScopesNeverSendReceiptText() = runTest {
        val unreachable = HestiaTransport { error("No request expected") }
        val deniedApi = HestiaReceiptSubmissionApi(authorization("budget.receipts.view"), credential(), { true }, unreachable)
        val denied = runCatching { deniedApi.parseText("Fixture receipt", HestiaReceiptTextSource.Paste) }.exceptionOrNull()
        assertEquals(HestiaFailureKind.Forbidden, (denied as HestiaFailure).kind)
        val staleApi = HestiaReceiptSubmissionApi(authorization, credential(), { false }, unreachable)
        assertTrue(runCatching { staleApi.parseText("Fixture receipt", HestiaReceiptTextSource.Paste) }
            .exceptionOrNull() is CancellationException)
    }

    @Test
    fun staleResponseAndForeignDraftCannotCrossSubmissionScopes() = runTest {
        var current = true
        val staleApi = HestiaReceiptSubmissionApi(authorization, credential(), { current }) {
            current = false
            HestiaResponse(200, parseReply())
        }
        assertTrue(runCatching { staleApi.parseText("Fixture receipt", HestiaReceiptTextSource.Paste) }
            .exceptionOrNull() is CancellationException)
        val other = api { error("No requests expected for another flow's draft") }
        val draft = api { HestiaResponse(200, parseReply()) }.parseText("Fixture receipt", HestiaReceiptTextSource.Paste)
        assertTrue(runCatching { other.confirm(draft, review()) }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { other.discardDraft(draft) }.exceptionOrNull() is IllegalArgumentException)
    }

    @Test
    fun invalidWireRepliesAndOversizedInputFailClosed() = runTest {
        val api = api { HestiaResponse(200, parseReply().replace("\"status\":\"draft\"", "\"status\":\"confirmed\"")) }
        val malformed = runCatching { api.parseText("Fixture receipt", HestiaReceiptTextSource.Paste) }.exceptionOrNull()
        assertEquals(HestiaFailureKind.InvalidResponse, (malformed as HestiaFailure).kind)

        val noRequests = api { error("No request expected for invalid text") }
        for (invalid in listOf("   ", "ł".repeat(16_385), "line\n".repeat(501), "\"".repeat(30_000))) {
            assertTrue(runCatching { noRequests.parseText(invalid, HestiaReceiptTextSource.Paste) }
                .exceptionOrNull() is IllegalArgumentException)
        }
        assertThrows(IllegalArgumentException::class.java) {
            HestiaReceiptConfirmation(HestiaReceiptKind.Purchase, LocalDate.of(2026, 12, 3), cardNumber, "PLN", HestiaReceiptPayment.Card)
        }
    }

    @Test
    fun merchantLimitCountsNormalizedUnicodeCodePoints() {
        fun withShop(shop: String) = HestiaReceiptConfirmation(
            HestiaReceiptKind.Purchase, LocalDate.of(2026, 12, 3), "4.50", "PLN", HestiaReceiptPayment.Cash,
            shopName = shop,
        )
        val supplementary = "🌿"
        assertEquals(supplementary.repeat(128), withShop(supplementary.repeat(128)).shopName)
        assertThrows(IllegalArgumentException::class.java) { withShop(supplementary.repeat(129)) }
        assertEquals("Å".repeat(128), withShop("A\u030A".repeat(128)).shopName)
        assertEquals("Fixture shop", withShop("  Fixture\tshop  ").shopName)
    }

    @Test
    fun partialOrStaleConfirmReplyCannotAcknowledgeAReceipt() = runTest {
        val replies = listOf(
            """{"ok":true}""",
            confirmReply().replace("\"ok\":true", "\"ok\":false"),
            confirmReply().replace(receiptId, "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee"),
            confirmReply().replace("\"version\":2", "\"version\":1"),
            confirmReply().replace("\"confirmed\"", "\"imported\""),
        )
        for (reply in replies) {
            val api = api { request ->
                HestiaResponse(200, if (request.path.endsWith("/parse-text")) parseReply() else reply)
            }
            val draft = api.parseText("Fixture receipt", HestiaReceiptTextSource.Paste)
            val failure = runCatching { api.confirm(draft, review()) }.exceptionOrNull() as HestiaFailure
            assertEquals(HestiaFailureKind.InvalidResponse, failure.kind)
        }
    }

    @Test
    fun confirmationSeparatesAnEmptyReviewedFieldFromAnOmittedField() = runTest {
        var sent: JsonObject? = null
        val flow = api { request ->
            if (request.path.endsWith("/parse-text")) {
                HestiaResponse(200, parseReply())
            } else {
                sent = json(checkNotNull(request.body))
                HestiaResponse(200, confirmReply())
            }
        }
        val bound = flow.parseText("Fixture receipt", HestiaReceiptTextSource.Paste)
        flow.confirm(bound, HestiaReceiptConfirmation(
            HestiaReceiptKind.Purchase, LocalDate.of(2026, 12, 3), "4.50", "PLN", HestiaReceiptPayment.Cash,
            taxNumber = "",
        ))
        val body = checkNotNull(sent)
        assertEquals(JsonNull, body["receipt_time"])
        assertFalse(body.containsKey("raw_shop_name"))
        assertEquals(JsonPrimitive(""), body["raw_nip"])
    }

    @Test
    fun matchGrantKeepsWellFormedCandidatesAndDropsMalformedOnes() = runTest {
        val valid = candidate("acct-1", "entry-1")
        val replies = listOf(
            valid.replace("\"merchant_token_hit\":true", "\"merchant_token_hit\":true,\"future_field\":{\"nested\":1}"),
            candidate("acct-2", "entry-2", amount = "-7.00", direction = "FUTURE", strength = "future_strength",
                dates = """"transaction_date":null,"booking_date":"2026-12-02""""),
            candidate("acct-3", "entry-3", amount = "\u22128.10", direction = "DBIT", hit = "false")
                .replace(",\"match_strength\":\"nip\"", "").replace("\"transaction_date\":\"2026-12-03\"", "\"transaction_date\":null")
                .replace("\"booking_date\":\"2026-12-03\"", "\"booking_date\":null"),
            valid,
            "17",
            candidate("acct-4", "entry-4", token = ""),
            candidate("acct-5", "entry-5", token = "t".repeat(4097)),
            candidate("a".repeat(129), "entry-6"),
            candidate("acct-7", "e".repeat(1025)),
            candidate("acct-8", "entry-8", amount = "1e3"),
            candidate("acct-9", "entry-9", amount = "4.50", currency = "pln"),
            candidate("acct-10", "entry-10", hit = "\"true\""),
            candidate("acct-11", "entry-11").replace("\"merchant_token_hit\":true,", ""),
            candidate("acct-12", "entry-12", dates = """"transaction_date":"2026-13-01","booking_date":null,"value_date":null"""),
            candidate("acct-13", "entry-13", dates = """"transaction_date":20261203,"booking_date":null,"value_date":null"""),
            candidate("acct-14", "entry-14").replace("\"currency\":\"PLN\",", ""),
            candidate("acct-15", "entry-15", dates = """"transaction_date":null,"booking_date":{},"value_date":null"""),
            candidate("acct-16", "entry-16").replace(",\"candidate_token\":\"fixture-token-entry-16\"", ""),
            candidate("acct-17", "entry-17").replace("\"amount\":\"4.50\"", "\"amount\":4.5"),
            candidate("acct-18", "entry-18").replace("\"match_strength\":\"nip\"", "\"match_strength\":null"),
        )
        val draft = api(authorization(Add, Match), credential(Add, Match)) {
            HestiaResponse(200, parseReply(replies.joinToString(",", "[", "]")))
        }.parseText("Fixture receipt", HestiaReceiptTextSource.Paste)

        assertTrue(draft.canMatch)
        assertEquals(listOf("acct-1", "acct-2", "acct-3", "acct-18"), draft.candidates.map { it.accountId })
        val (first, unsigned, debit, nullStrength) = draft.candidates
        assertTrue(nullStrength.knownStrength)
        assertEquals("entry-1", first.entryReference)
        assertEquals(BigDecimal("4.50"), first.amount)
        assertEquals("PLN", first.currency)
        assertEquals(LocalDate.of(2026, 12, 3), first.date)
        assertTrue(first.merchantTokenHit)
        assertTrue(first.knownStrength)
        assertEquals(BigDecimal("7.00"), unsigned.amount)
        assertEquals(LocalDate.of(2026, 12, 2), unsigned.date)
        assertFalse(unsigned.knownStrength)
        assertEquals(BigDecimal("-8.10"), debit.amount)
        assertNull(debit.date)
        assertFalse(debit.merchantTokenHit)
        assertTrue(debit.knownStrength)
    }

    @Test
    fun candidatesAreCappedAndAbsentOrForeignShapesYieldNone() = runTest {
        val many = (1..105).joinToString(",", "[", "]") { candidate("acct-$it", "entry-$it") }
        val matching = api(authorization(Add, Match), credential(Add, Match)) { HestiaResponse(200, parseReply(many)) }
        assertEquals(100, matching.parseText("Fixture receipt", HestiaReceiptTextSource.Paste).candidates.size)
        for (shape in listOf(null, "null", "{}", "[]")) {
            val reply = if (shape == null) parseReply().replace(",\"candidates\":[]", "") else parseReply(shape)
            val draft = api(authorization(Add, Match), credential(Add, Match)) { HestiaResponse(200, reply) }
                .parseText("Fixture receipt", HestiaReceiptTextSource.Paste)
            assertTrue(draft.canMatch)
            assertTrue(draft.candidates.isEmpty())
        }
        val withoutGrant = api { HestiaResponse(200, parseReply(many)) }.parseText("Fixture receipt", HestiaReceiptTextSource.Paste)
        assertFalse(withoutGrant.canMatch)
        assertTrue(withoutGrant.candidates.isEmpty())
        val withoutIssuedGrant = api(authorization(Add, Match), credential(Add)) { HestiaResponse(200, parseReply(many)) }
            .parseText("Fixture receipt", HestiaReceiptTextSource.Paste)
        assertFalse(withoutIssuedGrant.canMatch)
    }

    @Test
    fun confirmSendsOnlyTheDraftsOwnChosenCandidate() = runTest {
        val sent = mutableListOf<JsonObject>()
        val flow = api(authorization(Add, Match), credential(Add, Match)) { request ->
            if (request.path.endsWith("/parse-text")) {
                HestiaResponse(200, parseReply("[${candidate("acct-1", "entry-1", token = "fixture-candidate-token")}]"))
            } else {
                sent += json(checkNotNull(request.body))
                HestiaResponse(200, confirmReply())
            }
        }
        val draft = flow.parseText("Fixture receipt", HestiaReceiptTextSource.Paste)
        flow.confirm(draft, review(), draft.candidates.single())
        assertEquals(
            json("""{"account_id":"acct-1","candidate_token":"fixture-candidate-token","entry_reference":"entry-1"}"""),
            sent.single()["link"],
        )
        val other = flow.parseText("Fixture receipt", HestiaReceiptTextSource.Paste)
        assertTrue(runCatching { flow.confirm(draft, review(), other.candidates.single()) }.exceptionOrNull()
            is IllegalArgumentException)
        assertEquals(1, sent.size)
    }

    private fun api(transport: HestiaTransport) = HestiaReceiptSubmissionApi(authorization, credential(), { true }, transport)

    private fun api(authorization: HestiaDeviceAuthorization, credential: HestiaDeviceCredential, transport: HestiaTransport) =
        HestiaReceiptSubmissionApi(authorization, credential, { true }, transport)

    private fun authorization(vararg grants: String) = HestiaDeviceAuthorization.decode(session, json(
        """{"user":"${session.user}","own_budget":null,"delegated_receipts":{"can_use":true,
           "permissions":${grants.joinToString(",", "[", "]") { "\"$it\"" }}}}""",
    ), false)

    private fun credential(vararg issued: String) = checkNotNull(HestiaDeviceCredential.fromExchange(session, json("""
        {"token":"fixture-receipt-device-token","actor":"${session.user}","owner":"fixture-owner",
         "owner_key":"${"A".repeat(43)}","scope":"receipts","token_id":"fixture-slot","expires_at":"2031-01-01T00:00:00Z",
         "issued_permissions":${issued.ifEmpty { arrayOf(Add) }.joinToString(",", "[", "]") { "\"$it\"" }}}
    """.trimIndent())))

    private fun candidate(
        account: String,
        entry: String,
        amount: String = "4.50",
        currency: String = "PLN",
        direction: String = "DBIT",
        strength: String = "nip",
        hit: String = "true",
        token: String = "fixture-token-$entry",
        dates: String = """"transaction_date":"2026-12-03","booking_date":"2026-12-03","value_date":null""",
    ) = """
        {"account_id":"$account","entry_reference":"$entry","amount":"$amount","currency":"$currency",
         "credit_debit_indicator":"$direction",$dates,"merchant_token_hit":$hit,"match_strength":"$strength",
         "date_distance":0,"candidate_token":"$token"}
    """.trimIndent()

    private fun review(line: HestiaReceiptLineEdit? = null) = HestiaReceiptConfirmation(
        HestiaReceiptKind.Purchase, LocalDate.of(2026, 12, 3), "4.50", "PLN", HestiaReceiptPayment.Cash,
        time = LocalTime.of(12, 34, 56), shopName = "Fixture shop $cardNumber", lines = line?.let(::listOf),
    )

    private fun parseReply(candidates: String = "[]") = """
        {"receipt_id":"$receiptId","version":1,"draft":{"receipt_id":"$receiptId","version":1,
         "status":"draft","raw_nip":null,"total_amount":"4.50","future_field":{}},"candidates":$candidates}
    """.trimIndent()

    private fun confirmReply() = """
        {"ok":true,"receipt":{"receipt_id":"$receiptId","version":2,"status":"confirmed"}}
    """.trimIndent()

    private fun Request.jsonBody(): JsonObject {
        val buffer = Buffer()
        body!!.writeTo(buffer)
        return json(buffer.readUtf8())
    }

    private fun json(raw: String): JsonObject = Json.parseToJsonElement(raw).jsonObject

    private companion object {
        const val Add = "budget.receipts.add"
        const val Match = "budget.receipts.match"
    }
}
