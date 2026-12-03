package ie.klatt.vesta

import java.net.URI
import java.net.URISyntaxException
import java.net.URL
import java.util.Locale

internal class HestiaOrigin private constructor(private val uri: URI) {
    val address: String = uri.toASCIIString()

    fun url(path: String): URL = URI("https", null, uri.host, uri.port, path, null, null).toURL()

    override fun equals(other: Any?): Boolean = other is HestiaOrigin && uri == other.uri

    override fun hashCode(): Int = uri.hashCode()

    companion object {
        fun parse(input: String): HestiaOrigin? {
            val candidate = try {
                URI(input.trim())
            } catch (_: URISyntaxException) {
                return null
            }
            val host = candidate.host?.lowercase(Locale.ROOT) ?: return null
            val path = candidate.rawPath
            if (!candidate.scheme.equals("https", ignoreCase = true) ||
                candidate.rawUserInfo != null ||
                candidate.rawQuery != null ||
                candidate.rawFragment != null ||
                (path != "" && path != "/") ||
                candidate.rawAuthority.endsWith(':') ||
                (candidate.port != -1 && candidate.port !in 1..65535)
            ) {
                return null
            }
            val port = if (candidate.port == 443) -1 else candidate.port
            return HestiaOrigin(URI("https", null, host, port, null, null, null))
        }
    }
}
