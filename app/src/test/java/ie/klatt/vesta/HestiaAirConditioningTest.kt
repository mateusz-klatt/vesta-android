package ie.klatt.vesta

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HestiaAirConditioningTest {
    @Test
    fun capabilityRequiresFileAndAtLeastOneValidPowerOnProgram() {
        val snapshots = listOf(
            "{}",
            """{"klima":null}""",
            """{"klima":{}}""",
            """{"klima":{"power_on":{"cool":[21]}}}""",
            """{"klima":{"file":false,"power_on":{"cool":[21]}}}""",
            """{"klima":{"file":" ","power_on":{"cool":[21]}}}""",
            """{"klima":{"file":"$File","modes":{"cool":[21]},"presets":["off"]}}""",
            """{"klima":{"file":"$File","power_on":["cool",21]}}""",
            """{"klima":{"file":"$File","power_on":{" ":[21],"cool":["21",true,21.5,null]}}}""",
        )
        snapshots.forEach { assertNull(it, decode(it)) }
    }

    @Test
    fun exposesOnlyDistinctSortedAdvertisedIntegerTargets() {
        val model = requireNotNull(decode("""{
            "klima":{"file":"$File","modes":{"cool":[16,20,30]},"power_on":{
                "cool":[26,18,26,22,"24",true,19.5,2147483648,null,{}],
                "eco_heat":[23,20],"ignored":false,"empty":[]," ":[21]
            }},"future_field":[1]
        }"""))

        assertEquals(mapOf("cool" to listOf(18, 22, 26), "eco_heat" to listOf(20, 23)), model.programs)
        assertEquals(HestiaIrCommand(File, "on_eco_heat_23"), model.set("eco_heat", 23))
        assertNull(model.set("cool", 24))
        assertNull(model.set("cool", 20))
        assertNull(model.set("other", 23))
        assertFalse(model.canTurnOff)
        assertNull(model.turnOff())
        assertNull(model.state)
    }

    @Test
    fun reportedStatePreservesUnrecognizedModeAndOptionalFields() {
        val reported = decode(snapshot(state = """{"power":false,"mode":"old_mode","temp":14,"extra":true}"""))
        val model = requireNotNull(reported)
        assertEquals(HestiaAirConditioningState(false, "old_mode", 14), model.state)
        assertNull(model.set("old_mode", 14))
        assertEquals(
            HestiaAirConditioningState(true, null, null),
            decode(snapshot(state = """{"power":true}"""))?.state,
        )
        assertEquals(
            HestiaAirConditioningState(false, null, null),
            decode(snapshot(state = """{"power":false,"mode":null,"temp":null}"""))?.state,
        )
    }

    @Test
    fun ignoresInvalidStateFieldsWithoutInventingPowerOrConvertingStrings() {
        val invalidStates = listOf("null", "[]", "{}", """{"power":"false"}""", """{"power":0}""")
        invalidStates.forEach { assertNull(it, requireNotNull(decode(snapshot(state = it))).state) }
        assertEquals(
            HestiaAirConditioningState(true, null, null),
            decode(snapshot(state = """{"power":true,"mode":42,"temp":"22"}"""))?.state,
        )
        assertEquals(
            HestiaAirConditioningState(true, "cool", null),
            decode(snapshot(state = """{"power":true,"mode":"cool","temp":22.0}"""))?.state,
        )
    }

    @Test
    fun supportChecksTheExactFileButtonAndExplicitOffPreset() {
        val model = requireNotNull(decode(snapshot(presets = """["fan",false,"off"]""")))
        assertTrue(model.canTurnOff)
        assertEquals(HestiaIrCommand(File, "off"), model.turnOff())
        assertTrue(model.supports(HestiaIrCommand(File, "off")))
        assertTrue(model.supports(HestiaIrCommand(File, "on_eco_heat_23")))
        val unsupported = listOf("on_eco_heat_22", "on_eco_heat_023", "on_eco_heat_+23", "eco_heat_23", "fan", "OFF")
        unsupported.forEach { assertFalse(it, model.supports(HestiaIrCommand(File, it))) }
        assertFalse(model.supports(HestiaIrCommand("other-example.ir", "on_eco_heat_23")))
        assertFalse(model.supports(HestiaIrCommand("other-example.ir", "off")))

        for (presets in listOf("null", "\"off\"", """["OFF"," off ",false]""")) {
            val withoutOff = requireNotNull(decode(snapshot(presets = presets)))
            assertFalse(withoutOff.canTurnOff)
            assertNull(withoutOff.turnOff())
            assertFalse(withoutOff.supports(HestiaIrCommand(File, "off")))
        }
    }

    private fun decode(body: String) = Json.parseToJsonElement(body).jsonObject.hestiaAirConditioning()

    private fun snapshot(presets: String = "[]", state: String = "null") = """
        {"klima":{"file":"$File","power_on":{"eco_heat":[20,23]},"presets":$presets},"klima_state":$state}
    """.trimIndent()

    private companion object {
        const val File = "example-cooling.ir"
    }
}
