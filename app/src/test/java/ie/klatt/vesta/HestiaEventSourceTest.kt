package ie.klatt.vesta

import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HestiaEventSourceTest {
    private val origin = requireNotNull(HestiaOrigin.parse("https://hestia.example"))

    @Test
    fun usesTheUnversionedBearerStreamAndCancelsTheCallWithItsCollector() = runTest {
        val factory = TestFactory()
        val job = launch { HttpsHestiaEventSource(factory).updates(origin, "fake-session-token").collect() }
        runCurrent()
        val request = factory.call.request()
        assertEquals("GET", request.method)
        assertEquals("https://hestia.example/api/events", request.url.toString())
        assertEquals("text/event-stream", request.header("Accept"))
        assertEquals("Bearer fake-session-token", request.header("Authorization"))
        assertNull(request.header("Cookie"))
        assertNull(request.header("X-Hestia-Contract-Version"))
        assertFalse(factory.call.isCanceled())
        job.cancel()
        runCurrent()
        assertTrue(factory.call.isCanceled())
    }

    @Test
    fun deliversAnInvalidationWithoutAUserSessionAndClosesAtEof() = runTest {
        val factory = TestFactory()
        var updates = 0
        val job = launch {
            HttpsHestiaEventSource(factory).updates(origin, null).collect { updates++ }
        }
        runCurrent()
        assertNull(factory.call.request().header("Authorization"))
        factory.call.respond(200, "text/event-stream", ":keepalive\n\ndata: {\"name\":\"future-field\"}\n\n")
        runCurrent()
        assertTrue(updates > 0)
        assertTrue(job.isCompleted)
    }

    @Test
    fun namesEveryDeviceWhoseStateChangedEvenIfTheEventsComeTogether() = runTest {
        val factory = TestFactory()
        val updates = mutableListOf<Set<String>>()
        val job = launch { HttpsHestiaEventSource(factory).updates(origin, null).collect { updates += it } }
        runCurrent()
        val events = listOf(
            """{"type":"state","node":7,"fields":{"switch":true}}""",
            """{"type":"activity","node":8,"ts":1.5}""",
            """{"type":"state","node":9,"fields":{"level":20}}""",
            """{"type":"discovery_changed"}""",
        )
        factory.call.respond(200, "text/event-stream", events.joinToString("") { "data: $it\n\n" })
        runCurrent()
        // The whole stream was read before the collector ran, so its few updates stand for all of it.
        assertEquals(listOf("7", "9"), updates.flatten())
        assertTrue(job.isCompleted)
    }

    @Test
    fun onlyAStateEventWithANumericNodeNamesADevice() {
        assertEquals("7", changedDevice("""{"type":"state","node":7,"fields":{}}"""))
        for (other in listOf(
            """{"type":"activity","node":7}""",
            """{"type":["state"],"node":7}""",
            """{"type":"state","fields":{}}""",
            """{"type":"state","node":"7"}""",
            """{"type":"state","node":7.5}""",
            """{"type":"state","node":null}""",
            "[7]", "ping", "{", "",
        )) {
            assertNull(other, changedDevice(other))
        }
    }

    @Test
    fun understandsAnUnavailableStreamWithoutParsingAnErrorBody() = runTest {
        val statuses = mapOf(
            302 to HestiaFailureKind.Redirect,
            401 to HestiaFailureKind.Unauthorized,
            403 to HestiaFailureKind.Forbidden,
            429 to HestiaFailureKind.InvalidResponse,
            200 to HestiaFailureKind.InvalidResponse,
        )
        for ((status, expected) in statuses) {
            val factory = TestFactory()
            var actual: HestiaFailureKind? = null
            val job = launch {
                try {
                    HttpsHestiaEventSource(factory).updates(origin, null).collect()
                } catch (failure: HestiaFailure) {
                    actual = failure.kind
                }
            }
            runCurrent()
            factory.call.respond(status, "application/json", "{}")
            runCurrent()
            assertEquals(expected, actual)
            assertTrue(job.isCompleted)
        }
    }

    @Test
    fun mapsAnIoFailureToAnUnavailableNetwork() = runTest {
        val factory = TestFactory()
        var actual: HestiaFailureKind? = null
        val job = launch {
            try {
                HttpsHestiaEventSource(factory).updates(origin, null).collect()
            } catch (failure: HestiaFailure) {
                actual = failure.kind
            }
        }
        runCurrent()
        factory.call.fail()
        runCurrent()
        assertEquals(HestiaFailureKind.Network, actual)
        assertTrue(job.isCompleted)
    }

    private class TestFactory : Call.Factory {
        lateinit var call: TestCall
        override fun newCall(request: Request): Call = TestCall(request).also { call = it }
    }

    private class TestCall(
        private val request: Request,
    ) : Call by HttpsHestiaTransport.defaultClient.newCall(request) {
        private lateinit var callback: Callback
        private var cancelled = false

        override fun enqueue(responseCallback: Callback) {
            callback = responseCallback
        }

        override fun cancel() {
            cancelled = true
        }

        override fun isCanceled(): Boolean = cancelled

        fun respond(status: Int, type: String, payload: String) {
            callback.onResponse(
                this,
                Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(status)
                    .message("Test response")
                    .body(payload.toResponseBody(type.toMediaType()))
                    .build(),
            )
        }

        fun fail() {
            callback.onFailure(this, IOException("Unavailable"))
        }
    }
}
