package ie.klatt.vesta

import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeParseException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal data class HestiaClimate(val crib: HestiaClimateReading?, val outdoor: HestiaClimateReading?)

internal data class HestiaClimateReading(
    val temperature: Double?,
    val humidityPercent: Int?,
    val sampledAt: Instant?,
    val batteryLow: Boolean,
) {
    fun isStale(now: Instant): Boolean = sampledAt?.let { Duration.between(it, now) > StaleAfter } == true

    private companion object {
        val StaleAfter: Duration = Duration.ofMinutes(15)
    }
}

internal fun JsonObject.hestiaClimate(): HestiaClimate? {
    val globals = this["globals"] as? JsonObject ?: return null
    val crib = globals.reportedNumber("crib_temp")?.let { temperature ->
        HestiaClimateReading(temperature, null, globals.sampledAt("crib_temp_ts"), batteryLow = false)
    }
    val outdoorTemperature = globals.reportedNumber("outdoor_temp")
    val outdoorHumidity = globals.reportedNumber("outdoor_humidity")?.takeIf { it in 0.0..100.0 }?.toInt()
    val outdoorBatteryLow = globals.reportedBoolean("outdoor_battery_ok") == false
    val outdoor = if (outdoorTemperature != null || outdoorHumidity != null || outdoorBatteryLow) {
        HestiaClimateReading(
            temperature = outdoorTemperature,
            humidityPercent = outdoorHumidity,
            sampledAt = globals.sampledAt("outdoor_temp_ts"),
            batteryLow = outdoorBatteryLow,
        )
    } else {
        null
    }
    return if (crib == null && outdoor == null) null else HestiaClimate(crib, outdoor)
}

private fun JsonObject.sampledAt(key: String): Instant? {
    val timestamp = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
    return try {
        Instant.parse(timestamp)
    } catch (_: DateTimeParseException) {
        null
    }
}
