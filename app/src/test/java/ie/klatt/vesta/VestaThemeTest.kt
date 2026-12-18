package ie.klatt.vesta

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import kotlin.math.max
import kotlin.math.min
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VestaThemeTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun lightThemeUsesTheIosPaletteAndMeetsAaTextContrast() {
        val colors = show(darkTheme = false)

        assertEquals(Color(0xFFE8551C), colors.primary)
        assertEquals(Color(0xFFFBF1E3), colors.background)
        assertEquals(Color(0xFFFFFDF8), colors.surface)
        assertEquals(Color.Black, colors.onSurface)
        assertEquals(Color(0xFF3C3C43).copy(alpha = 0.74f), colors.onSurfaceVariant)
        assertEquals(Color(0xFF1E7B34), colors.credit)
        assertEquals(Color(0xFFBA4416), colors.accentText)
        assertContrast(colors)
    }

    @Test
    fun darkThemeUsesTheIosPaletteAndMeetsAaTextContrast() {
        val colors = show(darkTheme = true)

        assertEquals(Color(0xFFFF9D3C), colors.primary)
        assertEquals(Color(0xFF241B14), colors.background)
        assertEquals(Color(0xFF322619), colors.surface)
        assertEquals(Color.White, colors.onSurface)
        assertEquals(Color(0xFFEBEBF5).copy(alpha = 0.60f), colors.onSurfaceVariant)
        assertEquals(Color(0xFF30D158), colors.credit)
        assertEquals(colors.primary, colors.accentText)
        assertContrast(colors)
    }

    @Test
    fun cardsPadTheirContentBy14DpOnEverySide() {
        compose.setContent {
            VestaTheme(darkTheme = false) {
                HestiaCard(Modifier.testTag("card")) { Box(Modifier.fillMaxWidth().height(20.dp).testTag("content")) }
            }
        }

        val card = compose.onNodeWithTag("card").getUnclippedBoundsInRoot()
        val content = compose.onNodeWithTag("content").getUnclippedBoundsInRoot()
        assertEquals(14f, (content.left - card.left).value, 0.5f)
        assertEquals(14f, (content.top - card.top).value, 0.5f)
        assertEquals(14f, (card.right - content.right).value, 0.5f)
        assertEquals(14f, (card.bottom - content.bottom).value, 0.5f)
    }

    @Test
    fun textButtonsAndFocusedFieldLabelsUseTheTextAccent() {
        lateinit var colors: ColorScheme
        var labelColor = Color.Unspecified
        var borderColor = Color.Unspecified
        var dark by mutableStateOf(false)
        compose.setContent {
            VestaTheme(darkTheme = dark) {
                colors = MaterialTheme.colorScheme
                val field = hestiaTextFieldColors()
                SideEffect {
                    labelColor = field.focusedLabelColor
                    borderColor = field.focusedIndicatorColor
                }
                Column {
                    HestiaTextButton(onClick = {}) { Text("text") }
                    HestiaTextButton(onClick = {}, enabled = false) { Text("text off") }
                }
            }
        }

        for (theme in listOf(false, true)) {
            compose.runOnIdle { dark = theme }
            compose.waitForIdle()
            assertEquals(colors.accentText, textColor("text"))
            assertEquals(colors.onSurfaceVariant.copy(alpha = 0.38f), textColor("text off"))
            assertEquals(colors.accentText, labelColor)
            assertEquals(colors.primary, borderColor)
        }
    }

    private fun textColor(text: String): Color {
        val results = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(text).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
        return results.single().layoutInput.style.color
    }

    private fun show(darkTheme: Boolean): ColorScheme {
        lateinit var colors: ColorScheme
        compose.setContent {
            VestaTheme(darkTheme = darkTheme) {
                val scheme = MaterialTheme.colorScheme
                SideEffect { colors = scheme }
            }
        }
        return compose.runOnIdle { colors }
    }

    private fun assertContrast(colors: ColorScheme) {
        assertEquals(colors.onSurface, colors.onBackground)
        assertEquals(Color.Black, colors.onPrimary)
        assertContrast(colors.onPrimary, colors.primary, minimum = 4.5)
        assertContrast(colors.onBackground, colors.background, minimum = 4.5)
        assertContrast(colors.onSurface, colors.surface, minimum = 4.5)
        assertContrast(colors.onSurfaceVariant, colors.background, minimum = 4.5)
        assertContrast(colors.onSurfaceVariant, colors.surface, minimum = 4.5)
        assertContrast(colors.onSecondaryContainer, colors.secondaryContainer, minimum = 4.5)
        assertContrast(colors.accentText, colors.background, minimum = 4.5)
        assertContrast(colors.accentText, colors.surface, minimum = 4.5)
        assertContrast(colors.credit, colors.background, minimum = 4.5)
        assertContrast(colors.credit, colors.surface, minimum = 4.5)
        assertContrast(colors.primary, colors.background, minimum = 3.0) // Toolbar icons
        assertContrast(colors.primary, colors.surface, minimum = 3.0) // Scrolled toolbar icons
    }

    private fun assertContrast(foreground: Color, background: Color, minimum: Double) {
        val text = foreground.compositeOver(background).luminance()
        val fill = background.luminance()
        val contrast = (max(text, fill) + 0.05) / (min(text, fill) + 0.05)
        assertTrue("Contrast for $foreground over $background is $contrast, expected at least $minimum", contrast >= minimum)
    }
}
