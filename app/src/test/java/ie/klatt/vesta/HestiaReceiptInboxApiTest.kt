package ie.klatt.vesta

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HestiaReceiptInboxApiTest {
    @Test
    fun usesTheNeedsActionContractAndKeepsTheOpaqueCursorScoped() = runTest {
        val cursorValue = "opaque:/+&="
        val transport = Replies(
            listPage(
                summary(),
                summary(SecondId, "needs_review"),
                summary(ThirdId, "confirmed"),
                summary(FourthId, "future_state"),
                summary(),
                next = cursorValue,
            ),
            listPage(summary(status = "draft"), next = cursorValue),
        )
        val api = HestiaReceiptInboxApi(transport)
        val scope = access()
        val first = api.list(scope) { true }
        val next = requireNotNull(first.nextCursor)
        val second = api.list(scope, next) { true }

        assertEquals(HestiaReceiptInboxFilter.NeedsAction, first.filter)
        assertEquals(
            listOf(HestiaReceiptInboxStatus.Imported, HestiaReceiptInboxStatus.NeedsReview, HestiaReceiptInboxStatus.Unknown),
            first.receipts.map { it.status },
        )
        assertEquals(listOf(FirstId, SecondId, FourthId), first.receipts.map { it.id })
        assertEquals(HestiaReceiptInboxStatus.Draft, second.receipts.single().status)
        assertNull(second.nextCursor)
        assertEquals(
            json("""{"statuses":["imported","needs_review","draft"]}"""),
            json(requireNotNull(transport.requests[0].body)),
        )
        assertEquals(
            json("""{"statuses":["imported","needs_review","draft"],"cursor":"$cursorValue"}"""),
            json(requireNotNull(transport.requests[1].body)),
        )
        transport.requests.forEach {
            assertEquals(Origin, it.origin)
            assertEquals(DeviceBearer, it.bearerToken)
            assertEquals("POST", it.method)
            assertEquals(ListPath, it.path)
            assertEquals("0.65.0", it.contractVersion)
            assertTrue(it.query.isEmpty())
        }
    }

    @Test
    fun specificFirstPageContractRejectionSelectsTheLegacyFilterForFollowingPages() = runTest {
        val transport = Replies(
            HestiaResponse(400, """{"error":{"code":"budget_receipt_contract_version_invalid"}}"""),
            listPage(summary(), next = "legacy-cursor"),
            listPage(summary(SecondId)),
        )
        val api = HestiaReceiptInboxApi(transport)
        val scope = access()
        val first = api.list(scope) { true }
        assertEquals(HestiaReceiptInboxFilter.Imported, first.filter)
        val second = api.list(scope, requireNotNull(first.nextCursor)) { true }
        assertEquals(HestiaReceiptInboxFilter.Imported, second.filter)
        assertEquals(listOf("0.65.0", "0.60.0", "0.60.0"), transport.requests.map { it.contractVersion })
        assertEquals(json("""{"status":"imported"}"""), json(requireNotNull(transport.requests[1].body)))
        assertEquals(
            json("""{"status":"imported","cursor":"legacy-cursor"}"""),
            json(requireNotNull(transport.requests[2].body)),
        )
    }

    @Test
    fun doesNotReplayDenialsOrChangeTheFilterOfAnExistingCursor() = runTest {
        val errors = listOf(
            HestiaResponse(400, """{"error":"budget_receipt_invalid_request"}""") to HestiaReceiptInboxFailureKind.InvalidResponse,
            HestiaResponse(400) to HestiaReceiptInboxFailureKind.InvalidResponse,
            HestiaResponse(401) to HestiaReceiptInboxFailureKind.Unauthorized,
            HestiaResponse(403) to HestiaReceiptInboxFailureKind.Forbidden,
            HestiaResponse(404) to HestiaReceiptInboxFailureKind.NotFound,
            HestiaResponse(404, """{"ok":false,"error":"budget_receipt_not_found"}""") to HestiaReceiptInboxFailureKind.ReceiptGone,
            HestiaResponse(429) to HestiaReceiptInboxFailureKind.RateLimited,
            HestiaResponse(503) to HestiaReceiptInboxFailureKind.Unavailable,
            HestiaResponse(302) to HestiaReceiptInboxFailureKind.Redirect,
        )
        for ((reply, expected) in errors) {
            val transport = Replies(reply)
            assertEquals(expected, fails<HestiaReceiptInboxFailure> {
                HestiaReceiptInboxApi(transport).list(access()) { true }
            }.kind)
            assertEquals(1, transport.requests.size)
        }

        val transport = Replies(listPage(summary(), next = "first-cursor"), Unsupported)
        val api = HestiaReceiptInboxApi(transport)
        val scope = access()
        val cursor = requireNotNull(api.list(scope) { true }.nextCursor)
        assertEquals(HestiaReceiptInboxFailureKind.UnsupportedContract, fails<HestiaReceiptInboxFailure> {
            api.list(scope, cursor) { true }
        }.kind)
        assertEquals(listOf("0.65.0", "0.65.0"), transport.requests.map { it.contractVersion })
    }

    @Test
    fun requiresCurrentReceiptScopeIssuedPermissionsAndAnExchangedDeviceBearer() = runTest {
        val transport = Replies(listPage(summary(), next = "first-cursor"))
        val api = HestiaReceiptInboxApi(transport)
        for (missing in ReviewPermissions) {
            val scope = HestiaReceiptInboxScope(credential(), ReviewPermissions - missing)
            assertEquals(HestiaReceiptInboxFailureKind.Forbidden, fails<HestiaReceiptInboxFailure> {
                api.list(scope) { true }
            }.kind)
        }
        val narrow = HestiaReceiptInboxScope(credential(issued = setOf("budget.receipts.add")), ReviewPermissions)
        assertEquals(HestiaReceiptInboxFailureKind.Forbidden, fails<HestiaReceiptInboxFailure> {
            api.detail(narrow, FirstId) { true }
        }.kind)
        assertNull(HestiaDeviceCredential.fromExchange(Session, exchangeReply(Session.bearerToken, ReviewPermissions)))
        fails<CancellationException> { api.list(access()) { false } }
        assertTrue(transport.requests.isEmpty())

        val cursor = requireNotNull(api.list(access()) { true }.nextCursor)
        fails<CancellationException> { api.list(access(), cursor) { true } }
        assertEquals(1, transport.requests.size)
    }

    @Test
    fun supersededReceiptScopeDiscardsLateRowsAndCannotTriggerFallback() = runTest {
        for (reply in listOf(listPage(summary()), Unsupported)) {
            var current = true
            var calls = 0
            val api = HestiaReceiptInboxApi(HestiaTransport {
                calls++
                current = false
                reply
            })
            fails<CancellationException> { api.list(access()) { current } }
            assertEquals(1, calls)
        }
    }

    @Test
    fun keepsDeviceAndAvailabilityErrorsDistinctWithoutReplayingTheRead() = runTest {
        val errors = listOf(
            Triple(401, "device_token_expired", HestiaReceiptInboxFailureKind.DeviceExpired),
            Triple(401, "device_token_revoked", HestiaReceiptInboxFailureKind.DeviceRevoked),
            Triple(401, "device_token_invalid", HestiaReceiptInboxFailureKind.DeviceInvalid),
            Triple(404, "budget_receipts_disabled", HestiaReceiptInboxFailureKind.Disabled),
            Triple(404, "budget_disabled", HestiaReceiptInboxFailureKind.Disabled),
        )
        for ((status, code, kind) in errors) {
            val transport = Replies(HestiaResponse(status, """{"error":{"code":"$code"}}"""))
            assertEquals(kind, fails<HestiaReceiptInboxFailure> {
                HestiaReceiptInboxApi(transport).detail(access(canMatch = true), FirstId) { true }
            }.kind)
            assertEquals(1, transport.requests.size)
        }
        val failedNetwork = HestiaReceiptInboxApi(HestiaTransport { throw HestiaFailure(HestiaFailureKind.Network) })
        assertEquals(HestiaReceiptInboxFailureKind.Network, fails<HestiaReceiptInboxFailure> {
            failedNetwork.list(access()) { true }
        }.kind)
    }

    @Test
    fun readsTheExactReceiptAndProjectsTheMoneyAndMatchedFxFields() = runTest {
        val receipt = JsonObject(summary() + mapOf(
            "display_shop_name" to JsonPrimitive("Fixture merchant"),
            "raw_shop_name" to JsonPrimitive("Fixture subsidiary"),
            "chain_key" to JsonPrimitive("fixture-chain"),
            "raw_nip" to JsonPrimitive("0000000000"),
            "receipt_date" to JsonPrimitive("2026-03-19"),
            "due_date" to JsonPrimitive("2026-03-31"),
            "total_amount" to JsonPrimitive("10.00"),
            "currency" to JsonPrimitive("EUR"),
            "invoice_number" to JsonPrimitive("FIXTURE-23"),
            "gateway_status" to JsonPrimitive("paid"),
            "has_document" to JsonPrimitive(false),
            "payee_host" to JsonPrimitive("payee.example.test"),
            "linked" to JsonPrimitive(true),
            "fx_link" to Fx,
        ))
        val transport = Replies(detail(receipt))
        val actual = HestiaReceiptInboxApi(transport).detail(access(canMatch = true), FirstId) { true }
        assertEquals(
            HestiaReceiptInboxSummary(
                id = FirstId,
                status = HestiaReceiptInboxStatus.Imported,
                displayShopName = "Fixture merchant",
                rawShopName = "Fixture subsidiary",
                chainKey = "fixture-chain",
                rawNip = "0000000000",
                receiptDate = "2026-03-19",
                dueDate = "2026-03-31",
                totalAmount = "10.00",
                currency = "EUR",
                invoiceNumber = "FIXTURE-23",
                gatewayStatus = HestiaReceiptInboxGatewayStatus.Paid,
                hasDocument = false,
                payeeHost = "payee.example.test",
                linked = true,
            ),
            actual.summary,
        )
        assertEquals(
            HestiaReceiptInboxFx("10.00", "EUR", "42.30", "PLN", HestiaReceiptInboxFxQuote("4.2300", "EUR", "2026-03-20")),
            actual.fx,
        )
        val request = transport.requests.single()
        assertEquals("GET", request.method)
        assertEquals(DetailPath, request.path)
        assertEquals("0.70.0", request.contractVersion)
        assertEquals(mapOf("receipt_id" to FirstId), request.query)
        assertEquals(DeviceBearer, request.bearerToken)
        assertEquals(Origin, request.origin)
        assertNull(request.body)
    }

    @Test
    fun readsTheDateAndTheAmountOfTheLinkedTransaction() = runTest {
        fun transaction(date: String, amount: String, currency: String) = Json.parseToJsonElement(
            """{"account_label":"Fixture account","booking_date":$date,"amount":$amount,"currency":$currency}""",
        )
        val cases = listOf(
            transaction("\"2026-03-20\"", "\"-42.30\"", "\"PLN\"") to "2026-03-20 · -42.30 PLN",
            transaction("null", "\"-42.30\"", "\"PLN\"") to "-42.30 PLN",
            transaction("\"2026-03-20\"", "null", "null") to "2026-03-20",
            transaction("\"2026-03-20\"", "\"-42.30\"", "null") to "2026-03-20 · -42.30",
            // Hestia promises text. Anything else is left out, and the receipt still counts as linked.
            transaction("20260320", "-42.3", "false") to null,
            Json.parseToJsonElement("{}") to null,
        )
        for ((transaction, details) in cases) {
            val reply = detail(JsonObject(summary() + ("linked_transaction" to transaction)))
            val receipt = HestiaReceiptInboxApi(Replies(reply)).detail(access(), FirstId) { true }.summary
            assertEquals(transaction.toString(), details, receipt.linkedTransaction?.details)
            assertTrue(receipt.hasBankLink)
        }
        for (absent in listOf(JsonNull, JsonPrimitive("linked"), JsonArray(emptyList()))) {
            val reply = detail(JsonObject(summary() + ("linked_transaction" to absent)))
            val receipt = HestiaReceiptInboxApi(Replies(reply)).detail(access(), FirstId) { true }.summary
            assertNull(receipt.linkedTransaction)
            assertFalse(receipt.hasBankLink)
        }
    }

    @Test
    fun omitsFxWhenMatchingIsNotGrantedOrTheOlderContractWasNeeded() = runTest {
        val detail = detail(JsonObject(summary() + ("fx_link" to Fx)))
        val transport = Replies(detail, Unsupported, detail)
        val api = HestiaReceiptInboxApi(transport)

        assertNull(api.detail(access(), FirstId) { true }.fx)
        assertNull(api.detail(access(canMatch = true), FirstId) { true }.fx)
        assertEquals(listOf("0.60.0", "0.70.0", "0.60.0"), transport.requests.map { it.contractVersion })
    }

    @Test
    fun rejectsMalformedQueueEnvelopesAndDetailsForADifferentReceipt() = runTest {
        val errors = arrayOf(
            HestiaResponse(200, """{"receipts":"""),
            HestiaResponse(200, """{"next_cursor":null}"""),
            HestiaResponse(200, """{"receipts":[]}"""),
            HestiaResponse(200, """{"receipts":[],"next_cursor":12}"""),
            listPage(summary(), next = "x".repeat(8193)),
            HestiaResponse(200, """{"receipts":[{"receipt_id":"not-an-id","status":"imported"}],"next_cursor":null}"""),
            HestiaResponse(200, """{"receipts":[{"receipt_id":"$FirstId"}],"next_cursor":null}"""),
        )
        val transport = Replies(*errors, detail(summary(SecondId)))
        val api = HestiaReceiptInboxApi(transport)
        repeat(errors.size) {
            assertEquals(HestiaReceiptInboxFailureKind.InvalidResponse, fails<HestiaReceiptInboxFailure> {
                api.list(access()) { true }
            }.kind)
        }
        assertEquals(HestiaReceiptInboxFailureKind.InvalidResponse, fails<HestiaReceiptInboxFailure> {
            api.detail(access(), FirstId) { true }
        }.kind)
        fails<HestiaReceiptInboxFailure> { api.detail(access(), "invalid-id/?receipt_id=other") { true } }
        assertEquals(errors.size + 1, transport.requests.size)
        assertFalse(transport.requests.any { it.path.contains("invalid-id") })
    }

    private suspend inline fun <reified T : Throwable> fails(block: () -> Unit): T {
        try {
            block()
        } catch (failure: Throwable) {
            if (failure is T) return failure
            throw failure
        }
        error("Expected ${T::class.java.simpleName}")
    }

    private class Replies(vararg responses: HestiaResponse) : HestiaTransport {
        private val remaining = ArrayDeque(responses.toList())
        val requests = mutableListOf<HestiaRequest>()

        override suspend fun execute(request: HestiaRequest): HestiaResponse {
            requests += request
            return remaining.removeFirst()
        }
    }

    private companion object {
        val Origin = requireNotNull(HestiaOrigin.parse("https://receipt.example.test"))
        const val DeviceBearer = "opaque-device-fixture"
        val Session = HestiaSession(Origin, "fixture-actor", "synthetic-installation-bearer")
        val ReviewPermissions = setOf("budget.receipts.add", "budget.receipts.view", "budget.receipts.edit")
        val Unsupported = HestiaResponse(400, """{"error":"budget_receipt_contract_version_invalid"}""")
        const val ListPath = "/api/budget/receipts/list"
        const val DetailPath = "/api/budget/receipts/detail"
        const val FirstId = "00000000-0000-0000-0000-000000000001"
        const val SecondId = "00000000-0000-0000-0000-000000000002"
        const val ThirdId = "00000000-0000-0000-0000-000000000003"
        const val FourthId = "00000000-0000-0000-0000-000000000004"
        val Fx = json("""
            {"receipt_amount":"10.00","receipt_currency":"EUR","booked_amount":"42.30","booked_currency":"PLN",
             "quote":{"rate":"4.2300","unit_currency":"EUR","publication_date":"2026-03-20"}}
        """.trimIndent())

        fun access(canMatch: Boolean = false) = HestiaReceiptInboxScope(
            credential(),
            if (canMatch) ReviewPermissions + "budget.receipts.match" else ReviewPermissions,
        )

        fun credential(issued: Set<String> = ReviewPermissions + "budget.receipts.match") =
            requireNotNull(HestiaDeviceCredential.fromExchange(Session, exchangeReply(DeviceBearer, issued)))

        fun exchangeReply(token: String, issued: Set<String>) = buildJsonObject {
            put("token", token)
            put("token_id", "fixture-slot")
            put("owner", "fixture-owner")
            put("actor", Session.user)
            put("owner_key", "a".repeat(43))
            put("scope", "receipts")
            put("expires_at", "2099-01-03T00:00:00Z")
            put("issued_permissions", JsonArray(issued.map(::JsonPrimitive)))
        }

        fun summary(id: String = FirstId, status: String = "imported") = buildJsonObject {
            put("receipt_id", id)
            put("status", status)
        }

        fun listPage(vararg receipts: JsonObject, next: String? = null) =
            HestiaResponse(200, buildJsonObject {
                put("receipts", JsonArray(receipts.toList()))
                put("next_cursor", next?.let(::JsonPrimitive) ?: JsonNull)
            }.toString())

        fun detail(receipt: JsonObject) = HestiaResponse(200, buildJsonObject { put("receipt", receipt) }.toString())

        fun json(source: String) = Json.parseToJsonElement(source)
    }
}
