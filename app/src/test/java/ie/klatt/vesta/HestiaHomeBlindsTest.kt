package ie.klatt.vesta

import android.view.KeyEvent as AndroidKeyEvent
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.TouchInjectionScope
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
import org.junit.Assert.assertFalse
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
    fun aKeyNeitherMovesNorEndsTheTouchOfAFinger() {
        val selections = mutableListOf<Int>()
        showBlinds(selections)
        val slider = compose.onNodeWithContentDescription("All blinds")

        // The arrow key goes down before the focus is here, so it changes nothing.
        slider.performKeyPress(arrow(AndroidKeyEvent.ACTION_DOWN))
        slider.requestFocus()
        slider.performTouchInput { down(center) }
        slider.performKeyPress(arrow(AndroidKeyEvent.ACTION_UP))
        compose.runOnIdle { assertEquals(emptyList<Int>(), selections) }
        slider.performTouchInput { up() }
        compose.runOnIdle { assertEquals(listOf(50), selections) }

        slider.performTouchInput { dragHalfway() }
        val progress = slider.progress()
        press(AndroidKeyEvent.KEYCODE_MOVE_END)
        compose.onNodeWithText("$progress%").assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf(50), selections) }
        slider.performTouchInput { up() }
        compose.runOnIdle { assertEquals(listOf(50, progress), selections) }
    }

    @Test
    fun aDragThatAParentTakesOverEndsItsPreviewWhileTheFingerIsStillDown() {
        var takesOver = false
        val selections = mutableListOf<Int>()
        showBlinds(
            selections,
            Modifier.pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        if (takesOver) event.changes.forEach { it.consume() }
                    }
                }
            },
        )
        val slider = compose.onNodeWithContentDescription("All blinds")

        slider.performTouchInput { dragHalfway() }
        compose.onNodeWithText("${slider.progress()}%").assertIsDisplayed()
        takesOver = true
        slider.performTouchInput { moveTo(Offset(width * 0.8f, centerY)) }
        compose.onNodeWithText("50%").assertIsDisplayed()
        slider.performTouchInput { up() }
        compose.onNodeWithText("50%").assertIsDisplayed()
        compose.runOnIdle { assertEquals(emptyList<Int>(), selections) }
    }

    @Test
    fun enterSendsTheShownPositionOnceButNotDuringATouch() {
        val selections = mutableListOf<Int>()
        showBlinds(selections)
        val slider = compose.onNodeWithContentDescription("All blinds")
        slider.requestFocus()

        listOf(
            AndroidKeyEvent.KEYCODE_ENTER,
            AndroidKeyEvent.KEYCODE_NUMPAD_ENTER,
            AndroidKeyEvent.KEYCODE_DPAD_CENTER,
        ).forEachIndexed { index, code ->
            press(code, held = true)
            compose.runOnIdle { assertEquals(List(index + 1) { 50 }, selections) }
        }

        slider.performTouchInput { down(center) }
        press(AndroidKeyEvent.KEYCODE_ENTER)
        compose.runOnIdle { assertEquals(3, selections.size) }
        slider.performTouchInput { cancel() }
        compose.runOnIdle { assertEquals(3, selections.size) }
    }

    @Test
    fun aScreenReaderSendsThePositionItHearsInOneStep() {
        var summary by mutableStateOf(snapshot(null, null))
        var enabled by mutableStateOf(true)
        val selections = mutableListOf<Int>()
        compose.setContent {
            MaterialTheme {
                HestiaHomeScenes(summary, enabled, onScene = {}, onSetAllBlindsPosition = { selections += it })
            }
        }
        val slider = compose.onNodeWithContentDescription("All blinds")
        fun actions() = slider.fetchSemanticsNode().config.getOrElseNullable(SemanticsActions.CustomActions) { null }.orEmpty()

        assertEquals(listOf("Set 50%"), actions().map { it.label })
        compose.runOnIdle { summary = snapshot(64, 99) }
        assertEquals(listOf("Set 75%"), actions().map { it.label })
        compose.runOnIdle { assertTrue(actions().single().action()) }
        compose.runOnIdle { assertEquals(listOf(75), selections) }

        slider.performTouchInput { down(center) }
        compose.runOnIdle { assertFalse(actions().single().action()) }
        slider.performTouchInput { cancel() }
        slider.performTouchInput { dragHalfway() }
        assertEquals(emptyList<String>(), actions().map { it.label })
        slider.performTouchInput { cancel() }
        assertEquals(1, actions().size)
        compose.runOnIdle { enabled = false }
        assertEquals(emptyList<String>(), actions().map { it.label })
        compose.runOnIdle { assertEquals(listOf(75), selections) }
    }

    @Test
    fun aScreenReaderSetsNoPositionWhileAFingerIsOnTheSlider() {
        val selections = mutableListOf<Int>()
        showBlinds(selections)
        val slider = compose.onNodeWithContentDescription("All blinds")
        fun set(percent: Float, accepted: Boolean) =
            slider.performSemanticsAction(SemanticsActions.SetProgress) { assertEquals(accepted, it(percent)) }

        slider.performTouchInput { dragHalfway() }
        val progress = slider.progress()
        set(10f, accepted = false)
        compose.onNodeWithText("$progress%").assertIsDisplayed()
        compose.runOnIdle { assertEquals(emptyList<Int>(), selections) }
        slider.performTouchInput { up() }
        compose.runOnIdle { assertEquals(listOf(progress), selections) }

        slider.performTouchInput { down(center) }
        set(10f, accepted = false)
        slider.performTouchInput { cancel() }
        set(50f, accepted = false)
        compose.runOnIdle { assertEquals(listOf(progress), selections) }
        set(10f, accepted = true)
        compose.runOnIdle { assertEquals(listOf(progress, 10), selections) }
    }

    @Test
    fun aSingleBlindOffersNoActionForThePositionItAlreadyHas() {
        val selections = mutableListOf<Int>()
        compose.setContent {
            MaterialTheme { HestiaBlindRow("Study", level = 50, enabled = true) { selections += it } }
        }
        val slider = compose.onNodeWithContentDescription("Study")
        slider.assert(SemanticsMatcher.keyNotDefined(SemanticsActions.CustomActions))
        slider.requestFocus()
        press(AndroidKeyEvent.KEYCODE_ENTER, on = "Study")
        compose.runOnIdle { assertEquals(emptyList<Int>(), selections) }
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

    private fun showBlinds(selections: MutableList<Int>, parent: Modifier = Modifier) = compose.setContent {
        MaterialTheme {
            Box(parent) {
                HestiaHomeScenes(
                    snapshot(0, 99), enabled = true, onScene = {}, onSetAllBlindsPosition = { selections += it },
                )
            }
        }
    }

    private fun TouchInjectionScope.dragHalfway() {
        down(Offset(width * 0.15f, centerY))
        moveTo(Offset(width * 0.35f, centerY))
        moveTo(Offset(width * 0.75f, centerY))
    }

    private fun SemanticsNodeInteraction.progress() =
        fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current.roundToInt()

    private fun press(code: Int, held: Boolean = false, on: String = "All blinds") {
        val slider = compose.onNodeWithContentDescription(on)
        slider.performKeyPress(KeyEvent(AndroidKeyEvent(0L, 0L, AndroidKeyEvent.ACTION_DOWN, code, 0)))
        if (held) slider.performKeyPress(KeyEvent(AndroidKeyEvent(0L, 0L, AndroidKeyEvent.ACTION_DOWN, code, 1)))
        slider.performKeyPress(KeyEvent(AndroidKeyEvent(0L, 0L, AndroidKeyEvent.ACTION_UP, code, 0)))
    }

    private fun arrow(action: Int) = KeyEvent(AndroidKeyEvent(action, AndroidKeyEvent.KEYCODE_DPAD_RIGHT))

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
