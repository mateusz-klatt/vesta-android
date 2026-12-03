package ie.klatt.vesta

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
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
class HestiaBlindRowTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun accessibilitySelectionCommitsOnceAndTheLabelWaitsForDiscovery() {
        var reportedLevel by mutableIntStateOf(0)
        val commands = mutableListOf<Int>()
        compose.setContent {
            MaterialTheme {
                HestiaBlindRow("Study blind", reportedLevel, enabled = true) { commands += it }
            }
        }

        compose.onNodeWithText("Lowered").assertIsDisplayed()
        compose.onNodeWithContentDescription("Study blind").performSemanticsAction(SemanticsActions.SetProgress) {
            assertTrue(it(50f))
        }
        compose.onNodeWithText("Lowered").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(listOf(50), commands)
            reportedLevel = 64
        }

        compose.onNodeWithText("50%").assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf(50), commands) }
    }

    @Test
    fun cancelledDragDoesNotMoveTheBlind() {
        val commands = mutableListOf<Int>()
        compose.setContent {
            MaterialTheme {
                HestiaBlindRow("Study blind", level = 0, enabled = true) { commands += it }
            }
        }

        val slider = compose.onNodeWithContentDescription("Study blind")
        slider.performTouchInput {
            // Start inside the actual track and send movement after the touch slop is crossed.
            down(Offset(width * 0.15f, centerY))
            moveTo(Offset(width * 0.35f, centerY))
            moveTo(Offset(width * 0.55f, centerY))
            moveTo(Offset(width * 0.75f, centerY))
        }
        slider.assert(SemanticsMatcher("has a positive drag preview") {
            it.config[SemanticsProperties.ProgressBarRangeInfo].current > 0f
        })
        slider.performTouchInput { cancel() }
        slider.assert(SemanticsMatcher("has reset the drag preview") {
            it.config[SemanticsProperties.ProgressBarRangeInfo].current == 0f
        })
        compose.runOnIdle { assertTrue(commands.isEmpty()) }
        compose.onNodeWithText("Lowered").assertIsDisplayed()
    }
}
