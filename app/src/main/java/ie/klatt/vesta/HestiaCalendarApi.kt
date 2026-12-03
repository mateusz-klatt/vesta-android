package ie.klatt.vesta

import java.net.HttpURLConnection
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

internal sealed interface HestiaCalendarResult {
    data class Page(val agenda: HestiaAgendaPage) : HestiaCalendarResult
    data object Unavailable : HestiaCalendarResult
}

internal class HestiaCalendarApi(private val transport: HestiaTransport = HttpsHestiaTransport()) {
    suspend fun isAvailable(origin: HestiaOrigin, identity: HestiaIdentity, session: HestiaSession?): Boolean {
        val actor = identity as? HestiaIdentity.User
        val authenticationOff = identity == HestiaIdentity.AuthenticationOff
        if (authenticationOff) {
            if (session != null) return false
        } else if (session == null || actor?.name != session.user || origin != session.origin) {
            return false
        }

        val featuresResponse = transport.execute(HestiaRequest(origin, "GET", "/api/auth/features"))
        // Earlier Hestia releases have no public feature endpoint.
        if (featuresResponse.status == HttpURLConnection.HTTP_NOT_FOUND) return false
        val featureDocument = featuresResponse.calendarJson()
        val contract = (featureDocument["auth_contract"] as? JsonPrimitive)
            ?.takeUnless { it.isString }?.intOrNull ?: return false
        if (contract < 2) return false
        val features = featureDocument.stringList("features") ?: return false
        if ("calendar_instances" !in features) return false

        if ("capabilities" !in features) {
            return authenticationOff || (actor != null && actor.role != HestiaRole.Unknown)
        }
        val caps = transport.execute(
            HestiaRequest(origin, "GET", "/api/me/capabilities", session.tokenAt(origin)),
        ).calendarJson()
        val permissions = caps.stringList("installation_permissions") ?: return false
        if (authenticationOff) return caps["user"] == JsonNull
        val user = (caps["user"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        return user == actor?.name && "calendar.view" in permissions
    }

    suspend fun agenda(
        origin: HestiaOrigin,
        session: HestiaSession?,
        from: LocalDate,
        to: LocalDate,
        zone: ZoneId,
        group: String?,
    ): HestiaCalendarResult {
        val query = buildMap {
            put("from", from.toString())
            put("to", to.toString())
            put("tz", zone.id)
            group?.let { put("group", it) }
        }
        val response = transport.execute(
            HestiaRequest(origin, "GET", "/api/calendars/instances", session.tokenAt(origin), query = query),
        )
        if (response.status == HttpURLConnection.HTTP_UNAVAILABLE) return HestiaCalendarResult.Unavailable
        val page = HestiaAgendaPage.decode(response.calendarJson())
            ?: throw HestiaFailure(HestiaFailureKind.InvalidResponse)
        return HestiaCalendarResult.Page(page)
    }
}

private fun HestiaSession?.tokenAt(origin: HestiaOrigin): String? {
    if (this != null && this.origin != origin) throw HestiaFailure(HestiaFailureKind.Unauthorized)
    return this?.bearerToken
}

private fun JsonObject.stringList(field: String): List<String>? = (this[field] as? JsonArray)?.map { value ->
    val string = (value as? JsonPrimitive)?.takeIf { it.isString } ?: return null
    string.content
}

private fun HestiaResponse.calendarJson(): JsonObject {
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
