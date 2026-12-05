package ie.klatt.vesta

import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class HestiaQrLoginApiTest {
    private val origin = requireNotNull(HestiaOrigin.parse("https://hestia.example:8443"))
    private val otherOrigin = requireNotNull(HestiaOrigin.parse("https://hestia.example:10443"))
    private val fakeCode = "A".repeat(19)
    private val success = HestiaResponse(200, """{"ok":true,"user":"owner","token":"fake-session-token"}""")
    private val rateLimitBody = """{"error":{"code":"qr_rate_limited"}}"""

    @Test
    fun featuresAdvertiseQrLoginOnlyForModernWellFormedReplies() = runBlocking {
        val cases = listOf(
            HestiaResponse(200, """{"auth_contract":2,"features":["capabilities","qr_login"],"qr_origin":"https://HESTIA.example:8443"}""")
                to HestiaQrLoginFeatures(true, origin),
            HestiaResponse(200, """{"auth_contract":3,"features":["qr_login","future_feature"],"qr_origin":null}""")
                to HestiaQrLoginFeatures(true, null),
            HestiaResponse(200, """{"auth_contract":2,"features":["capabilities"],"qr_origin":null}""")
                to HestiaQrLoginFeatures(false, null),
            HestiaResponse(200, """{"auth_contract":2,"features":["qr_login"],"qr_origin":"https://hestia.example/path"}""")
                to HestiaQrLoginFeatures(true, null),
            HestiaResponse(200, """{"auth_contract":2,"features":["qr_login"],"qr_origin":"http://hestia.example"}""")
                to HestiaQrLoginFeatures(true, null),
            HestiaResponse(200, """{"auth_contract":1,"features":["qr_login"],"qr_origin":null}""")
                to HestiaQrLoginFeatures.Unsupported,
            HestiaResponse(200, """{"auth_contract":"2","features":["qr_login"],"qr_origin":null}""")
                to HestiaQrLoginFeatures.Unsupported,
            HestiaResponse(200, """{"features":["qr_login"],"qr_origin":null}""") to HestiaQrLoginFeatures.Unsupported,
            HestiaResponse(200, """{"auth_contract":2,"features":false,"qr_origin":null}""")
                to HestiaQrLoginFeatures.Unsupported,
            HestiaResponse(200, """{"auth_contract":2,"features":["qr_login",1],"qr_origin":null}""")
                to HestiaQrLoginFeatures.Unsupported,
            HestiaResponse(200, """{"auth_contract":2,"features":["qr_login"]}""") to HestiaQrLoginFeatures.Unsupported,
            HestiaResponse(200, """{"auth_contract":2,"features":["qr_login"],"qr_origin":7}""")
                to HestiaQrLoginFeatures.Unsupported,
            HestiaResponse(200, "not json") to HestiaQrLoginFeatures.Unsupported,
            HestiaResponse(401) to HestiaQrLoginFeatures.Unsupported,
            HestiaResponse(404) to HestiaQrLoginFeatures.Unsupported,
            HestiaResponse(500) to HestiaQrLoginFeatures.Unsupported,
        )
        cases.forEach { (reply, expected) ->
            val requests = mutableListOf<HestiaRequest>()
            val api = qrApi(HestiaTransport { requests += it; reply })
            assertEquals(reply.body, expected, api.features(origin))
            val request = requests.single()
            assertEquals("GET", request.method)
            assertEquals("/api/auth/features", request.path)
            assertNull(request.bearerToken)
        }
    }

    @Test
    fun featuresProbeNetworkFailuresEscape() = runBlocking {
        val api = qrApi(HestiaTransport { throw HestiaFailure(HestiaFailureKind.Network) })
        val failure = runCatching { api.features(origin) }.exceptionOrNull() as HestiaFailure
        assertEquals(HestiaFailureKind.Network, failure.kind)
    }

    @Test
    fun redeemPostsOnlyTheOriginAndCodeWithoutCredentials() = runBlocking {
        val requests = mutableListOf<HestiaRequest>()
        val api = qrApi(HestiaTransport { requests += it; success })

        val session = api.redeem(origin, fakeCode)

        assertEquals(origin, session.origin)
        assertEquals("owner", session.user)
        assertEquals("fake-session-token", session.bearerToken)
        val request = requests.single()
        assertEquals(origin, request.origin)
        assertEquals("POST", request.method)
        assertEquals("/api/auth/qr-redeem", request.path)
        assertNull(request.bearerToken)
        assertTrue(request.query.isEmpty())
        val body = Json.parseToJsonElement(requireNotNull(request.body)) as JsonObject
        assertEquals(setOf("origin", "code"), body.keys)
        assertEquals("https://hestia.example:8443", body.getValue("origin").jsonPrimitive.content)
        assertEquals(fakeCode, body.getValue("code").jsonPrimitive.content)
    }

    @Test
    fun redeemMapsSanitizedErrors() = runBlocking {
        fun error(code: String) = """{"error":{"code":"$code","detail":"fake-redacted-value"}}"""
        val cases = listOf(
            HestiaResponse(400, error("qr_auth_ambiguous")) to HestiaQrLoginError.AmbiguousAuth,
            HestiaResponse(400, error("qr_origin_mismatch")) to HestiaQrLoginError.OriginMismatch,
            HestiaResponse(400, error("qr_invalid_request")) to HestiaQrLoginError.Failed,
            HestiaResponse(400, error("unexpected-echo")) to HestiaQrLoginError.Failed,
            HestiaResponse(400, "") to HestiaQrLoginError.Failed,
            HestiaResponse(400, """{"error":"qr_origin_mismatch"}""") to HestiaQrLoginError.Failed,
            HestiaResponse(400, """{"error":{"code":7}}""") to HestiaQrLoginError.Failed,
            HestiaResponse(400, "[]") to HestiaQrLoginError.Failed,
            HestiaResponse(401, error("qr_code_invalid")) to HestiaQrLoginError.InvalidCode,
            HestiaResponse(401, error("native_session_required")) to HestiaQrLoginError.Failed,
            HestiaResponse(408, error("request_timeout")) to HestiaQrLoginError.Failed,
            HestiaResponse(411, error("length_required")) to HestiaQrLoginError.Failed,
            HestiaResponse(413, error("request_too_large")) to HestiaQrLoginError.Failed,
            HestiaResponse(415, error("unsupported_media_type")) to HestiaQrLoginError.Failed,
            HestiaResponse(429, error("qr_rate_limited")) to HestiaQrLoginError.RateLimited(null),
            HestiaResponse(503, error("auth_origin_unavailable")) to HestiaQrLoginError.OriginUnavailable,
            HestiaResponse(503, error("auth_bridge_incompatible")) to HestiaQrLoginError.OriginUnavailable,
            HestiaResponse(302) to HestiaQrLoginError.Failed,
            HestiaResponse(500, error("qr_code_invalid")) to HestiaQrLoginError.Failed,
            HestiaResponse(200, "{}") to HestiaQrLoginError.Failed,
            HestiaResponse(200, "not json") to HestiaQrLoginError.Failed,
            HestiaResponse(200, "[]") to HestiaQrLoginError.Failed,
            HestiaResponse(200, """{"ok":"true","user":"owner","token":"fake-session-token"}""") to HestiaQrLoginError.Failed,
            HestiaResponse(200, """{"ok":true,"user":7,"token":"fake-session-token"}""") to HestiaQrLoginError.Failed,
            HestiaResponse(200, """{"ok":false,"user":"owner","token":"fake-session-token"}""") to HestiaQrLoginError.InvalidCode,
            HestiaResponse(200, """{"ok":true,"user":"","token":"fake-session-token"}""") to HestiaQrLoginError.InvalidCode,
            HestiaResponse(200, """{"ok":true,"user":"owner","token":""}""") to HestiaQrLoginError.InvalidCode,
            HestiaResponse(200, """{"ok":true,"user":" ","token":"fake-session-token"}""") to HestiaQrLoginError.Failed,
            HestiaResponse(200, """{"ok":true,"user":"owner","token":"fake token"}""") to HestiaQrLoginError.Failed,
        )
        cases.forEach { (reply, expected) ->
            val api = qrApi(HestiaTransport { reply })
            assertRedeemFails(api, origin, expected, "${reply.status} ${reply.body}")
        }
        val offline = qrApi(HestiaTransport { throw HestiaFailure(HestiaFailureKind.Network) })
        assertRedeemFails(offline, origin, HestiaQrLoginError.Failed)
    }

    @Test
    fun redeemRejectsASuccessThatEchoesTheCode() = runBlocking {
        val wide = fakeCode.map { (it.code - 'A'.code + 'Ａ'.code).toChar() }.joinToString("")
        val echoes = listOf(
            """{"ok":true,"user":"$fakeCode","token":"fake-session-token"}""",
            """{"ok":true,"user":"owner-${fakeCode.lowercase()}","token":"fake-session-token"}""",
            """{"ok":true,"user":"$wide","token":"fake-session-token"}""",
            """{"ok":true,"user":"owner","token":"fake.$fakeCode"}""",
        )
        echoes.forEach { body ->
            assertRedeemFails(qrApi(HestiaTransport { HestiaResponse(200, body) }), origin, HestiaQrLoginError.Failed, body)
        }
    }

    @Test
    fun redeemRejectsInsecureOrNonCanonicalOriginsBeforeSendingTheCode() = runBlocking {
        val requests = mutableListOf<HestiaRequest>()
        val api = qrApi(HestiaTransport { requests += it; success })
        val loopback = requireNotNull(HestiaOrigin.parse("http://localhost:8080", allowLoopbackHttp = true))
        // Hestia cannot bind a code to an origin longer than 45 bytes.
        val nonCanonical = requireNotNull(HestiaOrigin.parse("https://" + "a".repeat(40) + ".example"))
        listOf(loopback, nonCanonical).forEach { assertRedeemFails(api, it, HestiaQrLoginError.OriginMismatch) }
        assertTrue(requests.isEmpty())
    }

    @Test
    fun redeemStopsWhenCancelled() = runBlocking {
        val requests = mutableListOf<HestiaRequest>()
        val api = qrApi(HestiaTransport { requests += it; success })
        val cancelled = Job().apply { cancel() }
        val failure = runCatching { withContext(cancelled) { api.redeem(origin, fakeCode) } }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertTrue(requests.isEmpty())
    }

    @Test
    fun redeemHonorsRetryAfterSecondsAndHttpDatesWithoutResending() = runBlocking {
        val replies = ArrayDeque(listOf(
            HestiaResponse(429, rateLimitBody, "30"),
            HestiaResponse(429, rateLimitBody, "Thu, 01 Jan 1970 00:00:45 GMT"),
            HestiaResponse(429, rateLimitBody, "Thursday, 01-Jan-70 00:01:00 GMT"),
            HestiaResponse(429, rateLimitBody, "Thu Jan  1 00:01:15 1970"),
            success,
        ))
        val requests = mutableListOf<HestiaRequest>()
        val clock = TestClock()
        val api = clock.api { request ->
            requests += request
            if (request.origin == otherOrigin) success else replies.removeFirst()
        }
        fun sent() = requests.count { it.origin == origin }

        assertRedeemFails(api, origin, HestiaQrLoginError.RateLimited(30.0))
        clock.advance(10)
        assertRedeemFails(api, origin, HestiaQrLoginError.RateLimited(20.0))
        assertEquals(1, sent())
        api.redeem(otherOrigin, fakeCode)

        clock.advance(20)
        assertRedeemFails(api, origin, HestiaQrLoginError.RateLimited(15.0))
        assertRedeemFails(api, origin, HestiaQrLoginError.RateLimited(15.0))
        assertEquals(2, sent())
        clock.advance(15)
        assertRedeemFails(api, origin, HestiaQrLoginError.RateLimited(15.0))
        clock.advance(15)
        assertRedeemFails(api, origin, HestiaQrLoginError.RateLimited(15.0))
        clock.advance(15)
        api.redeem(origin, fakeCode)
        assertEquals(5, sent())
    }

    @Test
    fun aShorterConcurrentRetryAfterCannotShortenTheCooldown() = runBlocking {
        val clock = TestClock()
        val first = CompletableDeferred<HestiaResponse>()
        val second = CompletableDeferred<HestiaResponse>()
        val replies = ArrayDeque(listOf(first, second))
        val api = clock.api { replies.removeFirst().await() }
        val attempts = List(2) { async(start = CoroutineStart.UNDISPATCHED) { runCatching { api.redeem(origin, fakeCode) } } }
        first.complete(HestiaResponse(429, rateLimitBody, "60"))
        second.complete(HestiaResponse(429, rateLimitBody, "5"))
        val errors = attempts.awaitAll().map { (it.exceptionOrNull() as HestiaQrLoginFailure).error }
        assertEquals(listOf(HestiaQrLoginError.RateLimited(60.0), HestiaQrLoginError.RateLimited(5.0)), errors)
        clock.advance(10)
        assertRedeemFails(api, origin, HestiaQrLoginError.RateLimited(50.0))
    }

    @Test
    fun redeemClampsOversizedRetryAfterToFifteenMinutes() = runBlocking {
        val headers = listOf(
            "18446744073709551615",
            "18446744073709551616",
            "1760000000",
            "1760000000000",
            "Fri, 31 Dec 9999 23:59:59 GMT",
        )
        val replies = ArrayDeque(headers.flatMap { listOf(HestiaResponse(429, rateLimitBody, it), success) })
        var sent = 0
        val clock = TestClock()
        val api = clock.api { sent++; replies.removeFirst() }
        headers.forEachIndexed { index, header ->
            assertRedeemFails(api, origin, HestiaQrLoginError.RateLimited(900.0), header)
            clock.advance(899)
            assertRedeemFails(api, origin, HestiaQrLoginError.RateLimited(1.0), header)
            assertEquals(header, 2 * index + 1, sent)
            clock.advance(1)
            api.redeem(origin, fakeCode)
        }
    }

    @Test
    fun redeemTreatsInvalidOrZeroRetryAfterAsNoCooldown() = runBlocking {
        val cases = listOf(
            "Mon, 30 Feb 1970 00:00:30 GMT" to null,
            "Fri, 01 Jan 1970 00:00:30 GMT" to null,
            "Thu, 01 Jan 1970 00:00:30 GMT trailing" to null,
            "0" to 0.0,
            "-1" to null,
            "soon" to null,
            "  " to null,
        )
        val replies = ArrayDeque(cases.map { HestiaResponse(429, rateLimitBody, it.first) } + success)
        var sent = 0
        val api = TestClock().api { sent++; replies.removeFirst() }
        cases.forEach { (header, delay) ->
            assertRedeemFails(api, origin, HestiaQrLoginError.RateLimited(delay), header)
        }
        api.redeem(origin, fakeCode)
        assertEquals(cases.size + 1, sent)
    }

    @Test
    fun retryAfterDatesInThePastMeanNoDelay() {
        val now = Instant.parse("2026-01-01T00:00:00Z")
        assertEquals(0.0, HestiaQrLoginApi.retryAfter("Thu, 01 Jan 1970 00:00:00 GMT", now))
        assertEquals(30.0, HestiaQrLoginApi.retryAfter("Thursday, 01-Jan-26 00:00:30 GMT", now))
        assertEquals(12.0, HestiaQrLoginApi.retryAfter(" 12\t", now))
        assertNull(HestiaQrLoginApi.retryAfter(null, now))
    }

    @Test
    fun transportKeepsOnlyRedeemErrorCodesRetryAfterAndNoStore() = runBlocking {
        val seen = mutableListOf<Request>()
        var status = 401
        val client = HttpsHestiaTransport.defaultClient.newBuilder()
            .addInterceptor { chain ->
                val request = chain.request()
                seen += request
                Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(status)
                    .message("Synthetic response")
                    .header("Retry-After", "30")
                    .body("""{"error":{"code":"qr_code_invalid"}}""".toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val transport = HttpsHestiaTransport(client)
        val redeem = HestiaRequest(origin, "POST", HestiaQrRedeemPath, body = """{"origin":"x","code":"y"}""")

        val invalid = transport.execute(redeem)
        assertEquals("""{"error":{"code":"qr_code_invalid"}}""", invalid.body)
        assertNull(invalid.retryAfter)
        val sent = seen.single()
        assertEquals("no-store", sent.header("Cache-Control"))
        assertNull(sent.header("Authorization"))
        assertNull(sent.header("Cookie"))
        assertEquals("application/json", sent.body?.contentType().toString())
        val buffer = Buffer().also { requireNotNull(sent.body).writeTo(it) }
        assertEquals("""{"origin":"x","code":"y"}""", buffer.readUtf8())

        status = 429
        val limited = transport.execute(redeem)
        assertEquals("30", limited.retryAfter)
        assertEquals("", limited.body)

        status = 401
        val authenticated = HestiaRequest(origin, "POST", HestiaQrRedeemPath, "fake-session-token", body = "{}")
        assertEquals("", transport.execute(authenticated).body)
    }

    private suspend fun assertRedeemFails(
        api: HestiaQrLoginApi,
        target: HestiaOrigin,
        expected: HestiaQrLoginError,
        message: String = expected.toString(),
    ) {
        try {
            api.redeem(target, fakeCode)
            fail("Expected QR redeem to fail: $message")
        } catch (failure: HestiaQrLoginFailure) {
            assertEquals(message, expected, failure.error)
            assertFalse(failure.message.orEmpty().contains("fake-redacted-value"))
            assertFalse(failure.message.orEmpty().contains(fakeCode))
        }
    }

    private fun qrApi(transport: HestiaTransport) = HestiaQrLoginApi(transport, monotonicNanos = { 0L })

    private class TestClock {
        private var elapsedSeconds = 0L

        fun advance(seconds: Long) {
            elapsedSeconds += seconds
        }

        fun api(reply: suspend (HestiaRequest) -> HestiaResponse) = HestiaQrLoginApi(
            HestiaTransport { reply(it) },
            now = { Instant.ofEpochSecond(elapsedSeconds) },
            monotonicNanos = { elapsedSeconds * 1_000_000_000L },
        )
    }
}
