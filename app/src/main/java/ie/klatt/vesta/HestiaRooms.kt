package ie.klatt.vesta

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal data class HestiaRoom(val name: String?, val devices: List<HestiaDevice>)

internal data class HestiaDevice(val node: String, val name: String?)

internal fun JsonObject.hestiaRooms(): List<HestiaRoom> {
    val devices = this["devices"] as? JsonObject ?: return emptyList()
    return devices.entries
        .sortedWith(compareBy({ it.key.toIntOrNull() ?: 0 }, { it.key }))
        .mapNotNull { (node, value) ->
            val device = value as? JsonObject ?: return@mapNotNull null
            device.label("room") to HestiaDevice(node, device.label("name"))
        }
        .groupBy({ it.first }, { it.second })
        .map { (room, members) -> HestiaRoom(room, members) }
}

private fun JsonObject.label(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content
