package ie.klatt.vesta

import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull

internal sealed interface HestiaAgendaTime {
    data class AllDay(val date: LocalDate) : HestiaAgendaTime
    data class Timed(val instant: Instant) : HestiaAgendaTime
}

internal enum class HestiaAgendaStatus { Confirmed, Tentative }

internal data class HestiaAgendaOccurrence(
    val id: String,
    val eventId: String,
    val revision: Long,
    val group: String,
    val summary: String,
    val location: String,
    val start: HestiaAgendaTime,
    val end: HestiaAgendaTime,
    val status: HestiaAgendaStatus,
    val recurrenceId: String?,
) {
    val allDay: Boolean get() = start is HestiaAgendaTime.AllDay
}

internal data class HestiaAgendaDay(
    val date: LocalDate,
    val occurrences: List<HestiaAgendaOccurrence>,
)

internal data class HestiaAgendaPage(
    val enabled: Boolean,
    val groups: List<String>,
    val truncated: Boolean,
    val occurrences: List<HestiaAgendaOccurrence>,
) {
    fun sections(from: LocalDate, to: LocalDate, timeZone: ZoneId): List<HestiaAgendaDay> {
        if (from >= to || occurrences.isEmpty()) return emptyList()

        val ordered = occurrences.map {
            AgendaInterval(it, it.start.inZone(timeZone), it.end.inZone(timeZone))
        }.sortedWith(compareBy({ !it.event.allDay }, { it.start }, { it.event.summary }, { it.event.id }))

        return buildList {
            var date = from
            var dayStart = date.atStartOfDay(timeZone).toInstant()
            while (date < to) {
                val nextDate = date.plusDays(1)
                val dayEnd = nextDate.atStartOfDay(timeZone).toInstant()
                if (dayStart < dayEnd) {
                    val items = ordered.filter { it.overlaps(dayStart, dayEnd) }.map { it.event }
                    if (items.isNotEmpty()) add(HestiaAgendaDay(date, items))
                }
                date = nextDate
                dayStart = dayEnd
            }
        }
    }

    companion object {
        fun decode(document: JsonObject): HestiaAgendaPage? {
            val enabled = document.boolean("enabled") ?: return null
            val truncated = document.boolean("truncated") ?: return null
            val groups = (document["groups"] as? JsonArray) ?: return null
            val groupIds = groups.map { (it as? JsonObject)?.string("id") ?: return null }
            val instances = (document["instances"] as? JsonArray) ?: return null
            // A malformed occurrence must not discard the rest of the calendar.
            return HestiaAgendaPage(enabled, groupIds, truncated, instances.mapNotNull(::decodeOccurrence))
        }
    }
}

private data class AgendaInterval(
    val event: HestiaAgendaOccurrence,
    val start: Instant,
    val end: Instant,
) {
    fun overlaps(dayStart: Instant, dayEnd: Instant): Boolean =
        start < dayEnd && if (end > start) end > dayStart else start >= dayStart
}

private fun HestiaAgendaTime.inZone(zone: ZoneId): Instant = when (this) {
    is HestiaAgendaTime.AllDay -> date.atStartOfDay(zone).toInstant()
    is HestiaAgendaTime.Timed -> instant
}

private fun decodeOccurrence(element: JsonElement): HestiaAgendaOccurrence? {
    val row = element as? JsonObject ?: return null
    val id = row.string("instance_id") ?: return null
    val eventId = row.string("event_id") ?: return null
    val revision = row.unquoted("revision")?.longOrNull?.takeIf { it > 0 } ?: return null
    val group = row.string("group") ?: return null
    val summary = row.string("summary") ?: return null
    val location = row.string("location") ?: return null
    val allDay = row.boolean("all_day") ?: return null
    val start = decodeTime(row["start"])?.time ?: return null
    val end = decodeTime(row["end"])?.time ?: return null
    if ((start is HestiaAgendaTime.AllDay) != allDay || (end is HestiaAgendaTime.AllDay) != allDay) return null
    val status = when (row.string("status")) {
        "confirmed" -> HestiaAgendaStatus.Confirmed
        "tentative" -> HestiaAgendaStatus.Tentative
        else -> return null
    }
    val recurrence = row["recurrence_id"] ?: return null
    val recurrenceId = if (recurrence == JsonNull) null else decodeTime(recurrence)?.raw ?: return null
    return HestiaAgendaOccurrence(id, eventId, revision, group, summary, location, start, end, status, recurrenceId)
}

private data class DecodedAgendaTime(val time: HestiaAgendaTime, val raw: String)

private val AgendaDate = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")
private val AgendaDateTime =
    Regex("([0-9]{4}-[0-9]{2}-[0-9]{2}[Tt][0-9]{2}:[0-9]{2}:[0-9]{2})(\\.[0-9]+)?([Zz]|[+-][0-9]{2}:[0-9]{2})?")

private fun decodeTime(element: JsonElement?): DecodedAgendaTime? {
    val value = element as? JsonObject ?: return null
    return try {
        val date = value.string("date")
        if (date != null) {
            if (!AgendaDate.matches(date)) return null
            val localDate = LocalDate.parse(date)
            if (localDate.year == 0) return null
            return DecodedAgendaTime(HestiaAgendaTime.AllDay(localDate), date)
        }

        val dateTime = value.string("dateTime") ?: return null
        val timeZone = value.string("timeZone")
        val zoneField = value["timeZone"]
        if (zoneField != null && zoneField != JsonNull && timeZone == null) return null
        val instant = parseAgendaInstant(dateTime, timeZone) ?: return null
        DecodedAgendaTime(HestiaAgendaTime.Timed(instant), dateTime)
    } catch (_: DateTimeException) {
        null
    }
}

private fun parseAgendaInstant(dateTime: String, timeZone: String?): Instant? {
    val parts = AgendaDateTime.matchEntire(dateTime) ?: return null
    // Keep nanosecond precision even when the source includes more fractional digits.
    val localTime = LocalDateTime.parse(parts.groupValues[1] + parts.groupValues[2].take(10))
    if (localTime.year == 0) return null
    val explicitOffset = parts.groups[3]?.value
    val offset = if (explicitOffset != null) {
        ZoneOffset.of(explicitOffset.uppercase())
    } else {
        // A named local timestamp in a DST gap does not identify a real instant.
        val zone = ZoneId.of(timeZone ?: return null)
        zone.rules.getValidOffsets(localTime).firstOrNull() ?: return null
    }
    return localTime.toInstant(offset)
}

private fun JsonObject.string(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun JsonObject.unquoted(key: String): JsonPrimitive? =
    (this[key] as? JsonPrimitive)?.takeUnless { it.isString }

private fun JsonObject.boolean(key: String): Boolean? = unquoted(key)?.booleanOrNull
