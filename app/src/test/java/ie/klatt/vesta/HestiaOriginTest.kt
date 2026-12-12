package ie.klatt.vesta

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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

    @Test
    fun spellingsOfOneIpv6AddressAreOneOriginButKeepTheirAddress() {
        val short = checkNotNull(HestiaOrigin.parse("https://[2001:db8::1]"))
        val long = checkNotNull(HestiaOrigin.parse("https://[2001:0DB8:0:0:0:0:0:1]:443/"))
        assertEquals(short, long)
        assertEquals(short.hashCode(), long.hashCode())
        assertEquals("https://[2001:db8:0:0:0:0:0:1]", checkNotNull(HestiaOrigin.parse("https://[2001:db8:0:0:0:0:0:1]")).address)
        for (other in listOf("https://[2001:db8::2]", "https://[2001:db8::1]:8443", "https://hestia.example")) {
            assertNotEquals(short, HestiaOrigin.parse(other))
        }
    }

    @Test
    fun loopbackLookalikesStayRejectedOverHttp() {
        listOf(
            "http://localhost.:8927",
            "http://127.0.0.1.:8927",
            "http://[::ffff:127.0.0.1]:8927",
            "http://user@127.0.0.1:8927",
            "http://localhost.hestia.example",
            "http://127.0.0.2:8927",
        ).forEach { assertNull(it, HestiaOrigin.parse(it, allowLoopbackHttp = true)) }
    }

    @Test
    fun loopbackRequestsBypassAnyProxy() {
        val previous = java.net.ProxySelector.getDefault()
        val proxy = java.net.Proxy(java.net.Proxy.Type.HTTP, java.net.InetSocketAddress.createUnresolved("proxy.hestia.example", 3128))
        java.net.ProxySelector.setDefault(object : java.net.ProxySelector() {
            override fun select(uri: java.net.URI?) = listOf(proxy)
            override fun connectFailed(uri: java.net.URI?, sa: java.net.SocketAddress?, ioe: java.io.IOException?) = Unit
        })
        try {
            listOf("http://127.0.0.1:8927/api/login", "http://localhost:8927/", "http://[::1]:8927/").forEach {
                assertEquals(it, listOf(java.net.Proxy.NO_PROXY), LoopbackDirectProxySelector.select(java.net.URI(it), debug = true))
                assertEquals(it, listOf(proxy), LoopbackDirectProxySelector.select(java.net.URI(it), debug = false))
            }
            listOf("https://127.0.0.1:8443/", "https://localhost:8443/", "https://[::1]:8443/", "https://hestia.example/").forEach {
                assertEquals(it, listOf(proxy), LoopbackDirectProxySelector.select(java.net.URI(it), debug = true))
            }
        } finally {
            java.net.ProxySelector.setDefault(previous)
        }
    }

    @Test
    fun releaseNetworkSecurityConfigDeniesLoopbackCleartext() {
        val xml = java.io.File("src/main/res/xml/network_security_config.xml").readText()
        assertFalse(xml.contains("cleartextTrafficPermitted=\"true\""))
        listOf("localhost", "127.0.0.1", "::1").forEach { assertTrue(it, xml.contains(">$it<")) }
        val manifest = java.io.File("src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("android:networkSecurityConfig=\"@xml/network_security_config\""))
        assertTrue(manifest.contains("android:usesCleartextTraffic=\"false\""))
    }

    @Test
    fun proxySelectorDelegatesFailuresAndFallsBackToDirect() {
        val previous = java.net.ProxySelector.getDefault()
        var failed: java.net.URI? = null
        java.net.ProxySelector.setDefault(object : java.net.ProxySelector() {
            override fun select(uri: java.net.URI?) = emptyList<java.net.Proxy>()
            override fun connectFailed(uri: java.net.URI?, sa: java.net.SocketAddress?, ioe: java.io.IOException?) {
                failed = uri
            }
        })
        try {
            val uri = java.net.URI("https://hestia.example/")
            // An empty platform answer falls back to a direct connection rather than failing the call.
            assertEquals(listOf(java.net.Proxy.NO_PROXY), LoopbackDirectProxySelector.select(uri))
            // The build-default entry point: direct in debug (loopback http) and via the empty-answer fallback otherwise.
            assertEquals(listOf(java.net.Proxy.NO_PROXY), LoopbackDirectProxySelector.select(java.net.URI("http://127.0.0.1:8927/")))
            LoopbackDirectProxySelector.connectFailed(uri, null, java.io.IOException("synthetic"))
            assertEquals(uri, failed)
        } finally {
            java.net.ProxySelector.setDefault(previous)
        }
    }
}
