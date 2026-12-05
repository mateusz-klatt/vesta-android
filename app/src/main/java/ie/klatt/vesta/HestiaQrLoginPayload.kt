package ie.klatt.vesta

import java.util.Base64
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.Locale

/**
 * A single-use sign-in code shown by Hestia as `hestia-login:<https origin>#<code>`.
 *
 * The rules match Vesta iOS `QRLoginPayload` and Hestia `auth_qr`: the raw authority is checked before
 * any URI parser can normalize it, and the code must be the canonical unpadded base64url form of 14 bytes.
 */
internal class HestiaQrLoginPayload private constructor(val origin: HestiaOrigin, val code: String) {
    override fun equals(other: Any?): Boolean =
        other is HestiaQrLoginPayload && origin == other.origin && code == other.code

    override fun hashCode(): Int = 31 * origin.hashCode() + code.hashCode()

    // Keep the single-use code out of logs and crash reports.
    override fun toString(): String = "HestiaQrLoginPayload(origin=${origin.address})"

    companion object {
        private const val Prefix = "hestia-login:"
        private const val Scheme = "https://"
        private const val MaxPayloadBytes = 78
        private const val MaxOriginBytes = 45
        private const val CodeLength = 19
        private const val CodeBytes = 14
        private const val DefaultPort = 443
        private const val MaxPort = 65_535

        fun parse(raw: String): HestiaQrLoginPayload? {
            if (raw.length > MaxPayloadBytes || !raw.isSafeAscii() || !raw.startsWith(Prefix)) return null
            val parts = raw.substring(Prefix.length).split('#')
            if (parts.size != 2 || !isCanonicalCode(parts[1])) return null
            val origin = canonicalOrigin(parts[0]) ?: return null
            return HestiaQrLoginPayload(origin, parts[1])
        }

        /** Returns the canonical HTTPS origin, or null unless [raw] is exactly an origin Hestia can bind a code to. */
        fun canonicalOrigin(raw: String): HestiaOrigin? {
            if (raw.length > MaxOriginBytes || !raw.isSafeAscii() || !raw.startsWith(Scheme)) return null
            val authority = raw.substring(Scheme.length)
            if (authority.any { it in "@/#" }) return null

            val host: String
            val port: String
            if (authority.startsWith('[')) {
                val end = authority.indexOf(']')
                if (end < 0 || !isIPv6(authority.substring(1, end))) return null
                host = authority.substring(0, end + 1)
                port = authority.substring(end + 1)
            } else {
                val separator = authority.indexOf(':').takeIf { it >= 0 } ?: authority.length
                host = authority.substring(0, separator)
                port = authority.substring(separator)
                if (!isHostnameOrIPv4(host)) return null
            }

            var canonical = Scheme + host.lowercase(Locale.ROOT)
            if (port.isNotEmpty()) {
                val digits = port.substring(1)
                if (port[0] != ':' || digits.isEmpty() || digits[0] == '0' || !digits.all(::isDigit)) return null
                val number = digits.toIntOrNull()?.takeIf { it in 1..MaxPort } ?: return null
                if (number != DefaultPort) canonical += ":$number"
            }
            // HestiaOrigin must agree byte for byte, so a URI parser can never widen what was validated here.
            // HestiaOrigin and OkHttp must both agree byte for byte, so the authority that is shown and
            // confirmed is exactly the one the request reaches (OkHttp rewrites IPv4-mapped IPv6, for one).
            val origin = HestiaOrigin.parse(canonical, allowLoopbackHttp = false) ?: return null
            return origin.takeIf { it.address == canonical && origin.okHttpOrigin() == canonical }
        }

        private fun HestiaOrigin.okHttpOrigin(): String? {
            val url = url("/").toExternalForm().toHttpUrlOrNull() ?: return null
            val host = if (':' in url.host) "[${url.host}]" else url.host
            val port = if (url.port == HttpUrl.defaultPort(url.scheme)) "" else ":${url.port}"
            return "${url.scheme}://$host$port"
        }

        private fun String.isSafeAscii(): Boolean =
            all { it in '!'..'~' && it != '\\' && it != '%' && it != '?' }

        private fun isCanonicalCode(code: String): Boolean {
            if (code.length != CodeLength || !code.all { isAlphanumeric(it) || it == '-' || it == '_' }) return false
            val decoded = Base64.getUrlDecoder().decode(code)
            return decoded.size == CodeBytes &&
                Base64.getUrlEncoder().withoutPadding().encodeToString(decoded) == code
        }

        /**
         * Hex IPv6 literals only. An embedded dotted IPv4 tail (`::ffff:192.0.2.1`) is rejected outright:
         * OkHttp would send such a mapped address as a bare IPv4 authority, not the origin the user confirmed.
         */
        private fun isIPv6(host: String): Boolean {
            val compressed = host.indexOf("::")
            if (compressed < 0) {
                val parts = host.split(':')
                return parts.size == 8 && parts.all(::isHexGroup)
            }
            if (host.indexOf("::", compressed + 1) >= 0) return false
            val parts = listOf(host.substring(0, compressed), host.substring(compressed + 2))
                .filter { it.isNotEmpty() }
                .flatMap { it.split(':') }
            return parts.size < 8 && parts.all(::isHexGroup)
        }

        private fun isHexGroup(group: String): Boolean =
            group.length in 1..4 && group.all { isDigit(it) || it in 'a'..'f' || it in 'A'..'F' }

        private fun isHostnameOrIPv4(host: String): Boolean {
            val labels = host.split('.')
            val validLabels = labels.all { label ->
                label.isNotEmpty() && isAlphanumeric(label.first()) && isAlphanumeric(label.last()) &&
                    label.all { isAlphanumeric(it) || it == '-' }
            }
            // Resolver aliases like 127.1, 0177.0.0.1, and hexadecimal IPv4 spellings are ambiguous.
            return validLabels && (!labels.all(::isIPv4Number) || isDottedIPv4(labels))
        }

        private fun isDottedIPv4(labels: List<String>): Boolean =
            labels.size == 4 && labels.all { label ->
                label.isNotEmpty() && (label.length == 1 || label[0] != '0') && label.length <= 3 &&
                    label.all(::isDigit) && label.toInt() <= 255
            }

        private fun isIPv4Number(label: String): Boolean {
            if (label.all(::isDigit)) return true
            val lower = label.lowercase(Locale.ROOT)
            return lower.startsWith("0x") && lower.length > 2 &&
                lower.substring(2).all { isDigit(it) || it in 'a'..'f' }
        }

        private fun isAlphanumeric(char: Char): Boolean = isDigit(char) || char in 'A'..'Z' || char in 'a'..'z'

        private fun isDigit(char: Char): Boolean = char in '0'..'9'
    }
}
