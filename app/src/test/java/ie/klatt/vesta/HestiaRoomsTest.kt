package ie.klatt.vesta

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Test

class HestiaRoomsTest {
    @Test
    fun keepsStableNumericNodeOrderAndOptionalRoomLabels() {
        val snapshot = Json.parseToJsonElement(
            """
            {
                "devices": {
                    "21": {"room": "Study", "name": "Window", "type": "future-device"},
                    "8": {"room": "Study", "name": "Desk", "future_state": [false, 0]},
                    "7": {"name": null},
                    "3": {"room": " ", "name": "Hall sensor"},
                    "10": {"room": null},
                    "99": false
                },
                "future_field": true
            }
            """.trimIndent(),
        ).jsonObject

        assertEquals(
            listOf(
                HestiaRoom(null, listOf(HestiaDevice("3", "Hall sensor"), HestiaDevice("7", null), HestiaDevice("10", null))),
                HestiaRoom("Study", listOf(HestiaDevice("8", "Desk"), HestiaDevice("21", "Window"))),
            ),
            snapshot.hestiaRooms(),
        )
    }

    @Test
    fun leavesSummaryUsableWithoutADeviceMap() {
        for (body in listOf("{}", """{"devices": null}""", """{"devices": {}}""")) {
            assertEquals(emptyList<HestiaRoom>(), Json.parseToJsonElement(body).jsonObject.hestiaRooms())
        }
    }
}
