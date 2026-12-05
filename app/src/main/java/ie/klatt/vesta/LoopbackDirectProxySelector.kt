package ie.klatt.vesta

import java.io.IOException
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.util.Locale

/**
 * Debug loopback http origins (local UAT over `adb reverse`) always connect directly, so a system
 * or PAC proxy can never receive their credentials or bearer tokens; every other host keeps the
 * platform's proxy selection.
 */
internal object LoopbackDirectProxySelector : ProxySelector() {
    private val loopbackHosts = setOf("localhost", "127.0.0.1", "::1", "[::1]")

    override fun select(uri: URI?): List<Proxy> = select(uri, BuildConfig.DEBUG)

    /** Only debug loopback **http** goes direct; https (any host) keeps the platform's proxy choice. */
    internal fun select(uri: URI?, debug: Boolean): List<Proxy> =
        if (debug && uri?.scheme.equals("http", ignoreCase = true) && uri?.host?.lowercase(Locale.ROOT) in loopbackHosts) {
            listOf(Proxy.NO_PROXY)
        } else {
            getDefault()?.select(uri)?.takeIf { it.isNotEmpty() } ?: listOf(Proxy.NO_PROXY)
        }

    override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {
        getDefault()?.connectFailed(uri, sa, ioe)
    }
}
