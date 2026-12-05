package ie.klatt.vesta

import ie.klatt.vesta.ReceiptReviewFixtures.scope
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Test

/** Attach-evidence refusals through the real HTTPS transport, which drops error bodies it does not capture. */
class HestiaReceiptEvidenceTransportTest {
    @Test
    fun attachRefusalsKeepTheirCodesThroughTheHttpsTransport() = runBlocking {
        val cases = listOf(
            409 to """{"error":"budget_receipt_stale_source"}""" to HestiaReceiptInboxFailureKind.LinkStale,
            409 to """{"error":"budget_receipt_conflict"}""" to HestiaReceiptInboxFailureKind.Conflict,
            400 to """{"error":"budget_receipt_contract_version_invalid"}""" to HestiaReceiptInboxFailureKind.UnsupportedContract,
            401 to """{"error":"device_token_revoked"}""" to HestiaReceiptInboxFailureKind.DeviceRevoked,
            404 to """{"error":"budget_receipt_not_found"}""" to HestiaReceiptInboxFailureKind.ReceiptGone,
        )
        for ((reply, kind) in cases) {
            val (status, body) = reply
            val client = HttpsHestiaTransport.defaultClient.newBuilder()
                .addInterceptor { chain ->
                    val request = chain.request()
                    assertEquals(HestiaReceiptAttachEvidencePath, request.url.encodedPath)
                    assertEquals("0.74.0", request.header("X-Hestia-Contract-Version"))
                    Response.Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(status)
                        .message("Synthetic response")
                        .body(body.toResponseBody("application/json".toMediaType()))
                        .build()
                }
                .build()
            val api = HestiaReceiptInboxApi(HttpsHestiaTransport(client))
            val failure = runCatching {
                api.attachEvidence(scope(), HestiaReceiptEvidenceTest.Source, HestiaReceiptEvidenceTest.Target) { true }
            }.exceptionOrNull() as HestiaReceiptInboxFailure
            assertEquals(body, kind, failure.kind)
        }
    }
}
