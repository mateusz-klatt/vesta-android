package ie.klatt.vesta

import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.Text
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Checks on a device that a secret field exposes a password node without its plaintext. */
@RunWith(AndroidJUnit4::class)
class HestiaSecretTextFieldAccessibilityTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun accessibilityNodesHideTheTypedSecret() {
        val state = TextFieldState()
        lateinit var view: View
        compose.setContent {
            view = LocalView.current
            HestiaSecretTextField(state, label = { Text(Label) }, enabled = true)
        }

        val field = compose.onNode(hasSetTextAction())
        field.performTextInput(Secret)
        compose.runOnIdle { assertEquals(Secret, state.text.toString()) }
        field.assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))

        val id = field.fetchSemanticsNode().id
        val tree = compose.onRoot(useUnmergedTree = true).fetchSemanticsNode()
        compose.runOnIdle {
            val provider = requireNotNull(view.accessibilityNodeProvider)
            val info = requireNotNull(provider.createAccessibilityNodeInfo(id))
            assertTrue(info.isPassword)
            assertTrue(info.isEditable)
            assertEquals(SecretMaskCharacter.toString().repeat(Secret.length), info.text?.toString())
            val exposed = tree.ids().mapNotNull(provider::createAccessibilityNodeInfo).map { it.describe() }
            assertTrue(exposed.any { Label in it })
            assertFalse(exposed.any { Secret in it })
        }
    }

    private fun SemanticsNode.ids(): List<Int> = listOf(id) + children.flatMap { it.ids() }

    private fun AccessibilityNodeInfo.describe(): String = listOf(
        text, contentDescription, hintText, stateDescription, tooltipText, paneTitle, error,
    ).joinToString("|")

    private companion object {
        const val Label = "Synthetic password"
        const val Secret = "synthetic-secret-42"
    }
}
