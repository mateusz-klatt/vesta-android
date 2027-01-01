package ie.klatt.vesta

import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Test

class HestiaReceiptReadTransportTest {
    private val origin = requireNotNull(HestiaOrigin.parse("https://hestia.example.test"))
    private val listPath = "/api/budget/receipts/list"
    private val detailPath = "/api/budget/receipts/detail"
    private val denial = """{"ok":false,"error":"unsupported_contract_version"}"""

    @Test
    fun versionedReceiptReadsKeepTheExactContractRejection() = runBlocking {
        val client = transport { request ->
            assertEquals("0.65.0", request.header("X-Hestia-Contract-Version"))
            assertEquals("Bearer hdt_fixture", request.header("Authorization"))
            reply(request)
        }
        val requests = listOf(
            HestiaRequest(origin, "POST", listPath, "hdt_fixture", body = "{}", contractVersion = "0.65.0"),
            HestiaRequest(origin, "GET", detailPath, "hdt_fixture", contractVersion = "0.65.0"),
            HestiaRequest(origin, "POST", HestiaReceiptTransactionSearchPath, "hdt_fixture", body = "{}", contractVersion = "0.65.0"),
        )
        requests.forEach { request ->
            val response = client.execute(request)
            assertEquals(400, response.status)
            assertEquals(denial, response.body)
        }
    }

    @Test
    fun preservesTheFeatureDisableCodeOnVersionedReceiptReads() = runBlocking {
        val request = HestiaRequest(origin, "GET", detailPath, "hdt_fixture", contractVersion = "0.60.0")
        val disabled = """{"ok":false,"error":"budget_receipts_disabled"}"""
        val response = transport { reply(it, body = disabled, status = 404) }.execute(request)
        assertEquals(404, response.status)
        assertEquals(disabled, response.body)
    }

    @Test
    fun preservesTheCodeOfA404OnlyOnTheBoundedRoutesThatAddAReceipt() = runBlocking {
        val missing = """{"ok":false,"error":"budget_receipt_not_found"}"""
        val client = transport { reply(it, body = missing, status = 404) }
        for (operation in listOf("parse-text", "confirm", "delete")) {
            val path = "/api/budget/receipts/$operation"
            val request = HestiaRequest(origin, "POST", path, "hdt_fixture", body = "{}")
            val response = client.execute(request)
            assertEquals(404, response.status)
            assertEquals(operation, missing, response.body)
            val untrusted = listOf(
                HestiaRequest(origin, "POST", path, body = "{}"),
                HestiaRequest(origin, "POST", path, "hdt_fixture", body = "{}", query = mapOf("id" to "fixture")),
            )
            untrusted.forEach { assertEquals(operation, "", client.execute(it).body) }
            val redirected = transport {
                reply(it.newBuilder().url("https://different.example.test/").build(), body = missing, status = 404)
            }
            assertEquals(operation, "", redirected.execute(request).body)
        }
    }

    @Test
    fun preservesALinkRefusalCodeOnlyForAConfirmConflict() = runBlocking {
        val taken = """{"ok":false,"error":"budget_receipt_tx_already_linked"}"""
        val confirmPath = "/api/budget/receipts/confirm"
        val request = HestiaRequest(origin, "POST", confirmPath, "hdt_fixture", body = "{}")
        val conflict = transport { reply(it, body = taken, status = 409) }.execute(request)
        assertEquals(409, conflict.status)
        assertEquals(taken, conflict.body)
        val untrusted = listOf(
            HestiaRequest(origin, "POST", confirmPath, body = "{}"),
            HestiaRequest(origin, "POST", confirmPath, "hdt_fixture"),
            HestiaRequest(origin, "POST", "/api/budget/receipts/parse-text", "hdt_fixture", body = "{}"),
        )
        val client = transport { reply(it, body = taken, status = 409) }
        untrusted.forEach { assertEquals("", client.execute(it).body) }
    }

    @Test
    fun onlyAVersionedConfirmKeepsTheBodyOfA400() = runBlocking {
        val confirmPath = "/api/budget/receipts/confirm"
        val client = transport { reply(it) }
        val versioned = HestiaRequest(origin, "POST", confirmPath, "hdt_fixture", body = "{}", contractVersion = "0.70.0")
        assertEquals(denial, client.execute(versioned).body)
        // The Add-receipt confirm sends no contract version and keeps master's behaviour.
        val unversioned = client.execute(HestiaRequest(origin, "POST", confirmPath, "hdt_fixture", body = "{}"))
        assertEquals(400, unversioned.status)
        assertEquals("", unversioned.body)
    }

    @Test
    fun ofTheVersionedConfirmsOnlyTheSearchedLinkKeepsTheBodyOfA404() = runBlocking {
        val confirmPath = "/api/budget/receipts/confirm"
        val missing = """{"ok":false,"error":"budget_receipt_not_found"}"""
        val client = transport { reply(it, body = missing, status = 404) }
        val linked = HestiaRequest(origin, "POST", confirmPath, "hdt_fixture", body = "{}", contractVersion = "0.71.0")
        assertEquals(missing, client.execute(linked).body)
        val candidate = HestiaRequest(origin, "POST", confirmPath, "hdt_fixture", body = "{}", contractVersion = "0.70.0")
        assertEquals("", client.execute(candidate).body)
        val search = HestiaRequest(
            origin, "POST", HestiaReceiptTransactionSearchPath, "hdt_fixture", body = "{}", contractVersion = "0.71.0",
        )
        assertEquals(missing, client.execute(search).body)
    }

    @Test
    fun otherRequestsKeepTheirStatusWithoutReadingTheDenialBody() = runBlocking {
        val client = transport { reply(it) }
        val requests = listOf(
            HestiaRequest(origin, "GET", listPath, "hdt_fixture", contractVersion = "0.65.0"),
            HestiaRequest(origin, "GET", detailPath, "hdt_fixture"),
            HestiaRequest(origin, "GET", detailPath, contractVersion = "0.65.0"),
            HestiaRequest(origin, "GET", "/api/me/capabilities", "hdt_fixture", contractVersion = "0.65.0"),
        )
        requests.forEach { request ->
            val response = client.execute(request)
            assertEquals(400, response.status)
            assertEquals("", response.body)
        }
    }

    @Test
    fun mismatchedNonJsonAndOversizedRepliesCannotTriggerFallback() = runBlocking {
        val request = HestiaRequest(origin, "GET", detailPath, "hdt_fixture", contractVersion = "0.65.0")
        val clients = listOf(
            transport { reply(it.newBuilder().url("https://elsewhere.example.test/").build()) },
            transport { reply(it, contentType = "text/plain") },
            transport { reply(it, body = " ".repeat(HestiaDeviceRevocationDenialMaxBytes) + denial) },
            transport { reply(it, status = 403) },
        )
        clients.forEach { assertEquals("", it.execute(request).body) }
        val expired = """{"ok":false,"error":"device_token_expired"}"""
        assertEquals(expired, transport { reply(it, status = 401, body = expired) }.execute(request).body)
    }

    @Test
    fun keepsTheLargerResponseBoundSpecificToAuthenticatedMonthlyBudget() = runBlocking {
        val monthlyPath = "/api/budget/analytics/monthly-budget"
        val budget = HestiaRequest(origin, "GET", monthlyPath, "fixture-device")
        val large = " ".repeat(2 * 1024 * 1024) + "{}"
        val client = transport { reply(it, body = large, status = 200) }
        assertEquals(large.length, client.execute(budget).body.length)
        val unrelated = HestiaRequest(origin, "GET", "/api/discovery", "fixture-device")
        val failure = runCatching { client.execute(unrelated) }.exceptionOrNull() as HestiaFailure
        assertEquals(HestiaFailureKind.InvalidResponse, failure.kind)

        val tooLarge = transport { reply(it, body = " ".repeat(4 * 1024 * 1024) + "{}", status = 200) }
        val budgetFailure = runCatching { tooLarge.execute(budget) }.exceptionOrNull() as HestiaFailure
        assertEquals(HestiaFailureKind.InvalidResponse, budgetFailure.kind)
    }

    private fun transport(response: (Request) -> Response): HestiaTransport {
        val client = HttpsHestiaTransport.defaultClient.newBuilder()
            .addInterceptor { response(it.request()) }
            .build()
        return HttpsHestiaTransport(client)
    }

    private fun reply(
        request: Request,
        body: String = denial,
        contentType: String = "application/json; charset=utf-8",
        status: Int = 400,
    ): Response = Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(status)
        .message("Synthetic response")
        .body(body.toResponseBody(contentType.toMediaType()))
        .build()
}
