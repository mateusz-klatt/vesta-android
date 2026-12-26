package ie.klatt.vesta

import kotlin.math.roundToInt
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull

internal data class HestiaRoom(val name: String?, val devices: List<HestiaDevice>)

internal data class HestiaDevice(
    val node: String,
    val name: String?,
    val isSwitch: Boolean = false,
    val switchOn: Boolean? = null,
    // Null represents a device without channels. An empty list leaves no safe channel to address.
    val channels: List<HestiaSwitchChannel>? = null,
    val blindLevel: Int? = null,
    val sceneCategory: HestiaSceneCategory? = null,
    val thermostat: HestiaThermostat? = null,
    val sensor: HestiaSensor? = null,
    val kind: HestiaDeviceKind? = null,
) {
    val controlNode: Int?
        get() = node.toIntOrNull()?.takeIf { it in 0..255 && it.toString() == node }

    val switchNode: Int? get() = controlNode.takeIf { isSwitch }

    val aggregateSwitchState: Boolean?
        get() = if (channels == null) switchOn else null
}

internal data class HestiaSwitchChannel(val number: Int, val name: String?, val on: Boolean)

internal data class HestiaSensor(val kind: HestiaSensorKind?, val state: HestiaSensorState?)

internal enum class HestiaDeviceKind { Light, Socket, Blinds, Thermostat }

internal enum class HestiaSensorKind { Door, Motion, Leak, Smoke }

internal sealed interface HestiaSensorState {
    data class Door(val value: String) : HestiaSensorState
    data class Motion(val detected: Boolean) : HestiaSensorState
    data class Temperature(val celsius: Double) : HestiaSensorState
}

internal data class HestiaThermostat(val on: Boolean?, val setpoint: Int?, val temperature: Double?) {
    companion object {
        val TargetRange = 4..28
        const val DefaultTarget = 21
    }
}

internal fun JsonObject.hestiaRooms(): List<HestiaRoom> {
    val devices = this["devices"] as? JsonObject ?: return emptyList()
    return devices.entries
        .sortedWith(compareBy({ it.key.toIntOrNull() ?: 0 }, { it.key }))
        .mapNotNull { (node, value) ->
            val device = value as? JsonObject ?: return@mapNotNull null
            val type = device.label("type")
            val isSwitch = type == "light" || type == "plug"
            device.label("room") to HestiaDevice(
                node = node,
                name = device.label("name"),
                isSwitch = isSwitch,
                switchOn = if (isSwitch) device.reportedBoolean("switch") else null,
                channels = if (isSwitch) device.switchChannels() else null,
                blindLevel = if (type == "blind") device.reportedBlindLevel() else null,
                sceneCategory = when (type) {
                    "light" -> HestiaSceneCategory.Lights
                    "blind" -> HestiaSceneCategory.Blinds
                    else -> null
                },
                thermostat = if (type == "thermostat") device.reportedThermostat() else null,
                sensor = if (isSwitch || type == "blind" || type == "thermostat") null else device.reportedSensor(type),
                kind = when (type) {
                    "light" -> HestiaDeviceKind.Light
                    "plug" -> HestiaDeviceKind.Socket
                    "blind" -> HestiaDeviceKind.Blinds
                    "thermostat" -> HestiaDeviceKind.Thermostat
                    else -> null
                },
            )
        }
        .groupBy({ it.first }, { it.second })
        .map { (room, members) -> HestiaRoom(room, members) }
}

private fun JsonObject.label(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content

internal fun JsonObject.reportedBoolean(key: String): Boolean? =
    (this[key] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull

private fun JsonObject.reportedBlindLevel(): Int? =
    (this["level"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.takeIf { it in 0..99 }

private fun JsonObject.reportedThermostat() = HestiaThermostat(
    on = reportedBoolean("thermostat_on"),
    setpoint = reportedNumber("setpoint")?.roundToInt()?.takeIf { it in HestiaThermostat.TargetRange },
    temperature = reportedNumber("temperature"),
)

private fun JsonObject.reportedSensor(type: String?): HestiaSensor? {
    val kind = when (type) {
        "door" -> HestiaSensorKind.Door
        "motion" -> HestiaSensorKind.Motion
        "water" -> HestiaSensorKind.Leak
        "smoke" -> HestiaSensorKind.Smoke
        else -> null
    }
    val state = label("door")?.let { HestiaSensorState.Door(it) }
        ?: reportedBoolean("motion")?.let { HestiaSensorState.Motion(it) }
        ?: reportedNumber("temperature")?.let { HestiaSensorState.Temperature(it) }
    return if (kind == null && state == null) null else HestiaSensor(kind, state)
}

internal fun JsonObject.reportedNumber(key: String): Double? =
    (this[key] as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull?.takeIf { it.isFinite() }

private fun JsonObject.switchChannels(): List<HestiaSwitchChannel>? {
    val endpoints = this["endpoints"]
    val states = endpoints as? JsonObject
    val endpointNames = this["endpoint_names"]
    val names = endpointNames as? JsonObject
    val noEndpoints = endpoints == JsonNull || states?.isEmpty() == true
    val noNames = endpointNames == null || endpointNames == JsonNull || names?.isEmpty() == true
    if (noEndpoints && noNames) {
        return null
    }
    return (1..2).mapNotNull { number ->
        val key = number.toString()
        val on = states?.reportedBoolean(key) ?: return@mapNotNull null
        HestiaSwitchChannel(number, names?.label(key), on)
    }
}
