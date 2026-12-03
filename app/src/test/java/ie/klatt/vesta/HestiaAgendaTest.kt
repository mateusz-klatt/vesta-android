package ie.klatt.vesta

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HestiaAgendaTest {
    @Test
    fun keepsPageMetadataAndValidRowsWhenAnOccurrenceIsMalformed() {
        val moved = timed(
            "series/2026-03-29T08:00:00Z",
            "2026-03-30T10:00:00+02:00",
            "2026-03-30T11:00:00+02:00",
        ).replacing(
            "event_id" to JsonPrimitive("series"),
            "revision" to JsonPrimitive(3_000_000_000L),
            "summary" to JsonPrimitive("Moved event"),
            "location" to JsonPrimitive("Meeting room"),
            "status" to JsonPrimitive("tentative"),
            "recurrence_id" to instant("2026-03-29T08:00:00Z"),
            "future_field" to JsonArray(emptyList()),
        )
        val wholeDay = allDay("whole", "2026-03-29", "2026-03-30")
        val malformed = timed("invalid", "2026-03-29T25:00:00Z", "2026-03-30T00:00:00Z")
        val page = decode(wholeDay, malformed, moved, truncated = true)

        assertTrue(page.enabled)
        assertTrue(page.truncated)
        assertEquals(listOf("Shared & home", "Work"), page.groups)
        assertEquals(listOf("whole", "series/2026-03-29T08:00:00Z"), page.occurrences.map { it.id })
        val first = page.occurrences.first()
        assertTrue(first.allDay)
        assertEquals(HestiaAgendaTime.AllDay(day("2026-03-29")), first.start)
        assertNull(first.recurrenceId)
        val second = page.occurrences.last()
        assertFalse(second.allDay)
        assertEquals("series", second.eventId)
        assertEquals(3_000_000_000L, second.revision)
        assertEquals("Shared & home", second.group)
        assertEquals("Moved event", second.summary)
        assertEquals("Meeting room", second.location)
        assertEquals(HestiaAgendaStatus.Tentative, second.status)
        assertEquals("2026-03-29T08:00:00Z", second.recurrenceId)
        assertEquals(HestiaAgendaTime.Timed(Instant.parse("2026-03-30T08:00:00Z")), second.start)
        assertEquals(HestiaAgendaTime.Timed(Instant.parse("2026-03-30T09:00:00Z")), second.end)
    }

    @Test
    fun requiresTypedPageMetadataAndPreservesADisabledPage() {
        val valid = page()
        val invalid = listOf(
            JsonObject(valid - "enabled"),
            valid.replacing("enabled" to JsonPrimitive("true")),
            valid.replacing("truncated" to JsonNull),
            valid.replacing("groups" to JsonArray(listOf(JsonPrimitive("Group")))),
            valid.replacing("groups" to JsonArray(listOf(buildJsonObject { put("id", false) }))),
            valid.replacing("instances" to buildJsonObject {}),
        )
        invalid.forEach { assertNull(it.toString(), HestiaAgendaPage.decode(it)) }

        val disabled = requireNotNull(HestiaAgendaPage.decode(valid.replacing(
            "enabled" to JsonPrimitive(false),
            "groups" to JsonArray(emptyList()),
        )))
        assertFalse(disabled.enabled)
        assertFalse(disabled.truncated)
        assertTrue(disabled.groups.isEmpty())
        assertTrue(disabled.occurrences.isEmpty())
    }

    @Test
    fun skipsInvalidScalarsTimeShapesAndNonExplicitRecurrenceIds() {
        val row = allDay("valid", "2026-03-28", "2026-03-29")
        val invalid = listOf(
            JsonNull,
            JsonObject(row - "recurrence_id"),
            row.replacing("revision" to JsonPrimitive("1")),
            row.replacing("all_day" to JsonPrimitive("true")),
            row.replacing("summary" to JsonPrimitive(17)),
            row.replacing("status" to JsonPrimitive("cancelled")),
            row.replacing("start" to JsonNull),
            row.replacing("start" to date("2026-02-30")),
            row.replacing("end" to JsonPrimitive("2026-03-29")),
            row.replacing("end" to instant("2026-03-29T00:00:00Z")),
            row.replacing("recurrence_id" to date("2026-03-40")),
        )
        val yearly = row.replacing("recurrence_id" to date("2026-03-28"))
        val decoded = decode(*invalid.toTypedArray(), yearly)
        assertEquals("2026-03-28", decoded.occurrences.single().recurrenceId)
    }

    @Test
    fun offsetsTakePrecedenceAndNamedZonesRejectNonexistentWallTimes() {
        val row = timed("time", "2026-03-29T03:04:05Z", "2026-03-29T04:04:05Z")
        val offset = row.replacing(
            "instance_id" to JsonPrimitive("offset"),
            "start" to instant("2026-03-29t01:04:05.123456789987-02:00", "Europe/Warsaw"),
        )
        val named = row.replacing(
            "instance_id" to JsonPrimitive("named"),
            "start" to instant("2026-03-29T05:04:05", "Europe/Warsaw"),
        )
        val fold = row.replacing(
            "instance_id" to JsonPrimitive("fold"),
            "start" to instant("2026-10-25T02:30:00", "Europe/Warsaw"),
        )
        val invalid = listOf(
            instant("2026-03-29T02:30:00", "Europe/Warsaw"),
            instant("2026-03-29T12:00:00", "Invalid/Zone"),
            instant("2026-03-29T12:00:00"),
            instant("2026-03-29T12:00:00+02:60", "Europe/Warsaw"),
        ).map { row.replacing("start" to it) }
        val decoded = decode(offset, named, fold, *invalid.toTypedArray())

        assertEquals(listOf("offset", "named", "fold"), decoded.occurrences.map { it.id })
        assertEquals(
            listOf(
                Instant.parse("2026-03-29T03:04:05.123456789Z"),
                Instant.parse("2026-03-29T03:04:05Z"),
                Instant.parse("2026-10-25T00:30:00Z"),
            ),
            decoded.occurrences.map { (it.start as HestiaAgendaTime.Timed).instant },
        )
    }

    @Test
    fun usesExclusiveLocalDayBoundsAndKeepsUnknownEndsOnTheirStartDay() {
        val page = decode(
            allDay("multi", "2026-03-27", "2026-03-30"),
            timed("crossing", "2026-03-28T23:30:00+01:00", "2026-03-29T03:30:00+02:00"),
            timed("midnight", "2026-03-29T23:00:00+02:00", "2026-03-30T00:00:00+02:00"),
            timed("reminder", "2026-03-30T09:00:00+02:00", "2026-03-30T09:00:00+02:00"),
            timed("outside", "2026-03-31T00:00:00+02:00", "2026-03-31T01:00:00+02:00"),
            timed("left-bound", "2026-03-27T23:00:00+01:00", "2026-03-28T00:00:00+01:00"),
        )
        val sections = page.sections(day("2026-03-28"), day("2026-03-31"), Warsaw)
        assertEquals(
            listOf(
                day("2026-03-28") to listOf("multi", "crossing"),
                day("2026-03-29") to listOf("multi", "crossing", "midnight"),
                day("2026-03-30") to listOf("reminder"),
            ),
            sections.map { it.date to it.occurrences.map { event -> event.id } },
        )
        assertTrue(page.sections(day("2026-03-28"), day("2026-03-28"), Warsaw).isEmpty())
    }

    @Test
    fun aMidnightGapDoesNotCarryTheAdjustedHourToTheFollowingDay() {
        val page = decode(
            allDay("multi", "2018-11-03", "2018-11-06"),
            timed("starts-on-next-midnight", "2018-11-05T00:00:00-02:00", "2018-11-05T00:15:00-02:00"),
        )
        val sections = page.sections(day("2018-11-03"), day("2018-11-07"), ZoneId.of("America/Sao_Paulo"))
        assertEquals(
            listOf(
                day("2018-11-03") to listOf("multi"),
                day("2018-11-04") to listOf("multi"),
                day("2018-11-05") to listOf("multi", "starts-on-next-midnight"),
            ),
            sections.map { it.date to it.occurrences.map { event -> event.id } },
        )
    }

    @Test
    fun omitsEmptyDaysAndOrdersByAllDayThenStartSummaryAndId() {
        val early = timed("z", "2026-03-29T09:00:00Z", "2026-03-29T10:00:00Z")
            .replacing("summary" to JsonPrimitive("A"))
        val page = decode(
            timed("later", "2026-03-29T10:00:00Z", "2026-03-29T11:00:00Z"),
            early,
            early.replacing("instance_id" to JsonPrimitive("a")),
            early.replacing("instance_id" to JsonPrimitive("b"), "summary" to JsonPrimitive("B")),
            allDay("whole", "2026-03-29", "2026-03-30"),
        )
        val section = page.sections(day("2026-03-28"), day("2026-03-31"), Warsaw).single()
        assertEquals(day("2026-03-29"), section.date)
        assertEquals(listOf("whole", "a", "z", "b", "later"), section.occurrences.map { it.id })
    }

    private fun decode(vararg instances: JsonElement, truncated: Boolean = false): HestiaAgendaPage =
        requireNotNull(HestiaAgendaPage.decode(page(*instances, truncated = truncated)))

    private fun page(vararg instances: JsonElement, truncated: Boolean = false): JsonObject = buildJsonObject {
        put("enabled", true)
        put("truncated", truncated)
        put("groups", JsonArray(listOf("Shared & home", "Work").map { id -> buildJsonObject { put("id", id) } }))
        put("instances", JsonArray(instances.toList()))
    }

    private fun allDay(id: String, start: String, end: String): JsonObject =
        occurrence(id, date(start), date(end), allDay = true)

    private fun timed(id: String, start: String, end: String): JsonObject =
        occurrence(id, instant(start), instant(end), allDay = false)

    private fun occurrence(id: String, start: JsonObject, end: JsonObject, allDay: Boolean): JsonObject =
        buildJsonObject {
            put("instance_id", id)
            put("event_id", id)
            put("revision", 1)
            put("group", "Shared & home")
            put("summary", id)
            put("location", "")
            put("start", start)
            put("end", end)
            put("all_day", allDay)
            put("status", "confirmed")
            put("recurrence_id", JsonNull)
        }

    private fun JsonObject.replacing(vararg fields: Pair<String, JsonElement>): JsonObject = JsonObject(this + fields)

    private fun date(value: String): JsonObject = buildJsonObject { put("date", value) }

    private fun instant(value: String, zone: String? = null): JsonObject = buildJsonObject {
        put("dateTime", value)
        if (zone != null) put("timeZone", zone)
    }

    private fun day(value: String): LocalDate = LocalDate.parse(value)

    companion object {
        private val Warsaw = ZoneId.of("Europe/Warsaw")
    }
}
