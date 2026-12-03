package ie.klatt.vesta

import java.io.ByteArrayInputStream
import java.net.URL
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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
            HestiaResponse(200, """{"ok":true,"user":"viewer","token":"fake-session-token"}"""),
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
            HestiaResponse(200, """{"summary":{"total":"2","unknown":0,"confirmed":2}}"""),
            HestiaResponse(200, "["),
        ))

        assertFailure(HestiaFailureKind.InvalidResponse) { api.login(origin, "demo", "fake-password") }
        assertFailure(HestiaFailureKind.InvalidResponse) { api.login(origin, "demo", "fake-password") }
        assertFailure(HestiaFailureKind.InvalidResponse) { api.discovery(origin) }
        assertFailure(HestiaFailureKind.InvalidResponse) { api.whoami(origin) }
    }

    @Test
    fun networkRedirectIsNotFollowedAndOnlyScopedBearerIsSent(): Unit = runBlocking {
        val connection = TestConnection(URL("https://hestia.example/api/discovery"), 302)
        val api = HestiaApi(HttpsHestiaTransport {
            assertEquals(connection.url, it)
            connection
        })

        assertFailure(HestiaFailureKind.Redirect) {
            api.discovery(origin, HestiaSession(origin, "demo", "fake-session-token"))
        }

        assertFalse(connection.instanceFollowRedirects)
        assertEquals("Bearer fake-session-token", connection.getRequestProperty("Authorization"))
        assertNull(connection.getRequestProperty("X-Hestia-Contract-Version"))
        assertFalse(connection.readBody)
        assertTrue(connection.disconnected)
    }

    @Test
    fun oversizedResponseIsRejectedAndClosed(): Unit = runBlocking {
        val connection = TestConnection(URL("https://hestia.example/api/discovery"), 200, ByteArray(3 * 1024 * 1024))
        val api = HestiaApi(HttpsHestiaTransport { connection })

        assertFailure(HestiaFailureKind.InvalidResponse) { api.discovery(origin) }
        assertTrue(connection.disconnected)
    }

    private suspend fun assertFailure(kind: HestiaFailureKind, block: suspend () -> Unit) {
        try {
            block()
            fail("Expected $kind")
        } catch (failure: HestiaFailure) {
            assertEquals(kind, failure.kind)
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

    private class TestConnection(
        url: URL,
        private val status: Int,
        private val body: ByteArray = byteArrayOf(),
    ) : HttpsURLConnection(url) {
        var disconnected = false
            private set
        var readBody = false
            private set

        override fun connect() = Unit
        override fun disconnect() { disconnected = true }
        override fun usingProxy(): Boolean = false
        override fun getResponseCode(): Int = status
        override fun getInputStream(): ByteArrayInputStream {
            readBody = true
            return ByteArrayInputStream(body)
        }
        override fun getCipherSuite(): String = "test"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = emptyArray()
    }
}
