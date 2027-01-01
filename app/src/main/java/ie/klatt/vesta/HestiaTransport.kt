package ie.klatt.vesta

import java.io.IOException
import java.net.HttpURLConnection
import java.nio.charset.CharacterCodingException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.Authenticator
import okhttp3.EventListener
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink

internal const val HestiaDeviceSelfRevokePath = "/api/budget/receipts/device-token/revoke"
internal const val HestiaDeviceRevocationDenialMaxBytes = 4 * 1024
internal const val HestiaDeviceExchangePath = "/api/auth/device-token"
internal const val HestiaQrRedeemPath = "/api/auth/qr-redeem"
internal const val HestiaLogoutPath = "/api/logout"

internal class HestiaRequest(
    val origin: HestiaOrigin,
    val method: String,
    val path: String,
    val bearerToken: String? = null,
    val body: String? = null,
    val query: Map<String, String> = emptyMap(),
    val captureDeviceRevocationDenial: Boolean = false,
    val contractVersion: String? = null,
    val allowExpiredPresenceProbe: Boolean = false,
    val expiredProbeRevision: Long? = null,
    val automaticDeviceRevoke: Boolean = false,
) {
    fun url(): HttpUrl = origin.url(path).toExternalForm().toHttpUrl().newBuilder().apply {
        query.forEach { (name, value) -> addQueryParameter(name, value) }
    }.build()
}

internal class HestiaResponse(val status: Int, val body: String = "", val retryAfter: String? = null) {
    fun json(): JsonObject {
        when (status) {
            HttpURLConnection.HTTP_OK -> Unit
            HttpURLConnection.HTTP_UNAUTHORIZED -> throw HestiaFailure(HestiaFailureKind.Unauthorized)
            HttpURLConnection.HTTP_FORBIDDEN -> throw HestiaFailure(HestiaFailureKind.Forbidden)
            in 300..399 -> throw HestiaFailure(HestiaFailureKind.Redirect)
            else -> throw HestiaFailure(HestiaFailureKind.InvalidResponse)
        }
        return try {
            Json.parseToJsonElement(body) as? JsonObject ?: throw HestiaFailure(HestiaFailureKind.InvalidResponse)
        } catch (_: SerializationException) {
            throw HestiaFailure(HestiaFailureKind.InvalidResponse)
        }
    }
}

internal fun interface HestiaTransport {
    suspend fun execute(request: HestiaRequest): HestiaResponse
}

/** An automatic revoke that certainly never left this phone. */
internal class HestiaUnsentRequestFailure : IOException("Automatic revoke failed before its request")

internal class HttpsHestiaTransport(
    private val callFactory: Call.Factory? = null,
) : HestiaTransport {
    override suspend fun execute(request: HestiaRequest): HestiaResponse {
        val client = when {
            request.automaticDeviceRevoke -> revokeClient
            request.method != "POST" -> defaultClient
            // A queued IR transmission can take up to 120 seconds on Hestia.
            request.path == "/api/ir" -> irClient
            // Hestia paces the scene's per-device commands before replying.
            request.path == "/api/scene" -> sceneClient
            else -> defaultClient
        }
        val timeoutMillis = client.callTimeoutMillis.toLong()
        val factory = callFactory ?: client
        val responseLimit = if (request.method == "GET" && request.path in BoundedBudgetPaths &&
            request.bearerToken != null
        ) MaxBudgetResponseBytes else MaxResponseBytes
        val captureDenial = request.captureDeviceRevocationDenial && request.method == "POST" &&
            request.path == HestiaDeviceSelfRevokePath && request.query.isEmpty() && request.bearerToken != null
        val capturePresenceDenial = request.method == "POST" && request.path == HestiaAlarmPresencePath &&
            request.query.isEmpty() && request.bearerToken != null
        val captureReceiptReadError = request.bearerToken != null && request.contractVersion != null &&
            (request.method == "POST" && request.path == "/api/budget/receipts/list" ||
                request.method == "GET" && request.path == "/api/budget/receipts/detail" ||
                request.method == "GET" && request.path == HestiaReceiptGroupDetailPath ||
                request.method == "POST" && request.path == HestiaReceiptTransactionSearchPath)
        val receiptWrite = request.method == "POST" && request.query.isEmpty() && request.bearerToken != null &&
            request.body != null
        val captureReceiptDeleteError = receiptWrite && request.path == "/api/budget/receipts/delete"
        val captureReceiptConfirmError = receiptWrite && request.path == "/api/budget/receipts/confirm"
        val captureReceiptParseError = receiptWrite && request.path == "/api/budget/receipts/parse-text"
        // Attach-evidence refusals name a stale target, a stale receipt or a device-token cause.
        val captureEvidenceError = receiptWrite && request.path == HestiaReceiptAttachEvidencePath &&
            request.contractVersion != null
        // A device-token denial names its cause, which decides whether pairing again can help.
        val captureReceiptWriteDenial = receiptWrite && request.path in ReceiptWritePaths
        // A QR redeem is unauthenticated, so its error code is the only detail Vesta reads.
        val captureQrRedeemError = request.method == "POST" && request.path == HestiaQrRedeemPath &&
            request.bearerToken == null && request.query.isEmpty()
        val captureBudgetCursorError = request.method == "GET" && request.path == BudgetTransactionsPath &&
            request.bearerToken != null && request.contractVersion != null && !request.query["cursor"].isNullOrEmpty()
        // An older hestia refuses the month's contract version by code, and is asked again without it.
        val captureMonthVersionError = request.method == "GET" && request.path == MonthlyBudgetPath &&
            request.bearerToken != null && request.contractVersion != null
        // A budget 401 names device_token_expired or device_token_invalid so an ended token can renew in place.
        val captureBudgetAuthError = request.method == "GET" && request.path in BudgetAuthPaths &&
            request.bearerToken != null
        // A native exchange error's code proves that hestia itself refused, and why. Without one an intermediary may have
        // answered for a request that hestia carried out.
        val captureExchangeError = request.method == "POST" && request.path == HestiaDeviceExchangePath &&
            request.query.isEmpty() && request.bearerToken != null && request.body != null
        // A presence-device refusal is told apart by its code: an older hestia names the contract or nothing at all,
        // and a removal names a device that is already gone.
        val captureAlarmDevicesError = request.bearerToken != null && request.contractVersion != null &&
            request.path in AlarmDevicesPaths
        // Bulk acknowledgement tells an expired boundary (404) or non-fired boundary (409) apart from an older server.
        val captureAlarmAckAllError = request.method == "POST" && request.path == HestiaAlarmAckAllPath &&
            request.query.isEmpty() && request.bearerToken != null && request.contractVersion != null
        // A member who is gone (404 with its code) is told apart from an older server without the route.
        val captureLeaveOutError = request.method == "POST" && request.path == HestiaAlarmLeaveOutPath &&
            request.query.isEmpty() && request.bearerToken != null && request.contractVersion != null
        // A logout's outcome is its status alone: its body is never read, so a 2xx that cannot be decoded is still done.
        val discardBody = request.method == "POST" && request.path == HestiaLogoutPath
        val capturedErrors = when {
            captureDenial -> DeviceRevocationErrors
            capturePresenceDenial -> PresenceErrors
            captureExchangeError -> DeviceExchangeErrors
            captureReceiptReadError -> ReceiptReadErrors
            captureReceiptDeleteError -> ReceiptDeleteErrors + HttpURLConnection.HTTP_UNAUTHORIZED
            captureEvidenceError -> AttachEvidenceErrors
            // A searched transaction's confirm also reads a 404: its code tells a deleted receipt from a gone transaction.
            captureReceiptConfirmError && request.contractVersion == ManualLinkContract -> ManualLinkConfirmErrors
            // Only the versioned review confirm reads a 400's code, to fall back on an older contract.
            captureReceiptConfirmError && request.contractVersion != null -> VersionedReceiptConfirmErrors
            captureReceiptConfirmError -> ReceiptConfirmErrors + HttpURLConnection.HTTP_UNAUTHORIZED
            captureBudgetCursorError -> BudgetCursorErrors
            captureMonthVersionError -> MonthVersionErrors
            captureBudgetAuthError -> BudgetAuthErrors
            captureReceiptParseError -> ReceiptParseErrors
            captureReceiptWriteDenial -> setOf(HttpURLConnection.HTTP_UNAUTHORIZED)
            captureQrRedeemError -> QrRedeemErrors
            captureAlarmDevicesError -> AlarmDevicesErrors
            captureAlarmAckAllError -> AlarmAckAllErrors
            captureLeaveOutError -> setOf(HttpURLConnection.HTTP_NOT_FOUND)
            else -> emptySet()
        }
        val admission = HestiaDeviceTransportAdmission.verify(request)
        val httpRequest = request.toHttpRequest(admission)
        return try {
            if (request.automaticDeviceRevoke) {
                val sending = AtomicBoolean()
                return withContext(Dispatchers.IO) {
                    val call = factory.newCall(httpRequest.newBuilder().tag(AtomicBoolean::class.java, sending).build())
                    val response = try {
                        call.execute()
                    } catch (failure: IOException) {
                        // This thread alone writes the request, and it is done: not even a timeout leaves that open.
                        if (callFactory == null && !sending.get()) throw HestiaUnsentRequestFailure()
                        throw failure
                    }
                    response.use { it.readBounded(it.code in capturedErrors, responseLimit) }
                }
            }
            // Include time queued by the HTTP dispatcher in the deadline.
            withTimeoutOrNull(timeoutMillis) { awaitResponse(factory, httpRequest, capturedErrors, responseLimit, discardBody) }
                ?: throw HestiaFailure(HestiaFailureKind.Network)
        } catch (failure: HestiaUnsentRequestFailure) {
            throw failure
        } catch (_: CharacterCodingException) {
            throw HestiaFailure(HestiaFailureKind.InvalidResponse)
        } catch (_: IOException) {
            throw HestiaFailure(HestiaFailureKind.Network)
        }
    }

    private fun HestiaRequest.toHttpRequest(admission: HestiaDeviceTransportAdmission.Proof?): Request {
        val requestBody = when {
            body != null -> OneShotBody(body.encodeToByteArray(), JsonMediaType)
            method == "POST" -> EmptyRequestBody
            else -> null
        }
        val builder = Request.Builder()
            .url(url())
            .method(method, requestBody)
            .header("Accept", "application/json")
            .tag(HestiaDeviceTransportAdmission.Proof::class.java, admission)
        bearerToken?.let { builder.header("Authorization", "Bearer $it") }
        contractVersion?.let { builder.header("X-Hestia-Contract-Version", it) }
        if (path == HestiaQrRedeemPath) builder.header("Cache-Control", "no-store")
        return builder.build()
    }

    private suspend fun awaitResponse(
        factory: Call.Factory,
        request: Request,
        capturedErrors: Set<Int>,
        responseLimit: Int,
        discardBody: Boolean,
    ): HestiaResponse =
        suspendCancellableCoroutine { continuation ->
            val call = factory.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            if (!continuation.isActive) return@suspendCancellableCoroutine
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = runCatching {
                        response.use {
                            if (!continuation.isActive) return
                            val sameRequest = it.request.url == request.url && it.request.method == request.method &&
                                it.priorResponse == null
                            val limit = if (sameRequest) responseLimit else MaxResponseBytes
                            if (discardBody) {
                                HestiaResponse(it.code)
                            } else {
                                it.readBounded(sameRequest && it.code in capturedErrors, limit)
                            }
                        }
                    }
                    continuation.resumeWith(result)
                }
            })
        }

    private fun Response.readBounded(captureError: Boolean, responseLimit: Int): HestiaResponse {
        val retryAfter = if (code == HttpTooManyRequests) header("Retry-After") else null
        if (captureError) {
            return HestiaResponse(code, boundedJsonError(), retryAfter)
        }
        if (code != HttpURLConnection.HTTP_OK) return HestiaResponse(code, retryAfter = retryAfter)
        val bytes = body.byteStream().readNBytes(responseLimit + 1)
        if (bytes.size > responseLimit) {
            throw HestiaFailure(HestiaFailureKind.InvalidResponse)
        }
        return HestiaResponse(code, bytes.decodeToString(throwOnInvalidSequence = true))
    }

    private fun Response.boundedJsonError(): String {
        val type = body.contentType()
        if (type?.type != "application" || type.subtype != "json" ||
            body.contentLength() > MaxJsonErrorBytes) return ""
        return try {
            val bytes = body.byteStream().readNBytes(MaxJsonErrorBytes + 1)
            if (bytes.size > MaxJsonErrorBytes) "" else bytes.decodeToString(throwOnInvalidSequence = true)
        } catch (_: IOException) {
            ""
        }
    }

    // Requests with side effects must never be replayed automatically after a response.
    private class OneShotBody(private val bytes: ByteArray, private val type: MediaType?) : RequestBody() {
        override fun contentType(): MediaType? = type
        override fun contentLength(): Long = bytes.size.toLong()
        override fun isOneShot(): Boolean = true
        override fun writeTo(sink: BufferedSink) {
            sink.write(bytes)
        }
    }

    companion object {
        private const val TimeoutMillis = 10_000L
        private const val RevokeConnectTimeoutMillis = 4_000L
        private const val SceneTimeoutMillis = 60_000L
        private const val IrTimeoutMillis = 125_000L
        private const val MaxResponseBytes = 2 * 1024 * 1024
        private const val MaxBudgetResponseBytes = 4 * 1024 * 1024
        private const val BudgetTransactionsPath = "/api/budget/analytics/transactions"
        private val BoundedBudgetPaths = setOf(
            "/api/budget/analytics/overview",
            "/api/budget/analytics/monthly-budget/charts",
            "/api/budget/analytics/monthly-budget",
            "/api/budget/analytics/categories",
            BudgetTransactionsPath,
        )
        private val BudgetAuthPaths = BoundedBudgetPaths + "/api/budget/analytics/money"
        private val BudgetAuthErrors = setOf(HttpURLConnection.HTTP_UNAUTHORIZED)
        private val MonthVersionErrors = setOf(HttpURLConnection.HTTP_BAD_REQUEST, HttpURLConnection.HTTP_UNAUTHORIZED)
        private const val MaxJsonErrorBytes = HestiaDeviceRevocationDenialMaxBytes
        private val PresenceErrors = setOf(
            HttpURLConnection.HTTP_BAD_REQUEST,
            HttpURLConnection.HTTP_UNAUTHORIZED,
            HttpURLConnection.HTTP_FORBIDDEN,
        )
        private val DeviceRevocationErrors = setOf(HttpURLConnection.HTTP_UNAUTHORIZED)
        private val DeviceExchangeErrors = setOf(
            HttpURLConnection.HTTP_BAD_REQUEST,
            HttpURLConnection.HTTP_UNAUTHORIZED,
            HttpURLConnection.HTTP_FORBIDDEN,
            HttpURLConnection.HTTP_NOT_FOUND,
            HttpURLConnection.HTTP_CONFLICT,
            HttpURLConnection.HTTP_ENTITY_TOO_LARGE,
            HttpURLConnection.HTTP_UNSUPPORTED_TYPE,
        )
        private val ReceiptReadErrors = setOf(
            HttpURLConnection.HTTP_BAD_REQUEST,
            HttpURLConnection.HTTP_UNAUTHORIZED,
            HttpURLConnection.HTTP_NOT_FOUND,
        )
        private val ReceiptParseErrors = setOf(
            HttpURLConnection.HTTP_UNAUTHORIZED,
            HttpURLConnection.HTTP_NOT_FOUND,
            HttpURLConnection.HTTP_ENTITY_TOO_LARGE,
        )
        private val ReceiptDeleteErrors = setOf(HttpURLConnection.HTTP_NOT_FOUND)
        // A 404's code tells an expired draft from receipts that are turned off.
        private val ReceiptConfirmErrors = setOf(HttpURLConnection.HTTP_NOT_FOUND, HttpURLConnection.HTTP_CONFLICT)
        private val ReceiptWritePaths = setOf(
            "/api/budget/receipts/parse-text", "/api/budget/receipts/confirm", "/api/budget/receipts/delete",
        )
        private val VersionedReceiptConfirmErrors = setOf(
            HttpURLConnection.HTTP_BAD_REQUEST,
            HttpURLConnection.HTTP_UNAUTHORIZED,
            HttpURLConnection.HTTP_CONFLICT,
        )
        private val ManualLinkConfirmErrors = VersionedReceiptConfirmErrors + HttpURLConnection.HTTP_NOT_FOUND
        private val AttachEvidenceErrors = ManualLinkConfirmErrors + HttpURLConnection.HTTP_UNAUTHORIZED
        private val ManualLinkContract = HestiaReceiptTransactionSearchContract.Search.version
        private val BudgetCursorErrors = setOf(
            HttpURLConnection.HTTP_BAD_REQUEST,
            HttpURLConnection.HTTP_UNAUTHORIZED,
            HttpURLConnection.HTTP_CONFLICT,
        )
        private val QrRedeemErrors = setOf(HttpURLConnection.HTTP_BAD_REQUEST, HttpURLConnection.HTTP_UNAUTHORIZED)
        private val AlarmDevicesPaths = setOf(HestiaAlarmDevicesPath, HestiaAlarmDevicesUnenrollPath)
        private val AlarmDevicesErrors = setOf(HttpURLConnection.HTTP_BAD_REQUEST, HttpURLConnection.HTTP_NOT_FOUND)
        private val AlarmAckAllErrors = setOf(
            HttpURLConnection.HTTP_BAD_REQUEST,
            HttpURLConnection.HTTP_NOT_FOUND,
            HttpURLConnection.HTTP_CONFLICT,
        )
        private const val HttpTooManyRequests = 429
        private val JsonMediaType = "application/json".toMediaType()
        private val EmptyRequestBody = OneShotBody(ByteArray(0), null)
        internal val defaultClient = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .authenticator(Authenticator.NONE)
            .proxyAuthenticator(Authenticator.NONE)
            .addNetworkInterceptor { chain ->
                val request = chain.request()
                if (request.tag(HestiaDeviceTransportAdmission.Proof::class.java)?.current() == false) {
                    throw IOException("Device bearer admission changed")
                }
                chain.proceed(request)
            }
            .cookieJar(CookieJar.NO_COOKIES)
            .proxySelector(LoopbackDirectProxySelector)
            .callTimeout(TimeoutMillis, TimeUnit.MILLISECONDS)
            .build()
        /** Gives up connecting before the whole call times out, so an unreachable hestia is known to be unreached. */
        private val revokeClient = defaultClient.newBuilder()
            .connectTimeout(RevokeConnectTimeoutMillis, TimeUnit.MILLISECONDS)
            .eventListener(object : EventListener() {
                override fun requestHeadersStart(call: Call) {
                    call.request().tag(AtomicBoolean::class.java)?.set(true)
                }
            })
            .build()
        internal val sceneClient = defaultClient.newBuilder()
            .readTimeout(SceneTimeoutMillis, TimeUnit.MILLISECONDS)
            .callTimeout(SceneTimeoutMillis, TimeUnit.MILLISECONDS)
            .build()
        internal val irClient = defaultClient.newBuilder()
            .readTimeout(IrTimeoutMillis, TimeUnit.MILLISECONDS)
            .callTimeout(IrTimeoutMillis, TimeUnit.MILLISECONDS)
            .build()
    }
}
