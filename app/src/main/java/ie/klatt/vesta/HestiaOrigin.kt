package ie.klatt.vesta

import java.net.InetAddress
import java.net.URI
import java.net.URISyntaxException
import java.net.URL
import java.net.UnknownHostException
import java.util.Locale

internal class HestiaOrigin private constructor(private val uri: URI) {
    val address: String = uri.toASCIIString()

    fun url(path: String): URL = URI(uri.scheme, null, uri.host, uri.port, path, null, null).toURL()

    /** [address] with an IPv6 host in one spelling. The address itself keeps the one it was entered and stored with. */
    private val canonical: String = "${uri.scheme}://${canonicalHost(uri.host)}:${uri.port}"

    override fun equals(other: Any?): Boolean = other is HestiaOrigin && canonical == other.canonical

    override fun hashCode(): Int = canonical.hashCode()

    companion object {
        private fun canonicalHost(host: String): String {
            if (!host.startsWith('[')) return host
            return try {
                // A literal, so nothing is looked up.
                "[${InetAddress.getByName(host.removeSurrounding("[", "]")).hostAddress}]"
            } catch (_: UnknownHostException) {
                host
            }
        }

        /**
         * Plain `http://` is accepted only for loopback hosts and only in debuggable builds, so local
         * UAT can reach a dev server through `adb reverse` (the same scope as `NSAllowsLocalNetworking`
         * in Vesta iOS Debug). Release builds stay HTTPS-only; see the debug network security config.
         */
        private val LOOPBACK_HOSTS = setOf("localhost", "127.0.0.1", "[::1]")

        fun parse(input: String, allowLoopbackHttp: Boolean = BuildConfig.DEBUG): HestiaOrigin? {
            val candidate = try {
                URI(input.trim())
            } catch (_: URISyntaxException) {
                return null
            }
            val host = candidate.host?.lowercase(Locale.ROOT) ?: return null
            val scheme = candidate.scheme?.lowercase(Locale.ROOT)
            val secure = scheme == "https"
            // BuildConfig.DEBUG is required even if a caller passes true, so release can never accept http.
            val loopbackHttp = BuildConfig.DEBUG && allowLoopbackHttp && scheme == "http" && host in LOOPBACK_HOSTS
            val path = candidate.rawPath
            if (!(secure || loopbackHttp) ||
                candidate.rawUserInfo != null ||
                candidate.rawQuery != null ||
                candidate.rawFragment != null ||
                (path != "" && path != "/") ||
                candidate.rawAuthority.endsWith(':') ||
                (candidate.port != -1 && candidate.port !in 1..65535)
            ) {
                return null
            }
            val defaultPort = if (secure) 443 else 80
            val port = if (candidate.port == defaultPort) -1 else candidate.port
            return HestiaOrigin(URI(scheme, null, host, port, null, null, null))
        }
    }
}
