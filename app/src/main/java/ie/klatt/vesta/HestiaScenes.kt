package ie.klatt.vesta

internal enum class HestiaSceneCategory { Lights, Blinds }

internal enum class HestiaScene(val operation: String, val category: HestiaSceneCategory) {
    LightsOn("lights_on", HestiaSceneCategory.Lights),
    LightsOff("lights_off", HestiaSceneCategory.Lights),
    BlindsUp("blinds_up", HestiaSceneCategory.Blinds),
    BlindsDown("blinds_down", HestiaSceneCategory.Blinds),
}

internal fun HestiaHomeSummary.hasSceneCategory(category: HestiaSceneCategory): Boolean =
    rooms.any { room -> room.devices.any { it.controlNode != null && it.sceneCategory == category } }
