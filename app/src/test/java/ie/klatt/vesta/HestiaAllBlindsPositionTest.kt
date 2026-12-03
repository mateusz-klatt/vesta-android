package ie.klatt.vesta

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HestiaAllBlindsPositionTest {
    @Test
    fun averagesPerceptualPositionsAcrossRoomsAndIgnoresUnreportedLevels() {
        val mixed = summary("""
            {
                "devices": {
                    "7":{"type":"blind","level":0,"room":"Study"},
                    "8":{"type":"blind","level":99,"room":"Kitchen"},
                    "9":{"type":"blind","level":null},
                    "10":{"type":"light","level":99},
                    "11":{"type":"blind","level":"99"},
                    "12":{"type":"blind","level":100},
                    "unknown":{"type":"blind","level":99}
                }
            }
        """.trimIndent())

        val halfPercent = summary("""{"devices":{"7":{"type":"blind","level":0},"8":{"type":"blind","level":10}}}""")
        assertEquals(50, mixed.averageBlindPercent())
        assertEquals(1, halfPercent.averageBlindPercent())
        assertNull(summary("""{"devices":{"7":{"type":"blind","level":null}}}""").averageBlindPercent())
    }

    @Test
    fun sendsAnIntegerSceneValueWithTheScopedSessionAndRejectsOutOfRangeValues() = runTest {
        val origin = requireNotNull(HestiaOrigin.parse("https://hestia.example"))
        val other = requireNotNull(HestiaOrigin.parse("https://other.example"))
        val session = HestiaSession(origin, "operator", "fake-session-token")
        val requests = mutableListOf<HestiaRequest>()
        val api = HestiaApi(HestiaTransport {
            requests += it
            HestiaResponse(200, """{"ok":true,"sent":2,"total":2}""")
        })

        for (value in listOf(-1, 100)) {
            val failure = runCatching { api.setAllBlindsPosition(origin, session, value) }.exceptionOrNull()
            assertTrue(failure is IllegalArgumentException)
        }
        val failure = runCatching { api.setAllBlindsPosition(other, session, 64) }.exceptionOrNull() as HestiaFailure
        assertEquals(HestiaFailureKind.Unauthorized, failure.kind)
        assertTrue(requests.isEmpty())

        val valid = listOf(0, 64, 99)
        for (value in valid) api.setAllBlindsPosition(origin, session, value)
        assertEquals(valid.size, requests.size)
        for ((request, value) in requests.zip(valid)) {
            assertEquals("POST", request.method)
            assertEquals("/api/scene", request.path)
            assertEquals(origin, request.origin)
            assertEquals("fake-session-token", request.bearerToken)
            assertEquals(
                Json.parseToJsonElement("""{"op":"blinds_set","value":$value}"""),
                Json.parseToJsonElement(requireNotNull(request.body)),
            )
        }
    }

    private fun summary(body: String): HestiaHomeSummary {
        val rooms = Json.parseToJsonElement(body).jsonObject.hestiaRooms()
        return HestiaHomeSummary(total = 0, confirmed = 0, unknown = 0, mode = null, rooms = rooms)
    }
}
