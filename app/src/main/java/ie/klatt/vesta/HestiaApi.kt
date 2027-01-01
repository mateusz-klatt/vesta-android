package ie.klatt.vesta

import ie.klatt.vesta.generated.hestia.LoginRequest
import ie.klatt.vesta.generated.hestia.LoginSuccess
import java.net.HttpURLConnection
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

internal enum class HestiaRole { Viewer, Operator, Admin, Unknown }

internal sealed interface HestiaIdentity {
    data object AuthenticationOff : HestiaIdentity
    data object SignInRequired : HestiaIdentity
    data class User(val name: String, val role: HestiaRole) : HestiaIdentity
}

internal val HestiaIdentity.allowsSwitchControl: Boolean
    get() = when (this) {
        HestiaIdentity.AuthenticationOff -> true
        is HestiaIdentity.User -> role == HestiaRole.Operator || role == HestiaRole.Admin
        HestiaIdentity.SignInRequired -> false
    }

internal class HestiaSession(
    val origin: HestiaOrigin,
    val user: String,
    internal val bearerToken: String,
)

internal fun HestiaSession?.tokenFor(origin: HestiaOrigin): String? {
    if (this != null && this.origin != origin) throw HestiaFailure(HestiaFailureKind.Unauthorized)
    return this?.bearerToken
}

internal data class HestiaHomeSummary(
    val total: Int,
    val confirmed: Int,
    val unknown: Int,
    val mode: String?,
    val rooms: List<HestiaRoom> = emptyList(),
    val climate: HestiaClimate? = null,
    val airConditioning: HestiaAirConditioning? = null,
)

internal enum class HestiaFailureKind {
    Unauthorized, Forbidden, Redirect, Network, InvalidResponse, DeviceUnavailable,

    /** Hestia refused one command and sent nothing, for example for a device marked as inactive. */
    CommandRefused,
}

internal class HestiaFailure(val kind: HestiaFailureKind) : Exception(kind.name)

/**
 * What a logout's reply means for a queued bearer. Any 2xx (with or without `ok`) or a 401 is done; a timeout,
 * a network error or a transient status (408, 429, 502, 503, 504) is retried later; any other status is dropped,
 * as sending it again cannot help. [Retry] and [Drop] name the failure a sign-out shows.
 */
internal sealed interface HestiaLogoutOutcome {
    data object Done : HestiaLogoutOutcome
    data class Retry(val kind: HestiaFailureKind) : HestiaLogoutOutcome
    data class Drop(val kind: HestiaFailureKind) : HestiaLogoutOutcome
}

internal fun hestiaLogoutOutcome(status: Int): HestiaLogoutOutcome = when (status) {
    in 200..299, HttpURLConnection.HTTP_UNAUTHORIZED -> HestiaLogoutOutcome.Done
    HttpURLConnection.HTTP_CLIENT_TIMEOUT, 429, HttpURLConnection.HTTP_BAD_GATEWAY,
    HttpURLConnection.HTTP_UNAVAILABLE, HttpURLConnection.HTTP_GATEWAY_TIMEOUT ->
        HestiaLogoutOutcome.Retry(HestiaFailureKind.InvalidResponse)
    HttpURLConnection.HTTP_FORBIDDEN -> HestiaLogoutOutcome.Drop(HestiaFailureKind.Forbidden)
    in 300..399 -> HestiaLogoutOutcome.Drop(HestiaFailureKind.Redirect)
    else -> HestiaLogoutOutcome.Drop(HestiaFailureKind.InvalidResponse)
}

internal class HestiaApi(
    private val transport: HestiaTransport = HttpsHestiaTransport(),
    private val eventSource: HestiaEventSource = HttpsHestiaEventSource(),
    /** Live `alarm` frames for the alarm screen; tests inject their own. */
    val alarmEvents: HestiaAlarmEventSource = HttpsHestiaEventSource(),
) {
    val calendar = HestiaCalendarApi(transport)
    val alarm = HestiaAlarmApi(transport)
    val alarmPresence = HestiaAlarmPresenceApi(transport)
    val deviceExchange = HestiaDeviceExchangeApi(transport)
    val receiptInbox = HestiaReceiptInboxApi(transport)
    val receiptGroups = HestiaReceiptGroupsApi(receiptInbox)
    val budget = HestiaBudgetApi(transport)
    val budgetTransactions = HestiaBudgetTransactionsApi(transport)
    val qrLogin = HestiaQrLoginApi(transport)

    fun receiptSubmission(access: HestiaPairedDeviceAccess, isCurrent: () -> Boolean) =
        HestiaReceiptSubmissionApi(access.authorization, access.credential, isCurrent, transport)

    suspend fun whoami(origin: HestiaOrigin, session: HestiaSession? = null): HestiaIdentity {
        val response = transport.execute(HestiaRequest(origin, "GET", "/api/whoami", session.tokenFor(origin)))
        if (response.status == HttpURLConnection.HTTP_UNAUTHORIZED && session == null) {
            return HestiaIdentity.SignInRequired
        }
        val identity = response.json()
        if (identity["user"] == JsonNull && identity["role"] == JsonNull) {
            return HestiaIdentity.AuthenticationOff
        }
        val user = identity.string("user")?.takeIf { it.isNotBlank() }
        if (user == null) {
            if (session == null) return HestiaIdentity.SignInRequired
            throw HestiaFailure(HestiaFailureKind.InvalidResponse)
        }
        val roleName = identity.string("role")
        if (session != null && roleName == null && identity["role"] != JsonNull) {
            throw HestiaFailure(HestiaFailureKind.InvalidResponse)
        }
        val role = when (roleName) {
            "viewer" -> HestiaRole.Viewer
            "operator" -> HestiaRole.Operator
            "admin" -> HestiaRole.Admin
            else -> HestiaRole.Unknown
        }
        return HestiaIdentity.User(user, role)
    }

    suspend fun login(origin: HestiaOrigin, user: String, password: String): HestiaSession {
        val body = LoginWireJson.encodeToString(
            LoginRequest.serializer(),
            LoginRequest(user = user, password = password, bearer = true),
        )
        val reply = transport.execute(HestiaRequest(origin, "POST", "/api/login", body = body)).json()
        // The typed decoder also accepts quoted booleans.
        if (!reply.isOk()) throw HestiaFailure(HestiaFailureKind.InvalidResponse)
        val success = try {
            LoginWireJson.decodeFromJsonElement(LoginSuccess.serializer(), reply)
        } catch (_: SerializationException) {
            throw HestiaFailure(HestiaFailureKind.InvalidResponse)
        }
        val authenticatedUser = success.user.takeIf { it.isNotBlank() }
            ?: throw HestiaFailure(HestiaFailureKind.InvalidResponse)
        val token = success.token?.takeIf(BearerTokenPattern::matches)
            ?: throw HestiaFailure(HestiaFailureKind.InvalidResponse)
        return HestiaSession(origin, authenticatedUser, token)
    }

    suspend fun discovery(origin: HestiaOrigin, session: HestiaSession? = null): HestiaHomeSummary {
        val snapshot = transport.execute(
            HestiaRequest(origin, "GET", "/api/discovery", session.tokenFor(origin)),
        ).json()
        val summary = snapshot["summary"] as? JsonObject ?: throw HestiaFailure(HestiaFailureKind.InvalidResponse)
        return HestiaHomeSummary(
            total = summary.counter("total"),
            confirmed = summary.counter("confirmed"),
            unknown = summary.counter("unknown"),
            mode = snapshot.string("mode"),
            rooms = snapshot.hestiaRooms(),
            climate = snapshot.hestiaClimate(),
            airConditioning = snapshot.hestiaAirConditioning(),
        )
    }

    suspend fun sendIr(origin: HestiaOrigin, session: HestiaSession?, command: HestiaIrCommand) {
        val body = buildJsonObject {
            put("file", command.file)
            put("button", command.button)
        }.toString()
        postControl(origin, session, "/api/ir", body)
    }

    suspend fun setSwitch(origin: HestiaOrigin, session: HestiaSession?, node: Int, on: Boolean, endpoint: Int? = null) {
        require(endpoint == null || endpoint in 1..2)
        control(origin, session, node) {
            put("op", "switch")
            put("on", on)
            if (endpoint != null) put("endpoint", endpoint)
        }
    }

    suspend fun setBlindPosition(origin: HestiaOrigin, session: HestiaSession?, node: Int, value: Int) {
        require(value in 0..99)
        control(origin, session, node) {
            put("op", "cover")
            put("value", value)
        }
    }

    suspend fun setThermostatPower(origin: HestiaOrigin, session: HestiaSession?, node: Int, on: Boolean) {
        control(origin, session, node) {
            put("op", "thermostat_power")
            put("on", on)
        }
    }

    suspend fun setThermostatTemperature(origin: HestiaOrigin, session: HestiaSession?, node: Int, celsius: Int) {
        require(celsius in HestiaThermostat.TargetRange)
        control(origin, session, node) {
            put("op", "thermostat")
            put("celsius", celsius)
        }
    }

    suspend fun runScene(origin: HestiaOrigin, session: HestiaSession?, scene: HestiaScene) {
        postScene(origin, session, scene.operation)
    }

    suspend fun setAllBlindsPosition(origin: HestiaOrigin, session: HestiaSession?, value: Int) {
        require(value in 0..99)
        postScene(origin, session, "blinds_set", value)
    }

    private suspend fun postScene(origin: HestiaOrigin, session: HestiaSession?, operation: String, value: Int? = null) {
        val body = buildJsonObject {
            put("op", operation)
            if (value != null) put("value", value)
        }.toString()
        postControl(origin, session, "/api/scene", body)
    }

    private suspend fun control(
        origin: HestiaOrigin,
        session: HestiaSession?,
        node: Int,
        fields: JsonObjectBuilder.() -> Unit,
    ) {
        require(node in 0..255)
        val body = buildJsonObject {
            put("node", node)
            fields()
        }.toString()
        postControl(origin, session, "/api/control", body)
    }

    private suspend fun postControl(origin: HestiaOrigin, session: HestiaSession?, path: String, body: String) {
        val response = transport.execute(HestiaRequest(origin, "POST", path, session.tokenFor(origin), body))
        if (response.status == HttpURLConnection.HTTP_UNAVAILABLE) {
            throw HestiaFailure(HestiaFailureKind.DeviceUnavailable)
        }
        if (response.status == HttpURLConnection.HTTP_BAD_REQUEST) {
            throw HestiaFailure(HestiaFailureKind.CommandRefused)
        }
        if (!response.json().isOk()) throw HestiaFailure(HestiaFailureKind.InvalidResponse)
    }

    /** Logs the bearer out; the outcome tells a queued revocation whether to leave the queue. */
    suspend fun logout(session: HestiaSession): HestiaLogoutOutcome {
        val response = try {
            transport.execute(HestiaRequest(session.origin, "POST", HestiaLogoutPath, session.bearerToken))
        } catch (failure: HestiaFailure) {
            return if (failure.kind == HestiaFailureKind.Network) {
                HestiaLogoutOutcome.Retry(failure.kind)
            } else {
                HestiaLogoutOutcome.Drop(failure.kind)
            }
        }
        return hestiaLogoutOutcome(response.status)
    }

    fun updates(origin: HestiaOrigin, session: HestiaSession?): Flow<Set<String>> =
        eventSource.updates(origin, session.tokenFor(origin))

    private fun JsonObject.string(field: String): String? =
        (this[field] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonObject.isOk(): Boolean =
        (this["ok"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull == true

    private fun JsonObject.counter(field: String): Int =
        (this[field] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.takeIf { it >= 0 }
            ?: throw HestiaFailure(HestiaFailureKind.InvalidResponse)

    private companion object {
        val LoginWireJson = Json { ignoreUnknownKeys = true }
        val BearerTokenPattern = Regex("[A-Za-z0-9._~+/-]+=*")
    }
}
