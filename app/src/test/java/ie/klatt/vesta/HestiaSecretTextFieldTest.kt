package ie.klatt.vesta

import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.Text
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTextInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class HestiaSecretTextFieldTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun secretFieldIsAPasswordAndExposesOnlyMaskedText() {
        val state = TextFieldState()
        lateinit var view: View
        compose.setContent {
            view = LocalView.current
            HestiaSecretTextField(state, label = { Text(Label) }, enabled = true)
        }

        val field = compose.onNode(hasSetTextAction())
        field.assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
        field.performTextInput(Secret)
        compose.runOnIdle { assertEquals(Secret, state.text.toString()) }

        field.assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
        val node = field.fetchSemanticsNode()
        assertEquals(Mask, node.config.getOrNull(SemanticsProperties.EditableText)?.text)
        val tree = compose.onRoot(useUnmergedTree = true).fetchSemanticsNode()
        assertNoSemanticSecret(tree)
        assertNoSemanticSecret(compose.onRoot().fetchSemanticsNode())

        compose.runOnIdle {
            val provider = requireNotNull(view.accessibilityNodeProvider)
            val info = requireNotNull(provider.createAccessibilityNodeInfo(node.id))
            assertTrue(info.isPassword)
            assertTrue(info.isEditable)
            assertEquals("android.widget.EditText", info.className)
            assertEquals(Mask, info.text?.toString())
            val exposed = tree.ids().mapNotNull(provider::createAccessibilityNodeInfo).map { it.describe() }
            assertTrue(exposed.any { Label in it })
            assertFalse(exposed.any { Secret in it })
        }
    }

    private fun assertNoSemanticSecret(node: SemanticsNode) {
        node.config.forEach { (key, value) ->
            // Autofill reads InputText and FillableData so that a password manager can save the
            // credential, as with a platform password field. Accessibility does not read them.
            if (key != SemanticsProperties.InputText && key.name != "FillableData") {
                assertFalse("${key.name} exposes the secret", Secret in value.toString())
            }
        }
        node.children.forEach(::assertNoSemanticSecret)
    }

    private fun SemanticsNode.ids(): List<Int> = listOf(id) + children.flatMap { it.ids() }

    private fun AccessibilityNodeInfo.describe(): String = listOf(
        text, contentDescription, hintText, stateDescription, tooltipText, paneTitle, error,
    ).joinToString("|")

    private companion object {
        const val Label = "Synthetic password"
        const val Secret = "synthetic-secret-42"
        val Mask = SecretMaskCharacter.toString().repeat(Secret.length)
    }
}
