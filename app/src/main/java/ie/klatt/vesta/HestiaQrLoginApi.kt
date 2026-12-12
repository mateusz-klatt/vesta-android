package ie.klatt.vesta

import android.os.SystemClock
import java.net.HttpURLConnection
import java.text.Normalizer
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle
import java.time.temporal.ChronoField
import java.util.Locale
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/** What `/api/auth/features` advertises for QR sign-in. */
internal data class HestiaQrLoginFeatures(val qrLogin: Boolean, val qrOrigin: HestiaOrigin?) {
    companion object {
        val Unsupported = HestiaQrLoginFeatures(qrLogin = false, qrOrigin = null)
    }
}

internal sealed interface HestiaQrLoginError {
    data object Unsupported : HestiaQrLoginError
    data object AmbiguousAuth : HestiaQrLoginError
    data object OriginMismatch : HestiaQrLoginError
    data object InvalidCode : HestiaQrLoginError
    /** Hestia accepted the code and then refused the session it had issued for it. */
    data object Refused : HestiaQrLoginError
    data class RateLimited(val retryAfterSeconds: Double?) : HestiaQrLoginError
    data object OriginUnavailable : HestiaQrLoginError
    data object Failed : HestiaQrLoginError
}

/** Carries only a fixed error case, never server text or request data. */
internal class HestiaQrLoginFailure(val error: HestiaQrLoginError) : Exception("QR sign-in failed")

internal class HestiaQrLoginApi(
    private val transport: HestiaTransport = HttpsHestiaTransport(),
    private val now: () -> Instant = Instant::now,
    // Elapsed realtime keeps counting through deep sleep, so a server's cooldown is not stretched.
    private val monotonicNanos: () -> Long = SystemClock::elapsedRealtimeNanos,
) {
    private val retryLock = Mutex()
    private val retryDeadlines = mutableMapOf<HestiaOrigin, Long>()

    /** Mirrors Vesta iOS: a legacy, malformed, or non-200 reply means the server does not offer QR sign-in. */
    suspend fun features(origin: HestiaOrigin): HestiaQrLoginFeatures {
        val response = transport.execute(HestiaRequest(origin, "GET", "/api/auth/features"))
        if (response.status != HttpURLConnection.HTTP_OK) return HestiaQrLoginFeatures.Unsupported
        val document = try {
            response.json()
        } catch (_: HestiaFailure) {
            return HestiaQrLoginFeatures.Unsupported
        }
        val contract = (document["auth_contract"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
        val names = (document["features"] as? JsonArray)?.map { (it as? JsonPrimitive)?.takeIf { p -> p.isString } }
        val qrOrigin = document["qr_origin"]
        if (contract == null || contract < 2 || names == null || names.any { it == null } ||
            !(qrOrigin == JsonNull || (qrOrigin as? JsonPrimitive)?.isString == true)
        ) {
            return HestiaQrLoginFeatures.Unsupported
        }
        val advertised = (qrOrigin as? JsonPrimitive)?.takeIf { it.isString }?.content
        return HestiaQrLoginFeatures(
            qrLogin = names.any { it?.content == "qr_login" },
            qrOrigin = advertised?.let(HestiaQrLoginPayload::canonicalOrigin),
        )
    }

    suspend fun redeem(origin: HestiaOrigin, code: String): HestiaSession {
        currentCoroutineContext().ensureActive()
        // The code may only ever travel over HTTPS to the exact origin it was issued for.
        if (HestiaQrLoginPayload.canonicalOrigin(origin.address) != origin) {
            throw HestiaQrLoginFailure(HestiaQrLoginError.OriginMismatch)
        }
        val requestedAt = monotonicNanos()
        retryLock.withLock {
            retryDeadlines.entries.removeAll { it.value - requestedAt <= 0 }
            retryDeadlines[origin]?.let { deadline ->
                throw HestiaQrLoginFailure(HestiaQrLoginError.RateLimited((deadline - requestedAt) / NanosPerSecond))
            }
        }

        val body = buildJsonObject {
            put("origin", origin.address)
            put("code", code)
        }.toString()
        val response = try {
            transport.execute(HestiaRequest(origin, "POST", HestiaQrRedeemPath, body = body))
        } catch (_: HestiaFailure) {
            // Transport errors may describe the request. Expose only a fixed case.
            throw HestiaQrLoginFailure(HestiaQrLoginError.Failed)
        }
        currentCoroutineContext().ensureActive()
        if (response.status == HttpURLConnection.HTTP_OK) return session(origin, response.body, code)

        val error = when (response.status) {
            HttpURLConnection.HTTP_BAD_REQUEST -> when (errorCode(response.body)) {
                "qr_auth_ambiguous" -> HestiaQrLoginError.AmbiguousAuth
                "qr_origin_mismatch" -> HestiaQrLoginError.OriginMismatch
                else -> HestiaQrLoginError.Failed
            }
            HttpURLConnection.HTTP_UNAUTHORIZED -> when (errorCode(response.body)) {
                "qr_code_invalid" -> HestiaQrLoginError.InvalidCode
                else -> HestiaQrLoginError.Failed
            }
            HttpTooManyRequests -> {
                val receivedAt = monotonicNanos()
                val delay = retryAfter(response.retryAfter, now())
                if (delay != null && delay > 0) {
                    val deadline = receivedAt + (delay * NanosPerSecond).toLong()
                    retryLock.withLock {
                        val existing = retryDeadlines[origin]
                        if (existing == null || deadline - existing > 0) retryDeadlines[origin] = deadline
                    }
                }
                HestiaQrLoginError.RateLimited(delay)
            }
            HttpURLConnection.HTTP_UNAVAILABLE -> HestiaQrLoginError.OriginUnavailable
            else -> HestiaQrLoginError.Failed
        }
        throw HestiaQrLoginFailure(error)
    }

    private fun session(origin: HestiaOrigin, body: String, code: String): HestiaSession {
        val reply = try {
            Json.parseToJsonElement(body) as? JsonObject
        } catch (_: SerializationException) {
            null
        } ?: throw HestiaQrLoginFailure(HestiaQrLoginError.Failed)
        val ok = (reply["ok"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
        val user = (reply["user"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val token = (reply["token"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (ok == null || user == null || token == null) throw HestiaQrLoginFailure(HestiaQrLoginError.Failed)
        if (!ok || user.isEmpty() || token.isEmpty()) throw HestiaQrLoginFailure(HestiaQrLoginError.InvalidCode)
        if (user.isBlank() || !BearerTokenPattern.matches(token)) throw HestiaQrLoginFailure(HestiaQrLoginError.Failed)
        // A hostile server could echo the one-time code as the account name, which Vesta shows and stores.
        if (user.echoes(code) || token.echoes(code)) throw HestiaQrLoginFailure(HestiaQrLoginError.Failed)
        return HestiaSession(origin, user, token)
    }

    private fun String.echoes(code: String): Boolean =
        Normalizer.normalize(this, Normalizer.Form.NFKC).lowercase(Locale.ROOT).contains(code.lowercase(Locale.ROOT))

    private fun errorCode(body: String): String? = try {
        val error = (Json.parseToJsonElement(body) as? JsonObject)?.get("error") as? JsonObject
        (error?.get("code") as? JsonPrimitive)?.takeIf { it.isString }?.content
    } catch (_: SerializationException) {
        null
    }

    companion object {
        /** A server can delay QR redemption for at most 15 minutes per response. */
        const val MaximumRetryDelaySeconds = 900.0
        private const val HttpTooManyRequests = 429
        private const val NanosPerSecond = 1_000_000_000.0
        private val BearerTokenPattern = Regex("[A-Za-z0-9._~+/-]+=*")

        internal fun retryAfter(header: String?, now: Instant): Double? {
            val value = header?.trim(' ', '\t')?.takeIf { it.isNotEmpty() } ?: return null
            if (value.all { it in '0'..'9' }) {
                return (value.toBigInteger().min(MaximumRetryDelaySeconds.toLong().toBigInteger())).toDouble()
            }
            // HTTP-date uses IMF-fixdate and accepts the two historical formats.
            for (formatter in httpDateFormatters(now)) {
                val date = try {
                    formatter.parse(value, Instant::from)
                } catch (_: DateTimeParseException) {
                    continue
                }
                // Reject normalized invalid dates and inputs that only parse partially.
                if (formatter.format(date) != value) continue
                val seconds = (date.toEpochMilli() - now.toEpochMilli()) / 1_000.0
                return seconds.coerceIn(0.0, MaximumRetryDelaySeconds)
            }
            return null
        }

        private fun httpDateFormatters(now: Instant): List<DateTimeFormatter> {
            // RFC 9110: a two-digit year more than 50 years in the future means the most recent past year.
            val pivot = now.atZone(ZoneOffset.UTC).year - 49
            fun formatter(build: DateTimeFormatterBuilder.() -> Unit) = DateTimeFormatterBuilder()
                .parseCaseSensitive()
                .apply(build)
                .toFormatter(Locale.US)
                .withResolverStyle(ResolverStyle.STRICT)
                .withZone(ZoneOffset.UTC)
            return listOf(
                formatter { appendPattern("EEE, dd MMM uuuu HH:mm:ss 'GMT'") },
                formatter {
                    appendPattern("EEEE, dd-MMM-")
                    appendValueReduced(ChronoField.YEAR, 2, 2, pivot)
                    appendPattern(" HH:mm:ss 'GMT'")
                },
                formatter { appendPattern("EEE MMM dd HH:mm:ss uuuu") },
                formatter { appendPattern("EEE MMM  d HH:mm:ss uuuu") },
                formatter { appendPattern("EEE MMM d HH:mm:ss uuuu") },
            )
        }
    }
}
