package ie.klatt.vesta

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class HestiaQrLoginPayloadTest {
    private val fakeCode = "A".repeat(19)

    @Test
    fun sharedHestiaAuthorityCanonicalizationMatchesIos() {
        val maxOrigin = "https://" + "a".repeat(29) + ".example"
        val accepted = listOf(
            "https://hestia.example" to "https://hestia.example",
            "https://HESTIA.Example:443" to "https://hestia.example",
            "https://hestia-2.example:1" to "https://hestia-2.example:1",
            "https://hestia.example:65535" to "https://hestia.example:65535",
            "https://hestia" to "https://hestia",
            "https://192.0.2.1:8443" to "https://192.0.2.1:8443",
            "https://[2001:DB8::5]:443" to "https://[2001:db8::5]",
            "https://[1:2:3:4:5:6:7:8]" to "https://[1:2:3:4:5:6:7:8]",
            "https://[::1]" to "https://[::1]",
            "https://[::]" to "https://[::]",
            maxOrigin to maxOrigin,
        )
        accepted.forEach { (raw, canonical) ->
            val payload = HestiaQrLoginPayload.parse("hestia-login:$raw#$fakeCode")
            assertEquals(raw, canonical, payload?.origin?.address)
            assertEquals(raw, fakeCode, payload?.code)
            // The request reaches exactly the authority that was validated and shown.
            val sent = HestiaRequest(requireNotNull(payload).origin, "POST", HestiaQrRedeemPath).url()
            val host = if (':' in sent.host) "[${sent.host}]" else sent.host
            val port = if (sent.port == 443) "" else ":${sent.port}"
            assertEquals(raw, canonical, "${sent.scheme}://$host$port")
        }
    }

    @Test
    fun rejectsEveryOriginIosAndHestiaReject() {
        val maxOrigin = "https://" + "a".repeat(29) + ".example"
        val rejected = mapOf(
            "no origin" to "",
            "no host" to "https://",
            "non-HTTPS" to "http://hestia.example",
            "loopback HTTP" to "http://localhost",
            "scheme case" to "HTTPS://hestia.example",
            "userinfo" to "https://owner@hestia.example",
            "root path" to "https://hestia.example/",
            "path" to "https://hestia.example/path",
            "backslash" to "https://hestia.example\\path",
            "query" to "https://hestia.example?query",
            "fragment" to "https://hestia.example#fragment",
            "escaped host" to "https://hestia%2eexample",
            "whitespace" to "https://hestia.example ",
            "control character" to "https://hestia\u0000.example",
            "DEL" to "https://hestia\u007f.example",
            "non-ASCII" to "https://héstia.example",
            "empty label" to "https://hestia..example",
            "leading dot" to "https://.hestia.example",
            "trailing dot" to "https://hestia.example.",
            "leading hyphen" to "https://-hestia.example",
            "trailing hyphen" to "https://hestia-.example",
            "underscore" to "https://_hestia.example",
            "IPv4 out of range" to "https://192.0.2.256",
            "IPv4 leading zero" to "https://192.0.02.1",
            "IPv4 short form" to "https://192.1",
            "IPv4 hex alias" to "https://0xc0000201",
            "IPv6 without brackets" to "https://2001:db8::5",
            "IPv6 invalid literal" to "https://[2001:db8:::5]",
            "IPv6 two compressions" to "https://[1::2::3]",
            "IPv6 too many groups" to "https://[1:2:3:4:5:6:7:8:9]",
            "IPv6 too few groups" to "https://[1:2:3:4:5:6:7]",
            "IPv6 full with compression" to "https://[1:2:3:4:5:6:7::8]",
            "IPv6 long group" to "https://[12345::1]",
            "IPv6 non-hex group" to "https://[2001:db8::g]",
            "IPv6 trailing colon" to "https://[1:2:3:4:5:6:7:]",
            "IPv6 with invalid IPv4 suffix" to "https://[::ffff:192.0.02.1]",
            "IPv6 IPv4 suffix with too many groups" to "https://[1:2:3:4:5:6:7:192.0.2.1]",
            "IPv6 lone colon before IPv4" to "https://[:192.0.2.1]",
            "IPv4-mapped IPv6, dotted" to "https://[::ffff:192.0.2.1]:8443",
            "IPv4-mapped IPv6, hex" to "https://[::ffff:c000:201]",
            "IPv4-compatible IPv6" to "https://[::192.0.2.1]",
            "IPv6 OkHttp would rewrite" to "https://[2001:0db8::5]",
            "IPv6 uncompressed zeros" to "https://[1:0:0:0:0:0:0:8]",
            "IPv6 zone identifier" to "https://[fe80::1%25en0]",
            "IPv6 trailing text" to "https://[2001:db8::5]extra",
            "IPv6 missing bracket" to "https://[2001:db8::5",
            "IPv6 empty port" to "https://[2001:db8::5]:",
            "IPv4 in brackets" to "https://[192.0.2.1]",
            "empty port" to "https://hestia.example:",
            "zero port" to "https://hestia.example:0",
            "port leading zero" to "https://hestia.example:0443",
            "signed port" to "https://hestia.example:+443",
            "port out of range" to "https://hestia.example:65536",
            "huge port" to "https://hestia.example:99999999999",
            "too long" to maxOrigin + "x",
        )
        rejected.forEach { (reason, raw) ->
            assertNull(reason, HestiaQrLoginPayload.parse("hestia-login:$raw#$fakeCode"))
        }
    }

    @Test
    fun rejectsMalformedPayloadsAndNonCanonicalCodes() {
        val prefixAndOrigin = "hestia-login:https://hestia.example"
        val rejected = mapOf(
            "missing prefix" to "https://hestia.example#$fakeCode",
            "prefix case" to "Hestia-login:https://hestia.example#$fakeCode",
            "receipt pairing" to "hestia-pair:https://hestia.example#$fakeCode",
            "missing separator" to prefixAndOrigin + fakeCode,
            "two separators" to "$prefixAndOrigin#$fakeCode#",
            "empty code" to "$prefixAndOrigin#",
            "short code" to "$prefixAndOrigin#${fakeCode.dropLast(1)}",
            "long code" to "$prefixAndOrigin#${fakeCode}A",
            "padded code" to "$prefixAndOrigin#$fakeCode=",
            "trailing newline" to "$prefixAndOrigin#$fakeCode\n",
            "base64 instead of base64url" to "$prefixAndOrigin#${fakeCode.dropLast(1)}+",
            "non-zero unused bits" to "$prefixAndOrigin#${fakeCode.dropLast(1)}B",
            "empty" to "",
            "oversized" to "$prefixAndOrigin#$fakeCode" + "A".repeat(64),
            "javascript scheme" to "javascript:alert(1)",
            "URL query" to "$prefixAndOrigin?next=1#$fakeCode",
        )
        rejected.forEach { (reason, raw) -> assertNull(reason, HestiaQrLoginPayload.parse(raw)) }

        val urlSafe = "-_" + "A".repeat(17)
        assertEquals(urlSafe, HestiaQrLoginPayload.parse("$prefixAndOrigin#$urlSafe")?.code)
    }

    @Test
    fun canonicalOriginOnlyAcceptsHttpsOriginsAndNeverLoopbackHttp() {
        assertEquals("https://hestia.example", HestiaQrLoginPayload.canonicalOrigin("https://HESTIA.example:443")?.address)
        assertNull(HestiaQrLoginPayload.canonicalOrigin("http://localhost:8080"))
        assertNull(HestiaQrLoginPayload.canonicalOrigin("http://127.0.0.1"))
        // Java's URI rejects a final label starting with a digit, so such hosts fail closed.
        assertNull(HestiaQrLoginPayload.canonicalOrigin("https://hestia.2example"))
    }

    @Test
    fun valueSemanticsNeverExposeTheCode() {
        val payload = requireNotNull(HestiaQrLoginPayload.parse("hestia-login:https://hestia.example#$fakeCode"))
        val same = requireNotNull(HestiaQrLoginPayload.parse("hestia-login:https://HESTIA.example:443#$fakeCode"))
        val other = requireNotNull(HestiaQrLoginPayload.parse("hestia-login:https://hestia.example#${"B".repeat(18)}A"))
        assertEquals(payload, same)
        assertEquals(payload.hashCode(), same.hashCode())
        assertNotEquals(payload, other)
        assertNotEquals(payload, Any())
        assertNotNull(payload.toString())
        assertFalse(payload.toString().contains(fakeCode))
    }
}
