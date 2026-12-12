package ie.klatt.vesta

import java.util.UUID
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Hestia contract that first accepts `/api/alarm/push-token`; hestia refuses an older header there. */
internal const val HestiaAlarmPushContract = "0.91.0"
internal const val HestiaAlarmPushRegistrationContract = "0.102.0"

/** `/api/events` carries `alarm` frames only for this contract or newer. */
internal const val HestiaAlarmEventsContract = "0.90.0"

internal const val HestiaAlarmStatusPath = "/api/alarm/status"
internal const val HestiaAlarmEventsPath = "/api/alarm/events"
internal const val HestiaAlarmModePath = "/api/alarm/mode"
internal const val HestiaAlarmAckPath = "/api/alarm/events/ack"
internal const val HestiaAlarmPushTokenPath = "/api/alarm/push-token"

/**
 * Hestia contract of the presence-device routes. Only those two calls send it: hestia refuses them without it, and
 * every other route keeps its own.
 */
internal const val HestiaAlarmDevicesContract = "0.94.0"
internal const val HestiaAlarmDevicesPath = "/api/alarm/devices"
internal const val HestiaAlarmDevicesUnenrollPath = "/api/alarm/devices/unenroll"

internal const val HestiaAlarmViewPermission = "alarm.view"
/** hestia gates every alarm route on this too, while the capabilities list each grant alone. */
internal const val HestiaAlarmManagePermission = "system.manage_users"
internal const val HestiaAlarmControlPermission = "alarm.control"

/** Unknown future values decode to [Unknown] instead of failing the document. */
internal enum class AlarmMode(val wire: String?) {
    Auto("auto"),
    Armed("armed"),
    Disarmed("disarmed"),
    Unknown(null),
    ;

    companion object {
        fun of(wire: String): AlarmMode = entries.firstOrNull { it.wire == wire } ?: Unknown
        val selectable = listOf(Auto, Armed, Disarmed)
    }
}

internal enum class AlarmHousehold { Empty, Occupied, Unknown }

internal enum class AlarmMemberPlace { Home, Away, Unknown }

internal enum class AlarmEventKind { Door, Motion, Unknown }

internal enum class AlarmEventState { Pending, Fired, Cancelled, Unknown }

internal data class AlarmMember(val username: String, val place: AlarmMemberPlace)

internal data class AlarmEvent(
    val id: String,
    val node: Int?,
    val kind: AlarmEventKind,
    val occurredAt: Double,
    val state: AlarmEventState,
    val ackedBy: String?,
    val ackedAt: Double?,
) {
    val isAcknowledged: Boolean get() = ackedAt != null || ackedBy != null

    /** Hestia acknowledges only a fired event, once. */
    val canAcknowledge: Boolean get() = state == AlarmEventState.Fired && !isAcknowledged
}

internal data class AlarmStatus(
    val mode: AlarmMode,
    val effectiveArmed: Boolean,
    val household: AlarmHousehold,
    val members: List<AlarmMember>,
    val lastEvent: AlarmEvent?,
)

internal data class AlarmEventsPage(val events: List<AlarmEvent>, val nextCursor: String?)

internal const val AlarmEventsPageSize = 50

internal data class AlarmModeChange(val mode: AlarmMode, val effectiveArmed: Boolean, val household: AlarmHousehold)

/** [Unknown] is a platform this app does not know, or none: hestia sends null without a matching push registration. */
internal enum class AlarmDevicePlatform(val label: String?) { Ios("iOS"), Android("Android"), Unknown(null) }

/** [NotReported] is a device that has not reported since it enrolled; an unknown future value is [Unknown]. */
internal enum class AlarmDevicePlace { Home, Away, NotReported, Unknown }

internal data class AlarmDevice(
    val id: String,
    val username: String,
    val name: String,
    val platform: AlarmDevicePlatform,
    val place: AlarmDevicePlace,
    val lastSeenAt: Double?,
    /** hestia has not heard from it for the household's silence threshold, so it no longer counts. */
    val silent: Boolean,
) {
    /** What the list and the confirmation call this device. */
    val title: String get() = name.ifBlank { username }.ifBlank { id }

    /** The person it reports for and, when known, its platform. */
    val owner: String get() = listOfNotNull(username.takeIf { it.isNotBlank() }, platform.label).joinToString(" · ")
}

internal data class AlarmDeviceRemoval(val effectiveArmed: Boolean)

/** Why a presence-device call brought no result. */
internal enum class AlarmDevicesRefusal {
    /** 404 `alarm_device_missing`: the device is already gone. */
    Missing,

    /** A hestia without these routes or this contract. */
    Unsupported,
    Unauthorized,
    Forbidden,
    RateLimited,

    /** A 503, a network error, or a reply this app cannot read: worth another try. */
    Failed,
}

internal sealed interface AlarmDevicesReply<out T> {
    data class Done<T>(val value: T) : AlarmDevicesReply<T>
    data class Refused(val reason: AlarmDevicesRefusal) : AlarmDevicesReply<Nothing>
}

/** A read of an alarm route. [Unavailable] is an older hestia without it, which hides the screen. */
internal sealed interface HestiaAlarmRead<out T> {
    data class Loaded<T>(val value: T) : HestiaAlarmRead<T>
    data object Unavailable : HestiaAlarmRead<Nothing>
}

internal sealed interface HestiaAlarmWrite<out T> {
    data class Done<T>(val value: T) : HestiaAlarmWrite<T>

    /** The event is gone or no longer fired (404 or 409): reload instead of reporting a failure. */
    data object Stale : HestiaAlarmWrite<Nothing>
    data object RateLimited : HestiaAlarmWrite<Nothing>
    data object Failed : HestiaAlarmWrite<Nothing>
}

/**
 * The manager-session alarm routes. Hestia does not negotiate a contract version on them, so none is sent.
 * 401 and 403 are thrown as [HestiaFailure]; a route an older server lacks reads as [HestiaAlarmRead.Unavailable].
 */
internal class HestiaAlarmApi(private val transport: HestiaTransport = HttpsHestiaTransport()) {
    val devices = HestiaAlarmDevicesApi(transport)

    suspend fun status(session: HestiaSession): HestiaAlarmRead<AlarmStatus> {
        val response = transport.execute(HestiaRequest(session.origin, "GET", HestiaAlarmStatusPath, session.bearerToken))
        if (response.status in MissingRouteStatuses) return HestiaAlarmRead.Unavailable
        return HestiaAlarmRead.Loaded(decodeAlarmStatus(response.json()))
    }

    suspend fun events(session: HestiaSession, cursor: String? = null): HestiaAlarmRead<AlarmEventsPage> {
        val query = buildMap {
            put("limit", AlarmEventsPageSize.toString())
            cursor?.let { put("cursor", it) }
        }
        val response = transport.execute(
            HestiaRequest(session.origin, "GET", HestiaAlarmEventsPath, session.bearerToken, query = query),
        )
        if (response.status in MissingRouteStatuses) return HestiaAlarmRead.Unavailable
        return HestiaAlarmRead.Loaded(decodeAlarmEvents(response.json()))
    }

    suspend fun setMode(session: HestiaSession, mode: AlarmMode): HestiaAlarmWrite<AlarmModeChange> {
        val wire = checkNotNull(mode.wire) { "Only a known mode can be set" }
        val body = buildJsonObject { put("mode", wire) }.toString()
        val response = transport.execute(HestiaRequest(session.origin, "PUT", HestiaAlarmModePath, session.bearerToken, body))
        return write(response) { root ->
            val changed = AlarmMode.of(root.string("mode") ?: throw invalid())
            AlarmModeChange(changed, root.boolean("effective_armed") ?: throw invalid(), household(root.string("household")))
        }
    }

    suspend fun acknowledge(session: HestiaSession, eventId: String): HestiaAlarmWrite<AlarmEvent> {
        val body = buildJsonObject { put("id", eventId) }.toString()
        val response = transport.execute(HestiaRequest(session.origin, "POST", HestiaAlarmAckPath, session.bearerToken, body))
        return write(response) { root -> decodeAlarmEvent(root["event"] as? JsonObject ?: throw invalid()) }
    }

    private fun <T> write(response: HestiaResponse, decode: (JsonObject) -> T): HestiaAlarmWrite<T> = when (response.status) {
        200 -> {
            val root = response.json()
            if (root["ok"] != JsonPrimitive(true)) throw invalid()
            HestiaAlarmWrite.Done(decode(root))
        }
        404, 409 -> HestiaAlarmWrite.Stale
        429 -> HestiaAlarmWrite.RateLimited
        401 -> throw HestiaFailure(HestiaFailureKind.Unauthorized)
        403 -> throw HestiaFailure(HestiaFailureKind.Forbidden)
        in 300..399 -> throw HestiaFailure(HestiaFailureKind.Redirect)
        else -> HestiaAlarmWrite.Failed
    }

    private companion object {
        val MissingRouteStatuses = setOf(404, 405, 410, 501)
    }
}

/**
 * The presence-device routes of hestia #453, written by hand: the pinned contract does not include them. Every outcome
 * is a value, so a refusal here is never taken for one of the alarm screen's own.
 */
internal class HestiaAlarmDevicesApi(private val transport: HestiaTransport = HttpsHestiaTransport()) {
    suspend fun list(session: HestiaSession): AlarmDevicesReply<List<AlarmDevice>> =
        send(session, "GET", HestiaAlarmDevicesPath, null, ::decodeAlarmDevices)

    suspend fun unenroll(session: HestiaSession, deviceId: String): AlarmDevicesReply<AlarmDeviceRemoval> {
        val body = buildJsonObject { put("device_id", deviceId) }.toString()
        return send(session, "POST", HestiaAlarmDevicesUnenrollPath, body, ::decodeAlarmDeviceRemoval)
    }

    private suspend fun <T : Any> send(
        session: HestiaSession,
        method: String,
        path: String,
        body: String?,
        decode: (JsonObject) -> T?,
    ): AlarmDevicesReply<T> {
        val request = HestiaRequest(
            session.origin, method, path, session.bearerToken, body, contractVersion = HestiaAlarmDevicesContract,
        )
        val response = try {
            transport.execute(request)
        } catch (_: HestiaFailure) {
            return AlarmDevicesReply.Refused(AlarmDevicesRefusal.Failed)
        }
        val reply = response.body.jsonObjectOrNull()
        if (response.status == 200) {
            val value = reply?.let(decode) ?: return AlarmDevicesReply.Refused(AlarmDevicesRefusal.Failed)
            return AlarmDevicesReply.Done(value)
        }
        val code = reply?.string("error")
        return AlarmDevicesReply.Refused(
            when (response.status) {
                400 -> if (code == "contract_version_invalid") AlarmDevicesRefusal.Unsupported else AlarmDevicesRefusal.Failed
                404 -> if (code == "alarm_device_missing") AlarmDevicesRefusal.Missing else AlarmDevicesRefusal.Unsupported
                405, 410, 501 -> AlarmDevicesRefusal.Unsupported
                401 -> AlarmDevicesRefusal.Unauthorized
                403 -> AlarmDevicesRefusal.Forbidden
                429 -> AlarmDevicesRefusal.RateLimited
                else -> AlarmDevicesRefusal.Failed
            },
        )
    }
}

/** [SignedOut] is a 401: the session ended, and the next sign-in posts again. */
internal enum class AlarmPushResult { Done, Retry, Rejected, Forbidden, Unavailable, SignedOut, RegistrationIdUnsupported }

internal interface AlarmPushRegistrar {
    suspend fun register(
        session: HestiaSession, installId: String, token: String, registrationId: String? = null,
    ): AlarmPushResult
    suspend fun unregister(session: HestiaSession, installId: String, registrationId: String? = null): AlarmPushResult
}

/**
 * `/api/alarm/push-token` with the manager session, which hestia authorizes as it does the alarm screen. The install id is a
 * random UUID that names this installation only; the FCM token is never logged.
 */
internal class HestiaAlarmPushApi(private val transport: HestiaTransport = HttpsHestiaTransport()) : AlarmPushRegistrar {
    override suspend fun register(
        session: HestiaSession, installId: String, token: String, registrationId: String?,
    ): AlarmPushResult {
        if (registrationId != null && (token.length !in 1..4096 || token.any { it !in '!'..'~' })) {
            return AlarmPushResult.Rejected
        }
        val body = buildJsonObject {
            put("provider", "fcm")
            put("device_install_id", installId)
            put("token", token)
            if (registrationId != null) put("registration_id", registrationId)
        }.toString()
        return send(session, "POST", body, installId, registrationId)
    }

    override suspend fun unregister(session: HestiaSession, installId: String, registrationId: String?): AlarmPushResult {
        val body = buildJsonObject {
            put("device_install_id", installId)
            if (registrationId != null) put("registration_id", registrationId)
        }.toString()
        return send(session, "DELETE", body, installId, registrationId)
    }

    private suspend fun send(
        session: HestiaSession, method: String, body: String, installId: String, registrationId: String?,
    ): AlarmPushResult {
        if (registrationId != null && (!PushUuid.matches(installId) || !PushUuid.matches(registrationId))) {
            return AlarmPushResult.Rejected
        }
        val contract = if (registrationId == null) HestiaAlarmPushContract else HestiaAlarmPushRegistrationContract
        val response = try {
            transport.execute(
                HestiaRequest(
                    session.origin,
                    method,
                    HestiaAlarmPushTokenPath,
                    session.bearerToken,
                    body,
                    contractVersion = contract,
                ),
            )
        } catch (failure: HestiaFailure) {
            return if (failure.kind == HestiaFailureKind.Network) AlarmPushResult.Retry else AlarmPushResult.Rejected
        }
        return when (response.status) {
            200 -> if (registrationId == null || response.body.jsonObjectOrNull()?.get("ok") == JsonPrimitive(true)) {
                AlarmPushResult.Done
            } else AlarmPushResult.Retry
            400 -> when (response.errorCode().takeIf { registrationId != null }) {
                "contract_version_invalid", "alarm_invalid_request" -> AlarmPushResult.RegistrationIdUnsupported
                else -> AlarmPushResult.Rejected
            }
            401 -> AlarmPushResult.SignedOut
            403 -> when (response.errorCode()) {
                "auth_forbidden", "alarm_device_forbidden" -> AlarmPushResult.Forbidden
                else -> AlarmPushResult.Rejected
            }
            404, 405, 410 -> AlarmPushResult.Unavailable
            408, 429, in 500..599 -> AlarmPushResult.Retry
            else -> AlarmPushResult.Rejected
        }
    }

    private companion object {
        val PushUuid = Regex("^[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}$")
    }
}

/** A random install id in the form hestia accepts. */
internal fun newAlarmInstallId(): String = UUID.randomUUID().toString()

internal fun decodeAlarmStatus(root: JsonObject): AlarmStatus {
    val mode = AlarmMode.of(root.string("mode") ?: throw invalid())
    val armed = root.boolean("effective_armed") ?: throw invalid()
    val members = (root["members"] as? JsonArray).orEmpty().mapNotNull { element ->
        val member = element as? JsonObject ?: return@mapNotNull null
        val name = member.string("username") ?: return@mapNotNull null
        val place = when (member.string("presence")) {
            "home" -> AlarmMemberPlace.Home
            "away" -> AlarmMemberPlace.Away
            else -> AlarmMemberPlace.Unknown
        }
        AlarmMember(name, place)
    }
    val last = (root["last_event"] as? JsonObject)?.let(::decodeAlarmEventOrNull)
    return AlarmStatus(mode, armed, household(root.string("household")), members, last)
}

internal fun decodeAlarmEvents(root: JsonObject): AlarmEventsPage {
    val events = root["events"] as? JsonArray ?: throw invalid()
    // One malformed record does not hide the others.
    return AlarmEventsPage(
        events.mapNotNull { (it as? JsonObject)?.let(::decodeAlarmEventOrNull) },
        root.string("next_cursor"),
    )
}

internal fun decodeAlarmEvent(root: JsonObject): AlarmEvent = decodeAlarmEventOrNull(root) ?: throw invalid()

private fun decodeAlarmEventOrNull(root: JsonObject): AlarmEvent? {
    val id = root.string("id") ?: return null
    val occurredAt = root.number("occurred_at") ?: return null
    val kind = when (root.string("kind")) {
        "door" -> AlarmEventKind.Door
        "motion" -> AlarmEventKind.Motion
        else -> AlarmEventKind.Unknown
    }
    val state = when (root.string("state")) {
        "pending" -> AlarmEventState.Pending
        "fired" -> AlarmEventState.Fired
        "cancelled" -> AlarmEventState.Cancelled
        else -> AlarmEventState.Unknown
    }
    return AlarmEvent(
        id = id,
        node = root.number("node")?.takeIf { it % 1.0 == 0.0 && it in 0.0..Int.MAX_VALUE.toDouble() }?.toInt(),
        kind = kind,
        occurredAt = occurredAt,
        state = state,
        ackedBy = root.string("acked_by"),
        ackedAt = root.number("acked_at"),
    )
}

/** Null without a `devices` list. Keys this app does not know are ignored, and one malformed record does not hide the others. */
internal fun decodeAlarmDevices(root: JsonObject): List<AlarmDevice>? =
    (root["devices"] as? JsonArray)?.mapNotNull { (it as? JsonObject)?.let(::decodeAlarmDevice) }

private fun decodeAlarmDevice(root: JsonObject): AlarmDevice? {
    val id = root.string("device_id") ?: return null
    val platform = when (root.string("platform")) {
        "ios" -> AlarmDevicePlatform.Ios
        "android" -> AlarmDevicePlatform.Android
        else -> AlarmDevicePlatform.Unknown
    }
    return AlarmDevice(
        id = id,
        username = root.string("username").orEmpty(),
        name = root.string("device_name").orEmpty(),
        platform = platform,
        place = devicePlace(root["state"]),
        lastSeenAt = root.number("last_seen_at"),
        silent = root.boolean("silent") ?: false,
    )
}

private fun devicePlace(state: JsonElement?): AlarmDevicePlace = when (state) {
    null, JsonNull -> AlarmDevicePlace.NotReported
    JsonPrimitive("home") -> AlarmDevicePlace.Home
    JsonPrimitive("away") -> AlarmDevicePlace.Away
    else -> AlarmDevicePlace.Unknown
}

/** Null unless hestia confirmed the removal. Its status tells whether the alarm armed if this reply does not. */
internal fun decodeAlarmDeviceRemoval(root: JsonObject): AlarmDeviceRemoval? {
    if (root["ok"] != JsonPrimitive(true)) return null
    return AlarmDeviceRemoval(root.boolean("effective_armed") ?: false)
}

/** Whether an `/api/events` data frame is an `alarm` live event. */
internal fun isAlarmLiveEvent(data: String): Boolean = data.jsonObjectOrNull()?.string("type") == "alarm"

private fun String.jsonObjectOrNull(): JsonObject? = try {
    Json.parseToJsonElement(this) as? JsonObject
} catch (_: SerializationException) {
    null
}

private fun household(value: String?): AlarmHousehold = when (value) {
    "empty" -> AlarmHousehold.Empty
    "occupied" -> AlarmHousehold.Occupied
    else -> AlarmHousehold.Unknown
}

private fun invalid() = HestiaFailure(HestiaFailureKind.InvalidResponse)

private fun JsonObject.string(name: String): String? =
    (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeUnless { it.isEmpty() }

private fun JsonObject.boolean(name: String): Boolean? {
    val primitive = this[name] as? JsonPrimitive ?: return null
    if (primitive.isString || primitive is JsonNull) return null
    return primitive.content.toBooleanStrictOrNull()
}

private fun JsonObject.number(name: String): Double? {
    val primitive = this[name] as? JsonPrimitive ?: return null
    if (primitive.isString || primitive is JsonNull) return null
    return primitive.content.toDoubleOrNull()?.takeIf { it.isFinite() }
}
