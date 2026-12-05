package ie.klatt.vesta

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HestiaOriginTest {
    @Test
    fun loopbackHttpIsAcceptedOnlyWhenAllowed() {
        val local = requireNotNull(HestiaOrigin.parse(" HTTP://LOCALHOST:8927/ ", allowLoopbackHttp = true))
        assertEquals("http://localhost:8927", local.address)
        assertEquals("http://localhost:8927/api/auth/features", local.url("/api/auth/features").toExternalForm())
        assertEquals("http://127.0.0.1:8927", HestiaOrigin.parse("http://127.0.0.1:8927", allowLoopbackHttp = true)?.address)
        assertEquals("http://[::1]:8927", HestiaOrigin.parse("http://[::1]:8927/", allowLoopbackHttp = true)?.address)
        assertEquals("http://127.0.0.1", HestiaOrigin.parse("http://127.0.0.1:80", allowLoopbackHttp = true)?.address)

        listOf("http://localhost:8927", "http://127.0.0.1:8927", "http://[::1]:8927").forEach {
            assertNull(it, HestiaOrigin.parse(it, allowLoopbackHttp = false))
        }
    }

    @Test
    fun nonLoopbackHttpIsRejectedEvenWhenLoopbackIsAllowed() {
        listOf(
            "http://hestia.example", "http://10.0.2.2:8927", "http://192.168.1.10:8927",
            "http://127.0.0.2:8927", "http://localhost.example:8927", "ftp://localhost:8927",
            "http://localhost:8927/api", "http://user@localhost:8927", "http://localhost:0",
        ).forEach { assertNull(it, HestiaOrigin.parse(it, allowLoopbackHttp = true)) }
    }

    @Test
    fun httpsOriginsAreUnchangedByTheLoopbackSwitch() {
        listOf(true, false).forEach { allowed ->
            val origin = requireNotNull(HestiaOrigin.parse("https://hestia.example:443/", allowLoopbackHttp = allowed))
            assertEquals("https://hestia.example", origin.address)
            assertEquals("https://hestia.example/api/events", origin.url("/api/events").toExternalForm())
            assertEquals("https://localhost:8443", HestiaOrigin.parse("https://localhost:8443", allowLoopbackHttp = allowed)?.address)
        }
    }
}
