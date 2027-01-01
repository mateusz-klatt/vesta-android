package ie.klatt.vesta

import android.view.KeyEvent as AndroidKeyEvent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyPress
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.requestFocus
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

        compose.onNodeWithText("75%").assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf(70), selections) }
    }

    @Test
    fun aBlindThatIsMoreLoweredThanRaisedHasTheClosedIcon() {
        for (percent in listOf(0, 49)) assertEquals(R.drawable.ic_blinds_closed, blindIcon(percent))
        for (percent in listOf(50, 100)) assertEquals(R.drawable.ic_blinds_open, blindIcon(percent))
    }

    @Test
    fun touchingTheHandleAndLettingGoSendsThePositionItShows() {
        var summary by mutableStateOf(snapshot(null, null))
        val selections = mutableListOf<Int>()
        compose.setContent {
            MaterialTheme {
                HestiaHomeScenes(summary, enabled = true, onScene = {}, onSetAllBlindsPosition = { selections += it })
            }
        }

        val slider = compose.onNodeWithContentDescription("All blinds")
        compose.onNodeWithText("Set").assertDoesNotExist()
        compose.onNodeWithText("—").assertIsDisplayed()
        slider.performTouchInput { click(center) }
        compose.runOnIdle {
            assertEquals(listOf(50), selections)
            summary = snapshot(0, 99)
        }

        compose.onNodeWithText("50%").assertIsDisplayed()
        slider.performTouchInput { click(center) }
        compose.runOnIdle { assertEquals(listOf(50, 50), selections) }
    }

    @Test
    fun aReleasedKeyOrACancelledTouchSendsNothing() {
        val selections = mutableListOf<Int>()
        compose.setContent {
            MaterialTheme {
                HestiaHomeScenes(
                    snapshot(0, 99), enabled = true, onScene = {}, onSetAllBlindsPosition = { selections += it },
                )
            }
        }
        val slider = compose.onNodeWithContentDescription("All blinds")

        // An arrow key that brings the focus here goes down before that and comes up after it.
        fun arrow(action: Int) = KeyEvent(AndroidKeyEvent(action, AndroidKeyEvent.KEYCODE_DPAD_RIGHT))
        slider.performKeyPress(arrow(AndroidKeyEvent.ACTION_DOWN))
        slider.requestFocus()
        assertTrue(slider.performKeyPress(arrow(AndroidKeyEvent.ACTION_UP)))
        compose.runOnIdle { assertEquals(emptyList<Int>(), selections) }

        slider.performTouchInput {
            down(center)
            cancel()
        }
        slider.performTouchInput {
            down(center)
            moveTo(Offset(width * 0.7f, centerY))
            moveTo(Offset(width * 0.9f, centerY))
            cancel()
        }
        compose.runOnIdle { assertEquals(emptyList<Int>(), selections) }
        compose.onNodeWithText("50%").assertIsDisplayed()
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
        compose.onNodeWithText("$progress%").assertIsDisplayed()
        compose.runOnIdle { assertTrue(selections.isEmpty()) }

        slider.performTouchInput { up() }

        compose.onNodeWithText("0%").assertIsDisplayed()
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
