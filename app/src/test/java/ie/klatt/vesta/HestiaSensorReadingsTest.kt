package ie.klatt.vesta

import java.time.Instant
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HestiaSensorReadingsTest {
    private val sampleTime = Instant.parse("2026-01-02T03:04:05Z")

    @Test
    fun discoveryKeepsTheLegacyGetAndProjectsReadingValues() = runBlocking {
        val origin = requireNotNull(HestiaOrigin.parse("https://hestia.example"))
        val session = HestiaSession(origin, "viewer", "fake-session-token")
        val requests = mutableListOf<HestiaRequest>()
        val api = HestiaApi(HestiaTransport {
            requests += it
            HestiaResponse(200, """
                {
                    "summary":{"total":1,"confirmed":1,"unknown":0},
                    "devices":{"7":{"type":"motion","motion":false}},
                    "globals":{
                        "crib_temp":0,"crib_temp_ts":"$sampleTime",
                        "outdoor_temp":-3.25,"outdoor_humidity":57.9,"outdoor_temp_ts":"$sampleTime",
                        "outdoor_battery_ok":false,"crib_humidity":50,"crib_battery_ok":false,
                        "extra":{"reading":12}
                    }
                }
            """.trimIndent())
        })

        val summary = api.discovery(origin, session)

        val request = requests.single()
        assertEquals("GET", request.method)
        assertEquals("/api/discovery", request.path)
        assertEquals(origin, request.origin)
        assertEquals(session.bearerToken, request.bearerToken)
        assertNull(request.contractVersion)
        assertTrue(request.query.isEmpty())
        assertNull(request.body)
        assertEquals(
            HestiaSensor(HestiaSensorKind.Motion, HestiaSensorState.Motion(false)),
            summary.rooms.single().devices.single().sensor,
        )
        assertEquals(
            HestiaClimate(
                crib = HestiaClimateReading(0.0, null, sampleTime, batteryLow = false),
                outdoor = HestiaClimateReading(-3.25, 57, sampleTime, batteryLow = true),
            ),
            summary.climate,
        )
    }

    @Test
    fun missingOrMalformedGlobalsDoNotCreateReadouts() {
        val documents = listOf(
            "{}",
            """{"globals":null}""",
            """{"globals":[]}""",
            """{"globals":{"crib_temp":null,"crib_temp_ts":"$sampleTime","outdoor_temp":null,
                "outdoor_temp_ts":"$sampleTime","outdoor_humidity":null,"outdoor_battery_ok":true}}""",
            """{"globals":{"crib_temp":true,"outdoor_temp":"4.2","outdoor_humidity":"71",
                "outdoor_battery_ok":"false","crib_humidity":72,"crib_battery_ok":false}}""",
            """{"globals":{"crib_temp":1e309,"outdoor_temp":[],"outdoor_humidity":100.1}}""",
        )
        documents.forEach { assertNull(it, json(it).hestiaClimate()) }
    }

    @Test
    fun outdoorHumidityOrExplicitLowBatteryCanAppearWithoutTemperature() {
        val humidityOnly = json("""{"globals":{"outdoor_humidity":0,"outdoor_temp_ts":"bad"}}""").hestiaClimate()
        val batteryOnly = json("""{"globals":{"outdoor_battery_ok":false,"outdoor_temp_ts":123}}""").hestiaClimate()
        assertEquals(HestiaClimate(null, HestiaClimateReading(null, 0, null, batteryLow = false)), humidityOnly)
        assertEquals(HestiaClimate(null, HestiaClimateReading(null, null, null, batteryLow = true)), batteryOnly)
    }

    @Test
    fun freshnessUsesOnlyTheTimestampAndTheStrictFifteenMinuteBoundary() {
        val sample = HestiaClimateReading(22.0, null, sampleTime, batteryLow = false)
        assertFalse(sample.isStale(sampleTime.minusSeconds(1)))
        assertFalse(sample.isStale(sampleTime.plusSeconds(900)))
        assertTrue(sample.isStale(sampleTime.plusSeconds(900).plusNanos(1)))
        assertFalse(sample.copy(sampledAt = null, batteryLow = true).isStale(sampleTime.plusSeconds(901)))
    }

    @Test
    fun passiveDevicesPreferDoorThenMotionThenTemperature() {
        val devices = json("""{"devices":{
            "1":{"type":"door","door":"closed","motion":true,"temperature":12},
            "2":{"type":"motion","door":false,"motion":false,"temperature":15},
            "3":{"type":"water","door":null,"motion":"true","temperature":0},
            "4":{"type":"smoke","temperature":1e309},
            "5":{"type":"opaque","door":"?ff"},
            "6":{"type":"unclassified","door":" ","motion":0,"temperature":-1.25},
            "7":{"type":"unclassified","battery":0,"last_seen":"$sampleTime","temperature":"22"},
            "8":{"type":"light","temperature":12},
            "9":{"type":"blind","motion":true},
            "10":{"type":"thermostat","temperature":12},
            "11":{"type":"plug","door":"open"}}}""",
        ).hestiaRooms().single().devices
        assertEquals(
            listOf(
                HestiaSensor(HestiaSensorKind.Door, HestiaSensorState.Door("closed")),
                HestiaSensor(HestiaSensorKind.Motion, HestiaSensorState.Motion(false)),
                HestiaSensor(HestiaSensorKind.Leak, HestiaSensorState.Temperature(0.0)),
                HestiaSensor(HestiaSensorKind.Smoke, null),
                HestiaSensor(null, HestiaSensorState.Door("?ff")),
                HestiaSensor(null, HestiaSensorState.Temperature(-1.25)),
                null, null, null, null, null,
            ),
            devices.map { it.sensor },
        )
    }

    private fun json(body: String) = Json.parseToJsonElement(body).jsonObject
}
