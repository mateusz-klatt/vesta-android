package ie.klatt.vesta

import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.width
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
@Config(sdk = [37], qualifiers = "en-rUS-w360dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HestiaLargeTextTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun twoButtonsShareARowOnlyWhileBothLabelsFit() {
        val scale = mutableFloatStateOf(1f)
        val second = mutableStateOf("Second")
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, scale.floatValue)) {
                MaterialTheme {
                    ButtonPair {
                        Button({}) { Text("First") }
                        Button({}) { Text(second.value) }
                    }
                }
            }
        }
        fun bounds(text: String) = compose.onNode(hasText(text) and hasClickAction()).getUnclippedBoundsInRoot()
        fun assertStacked() {
            assertTrue(bounds(second.value).top > bounds("First").bottom)
            assertEquals(360f, bounds("First").width.value, 0.5f)
            assertEquals(360f, bounds(second.value).width.value, 0.5f)
        }
        assertEquals(bounds("First").top, bounds("Second").top)
        assertTrue(bounds("Second").left > bounds("First").right)
        assertEquals(bounds("First").width, bounds("Second").width)

        second.value = "A label that needs more than half of the row"
        assertStacked()
        second.value = "Second"
        scale.floatValue = 5f
        assertStacked()
    }

    @Test
    fun aChoiceBecomesAListWhenALabelDoesNotFitItsSegment() {
        val scale = mutableFloatStateOf(1f)
        val enabled = mutableStateOf(true)
        val picked = mutableListOf<String>()
        var disabledTextColor = androidx.compose.ui.graphics.Color.Unspecified
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, scale.floatValue)) {
                MaterialTheme {
                    disabledTextColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                    HestiaChoice(
                        listOf("Automatic", "Armed", "Disarmed"), "Armed", enabled = enabled.value,
                        onSelect = { picked += it },
                    ) { it }
                }
            }
        }
        fun option(text: String) = compose.onNode(hasText(text) and isSelectable())
        assertEquals(option("Automatic").getUnclippedBoundsInRoot().top, option("Disarmed").getUnclippedBoundsInRoot().top)

        scale.floatValue = 2f
        assertTrue(option("Disarmed").getUnclippedBoundsInRoot().top >= option("Armed").getUnclippedBoundsInRoot().bottom)
        option("Armed").assertIsSelected()
        option("Disarmed").assertIsNotSelected().performClick()
        assertEquals(listOf("Disarmed"), picked)

        enabled.value = false
        val layout = mutableListOf<TextLayoutResult>()
        option("Disarmed").assertIsNotEnabled().performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layout) }
        assertEquals(disabledTextColor, layout.single().layoutInput.style.color)
    }

    @Test
    fun aLongTitleStaysOnOneLineAndIsShownInFull() {
        val scale = mutableFloatStateOf(1f)
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, scale.floatValue)) {
                MaterialTheme { HestiaTitle("Anwesenheitsgeräte", MaterialTheme.typography.titleLarge) }
            }
        }
        fun layout() = mutableListOf<TextLayoutResult>().also { results ->
            compose.onNode(hasText("Anwesenheitsgeräte")).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
        }.single()
        scale.floatValue = 2.5f
        assertEquals(1, layout().lineCount)
        assertFalse(layout().hasVisualOverflow)
    }
}
