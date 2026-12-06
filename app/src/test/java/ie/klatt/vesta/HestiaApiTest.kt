package ie.klatt.vesta

import java.io.IOException
import javax.net.ssl.SSLHandshakeException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class HestiaApiTest {
    private val origin = requireNotNull(HestiaOrigin.parse("https://hestia.example"))

    @Test
    fun canonicalOriginsAreHttpsAndOriginOnly() {
        assertEquals(origin, HestiaOrigin.parse(" HTTPS://HESTIA.EXAMPLE:443/ "))
        assertEquals("https://hestia.example", origin.address)
        assertEquals("https://[::1]:8443", HestiaOrigin.parse("https://[::1]:8443/")?.address)
        val invalid = listOf(
            "http://hestia.example", "hestia.example", "https://hestia.example/api",
            "https://hestia.example/%2F", "https://hestia.example?", "https://hestia.example#",
            "https://test@hestia.example", "https://hestia.example:0", "https://hestia.example:",
            "https://hestia.example:65536",
        )
        invalid.forEach { assertNull(it, HestiaOrigin.parse(it)) }
    }

    @Test
    fun legacyLoginDiscoveryAndLogoutUseTheExpectedWireContract(): Unit = runBlocking {
        val transport = StubTransport(
            HestiaResponse(200, """{"ok":true,"user":"viewer","token":"fake-session-token","future":{"scope":[]}}"""),
            HestiaResponse(200, """{"user":"viewer","role":"viewer"}"""),
            HestiaResponse(200, """
                {"devices":{},"summary":{"total":0,"confirmed":0,"unknown":0},
                 "globals":{"crib_temp":null,"crib_temp_ts":null,"outdoor_battery_ok":null,
                            "outdoor_humidity":null,"outdoor_temp":null,"outdoor_temp_ts":null},
                 "ir_buttons":[],"klima":{},"klima_state":null,"mode":"home","target_mode":"home",
                 "env_override":null,
                 "rule_vocab":{"trigger_types":[],"state_fields":{},"cmp_ops":[],"frame_action_ops":[],
                               "modes":["home"],"sun_events":[],"presence_events":[],"condition_types":[]}}
            """.trimIndent()),
            HestiaResponse(200, """{"ok":true}"""),
        )
        val api = HestiaApi(transport)

        val session = api.login(origin, "viewer", "fake-password")
        val identity = api.whoami(origin, session)
        val summary = api.discovery(origin, session)
        api.logout(session)

        assertEquals(origin, session.origin)
        assertEquals("viewer", session.user)
        assertFalse(session.toString().contains("fake-session-token"))
        assertEquals(HestiaIdentity.User("viewer", HestiaRole.Viewer), identity)
        assertEquals(HestiaHomeSummary(0, 0, 0, "home"), summary)
        assertEquals(
            listOf("POST /api/login", "GET /api/whoami", "GET /api/discovery", "POST /api/logout"),
            transport.requests.map { "${it.method} ${it.path}" },
        )
        val login = transport.requests.first()
        assertNull(login.bearerToken)
        assertFalse(login.toString().contains("fake-password"))
        assertEquals(
            JsonObject(
                mapOf(
                    "user" to JsonPrimitive("viewer"),
                    "password" to JsonPrimitive("fake-password"),
                    "bearer" to JsonPrimitive(true),
                ),
            ),
            Json.parseToJsonElement(requireNotNull(login.body)),
        )
        transport.requests.drop(1).forEach {
            assertEquals(origin, it.origin)
            assertEquals("fake-session-token", it.bearerToken)
            assertNull(it.body)
        }
    }

    @Test
    fun onlyExplicitNullIdentityMeansAuthenticationOff(): Unit = runBlocking {
        val transport = StubTransport(
            HestiaResponse(200, """{"user":null,"role":null}"""),
            HestiaResponse(200, """{"user":null}"""),
            HestiaResponse(200, """{"user":"demo"}"""),
            HestiaResponse(200, """{"user":"demo","role":"future","extra":{}}"""),
            HestiaResponse(401),
            HestiaResponse(401),
        )
        val api = HestiaApi(transport)
        assertEquals(HestiaIdentity.AuthenticationOff, api.whoami(origin))
        assertEquals(HestiaIdentity.SignInRequired, api.whoami(origin))
        assertEquals(HestiaIdentity.User("demo", HestiaRole.Unknown), api.whoami(origin))
        assertEquals(HestiaIdentity.User("demo", HestiaRole.Unknown), api.whoami(origin))
        assertEquals(HestiaIdentity.SignInRequired, api.whoami(origin))
        assertFailure(HestiaFailureKind.Unauthorized) {
            api.whoami(origin, HestiaSession(origin, "demo", "fake-session-token"))
        }
    }

    @Test
    fun oldOriginSessionCannotSendToANewHostOrPort(): Unit = runBlocking {
        val transport = StubTransport()
        val api = HestiaApi(transport)
        val session = HestiaSession(origin, "demo", "fake-session-token")
        val otherHost = requireNotNull(HestiaOrigin.parse("https://other.example"))
        val otherPort = requireNotNull(HestiaOrigin.parse("https://hestia.example:8443"))

        assertFailure(HestiaFailureKind.Unauthorized) { api.whoami(otherHost, session) }
        assertFailure(HestiaFailureKind.Unauthorized) { api.discovery(otherPort, session) }
        assertTrue(transport.requests.isEmpty())
    }

    @Test
    fun malformedOrMissingRequiredWireValuesAreRejected(): Unit = runBlocking {
        val api = HestiaApi(StubTransport(
            HestiaResponse(200, """{"ok":true,"user":"demo"}"""),
            HestiaResponse(200, """{"ok":true,"user":"demo","token":"fake-token\nextra"}"""),
            HestiaResponse(200, """{"ok":"true","user":"demo","token":"fake-session-token"}"""),
            HestiaResponse(200, """{"ok":true,"user":7,"token":"fake-session-token"}"""),
            HestiaResponse(200, """{"ok":true,"user":"demo","token":7}"""),
            HestiaResponse(200, """{"summary":{"total":"2","unknown":0,"confirmed":2}}"""),
            HestiaResponse(200, "["),
        ))

        assertFailure(HestiaFailureKind.InvalidResponse) { api.login(origin, "demo", "fake-password") }
        assertFailure(HestiaFailureKind.InvalidResponse) { api.login(origin, "demo", "fake-password") }
        assertFailure(HestiaFailureKind.InvalidResponse) { api.login(origin, "demo", "fake-password") }
        assertFailure(HestiaFailureKind.InvalidResponse) { api.login(origin, "demo", "fake-password") }
        assertFailure(HestiaFailureKind.InvalidResponse) { api.login(origin, "demo", "fake-password") }
        assertFailure(HestiaFailureKind.InvalidResponse) { api.discovery(origin) }
        assertFailure(HestiaFailureKind.InvalidResponse) { api.whoami(origin) }
    }

    @Test
    fun networkRedirectIsNotFollowedAndOnlyScopedBearerIsSent(): Unit = runBlocking {
        val response = TestBody()
        val factory = TestCallFactory(302, response)
        val api = HestiaApi(HttpsHestiaTransport(factory))

        assertFailure(HestiaFailureKind.Redirect) {
            api.discovery(origin, HestiaSession(origin, "demo", "fake-session-token"))
        }

        val client = HttpsHestiaTransport.defaultClient
        assertFalse(client.followRedirects)
        assertFalse(client.followSslRedirects)
        assertFalse(client.retryOnConnectionFailure)
        assertEquals(CookieJar.NO_COOKIES, client.cookieJar)
        val request = factory.call.request()
        assertEquals("https://hestia.example/api/discovery", request.url.toString())
        assertEquals("Bearer fake-session-token", request.header("Authorization"))
        assertNull(request.header("X-Hestia-Contract-Version"))
        assertFalse(response.wasRead)
        assertTrue(response.closed)
    }

    @Test
    fun credentialSubmissionWritesJsonWithoutAnAuthorizationHeader(): Unit = runBlocking {
        val response = TestBody(
            """{"ok":true,"user":"demo","token":"fake-session-token"}""".encodeToByteArray(),
        )
        val factory = TestCallFactory(200, response)
        val api = HestiaApi(HttpsHestiaTransport(factory))

        val session = api.login(origin, "demo", "fake-password")

        assertEquals("demo", session.user)
        val request = factory.call.request()
        val requestBody = requireNotNull(request.body)
        val buffer = Buffer()
        requestBody.writeTo(buffer)
        assertEquals("https://hestia.example/api/login", request.url.toString())
        assertEquals("POST", request.method)
        assertEquals("application/json", request.header("Accept"))
        assertEquals("application/json", requestBody.contentType().toString())
        assertTrue(requestBody.isOneShot())
        assertNull(request.header("Authorization"))
        assertEquals(
            Json.parseToJsonElement("""{"user":"demo","password":"fake-password","bearer":true}"""),
            Json.parseToJsonElement(buffer.readUtf8()),
        )
        assertTrue(response.closed)
    }

    @Test
    fun logoutReportsWhetherAQueuedBearerIsDoneRetriedOrDropped(): Unit = runBlocking {
        val session = HestiaSession(origin, "demo", "fake-session-token")
        val done = HestiaLogoutOutcome.Done
        val expected = listOf(
            HestiaResponse(200, """{"ok":true}""") to done,
            HestiaResponse(200, """{"ok":false}""") to done,
            HestiaResponse(200, "{}") to done,
            HestiaResponse(200, "not json") to done,
            HestiaResponse(201) to done,
            HestiaResponse(204) to done,
            HestiaResponse(401) to done,
            HestiaResponse(408) to HestiaLogoutOutcome.Retry(HestiaFailureKind.InvalidResponse),
            HestiaResponse(429) to HestiaLogoutOutcome.Retry(HestiaFailureKind.InvalidResponse),
            HestiaResponse(502) to HestiaLogoutOutcome.Retry(HestiaFailureKind.InvalidResponse),
            HestiaResponse(503) to HestiaLogoutOutcome.Retry(HestiaFailureKind.InvalidResponse),
            HestiaResponse(504) to HestiaLogoutOutcome.Retry(HestiaFailureKind.InvalidResponse),
            HestiaResponse(301) to HestiaLogoutOutcome.Drop(HestiaFailureKind.Redirect),
            HestiaResponse(307) to HestiaLogoutOutcome.Drop(HestiaFailureKind.Redirect),
            HestiaResponse(400) to HestiaLogoutOutcome.Drop(HestiaFailureKind.InvalidResponse),
            HestiaResponse(403) to HestiaLogoutOutcome.Drop(HestiaFailureKind.Forbidden),
            HestiaResponse(404) to HestiaLogoutOutcome.Drop(HestiaFailureKind.InvalidResponse),
            HestiaResponse(409) to HestiaLogoutOutcome.Drop(HestiaFailureKind.InvalidResponse),
            HestiaResponse(500) to HestiaLogoutOutcome.Drop(HestiaFailureKind.InvalidResponse),
            HestiaResponse(501) to HestiaLogoutOutcome.Drop(HestiaFailureKind.InvalidResponse),
            HestiaResponse(505) to HestiaLogoutOutcome.Drop(HestiaFailureKind.InvalidResponse),
        )
        for ((response, outcome) in expected) {
            val api = HestiaApi(HestiaTransport { response })
            assertEquals("HTTP ${response.status}: ${response.body}", outcome, api.logout(session))
        }
        val offline = HestiaApi(HestiaTransport { throw HestiaFailure(HestiaFailureKind.Network) })
        assertEquals(HestiaLogoutOutcome.Retry(HestiaFailureKind.Network), offline.logout(session))
    }

    @Test
    fun logoutOverHttpsRetriesANetworkErrorAndMapsStatuses(): Unit = runBlocking {
        val session = HestiaSession(origin, "demo", "fake-session-token")
        val failing = HestiaApi(HttpsHestiaTransport(TestCallFactory(0, failure = IOException("fixture network failure"))))
        assertEquals(HestiaLogoutOutcome.Retry(HestiaFailureKind.Network), failing.logout(session))
        val withoutOk = HestiaApi(HttpsHestiaTransport(TestCallFactory(200, TestBody("{}".encodeToByteArray()))))
        assertEquals(HestiaLogoutOutcome.Done, withoutOk.logout(session))
        val serverError = HestiaApi(HttpsHestiaTransport(TestCallFactory(500, TestBody())))
        assertEquals(HestiaLogoutOutcome.Drop(HestiaFailureKind.InvalidResponse), serverError.logout(session))
        val limited = HestiaApi(HttpsHestiaTransport(TestCallFactory(429, TestBody())))
        assertEquals(HestiaLogoutOutcome.Retry(HestiaFailureKind.InvalidResponse), limited.logout(session))
    }

    @Test
    fun aCompletedLogoutIsDoneEvenWhenItsBodyCannotBeDecoded(): Unit = runBlocking {
        val session = HestiaSession(origin, "demo", "fake-session-token")
        val oversized = TestBody(ByteArray(2 * 1024 * 1024 + 1) { 'x'.code.toByte() })
        val invalidUtf8 = TestBody(byteArrayOf(0xC3.toByte(), 0x28, 0xFF.toByte()))
        for (body in listOf(oversized, invalidUtf8)) {
            val api = HestiaApi(HttpsHestiaTransport(TestCallFactory(200, body)))
            assertEquals(HestiaLogoutOutcome.Done, api.logout(session))
            assertTrue(body.closed)
        }
    }

    @Test
    fun logoutUsesAnEmptyPostWithTheBoundBearer(): Unit = runBlocking {
        val factory = TestCallFactory(200, TestBody("""{"ok":true}""".encodeToByteArray()))
        val api = HestiaApi(HttpsHestiaTransport(factory))

        api.logout(HestiaSession(origin, "demo", "fake-session-token"))

        val request = factory.call.request()
        assertEquals("https://hestia.example/api/logout", request.url.toString())
        assertEquals("POST", request.method)
        assertEquals("Bearer fake-session-token", request.header("Authorization"))
        val requestBody = requireNotNull(request.body)
        assertEquals(0L, requestBody.contentLength())
        assertTrue(requestBody.isOneShot())
    }

    @Test
    fun tlsFailureIsSanitized(): Unit = runBlocking {
        val factory = TestCallFactory(
            status = 200,
            failure = SSLHandshakeException("synthetic TLS detail for hestia.example"),
        )
        val api = HestiaApi(HttpsHestiaTransport(factory))

        assertFailure(HestiaFailureKind.Network) { api.whoami(origin) }
    }

    @Test
    fun successWithInvalidUtf8IsRejectedAndConnectionIsClosed(): Unit = runBlocking {
        val body = "{\"user\":\"".encodeToByteArray() + byteArrayOf(0xC3.toByte(), 0x28) +
            "\",\"role\":\"viewer\"}".encodeToByteArray()
        val response = TestBody(body)
        val api = HestiaApi(HttpsHestiaTransport(TestCallFactory(200, response)))

        assertFailure(HestiaFailureKind.InvalidResponse) { api.whoami(origin) }
        assertTrue(response.closed)
    }

    @Test
    fun forbiddenResponseDoesNotReadTheServerBody(): Unit = runBlocking {
        val response = TestBody("untrusted server error details".encodeToByteArray())
        val api = HestiaApi(HttpsHestiaTransport(TestCallFactory(403, response)))

        assertFailure(HestiaFailureKind.Forbidden) { api.discovery(origin) }
        assertFalse(response.wasRead)
        assertTrue(response.closed)
    }

    @Test
    fun oversizedResponseIsRejectedAndClosed(): Unit = runBlocking {
        val response = TestBody(ByteArray(3 * 1024 * 1024))
        val api = HestiaApi(HttpsHestiaTransport(TestCallFactory(200, response)))

        assertFailure(HestiaFailureKind.InvalidResponse) { api.discovery(origin) }
        assertTrue(response.closed)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun cancellingSignInCancelsTheCallAndClosesAnUnreadLateResponse() = runTest {
        val factory = TestCallFactory(status = 200, body = null)
        val api = HestiaApi(HttpsHestiaTransport(factory))
        val request = launch { api.login(origin, "demo", "fake-password") }
        runCurrent()
        assertTrue(factory.call.isExecuted())
        assertFalse(factory.call.isCanceled())

        request.cancelAndJoin()
        assertTrue(factory.call.isCanceled())

        val lateResponse = TestBody()
        factory.call.respond(lateResponse)
        assertFalse(lateResponse.wasRead)
        assertTrue(lateResponse.closed)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun overallDeadlineCancelsAQueuedCallEvenWithoutANetworkCallback() = runTest {
        val factory = TestCallFactory(status = 200, body = null)
        val api = HestiaApi(HttpsHestiaTransport(factory))
        val request = async { assertFailure(HestiaFailureKind.Network) { api.whoami(origin) } }
        runCurrent()
        assertTrue(factory.call.isExecuted())
        assertEquals(10_000, HttpsHestiaTransport.defaultClient.callTimeoutMillis)

        advanceTimeBy(9_999)
        assertFalse(factory.call.isCanceled())
        advanceTimeBy(1)
        runCurrent()

        assertTrue(factory.call.isCanceled())
        request.await()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun pacedScenesUseALongerDeadlineAndKeepOneShotTransportPolicy() = runTest {
        val factory = TestCallFactory(status = 200, body = null)
        val api = HestiaApi(HttpsHestiaTransport(factory))
        val request = async {
            assertFailure(HestiaFailureKind.Network) { api.runScene(origin, null, HestiaScene.LightsOff) }
        }
        runCurrent()
        assertTrue(factory.call.isExecuted())
        assertTrue(requireNotNull(factory.call.request().body).isOneShot())

        val client = HttpsHestiaTransport.sceneClient
        assertEquals(60_000, client.callTimeoutMillis)
        assertEquals(60_000, client.readTimeoutMillis)
        assertEquals(10_000, HttpsHestiaTransport.defaultClient.readTimeoutMillis)
        assertFalse(client.followRedirects)
        assertFalse(client.followSslRedirects)
        assertFalse(client.retryOnConnectionFailure)
        assertEquals(CookieJar.NO_COOKIES, client.cookieJar)

        advanceTimeBy(10_000)
        runCurrent()
        assertFalse(factory.call.isCanceled())
        advanceTimeBy(49_999)
        assertFalse(factory.call.isCanceled())
        advanceTimeBy(1)
        runCurrent()
        assertTrue(factory.call.isCanceled())
        request.await()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun queuedIrUsesAnExtendedDeadlineWithoutReplayingTheCommand() = runTest {
        val factory = TestCallFactory(status = 200, body = null)
        val api = HestiaApi(HttpsHestiaTransport(factory))
        val session = HestiaSession(origin, "demo", "fake-session-token")
        val request = async {
            assertFailure(HestiaFailureKind.Network) {
                api.sendIr(origin, session, HestiaIrCommand("fixture-climate.ir", "on_cool_22"))
            }
        }
        runCurrent()
        val httpRequest = factory.call.request()
        assertEquals("https://hestia.example/api/ir", httpRequest.url.toString())
        assertEquals("Bearer fake-session-token", httpRequest.header("Authorization"))
        assertNull(httpRequest.header("X-Hestia-Contract-Version"))
        assertTrue(requireNotNull(httpRequest.body).isOneShot())

        val client = HttpsHestiaTransport.irClient
        assertEquals(125_000, client.callTimeoutMillis)
        assertEquals(125_000, client.readTimeoutMillis)
        assertFalse(client.retryOnConnectionFailure)
        assertFalse(client.followRedirects)
        assertFalse(client.followSslRedirects)
        assertEquals(CookieJar.NO_COOKIES, client.cookieJar)

        advanceTimeBy(124_999)
        assertFalse(factory.call.isCanceled())
        advanceTimeBy(1)
        runCurrent()
        assertTrue(factory.call.isCanceled())
        request.await()
    }

    private suspend fun assertFailure(kind: HestiaFailureKind, block: suspend () -> Unit) {
        try {
            block()
            fail("Expected $kind")
        } catch (failure: HestiaFailure) {
            assertEquals(kind, failure.kind)
            assertEquals(kind.name, failure.message)
            assertNull(failure.cause)
        }
    }

    private class StubTransport(vararg responses: HestiaResponse) : HestiaTransport {
        private val remaining = ArrayDeque(responses.toList())
        val requests = mutableListOf<HestiaRequest>()

        override suspend fun execute(request: HestiaRequest): HestiaResponse {
            requests += request
            return remaining.removeFirst()
        }
    }

    private class TestCallFactory(
        private val status: Int,
        private val body: TestBody? = null,
        private val failure: IOException? = null,
    ) : Call.Factory {
        lateinit var call: TestCall
            private set
        override fun newCall(request: Request): Call = TestCall(request, status, body, failure).also { call = it }
    }

    private class TestCall(
        private val request: Request,
        private val status: Int,
        private val body: TestBody?,
        private val failure: IOException?,
    ) : Call by HttpsHestiaTransport.defaultClient.newCall(request) {
        private var callback: Callback? = null
        private var cancelled = false

        override fun request(): Request = request
        override fun execute(): Response = error("Expected an asynchronous call")
        override fun isExecuted(): Boolean = callback != null
        override fun isCanceled(): Boolean = cancelled
        override fun timeout(): Timeout = Timeout.NONE
        override fun clone(): Call = error("Expected one call")

        override fun cancel() {
            cancelled = true
        }

        override fun enqueue(responseCallback: Callback) {
            callback = responseCallback
            if (failure != null) {
                responseCallback.onFailure(this, failure)
            } else if (body != null) {
                respond(body)
            }
        }

        fun respond(body: TestBody) {
            val response = Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(status)
                .message("Test response")
                .body(body)
                .build()
            checkNotNull(callback).onResponse(this, response)
        }
    }

    private class TestBody(bytes: ByteArray = byteArrayOf()) : ResponseBody() {
        private val length = bytes.size.toLong()
        var closed = false
            private set
        var wasRead = false
            private set

        private val input = object : Source {
            private val data = Buffer().write(bytes)
            override fun timeout(): Timeout = Timeout.NONE
            override fun read(sink: Buffer, byteCount: Long): Long {
                wasRead = true
                return data.read(sink, byteCount)
            }
            override fun close() {
                closed = true
            }
        }.buffer()

        override fun contentType() = null
        override fun contentLength(): Long = length
        override fun source() = input
    }
}
