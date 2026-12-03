package ie.klatt.vesta

import kotlin.math.roundToInt

internal enum class HestiaSceneCategory { Lights, Blinds }

internal enum class HestiaScene(val operation: String, val category: HestiaSceneCategory) {
    LightsOn("lights_on", HestiaSceneCategory.Lights),
    LightsOff("lights_off", HestiaSceneCategory.Lights),
    BlindsUp("blinds_up", HestiaSceneCategory.Blinds),
    BlindsDown("blinds_down", HestiaSceneCategory.Blinds),
}

internal fun HestiaHomeSummary.hasSceneCategory(category: HestiaSceneCategory): Boolean =
    rooms.any { room -> room.devices.any { it.controlNode != null && it.sceneCategory == category } }

internal fun HestiaHomeSummary.averageBlindPercent(): Int? {
    val average = rooms.asSequence()
        .flatMap { it.devices.asSequence() }
        .filter { it.sceneCategory == HestiaSceneCategory.Blinds && it.controlNode != null }
        .mapNotNull { it.blindLevel }
        .map(HestiaBlindPosition::percent)
        .average()
    return if (average.isNaN()) null else average.roundToInt()
}
