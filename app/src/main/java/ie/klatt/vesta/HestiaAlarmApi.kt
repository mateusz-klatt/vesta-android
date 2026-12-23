package ie.klatt.vesta

import java.time.Instant
import java.util.UUID
import kotlin.math.ceil
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/** Hestia contract that first accepts `/api/alarm/push-token`; hestia refuses an older header there. */
internal const val HestiaAlarmPushContract = "0.91.0"

/** `/api/events` carries `alarm` frames only for this contract or newer. */
internal const val HestiaAlarmEventsContract = "0.90.0"

internal const val HestiaAlarmStatusPath = "/api/alarm/status"
internal const val HestiaAlarmEventsPath = "/api/alarm/events"
internal const val HestiaAlarmModePath = "/api/alarm/mode"
internal const val HestiaAlarmAckPath = "/api/alarm/events/ack"
internal const val HestiaAlarmAckAllPath = "/api/alarm/events/ack-all"
internal const val HestiaAlarmLeaveOutPath = "/api/alarm/members/leave-out"
internal const val HestiaAlarmPushTokenPath = "/api/alarm/push-token"
internal const val HestiaAuthFeaturesPath = "/api/auth/features"

/** Hestia contract that adds `/api/alarm/events/ack-all`; hestia refuses an older header there. */
internal const val HestiaAlarmAckAllContract = "0.103.0"

/**
 * Hestia contract that tells which members Auto doesn't count and lets a manager leave them out. An older hestia
 * ignores it on the status, which then has no such fields.
 */
internal const val HestiaAlarmMembersContract = "0.104.0"

/**
 * Hestia contract of the presence-device routes. Only those two calls send it: hestia refuses them without it, and
 * every other route keeps its own.
 */
internal const val HestiaAlarmDevicesContract = "0.94.0"

/** The list since hestia #541 also says until when a pairing is valid. An older hestia refuses this number. */
internal const val HestiaAlarmDevicesListContract = "0.107.0"
internal const val HestiaAlarmDevicesPath = "/api/alarm/devices"
internal const val HestiaAlarmDevicesUnenrollPath = "/api/alarm/devices/unenroll"

internal const val HestiaAlarmViewPermission = "alarm.view"
/** Required on top of alarm control to manage presence devices, and for any alarm access below contract 0.103.0. */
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

/** Why Auto can't arm the alarm. A future value is [Unknown]. */
internal enum class AlarmIdleReason { NoDevice, SilentDevices, LocationUnknown, MemberNotCounted, Unknown }

/** Why Auto doesn't count a member. A future value is [Unknown]: not counted. */
internal enum class AlarmUncountedStatus {
    /** Counted before, so Auto doesn't arm until they are counted again or left out. */
    Missing,

    /** Dropped out while the alarm was armed, so Auto can stay armed or arm again without them. */
    Held,

    /** A manager confirmed that Auto may arm without them. */
    LeftOut,
    NeverCounted,
    Unknown,
}

internal enum class AlarmEventKind { Door, Motion, Unknown }

internal enum class AlarmEventState { Pending, Fired, Cancelled, Unknown }

internal data class AlarmMember(val username: String, val place: AlarmMemberPlace)

internal data class AlarmUncountedMember(val username: String, val status: AlarmUncountedStatus)

/** A manager's choice about a member Auto doesn't count: let it arm without them, or take that back. */
internal data class AlarmLeaveOut(val username: String, val leftOut: Boolean)

internal data class AlarmEvent(
    val id: String,
    val node: Int?,
    val kind: AlarmEventKind,
    val occurredAt: Double,
    val state: AlarmEventState,
    val ackedBy: String?,
    val ackedAt: Double?,
    /** When the alarm fired. Only the event list has it, and an undated fire has none. */
    val fireAt: Double? = null,
) {
    val isAcknowledged: Boolean get() = ackedAt != null || ackedBy != null

    /** Hestia acknowledges only a fired event, once. */
    val canAcknowledge: Boolean get() = state == AlarmEventState.Fired && !isAcknowledged

    /** Whether acknowledging everything through [boundary] covers this event, by hestia's rule. */
    fun isAcknowledgedThrough(boundary: AlarmEvent): Boolean = canAcknowledge && (
        id == boundary.id ||
            AlarmEventOrder.compare(this, boundary) < 0 &&
            fireAt != null && boundary.fireAt != null && fireAt <= boundary.fireAt
        )
}

/** The order of hestia's event history, oldest first. */
internal val AlarmEventOrder: Comparator<AlarmEvent> = compareBy({ it.occurredAt }, { it.id })

internal data class AlarmStatus(
    val mode: AlarmMode,
    val effectiveArmed: Boolean,
    val household: AlarmHousehold,
    val members: List<AlarmMember>,
    val lastEvent: AlarmEvent?,
    /** Null in another mode, while Auto can arm, and from an older hestia. */
    val autoIdleReason: AlarmIdleReason? = null,
    /** Empty from an older hestia. They matter only in Auto. */
    val uncountedMembers: List<AlarmUncountedMember> = emptyList(),
) {
    /** Why Auto can't arm the alarm right now. */
    val idleReason: AlarmIdleReason? get() = autoIdleReason.takeIf { mode == AlarmMode.Auto }

    /** The members Auto arms or waits without. */
    val uncountedInAuto: List<AlarmUncountedMember> get() = if (mode == AlarmMode.Auto) uncountedMembers else emptyList()

    /** With nobody counted Auto can't arm, whoever is left out. */
    val isNobodyCounted: Boolean get() = members.isEmpty()

    /** Changing the mode ends a hold: Auto then waits for the member again. */
    val canStartAfresh: Boolean get() = !isNobodyCounted && uncountedInAuto.any { it.status == AlarmUncountedStatus.Held }
}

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
    /** From then on it reports only with a new pairing: using this one doesn't extend it. Null from an older hestia. */
    val pairingEndsAt: Double? = null,
    /** That moment is near or past. */
    val needsNewPairing: Boolean = false,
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

/** Outcome of `POST /api/alarm/events/ack-all` (contract 0.103.0). */
internal sealed interface HestiaAlarmAckAll {
    data class Done(val acknowledged: Int) : HestiaAlarmAckAll

    /** A hestia without 0.103.0: missing route (404 without `alarm_event_missing`, 405, 410, 501) or 400 `contract_version_invalid`. */
    data object Unsupported : HestiaAlarmAckAll

    /** 400 invalid request. */
    data object InvalidRequest : HestiaAlarmAckAll

    /** 401 authentication required. */
    data object Unauthorized : HestiaAlarmAckAll

    /** 403 permission or origin denied. */
    data object Forbidden : HestiaAlarmAckAll

    /** 404 `alarm_event_missing`: unknown or expired boundary event. */
    data object BoundaryMissing : HestiaAlarmAckAll

    /** 409 `alarm_event_not_fired`: boundary is pending or cancelled. */
    data object NotFired : HestiaAlarmAckAll

    /** 429 rate limited; [retryAfterSeconds] is positive seconds from `Retry-After` when valid. */
    data class RateLimited(val retryAfterSeconds: Int?) : HestiaAlarmAckAll

    /** 503 alarm database or authorization unavailable. */
    data object Unavailable : HestiaAlarmAckAll

    /** Network error, redirect, other 5xx, or an unreadable reply. */
    data object Failed : HestiaAlarmAckAll
}

/**
 * The manager-session alarm routes. The mode and single acknowledgement send no contract version.
 * The status and `/api/alarm/members/leave-out` send [HestiaAlarmMembersContract].
 * The event list, `/api/alarm/events/ack-all` and its `/api/auth/features` probe send [HestiaAlarmAckAllContract].
 * 401 and 403 are thrown as [HestiaFailure] on the base routes; a route an older server lacks reads as [HestiaAlarmRead.Unavailable].
 */
internal class HestiaAlarmApi(
    private val transport: HestiaTransport,
    private val now: () -> Instant,
) {
    constructor(transport: HestiaTransport = HttpsHestiaTransport()) : this(transport, Instant::now)
    val devices = HestiaAlarmDevicesApi(transport)

    suspend fun status(session: HestiaSession): HestiaAlarmRead<AlarmStatus> {
        val response = transport.execute(
            HestiaRequest(
                session.origin, "GET", HestiaAlarmStatusPath, session.bearerToken, contractVersion = HestiaAlarmMembersContract,
            ),
        )
        if (response.status in MissingRouteStatuses) return HestiaAlarmRead.Unavailable
        return HestiaAlarmRead.Loaded(decodeAlarmStatus(response.json()))
    }

    suspend fun events(session: HestiaSession, cursor: String? = null): HestiaAlarmRead<AlarmEventsPage> {
        val query = buildMap {
            put("limit", AlarmEventsPageSize.toString())
            cursor?.let { put("cursor", it) }
        }
        val response = transport.execute(
            // An older server ignores the version and leaves out fire_at.
            HestiaRequest(
                session.origin, "GET", HestiaAlarmEventsPath, session.bearerToken,
                query = query, contractVersion = HestiaAlarmAckAllContract,
            ),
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

    /**
     * Answers whether the alarm is armed now: either choice can arm or disarm it at once. [HestiaAlarmWrite.Stale] is a
     * member who is gone, was counted again or never counted.
     */
    suspend fun leaveOut(session: HestiaSession, choice: AlarmLeaveOut): HestiaAlarmWrite<Boolean> {
        val body = buildJsonObject {
            put("username", choice.username)
            put("left_out", choice.leftOut)
        }.toString()
        val response = transport.execute(
            HestiaRequest(
                session.origin, "POST", HestiaAlarmLeaveOutPath, session.bearerToken, body,
                contractVersion = HestiaAlarmMembersContract,
            ),
        )
        // Without its code a 404 is an older hestia without this route.
        if (response.status == 404 && response.body.jsonObjectOrNull()?.string("error") != "alarm_member_missing") {
            return HestiaAlarmWrite.Failed
        }
        return write(response) { root ->
            if (root.string("username") != choice.username || root.boolean("left_out") != choice.leftOut) throw invalid()
            root.boolean("effective_armed") ?: throw invalid()
        }
    }

    /**
     * Probes `/api/auth/features` at contract 0.103.0 without a session bearer. Hestia omits all versioned flags when
     * asked for a contract newer than it serves, and emits them as booleans when 0.103.0 is supported.
     */
    suspend fun supportsAckAll(origin: HestiaOrigin): Boolean {
        val response = try {
            transport.execute(
                HestiaRequest(origin, "GET", HestiaAuthFeaturesPath, contractVersion = HestiaAlarmAckAllContract),
            )
        } catch (_: HestiaFailure) {
            return false
        }
        if (response.status != 200) return false
        return response.body.jsonObjectOrNull()?.alarm0103Support() == true
    }

    suspend fun acknowledgeAll(session: HestiaSession, boundaryEventId: String): HestiaAlarmAckAll {
        val body = buildJsonObject { put("through", boundaryEventId) }.toString()
        val request = HestiaRequest(
            session.origin,
            "POST",
            HestiaAlarmAckAllPath,
            session.bearerToken,
            body,
            contractVersion = HestiaAlarmAckAllContract,
        )
        val response = try {
            transport.execute(request)
        } catch (_: HestiaFailure) {
            return HestiaAlarmAckAll.Failed
        }
        val reply = response.body.jsonObjectOrNull()
        if (response.status == 200) {
            val acknowledged = reply?.takeIf { it["ok"] == JsonPrimitive(true) }?.nonNegativeInt("acknowledged")
            return if (acknowledged != null) HestiaAlarmAckAll.Done(acknowledged) else HestiaAlarmAckAll.Failed
        }
        val code = reply?.takeIf { it["ok"] != JsonPrimitive(true) }?.string("error")
        return when (response.status) {
            400 -> if (code == "contract_version_invalid") HestiaAlarmAckAll.Unsupported else HestiaAlarmAckAll.InvalidRequest
            401 -> HestiaAlarmAckAll.Unauthorized
            403 -> HestiaAlarmAckAll.Forbidden
            404 -> if (code == "alarm_event_missing") HestiaAlarmAckAll.BoundaryMissing else HestiaAlarmAckAll.Unsupported
            405, 410, 501 -> HestiaAlarmAckAll.Unsupported
            409 -> if (code == null || code == "alarm_event_not_fired") HestiaAlarmAckAll.NotFired else HestiaAlarmAckAll.Failed
            429 -> HestiaAlarmAckAll.RateLimited(retryAfterSeconds(response.retryAfter))
            503 -> HestiaAlarmAckAll.Unavailable
            else -> HestiaAlarmAckAll.Failed
        }
    }

    private fun retryAfterSeconds(header: String?): Int? {
        val delay = HestiaQrLoginApi.retryAfter(header, now()) ?: return null
        return if (delay > 0.0) ceil(delay).toInt() else null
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

private val Alarm0103VersionedFeatureFlags = listOf(
    "budget_native_edit",
    "budget_delegated_read",
    "receipt_device_group_detail",
    "receipt_device_evidence",
    "receipt_device_transaction_search",
)

/**
 * Support for contract 0.103.0, or null when the features reply leaves it unresolved. Hestia omits all versioned
 * flags when asked for a contract newer than it serves, and emits them as booleans when 0.103.0 is supported.
 */
internal fun JsonObject.alarm0103Support(): Boolean? {
    val contract = (this["auth_contract"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
    if (contract == null || contract < 2) return null
    val features = this["features"] as? JsonArray ?: return null
    if (features.any { it !is JsonPrimitive || !it.isString }) return null
    val origin = this["qr_origin"]
    if (origin != JsonNull && (origin !is JsonPrimitive || !origin.isString)) return null
    return when {
        Alarm0103VersionedFeatureFlags.none(::containsKey) -> false
        Alarm0103VersionedFeatureFlags.all { boolean(it) != null } -> true
        else -> null
    }
}

/**
 * The presence-device routes of hestia #453, written by hand: the pinned contract does not include them. Every outcome
 * is a value, so a refusal here is never taken for one of the alarm screen's own.
 */
internal class HestiaAlarmDevicesApi(private val transport: HestiaTransport = HttpsHestiaTransport()) {
    suspend fun list(session: HestiaSession): AlarmDevicesReply<List<AlarmDevice>> = send(
        session, "GET", HestiaAlarmDevicesPath, null, HestiaAlarmDevicesListContract, ::decodeAlarmDevices,
        olderContract = HestiaAlarmDevicesContract,
    )

    suspend fun unenroll(session: HestiaSession, deviceId: String): AlarmDevicesReply<AlarmDeviceRemoval> {
        val body = buildJsonObject { put("device_id", deviceId) }.toString()
        return send(session, "POST", HestiaAlarmDevicesUnenrollPath, body, HestiaAlarmDevicesContract, ::decodeAlarmDeviceRemoval)
    }

    private suspend fun <T : Any> send(
        session: HestiaSession,
        method: String,
        path: String,
        body: String?,
        contract: String,
        decode: (JsonObject) -> T?,
        olderContract: String? = null,
    ): AlarmDevicesReply<T> {
        val request = HestiaRequest(session.origin, method, path, session.bearerToken, body, contractVersion = contract)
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
        if (olderContract != null && response.status == 400 && code == "contract_version_invalid") {
            // An older hestia is asked again with the contract that it knows.
            return send(session, method, path, body, olderContract, decode)
        }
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
internal enum class AlarmPushResult { Done, Retry, Rejected, Unavailable, SignedOut }

internal interface AlarmPushRegistrar {
    suspend fun register(session: HestiaSession, installId: String, token: String): AlarmPushResult
    suspend fun unregister(session: HestiaSession, installId: String): AlarmPushResult
}

/**
 * `/api/alarm/push-token` with the signed-in session, which hestia authorizes as it does the alarm screen. The install id is a
 * random UUID that names this installation only; the FCM token is never logged.
 */
internal class HestiaAlarmPushApi(private val transport: HestiaTransport = HttpsHestiaTransport()) : AlarmPushRegistrar {
    override suspend fun register(session: HestiaSession, installId: String, token: String): AlarmPushResult {
        val body = buildJsonObject {
            put("provider", "fcm")
            put("device_install_id", installId)
            put("token", token)
        }.toString()
        return send(session, "POST", body)
    }

    override suspend fun unregister(session: HestiaSession, installId: String): AlarmPushResult =
        send(session, "DELETE", buildJsonObject { put("device_install_id", installId) }.toString())

    private suspend fun send(session: HestiaSession, method: String, body: String): AlarmPushResult {
        val response = try {
            transport.execute(
                HestiaRequest(
                    session.origin,
                    method,
                    HestiaAlarmPushTokenPath,
                    session.bearerToken,
                    body,
                    contractVersion = HestiaAlarmPushContract,
                ),
            )
        } catch (failure: HestiaFailure) {
            return if (failure.kind == HestiaFailureKind.Network) AlarmPushResult.Retry else AlarmPushResult.Rejected
        }
        return when (response.status) {
            200 -> AlarmPushResult.Done
            401 -> AlarmPushResult.SignedOut
            404, 405, 410, 501 -> AlarmPushResult.Unavailable
            408, 429, 500, 502, 503, 504 -> AlarmPushResult.Retry
            else -> AlarmPushResult.Rejected
        }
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
    val uncounted = (root["uncounted_members"] as? JsonArray).orEmpty().mapNotNull { element ->
        val member = element as? JsonObject ?: return@mapNotNull null
        AlarmUncountedMember(member.string("username") ?: return@mapNotNull null, uncountedStatus(member.string("status")))
    }
    val last = (root["last_event"] as? JsonObject)?.let(::decodeAlarmEventOrNull)
    val idle = root.string("auto_idle_reason")?.let(::idleReason)
    return AlarmStatus(mode, armed, household(root.string("household")), members, last, idle, uncounted)
}

private fun idleReason(value: String): AlarmIdleReason = when (value) {
    "no_device" -> AlarmIdleReason.NoDevice
    "silent_devices" -> AlarmIdleReason.SilentDevices
    "location_unknown" -> AlarmIdleReason.LocationUnknown
    "member_not_counted" -> AlarmIdleReason.MemberNotCounted
    else -> AlarmIdleReason.Unknown
}

private fun uncountedStatus(value: String?): AlarmUncountedStatus = when (value) {
    "missing" -> AlarmUncountedStatus.Missing
    "held" -> AlarmUncountedStatus.Held
    "left_out" -> AlarmUncountedStatus.LeftOut
    "never_counted" -> AlarmUncountedStatus.NeverCounted
    else -> AlarmUncountedStatus.Unknown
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
        fireAt = root.number("fire_at"),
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
        pairingEndsAt = root.number("credential_ends_at"),
        needsNewPairing = root.boolean("credential_ending") ?: false,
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

private fun JsonObject.nonNegativeInt(name: String): Int? {
    val primitive = this[name] as? JsonPrimitive ?: return null
    if (primitive.isString || primitive is JsonNull) return null
    return primitive.intOrNull?.takeIf { it >= 0 }
}
