package ie.klatt.vesta

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

internal data class HestiaAirConditioning(
    private val file: String,
    val programs: Map<String, List<Int>>,
    val state: HestiaAirConditioningState?,
    val canTurnOff: Boolean,
) {
    fun set(mode: String, celsius: Int): HestiaIrCommand? =
        if (programs[mode]?.contains(celsius) == true) HestiaIrCommand(file, "${OnPrefix}${mode}_$celsius") else null

    fun turnOff(): HestiaIrCommand? = if (canTurnOff) HestiaIrCommand(file, OffPreset) else null

    fun supports(command: HestiaIrCommand): Boolean {
        if (command.file != file) return false
        if (command.button == OffPreset) return canTurnOff
        if (!command.button.startsWith(OnPrefix)) return false
        val program = command.button.removePrefix(OnPrefix)
        val mode = program.substringBeforeLast('_', missingDelimiterValue = "")
        val celsius = program.substringAfterLast('_').toIntOrNull() ?: return false
        return set(mode, celsius) == command
    }
}

internal data class HestiaAirConditioningState(val power: Boolean, val mode: String?, val celsius: Int?)

internal data class HestiaIrCommand(val file: String, val button: String)

internal fun JsonObject.hestiaAirConditioning(): HestiaAirConditioning? {
    val klima = this["klima"] as? JsonObject ?: return null
    val file = klima["file"].klimaText() ?: return null
    val powerOn = klima["power_on"] as? JsonObject ?: return null
    val programs = powerOn.mapNotNull { (mode, advertised) ->
        val temperatures = (advertised as? JsonArray)?.mapNotNull { it.klimaInteger() }.orEmpty().distinct().sorted()
        if (mode.isBlank() || temperatures.isEmpty()) null else mode to temperatures
    }.toMap()
    if (programs.isEmpty()) return null

    return HestiaAirConditioning(
        file = file,
        programs = programs,
        state = (this["klima_state"] as? JsonObject)?.airConditioningState(),
        canTurnOff = (klima["presets"] as? JsonArray)?.any { it.klimaText() == OffPreset } == true,
    )
}

private fun JsonObject.airConditioningState(): HestiaAirConditioningState? {
    val power = reportedBoolean("power") ?: return null
    return HestiaAirConditioningState(power, this["mode"].klimaText(), this["temp"].klimaInteger())
}

private fun JsonElement?.klimaText(): String? =
    (this as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content

private fun JsonElement?.klimaInteger(): Int? =
    (this as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull

private const val OnPrefix = "on_"
private const val OffPreset = "off"
