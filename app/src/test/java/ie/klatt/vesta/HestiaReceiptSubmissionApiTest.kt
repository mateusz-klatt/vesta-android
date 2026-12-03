package ie.klatt.vesta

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
    private val authorization = authorization("budget.receipts.add")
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

    private fun api(transport: HestiaTransport) = HestiaReceiptSubmissionApi(authorization, credential(), { true }, transport)

    private fun authorization(grant: String) = HestiaDeviceAuthorization.decode(session, json(
        """{"user":"${session.user}","own_budget":null,"delegated_receipts":{"can_use":true,"permissions":["$grant"]}}""",
    ), false)

    private fun credential() = checkNotNull(HestiaDeviceCredential.fromExchange(session, json("""
        {"token":"fixture-receipt-device-token","actor":"${session.user}","owner":"fixture-owner",
         "owner_key":"${"A".repeat(43)}","scope":"receipts","token_id":"fixture-slot","expires_at":"2031-01-01T00:00:00Z",
         "issued_permissions":["budget.receipts.add"]}
    """.trimIndent())))

    private fun review(line: HestiaReceiptLineEdit? = null) = HestiaReceiptConfirmation(
        HestiaReceiptKind.Purchase, LocalDate.of(2026, 12, 3), "4.50", "PLN", HestiaReceiptPayment.Cash,
        time = LocalTime.of(12, 34, 56), shopName = "Fixture shop $cardNumber", lines = line?.let(::listOf),
    )

    private fun parseReply() = """
        {"receipt_id":"$receiptId","version":1,"draft":{"receipt_id":"$receiptId","version":1,
         "status":"draft","raw_nip":null,"total_amount":"4.50","future_field":{}},"candidates":[]}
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
}
