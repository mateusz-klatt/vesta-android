package ie.klatt.vesta

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "en-rUS-w480dp-h1000dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HestiaAirConditioningCardTest {
    @get:Rule val compose = createComposeRule()

    private val commands = mutableListOf<HestiaIrCommand>()

    @Test
    fun reportedProgramIsPreselectedAndSetSendsIt() {
        show(airConditioning(state = HestiaAirConditioningState(power = true, mode = "heat", celsius = 24)))

        compose.onNodeWithText("Air conditioning").assertIsDisplayed()
        compose.onNodeWithText("🔥 24°").assertIsDisplayed()
        compose.onNodeWithContentDescription("On · Heat · 24°").assertIsDisplayed()
        compose.onNodeWithText("Heat").assertIsSelected()
        compose.onNodeWithText("24°").assertIsDisplayed()
        compose.onNodeWithText("Set").performClick()

        assertEquals(listOf(HestiaIrCommand(File, "on_heat_24")), commands)
    }

    @Test
    fun changingModeKeepsAnAdvertisedSetpointOrFallsBackToTheFirst() {
        show(airConditioning(state = HestiaAirConditioningState(power = false, mode = "cool", celsius = null)))

        assertPowerOffIcon()
        compose.onNodeWithText("Cool").assertIsSelected()
        compose.onNodeWithText("18°").assertIsDisplayed()

        compose.onNodeWithContentDescription("Air conditioning, Temperature")
            .performSemanticsAction(SemanticsActions.SetProgress) { it(2f) }
        compose.onNodeWithText("22°").assertIsDisplayed()

        compose.onNodeWithText("Heat").performClick()
        compose.onNodeWithText("22°").assertIsDisplayed()
        compose.onNodeWithText("Dry").performClick()
        compose.onNodeWithText("20°").assertIsDisplayed()
        compose.onNodeWithText("Set").performClick()
        compose.onNodeWithText("Turn off").performClick()

        assertEquals(listOf(HestiaIrCommand(File, "on_dry_20"), HestiaIrCommand(File, "off")), commands)
    }

    @Test
    fun unknownModesFallBackToTheirNameAndTheCoolPictogram() {
        show(
            airConditioning(
                programs = mapOf("eco" to listOf(21)),
                state = HestiaAirConditioningState(power = true, mode = "eco", celsius = null),
                canTurnOff = false,
            ),
            scale = TemperatureScale.Fahrenheit,
        )

        compose.onNodeWithText("❄️").assertIsDisplayed()
        compose.onNodeWithContentDescription("On · eco").assertIsDisplayed()
        compose.onNodeWithText("eco").assertIsSelected()
        compose.onNodeWithText("70°F").assertIsDisplayed()
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)).assertDoesNotExist()
        compose.onNodeWithText("Turn off").assertIsNotEnabled()
        compose.onNodeWithText("Set").assertIsEnabled().performClick()

        assertEquals(listOf(HestiaIrCommand(File, "on_eco_21")), commands)
    }

    @Test
    fun readOnlyCardShowsStateButDisablesEveryControl() {
        show(airConditioning(state = null), enabled = false)

        assertPowerOffIcon()
        compose.onNodeWithText("Auto").assertIsSelected().assertIsNotEnabled()
        compose.onNodeWithText("Cool").assertIsNotEnabled()
        compose.onNodeWithText("Set").assertIsNotEnabled()
        compose.onNodeWithText("Turn off").assertIsNotEnabled()
        assertTrue(commands.isEmpty())
    }

    @Test
    fun liveUpdatesDoNotChangeTheSetpointChosenByAModeSwitch() {
        var current by mutableStateOf(
            airConditioning(state = HestiaAirConditioningState(power = true, mode = "cool", celsius = 18)),
        )
        compose.setContent {
            MaterialTheme { HestiaAirConditioningCard(current, TemperatureScale.Celsius, true) { commands += it } }
        }

        compose.onNodeWithText("Heat").performClick()
        compose.onNodeWithText("20°").assertIsDisplayed()
        compose.runOnIdle {
            current = current.copy(state = HestiaAirConditioningState(power = true, mode = "cool", celsius = 22))
        }
        compose.onNodeWithText("Heat").assertIsSelected()
        compose.onNodeWithText("20°").assertIsDisplayed()
        compose.onNodeWithText("Set").performClick()

        assertEquals(listOf(HestiaIrCommand(File, "on_heat_20")), commands)
    }

    @Test
    fun twoSetpointsAreDiscreteChoicesInsteadOfASlider() {
        show(airConditioning(programs = mapOf("cool" to listOf(18, 26)), state = null))

        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)).assertDoesNotExist()
        compose.onNode(hasText("18°") and hasClickAction()).assertIsSelected()
        compose.onNode(hasText("26°") and hasClickAction()).performClick().assertIsSelected()
        compose.onNode(hasText("18°") and hasClickAction()).assertIsNotSelected()
        compose.onNodeWithText("Set").performClick()

        assertEquals(listOf(HestiaIrCommand(File, "on_cool_26")), commands)
    }

    @Test
    fun tintRunsFromBlueAtTheColdEndToRedAtTheWarmEnd() {
        val cold = airConditioningTint(0, 4)
        val warm = airConditioningTint(4, 4)
        assertTrue(cold.blue > cold.red)
        assertTrue(warm.red > warm.blue)
        assertEquals(cold, airConditioningTint(0, 0))
        assertEquals(warm, airConditioningTint(9, 4))
    }

    private fun assertPowerOffIcon() {
        // The power-off state is a vector icon described as "Off", not the U+23FB glyph some fonts lack.
        compose.onNode(hasContentDescription("Off") and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Image))
            .assertIsDisplayed()
        compose.onNodeWithText("\u23FB").assertDoesNotExist()
    }

    private fun show(
        airConditioning: HestiaAirConditioning,
        scale: TemperatureScale = TemperatureScale.Celsius,
        enabled: Boolean = true,
    ) {
        compose.setContent {
            MaterialTheme { HestiaAirConditioningCard(airConditioning, scale, enabled) { commands += it } }
        }
    }

    private fun airConditioning(
        programs: Map<String, List<Int>> = mapOf(
            "auto" to listOf(22),
            "cool" to listOf(18, 20, 22, 24),
            "dry" to listOf(20),
            "heat" to listOf(20, 22, 24),
        ),
        state: HestiaAirConditioningState?,
        canTurnOff: Boolean = true,
    ) = HestiaAirConditioning(File, programs, state, canTurnOff)

    private companion object {
        const val File = "synthetic-klima.ir"
    }
}
