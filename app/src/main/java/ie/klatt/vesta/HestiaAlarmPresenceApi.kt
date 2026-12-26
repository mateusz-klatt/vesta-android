package ie.klatt.vesta

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal data class AlarmPresenceDecoded(
    val state: AlarmPresenceValue,
    val deviceId: String,
    val reportedAt: Double,
    val effectiveArmed: Boolean,
)

/**
 * Decodes `POST /api/alarm/presence`. An unknown `state` becomes [AlarmPresenceValue.Unknown]
 * and does not fail the document. A body that is not JSON yields null.
 */
internal fun decodeAlarmPresence(body: String): AlarmPresenceDecoded? {
    if (body.length > MaxPresenceBytes) return null
    val root = try {
        Json.parseToJsonElement(body) as? JsonObject
    } catch (_: SerializationException) {
        return null
    } ?: return null
    if (root["ok"] != JsonPrimitive(true)) return null
    val stateText = root["state"].presenceString() ?: return null
    val state = when (stateText) {
        AlarmPlace.Home.wire -> AlarmPresenceValue.Home
        AlarmPlace.Away.wire -> AlarmPresenceValue.Away
        else -> AlarmPresenceValue.Unknown
    }
    val deviceId = root["device_id"].presenceString().orEmpty()
    val reportedAt = root["reported_at"].finiteNumber() ?: 0.0
    val armed = root["effective_armed"].presenceBoolean() ?: false
    if (state != AlarmPresenceValue.Unknown && (deviceId.isEmpty() || root["reported_at"].finiteNumber() == null ||
            root["effective_armed"].presenceBoolean() == null)
    ) {
        return null
    }
    return AlarmPresenceDecoded(state, deviceId, reportedAt, armed)
}

/**
 * Reports home or away. The contract header is omitted: hestia accepts this route without one.
 * [isCurrent] is checked again immediately before the request is written.
 */
internal class HestiaAlarmPresenceApi(
    private val transport: HestiaTransport = HttpsHestiaTransport(),
) : AlarmPresenceReporter {
    override suspend fun report(
        credential: AlarmReporterCredential,
        place: AlarmPlace,
        isCurrent: () -> Boolean,
    ): AlarmReportResult = executeReport(
        credential,
        buildJsonObject { put("state", place.wire) }.toString(),
        isCurrent,
    )

    /**
     * Checks whether an ended token was removed from the alarm before auto-renewal asks for `presence_opt_in`.
     * Uses [place] when known, or `{}` otherwise (hestia checks removal/expiry before parsing the body).
     */
    suspend fun probeExpiredToken(
        credential: AlarmReporterCredential,
        place: AlarmPlace?,
        expectedAdmissionRevision: Long? = null,
        isCurrent: () -> Boolean = { true },
    ): AlarmReportResult = executeReport(
        credential,
        if (place != null) buildJsonObject { put("state", place.wire) }.toString() else "{}",
        isCurrent = isCurrent,
        allowExpiredPresenceProbe = true,
        expiredProbeRevision = expectedAdmissionRevision,
    )

    private suspend fun executeReport(
        credential: AlarmReporterCredential,
        body: String,
        isCurrent: () -> Boolean,
        allowExpiredPresenceProbe: Boolean = false,
        expiredProbeRevision: Long? = null,
    ): AlarmReportResult {
        if (!isCurrent()) return AlarmReportResult.Skipped
        val request = HestiaRequest(
            credential.origin,
            "POST",
            HestiaAlarmPresencePath,
            credential.token,
            body,
            allowExpiredPresenceProbe = allowExpiredPresenceProbe,
            expiredProbeRevision = expiredProbeRevision,
        )
        val response = try {
            if (!isCurrent()) return AlarmReportResult.Skipped
            transport.execute(request)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: HestiaFailure) {
            return AlarmReportResult.Retry
        } catch (_: Exception) {
            return AlarmReportResult.Retry
        }
        if (!isCurrent()) return AlarmReportResult.Skipped
        return when (response.status) {
            200 -> when (val decoded = decodeAlarmPresence(response.body)) {
                // Not hestia's answer, but the page of a proxy in front of it.
                null -> AlarmReportResult.Retry
                else -> if (decoded.state == AlarmPresenceValue.Unknown) {
                    AlarmReportResult.Degraded
                } else {
                    AlarmReportResult.Recorded
                }
            }
            401 -> when (response.errorCode()) {
                HestiaDeviceTokenExpired -> AlarmReportResult.DeviceExpired
                "device_token_invalid" -> AlarmReportResult.Unrecognized
                "device_token_revoked" -> AlarmReportResult.Refused
                else -> AlarmReportResult.Retry
            }
            403 -> when (response.errorCode()) {
                "alarm_presence_replaced" -> AlarmReportResult.Replaced
                in PresenceRefusals -> AlarmReportResult.Refused
                else -> AlarmReportResult.Retry
            }
            // Only the alarm's own codes are about the report. Others, as for a cut-off body, are about the connection.
            400 -> if (response.errorCode()?.startsWith("alarm_") == true) {
                AlarmReportResult.Rejected
            } else {
                AlarmReportResult.Retry
            }
            // Also 404, 405, 410 and 501: a proxy can give them while hestia is being deployed, so they say nothing about
            // whether this phone may report. Only hestia's permission list does. The same goes for a 401 or 403 above
            // without a code that hestia gives here.
            else -> AlarmReportResult.Retry
        }
    }
}

/** hestia's own codes for a token without presence.report, or one that is no longer enrolled. */
private val PresenceRefusals = setOf("budget_forbidden", "auth_forbidden", "alarm_device_forbidden")

private const val MaxPresenceBytes = 32 * 1024

private fun kotlinx.serialization.json.JsonElement?.finiteNumber(): Double? {
    val primitive = this as? JsonPrimitive ?: return null
    if (primitive.isString) return null
    val value = primitive.content.toDoubleOrNull() ?: return null
    return value.takeIf { it.isFinite() }
}

private fun kotlinx.serialization.json.JsonElement?.presenceString(): String? =
    (this as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeUnless { it.isEmpty() }

private fun kotlinx.serialization.json.JsonElement?.presenceBoolean(): Boolean? {
    val primitive = this as? JsonPrimitive ?: return null
    if (primitive.isString) return null
    return primitive.content.toBooleanStrictOrNull()
}
