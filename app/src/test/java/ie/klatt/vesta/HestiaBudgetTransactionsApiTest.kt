package ie.klatt.vesta

import java.math.BigDecimal
import java.time.LocalDate
import java.time.YearMonth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HestiaBudgetTransactionsApiTest {
    @Test
    fun signedZeroKeepsItsNeighborsOnTheLedgerPage() = runTest {
        var amount = "-0.00"
        val api = HestiaBudgetTransactionsApi(HestiaTransport {
            page("$debit,${credit.replace("12.34", amount)}", total = 2)
        })
        val zero = api.transactions(access(), March) { true }.transactions
        assertEquals(2, zero.size)
        assertEquals(0, zero.last().amount.signum())
        amount = "-0.01"
        assertEquals(HestiaBudgetFailureKind.InvalidResponse, (runCatching {
            api.transactions(access(), March) { true }
        }.exceptionOrNull() as HestiaBudgetFailure).kind)
    }

    @Test
    fun readsTheScopedTransactionPagesAndProjectsTheVersionedReceiptMarker() = runTest {
        val requests = mutableListOf<HestiaRequest>()
        val api = HestiaBudgetTransactionsApi(HestiaTransport {
            requests += it
            if (it.query["cursor"] == null) {
                page(debit, cursor = OpaqueCursor, total = 2)
            } else {
                page(credit, total = 2)
            }
        })
        val access = access()

        val first = api.transactions(access, March, "PLN", Category, limit = 1) { true }
        val continuation = requireNotNull(first.nextCursor)
        val second = api.transactions(access, March, "PLN", Category, continuation, limit = 1) { true }
        assertNull(second.nextCursor)
        assertEquals(2, first.filteredTotal)
        assertEquals(2, second.filteredTotal)
        assertEquals(2, requests.size)
        for (request in requests) {
            assertEquals(Origin, request.origin)
            assertEquals("GET", request.method)
            assertEquals("/api/budget/analytics/transactions", request.path)
            assertEquals(DeviceBearer, request.bearerToken)
            assertEquals("0.60.0", request.contractVersion)
            assertNull(request.body)
        }
        val filters = mapOf("period" to "2026-03", "currency" to "PLN", "category_id" to Category, "limit" to "1")
        assertEquals(filters, requests[0].query)
        assertEquals(filters + ("cursor" to OpaqueCursor), requests[1].query)
        assertEquals(OpaqueCursor, requests[1].url().queryParameter("cursor"))

        val debit = first.transactions.single()
        assertEquals("fixture-bank-a\u001ffixture/entry", debit.id)
        assertEquals("fixture-bank-a", debit.accountId)
        assertEquals("fixture/entry", debit.entryReference)
        assertEquals(BigDecimal("12345678901234567890.12345"), debit.amount)
        assertEquals(HestiaBudgetTransactionDirection.Debit, debit.direction)
        assertEquals("PLN", debit.currency)
        assertEquals(LocalDate.of(2026, 3, 10), debit.bookingDate)
        assertEquals("Synthetic payee", debit.payee)
        assertEquals("Synthetic reference · Extra note", debit.details)
        assertEquals(Category, debit.categoryId)
        assertEquals("expense", debit.kind)
        assertEquals(HestiaBudgetTransactionReceipt(
            "Synthetic receipt shop", BigDecimal("451.17"), "PLN", HestiaBudgetTransactionReceiptStatus.Confirmed,
        ), debit.receipt)

        val credit = second.transactions.single()
        assertNotEquals(debit.id, credit.id)
        assertEquals(HestiaBudgetTransactionDirection.Credit, credit.direction)
        assertEquals(LocalDate.of(2026, 3, 9), credit.bookingDate)
        assertEquals("Synthetic payer", credit.payee)
        assertNull(credit.details)
        assertNull(credit.receipt)
    }

    @Test
    fun doesNotForwardAContinuationAfterFiltersOrAccessChange() = runTest {
        var requests = 0
        val api = HestiaBudgetTransactionsApi(HestiaTransport {
            requests++
            page(debit, cursor = OpaqueCursor, total = 2)
        })
        val access = access()
        val cursor = requireNotNull(api.transactions(access, March, "PLN", Category, limit = 1) { true }.nextCursor)

        assertInvalidRequest { api.transactions(access, March, "EUR", Category, cursor, 1) { true } }
        assertInvalidRequest { api.transactions(access, March.plusMonths(1), "PLN", Category, cursor, 1) { true } }
        assertInvalidRequest { api.transactions(access, March, "PLN", "uncategorised", cursor, 1) { true } }
        assertInvalidRequest { api.transactions(access, March, "PLN", Category, cursor, 2) { true } }
        fails<CancellationException> { api.transactions(access(), March, "PLN", Category, cursor, 1) { true } }
        fails<CancellationException> { api.transactions(access, March, "PLN", Category, cursor, 1) { false } }
        assertInvalidRequest { api.transactions(access, March, "pln") { true } }
        assertInvalidRequest { api.transactions(access, YearMonth.of(1899, 12)) { true } }
        assertInvalidRequest { api.transactions(access, March, categoryId = "") { true } }
        assertInvalidRequest { api.transactions(access, March, limit = 201) { true } }
        assertEquals(1, requests)
    }

    @Test
    fun signalsOnlyRecognizedContinuationRejectionsWithoutRequestingAnotherPage() = runTest {
        val requests = mutableListOf<HestiaRequest>()
        var response = page(debit, cursor = OpaqueCursor, total = 2)
        val api = HestiaBudgetTransactionsApi(HestiaTransport {
            requests += it
            response
        })
        val access = access()
        val cursor = requireNotNull(api.transactions(access, March, limit = 1) { true }.nextCursor)
        val rejected = listOf(
            Triple(409, StaleCursor, HestiaBudgetFailureKind.Unavailable),
            Triple(400, InvalidRequest, HestiaBudgetFailureKind.InvalidRequest),
        )
        for ((status, body, firstPageFailure) in rejected) {
            response = HestiaResponse(status, body)
            fails<HestiaBudgetTransactionsStaleCursor> {
                api.transactions(access, March, cursor = cursor, limit = 1) { true }
            }
            assertEquals(OpaqueCursor, requests.last().query["cursor"])
            assertEquals(firstPageFailure, fails<HestiaBudgetFailure> {
                api.transactions(access, March, limit = 1) { true }
            }.kind)
            assertNull(requests.last().query["cursor"])
        }

        val otherBodies = listOf(
            "", """{"ok":false,"error":"some_other_conflict"}""", """{"ok":"false","error":"budget_analytics_stale_cursor"}""",
            StaleCursor + " ".repeat(4_096), "[invalid JSON]",
        )
        for (body in otherBodies) {
            response = HestiaResponse(409, body)
            assertEquals(HestiaBudgetFailureKind.Unavailable, fails<HestiaBudgetFailure> {
                api.transactions(access, March, cursor = cursor, limit = 1) { true }
            }.kind)
        }
        response = HestiaResponse(400, StaleCursor)
        assertEquals(HestiaBudgetFailureKind.InvalidRequest, fails<HestiaBudgetFailure> {
            api.transactions(access, March, cursor = cursor, limit = 1) { true }
        }.kind)
        assertEquals(2 + 2 * rejected.size + otherBodies.size, requests.size)
    }

    @Test
    fun withholdsReceiptLinksWithoutTheIssuedAndLiveOwnerMatchingGrant() = runTest {
        val api = HestiaBudgetTransactionsApi(HestiaTransport { page(debit) })
        val missingGrant = listOf(
            access(issuedMatch = false),
            access(liveMatch = false),
            access(canUseReceipts = false),
        )
        for (access in missingGrant) {
            val row = api.transactions(access, March) { true }.transactions.single()
            assertEquals(BigDecimal("12345678901234567890.12345"), row.amount)
            assertNull(row.receipt)
        }
    }

    @Test
    fun retainsRowsWhenTheOptionalReceiptLinkIsInvalid() = runTest {
        val granted = access()
        val unknown = debit.replace("\"DBIT\"", "\"FUTURE\"")
            .replace("\"confirmed\"", "\"future_receipt_status\"")
        var response = page(debit)
        val api = HestiaBudgetTransactionsApi(HestiaTransport { response })

        response = page(unknown)
        val row = api.transactions(granted, March) { true }.transactions.single()
        assertEquals(HestiaBudgetTransactionDirection.Unknown, row.direction)
        assertEquals("Synthetic payee", row.payee)
        assertNull(row.receipt)

        response = page(debit.replace(ReceiptId, "not-a-receipt-id"))
        assertNull(api.transactions(granted, March) { true }.transactions.single().receipt)

        response = page(debit.replace("\"confirmed\"", "\"needs_review\"").replace("\"451.17\"", "\"unknown\""))
        val receipt = requireNotNull(api.transactions(granted, March) { true }.transactions.single().receipt)
        assertEquals(HestiaBudgetTransactionReceiptStatus.NeedsReview, receipt.status)
        assertNull(receipt.total)
    }

    @Test
    fun rejectsInvalidPageEnvelopesAndNonAdvancingContinuations() = runTest {
        val access = access()
        var response = page(debit, cursor = OpaqueCursor, total = 2)
        val api = HestiaBudgetTransactionsApi(HestiaTransport { response })
        val cursor = requireNotNull(api.transactions(access, March, limit = 1) { true }.nextCursor)
        assertEquals(HestiaBudgetFailureKind.InvalidResponse, fails<HestiaBudgetFailure> {
            api.transactions(access, March, cursor = cursor, limit = 1) { true }
        }.kind)

        val badPages = listOf(
            page(debit, period = "2026-04"),
            page(debit, total = 0),
            page(debit, cursor = "", total = 2),
            page(debit, cursor = "x".repeat(8193), total = 2),
            page(debit, cursor = OpaqueCursor, total = 1),
            page(debit.replace("\"12345678901234567890.12345\"", "1.25")),
            HestiaResponse(200, """{"period":"2026-03","filtered_total":0,"transactions":[]}"""),
        )
        for (badPage in badPages) {
            response = badPage
            assertEquals(HestiaBudgetFailureKind.InvalidResponse, fails<HestiaBudgetFailure> {
                api.transactions(access, March, limit = 1) { true }
            }.kind)
        }
    }

    @Test
    fun doesNotReturnLateResultsAndKeepsServerDenialsTyped() = runTest {
        var current = true
        var denial = false
        val client = HestiaBudgetTransactionsApi(HestiaTransport {
            current = false
            if (denial) throw HestiaFailure(HestiaFailureKind.Forbidden)
            page(debit)
        })
        fails<CancellationException> { client.transactions(access(), March) { current } }
        denial = true
        current = true
        fails<CancellationException> { client.transactions(access(), March) { current } }
        assertEquals(HestiaBudgetFailureKind.Forbidden, fails<HestiaBudgetFailure> {
            client.transactions(access(), March) { true }
        }.kind)

        val unauthorized = HestiaBudgetTransactionsApi(HestiaTransport { HestiaResponse(401) })
        assertEquals(HestiaBudgetFailureKind.Unauthorized, fails<HestiaBudgetFailure> {
            unauthorized.transactions(access(), March) { true }
        }.kind)
    }

    private suspend fun assertInvalidRequest(block: suspend () -> Unit) {
        assertEquals(HestiaBudgetFailureKind.InvalidRequest, fails<HestiaBudgetFailure> { block() }.kind)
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

    private companion object {
        const val Actor = "fixture-budget-owner"
        const val Category = "fixture-category"
        const val OpaqueCursor = "synthetic_cursor/+=="
        const val ReceiptId = "add4cf12-b8cd-4ec1-b46c-6318dfadb133"
        const val StaleCursor = """{"ok":false,"error":"budget_analytics_stale_cursor"}"""
        const val InvalidRequest = """{"ok":false,"error":"budget_analytics_invalid_request"}"""
        val March = YearMonth.of(2026, 3)
        val Origin = requireNotNull(HestiaOrigin.parse("https://budget.example.test"))
        const val DeviceBearer = "synthetic-device-token/+=="

        val debit = """
            {"account_id":"fixture-bank-a","entry_reference":"fixture/entry","credit_debit_indicator":"DBIT",
             "amount":"12345678901234567890.12345","currency":"PLN","booking_date":null,"value_date":"2026-03-10",
             "transaction_date":"2026-03-09","remittance_information":["Synthetic reference","","Extra note"],
             "metadata":{"creditor_name":"Synthetic payee","debtor_name":"Synthetic payer"},
             "effective":{"category_id":"$Category","kind":"expense"},
             "receipt":{"receipt_id":"$ReceiptId","shop_name":"Synthetic receipt shop","total":"451.17",
                        "currency":"PLN","status":"confirmed"}}
        """.trimIndent()

        val credit = """
            {"account_id":"fixture-bank-b","entry_reference":"fixture/entry","credit_debit_indicator":"CRDT",
             "amount":"12.34","currency":"PLN","booking_date":"2026-03-09","value_date":"2026-03-07",
             "transaction_date":"2026-03-05","remittance_information":[""],
             "metadata":{"creditor_name":"Synthetic payee","debtor_name":"Synthetic payer"},
             "effective":{"category_id":"$Category","kind":"income"}}
        """.trimIndent()

        fun page(row: String, cursor: String? = null, total: Int = 1, period: String = "2026-03") = HestiaResponse(200, """
            {"period":"$period","transactions":[$row],"filtered_total":$total,
             "next_cursor":${cursor?.let { "\"$it\"" } ?: "null"}}
        """.trimIndent())

        fun access(
            issuedMatch: Boolean = true,
            liveMatch: Boolean = true,
            canUseReceipts: Boolean = true,
        ): HestiaBudgetAccess {
            val session = HestiaSession(Origin, Actor, "synthetic-installation-bearer")
            val authorization = HestiaDeviceAuthorization.decode(session, json("""
                {"user":"$Actor","own_budget":{"permissions":${permissions(liveMatch)},"can_view":true,
                 "can_use_receipts":$canUseReceipts},
                 "delegated_receipts":null}
            """.trimIndent()), budgetReadAdvertised = true)
            val credential = requireNotNull(HestiaDeviceCredential.fromExchange(session, json("""
                {"token":"$DeviceBearer","token_id":"synthetic-slot","owner":"$Actor","actor":"$Actor",
                 "owner_key":"${"b".repeat(43)}","scope":"device","expires_at":"2035-01-02T03:04:05Z",
                 "issued_permissions":${permissions(issuedMatch)}}
            """.trimIndent())))
            return requireNotNull(HestiaBudgetAccess.from(credential, authorization))
        }

        fun permissions(match: Boolean): String =
            if (match) """["budget.view","budget.receipts.view","budget.receipts.match"]"""
            else """["budget.view","budget.receipts.view"]"""

        fun json(body: String): JsonObject = Json.parseToJsonElement(body) as JsonObject
    }
}
