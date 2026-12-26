package ie.klatt.vesta

import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Test

class HestiaBudgetTransactionsTransportTest {
    @Test
    fun keepsErrorBodiesOnlyForVersionedDeviceContinuationRequests() = runBlocking {
        val errors = mapOf(
            409 to """{"ok":false,"error":"budget_analytics_stale_cursor"}""",
            400 to """{"ok":false,"error":"budget_analytics_invalid_request"}""",
        )
        errors.forEach { (status, body) -> checkErrorBodyScope(status, body) }
    }

    @Test
    fun keepsTheMonthsErrorBodyOnlyWhenItsContractVersionMayBeRefused() = runBlocking {
        val body = """{"ok":false,"error":"budget_analytics_contract_version_invalid"}"""
        val month = HestiaRequest(origin, "GET", MonthlyBudgetPath, "fixture-device", contractVersion = "0.111.0")
        assertEquals(body, transport(400, body).execute(month).body)
        listOf(403, 404).forEach { assertEquals("", transport(it, body).execute(month).body) }
        val expired = """{"ok":false,"error":"device_token_expired"}"""
        assertEquals(expired, transport(401, expired).execute(month).body)
        listOf(
            HestiaRequest(origin, "GET", MonthlyBudgetPath, "fixture-device"),
            HestiaRequest(origin, "GET", MonthlyBudgetPath, contractVersion = "0.111.0"),
            HestiaRequest(origin, "GET", "$MonthlyBudgetPath/charts", "fixture-device", contractVersion = "0.111.0"),
        ).forEach { assertEquals("", transport(400, body).execute(it).body) }
    }

    private val origin = requireNotNull(HestiaOrigin.parse("https://budget.example.test"))

    private fun transport(status: Int, body: String): HestiaTransport {
        val client = HttpsHestiaTransport.defaultClient.newBuilder().addInterceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(status)
                .message("Synthetic response")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
        return HttpsHestiaTransport(client)
    }

    private suspend fun checkErrorBodyScope(status: Int, body: String) {
        val path = "/api/budget/analytics/transactions"
        val cursor = mapOf("cursor" to "fixture-cursor")
        val transport = transport(status, body)
        val page = HestiaRequest(origin, "GET", path, "fixture-device", query = cursor, contractVersion = "0.60.0")
        val response = transport.execute(page)
        assertEquals(status, response.status)
        assertEquals(body, response.body)

        val other = listOf(
            HestiaRequest(origin, "GET", path, "fixture-device", contractVersion = "0.60.0"),
            HestiaRequest(origin, "GET", path, "fixture-device", query = cursor),
            HestiaRequest(origin, "GET", path, query = cursor, contractVersion = "0.60.0"),
            HestiaRequest(origin, "GET", "/api/budget/analytics/categories", "fixture-device", query = cursor, contractVersion = "0.60.0"),
        )
        other.forEach { assertEquals("", transport.execute(it).body) }
    }
}
