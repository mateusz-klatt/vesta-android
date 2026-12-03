package ie.klatt.vesta

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "en-w480dp-h1000dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HestiaHomeBlindsTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun canSelectWhenPositionIsUnknownAndReadoutWaitsForDiscovery() {
        var summary by mutableStateOf(snapshot(null, null))
        val selections = mutableListOf<Int>()
        compose.setContent {
            MaterialTheme {
                HestiaHomeScenes(summary, enabled = true, onScene = {}, onSetAllBlindsPosition = { selections += it })
            }
        }

        val slider = compose.onNodeWithContentDescription("All blinds")
        compose.onNodeWithText("Raise").assertIsDisplayed()
        compose.onNodeWithText("Lower").assertIsDisplayed()
        compose.onNodeWithText("—").assertIsDisplayed()
        slider.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "—"))
        slider.performSemanticsAction(SemanticsActions.SetProgress) { assertTrue(it(70f)) }
        compose.onNodeWithText("—").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(listOf(70), selections)
            summary = snapshot(64, 99)
        }

        compose.onNode(hasText("75%") and !hasClickAction()).assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf(70), selections) }
    }

    @Test
    fun setsTheRetainedFiftyPercentTargetThroughAccessibilityAndTouch() {
        var summary by mutableStateOf(snapshot(null, null))
        val selections = mutableListOf<Int>()
        compose.setContent {
            MaterialTheme {
                HestiaHomeScenes(summary, enabled = true, onScene = {}, onSetAllBlindsPosition = { selections += it })
            }
        }

        val setFifty = compose.onNode(hasText("Set") and hasText("50%") and hasClickAction())
        compose.onNodeWithText("—").assertIsDisplayed()
        setFifty.performClick()
        compose.runOnIdle {
            assertEquals(listOf(50), selections)
            summary = snapshot(0, 99)
        }

        compose.onNode(hasText("50%") and !hasClickAction()).assertIsDisplayed()
        setFifty.performTouchInput { click() }
        compose.runOnIdle { assertEquals(listOf(50, 50), selections) }
    }

    @Test
    fun previewsADragAndSendsOnlyOnceWhenItFinishes() {
        val selections = mutableListOf<Int>()
        compose.setContent {
            MaterialTheme {
                HestiaHomeScenes(
                    snapshot(0, 0), enabled = true, onScene = {}, onSetAllBlindsPosition = { selections += it },
                )
            }
        }
        val slider = compose.onNodeWithContentDescription("All blinds")
        slider.performTouchInput {
            down(Offset(width * 0.15f, centerY))
            moveTo(Offset(width * 0.35f, centerY))
            moveTo(Offset(width * 0.55f, centerY))
            moveTo(Offset(width * 0.75f, centerY))
        }
        val progress = slider.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current.roundToInt()
        assertTrue(progress > 0)
        compose.onNode(hasText("$progress%") and !hasClickAction()).assertIsDisplayed()
        compose.onNodeWithText("Set").assertIsNotEnabled()
        compose.runOnIdle { assertTrue(selections.isEmpty()) }

        slider.performTouchInput { up() }

        compose.onNode(hasText("0%") and !hasClickAction()).assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf(progress), selections) }
    }

    private fun snapshot(firstLevel: Int?, secondLevel: Int?) = HestiaHomeSummary(
        total = 2,
        confirmed = 2,
        unknown = 0,
        mode = null,
        rooms = listOf(
            HestiaRoom("Study", listOf(blind("7", firstLevel))),
            HestiaRoom("Kitchen", listOf(blind("8", secondLevel))),
        ),
    )

    private fun blind(node: String, level: Int?) =
        HestiaDevice(node, null, blindLevel = level, sceneCategory = HestiaSceneCategory.Blinds)
}
