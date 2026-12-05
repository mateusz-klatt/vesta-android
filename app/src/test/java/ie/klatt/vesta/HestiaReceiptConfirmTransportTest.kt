package ie.klatt.vesta

import ie.klatt.vesta.ReceiptReviewFixtures.EntryA
import ie.klatt.vesta.ReceiptReviewFixtures.EntryB
import ie.klatt.vesta.ReceiptReviewFixtures.FirstId
import ie.klatt.vesta.ReceiptReviewFixtures.Fx
import ie.klatt.vesta.ReceiptReviewFixtures.Unsupported
import ie.klatt.vesta.ReceiptReviewFixtures.candidate
import ie.klatt.vesta.ReceiptReviewFixtures.detailReply
import ie.klatt.vesta.ReceiptReviewFixtures.saved
import ie.klatt.vesta.ReceiptReviewFixtures.scope
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The confirm fallback through the real HTTPS transport, which drops most error bodies. */
class HestiaReceiptConfirmTransportTest {
    private val versions = mutableListOf<String?>()

    @Test
    fun anOlderHestiasContractRefusalReachesTheLegacyRetry() = runBlocking {
        val api = HestiaReceiptInboxApi(transport())
        val detail = api.detail(scope(), FirstId) { true }
        val plan = detail.confirmPlan as HestiaReceiptInboxConfirmPlan.Ready
        val plain = detail.candidates.single { it.fx == null }
        val saved = api.confirm(scope(), detail, requireNotNull(detail.confirmation(plan, true)), plain) { true }
        assertEquals(4, saved.version)
        assertEquals(listOf("0.70.0", "0.60.0"), versions)
    }

    @Test
    fun anFxLinkIsNotRetriedOnTheLegacyContract() = runBlocking {
        val api = HestiaReceiptInboxApi(transport())
        val detail = api.detail(scope(), FirstId) { true }
        val plan = detail.confirmPlan as HestiaReceiptInboxConfirmPlan.Ready
        val converted = detail.candidates.single { it.fx != null }
        val failure = runCatching {
            api.confirm(scope(), detail, requireNotNull(detail.confirmation(plan, true)), converted) { true }
        }.exceptionOrNull()
        assertTrue(failure is HestiaReceiptInboxFailure)
        assertEquals(HestiaReceiptInboxFailureKind.LinkStale, (failure as HestiaReceiptInboxFailure).kind)
        assertEquals(listOf("0.70.0"), versions)
    }

    private fun transport(): HestiaTransport {
        val detail = detailReply(candidates = listOf(candidate(EntryA, fx = Fx), candidate(EntryB)))
        val client = HttpsHestiaTransport.defaultClient.newBuilder()
            .addInterceptor { chain ->
                val request = chain.request()
                if (request.url.encodedPath.endsWith("/detail")) {
                    reply(request, detail)
                } else {
                    val version = request.header("X-Hestia-Contract-Version")
                    versions += version
                    reply(request, if (version == "0.70.0") Unsupported else saved())
                }
            }
            .build()
        return HttpsHestiaTransport(client)
    }

    private fun reply(request: Request, response: HestiaResponse): Response = Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(response.status)
        .message("Synthetic response")
        .body(response.body.toResponseBody("application/json; charset=utf-8".toMediaType()))
        .build()
}
