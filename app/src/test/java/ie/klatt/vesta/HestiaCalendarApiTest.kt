package ie.klatt.vesta

import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class HestiaCalendarApiTest {
    private val origin = checkNotNull(HestiaOrigin.parse("https://hestia.example"))
    private val otherOrigin = checkNotNull(HestiaOrigin.parse("https://other.example.test"))
    private val session = HestiaSession(origin, "viewer", "test-bearer")
    private val viewer = HestiaIdentity.User("viewer", HestiaRole.Viewer)
    private val from = LocalDate.parse("2030-06-03")
    private val to = from.plusDays(30)
    private val zone = ZoneId.of("Europe/Warsaw")

    @Test
    fun advertisedCalendarRequiresCurrentActorsExplicitPermission() = runTest {
        val requests = mutableListOf<HestiaRequest>()
        val responses = ArrayDeque(listOf(
            """{"user":"viewer","installation_permissions":["calendar.view"],"future":true}""",
            """{"user":"viewer","installation_permissions":["ioc.view"]}""",
            """{"user":"another","installation_permissions":["calendar.view"]}""",
            """{"user":null,"installation_permissions":[]}""",
            """{"user":null,"installation_permissions":[false,"calendar.view"]}""",
        ))
        val api = HestiaCalendarApi { request ->
            requests += request
            when (request.path) {
                "/api/auth/features" -> HestiaResponse(200, featureDocument)
                "/api/me/capabilities" -> HestiaResponse(200, responses.removeFirst())
                else -> error("Unexpected route ${request.path}")
            }
        }

        assertTrue(api.isAvailable(origin, viewer, session))
        assertFalse(api.isAvailable(origin, viewer, session))
        assertFalse(api.isAvailable(origin, viewer, session))
        assertTrue(api.isAvailable(origin, HestiaIdentity.AuthenticationOff, null))
        assertFailure(HestiaFailureKind.InvalidResponse) { api.isAvailable(origin, HestiaIdentity.AuthenticationOff, null) }
        assertFalse(api.isAvailable(otherOrigin, viewer, session))
        assertFalse(api.isAvailable(origin, HestiaIdentity.AuthenticationOff, session))
        assertFalse(api.isAvailable(origin, HestiaIdentity.SignInRequired, null))
        assertEquals(10, requests.size)
        assertTrue(requests.filter { it.path == "/api/auth/features" }.all { it.bearerToken == null })
        assertEquals(listOf("test-bearer", "test-bearer", "test-bearer", null, null),
            requests.filter { it.path == "/api/me/capabilities" }.map { it.bearerToken })
    }

    @Test
    fun absentFeatureDoesNotProbeCapabilitiesAndLegacyAdvertisedCalendarUsesKnownRole() = runTest {
        val featureReplies = listOf(
            HestiaResponse(401),
            HestiaResponse(403),
            HestiaResponse(404),
            HestiaResponse(405),
            HestiaResponse(200, """{"auth_contract":2,"features":["capabilities"]}"""),
            HestiaResponse(200, """{"auth_contract":1,"features":["calendar_instances"]}"""),
            HestiaResponse(302),
            HestiaResponse(410),
        )
        for (reply in featureReplies) {
            val api = HestiaCalendarApi { request ->
                assertEquals("/api/auth/features", request.path)
                reply
            }
            assertFalse(api.isAvailable(origin, viewer, session))
        }
        val api = HestiaCalendarApi { request ->
            assertEquals("/api/auth/features", request.path)
            HestiaResponse(200, """{"auth_contract":2,"features":["calendar_instances"]}""")
        }
        assertTrue(api.isAvailable(origin, viewer, session))
        assertFalse(api.isAvailable(origin, viewer.copy(role = HestiaRole.Unknown), session))
        assertTrue(api.isAvailable(origin, HestiaIdentity.AuthenticationOff, null))
    }

    @Test
    fun malformedOrRetryableProbeRepliesFailWhileDefinitiveRefusalsReturnFalse() = runTest {
        val malformedFeatures = listOf(
            HestiaResponse(200, """{"auth_contract":"2","features":["calendar_instances"]}"""),
            HestiaResponse(200, """{"features":["calendar_instances"]}"""),
            HestiaResponse(200, """{"auth_contract":2,"features":[9,"calendar_instances"]}"""),
            HestiaResponse(200, """{"auth_contract":2}"""),
            HestiaResponse(200, "{broken"),
            HestiaResponse(500),
            // A 5xx, including 501, is retryable so an already loaded agenda survives a transient fault.
            HestiaResponse(501),
            HestiaResponse(503),
            HestiaResponse(408),
        )
        for (reply in malformedFeatures) {
            val api = HestiaCalendarApi { reply }
            assertFailure(HestiaFailureKind.InvalidResponse) { api.isAvailable(origin, viewer, session) }
        }

        val malformedCapabilities = listOf(
            HestiaResponse(200, """{"user":"viewer"}"""),
            HestiaResponse(200, """{"user":"viewer","installation_permissions":"calendar.view"}"""),
            HestiaResponse(200, """{"installation_permissions":["calendar.view"]}"""),
            HestiaResponse(200, """{"user":7,"installation_permissions":["calendar.view"]}"""),
            HestiaResponse(200, """{"user":["viewer"],"installation_permissions":["calendar.view"]}"""),
            HestiaResponse(502),
        )
        val definitiveCapabilities = listOf(HestiaResponse(302), HestiaResponse(404), HestiaResponse(410))
        for (reply in malformedCapabilities + definitiveCapabilities) {
            val api = HestiaCalendarApi { request ->
                when (request.path) {
                    "/api/auth/features" -> HestiaResponse(200, featureDocument)
                    "/api/me/capabilities" -> reply
                    else -> error("Unexpected route ${request.path}")
                }
            }
            if (reply in definitiveCapabilities) {
                assertFalse(api.isAvailable(origin, viewer, session))
            } else {
                assertFailure(HestiaFailureKind.InvalidResponse) { api.isAvailable(origin, viewer, session) }
            }
        }
    }

    @Test
    fun agendaUsesTheUnversionedPathAndEncodesOpaqueGroup() = runTest {
        val requests = mutableListOf<HestiaRequest>()
        val api = HestiaCalendarApi { request ->
            requests += request
            HestiaResponse(200, """{"enabled":true,"groups":[],"instances":[],"truncated":false}""")
        }
        val group = "Journée / reports & visits"
        val result = api.agenda(origin, session, from, to, zone, group) as HestiaCalendarResult.Page
        assertTrue(result.agenda.enabled)
        api.agenda(origin, null, from, to, zone, null)

        val first = requests[0]
        assertEquals("GET", first.method)
        assertEquals(session.bearerToken, first.bearerToken)
        val url = first.url()
        assertEquals("/api/calendars/instances", url.encodedPath)
        assertEquals(setOf("from", "to", "tz", "group"), url.queryParameterNames)
        assertEquals(from.toString(), url.queryParameter("from"))
        assertEquals(to.toString(), url.queryParameter("to"))
        assertEquals(zone.id, url.queryParameter("tz"))
        assertEquals(group, url.queryParameter("group"))
        assertNull(requests[1].url().queryParameter("group"))
        assertNull(requests[1].bearerToken)
    }

    @Test
    fun agendaPreservesUnavailableAndDenialsAndRejectsCrossOriginOrMalformedBodies() = runTest {
        val responses = ArrayDeque(listOf(
            HestiaResponse(503, "An intermediary is unavailable"), HestiaResponse(401), HestiaResponse(403),
            HestiaResponse(302), HestiaResponse(400), HestiaResponse(200, "[]"), HestiaResponse(200, "{broken"),
            HestiaResponse(200, "{}"),
        ))
        val api = HestiaCalendarApi { responses.removeFirst() }
        assertEquals(HestiaCalendarResult.Unavailable, api.agenda(origin, session, from, to, zone, null))
        val kinds = listOf(
            HestiaFailureKind.Unauthorized, HestiaFailureKind.Forbidden, HestiaFailureKind.Redirect,
            HestiaFailureKind.InvalidResponse, HestiaFailureKind.InvalidResponse,
            HestiaFailureKind.InvalidResponse, HestiaFailureKind.InvalidResponse,
        )
        for (kind in kinds) {
            val failure = runCatching { api.agenda(origin, session, from, to, zone, null) }.exceptionOrNull() as HestiaFailure
            assertEquals(kind, failure.kind)
        }
        val crossOrigin = runCatching { api.agenda(otherOrigin, session, from, to, zone, null) }
            .exceptionOrNull() as HestiaFailure
        assertEquals(HestiaFailureKind.Unauthorized, crossOrigin.kind)
        assertTrue(responses.isEmpty())
    }

    private suspend fun assertFailure(kind: HestiaFailureKind, block: suspend () -> Unit) {
        try {
            block()
            fail("Expected $kind")
        } catch (failure: HestiaFailure) {
            assertEquals(kind, failure.kind)
        }
    }

    private companion object {
        const val featureDocument = """{"auth_contract":2,"features":["capabilities","calendar_instances","future"],"qr_origin":null}"""
    }
}
