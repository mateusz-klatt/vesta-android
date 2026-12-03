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
    fun keepsOnlyTheExactVersionedDeviceCursorConflictBody() = runBlocking {
        val origin = requireNotNull(HestiaOrigin.parse("https://budget.example.test"))
        val path = "/api/budget/analytics/transactions"
        val cursor = mapOf("cursor" to "fixture-cursor")
        val body = """{"ok":false,"error":"budget_analytics_stale_cursor"}"""
        val client = HttpsHestiaTransport.defaultClient.newBuilder().addInterceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(409)
                .message("Synthetic response")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
        val transport = HttpsHestiaTransport(client)
        val page = HestiaRequest(origin, "GET", path, "fixture-device", query = cursor, contractVersion = "0.60.0")
        val response = transport.execute(page)
        assertEquals(409, response.status)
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
