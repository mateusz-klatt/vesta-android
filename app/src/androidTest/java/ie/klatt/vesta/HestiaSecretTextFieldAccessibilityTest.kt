package ie.klatt.vesta

import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityRecord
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
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Checks on a device that a secret field exposes a password node and events without plaintext. */
@RunWith(AndroidJUnit4::class)
class HestiaSecretTextFieldAccessibilityTest {
    @get:Rule val compose = createComposeRule()

    private val state = TextFieldState()
    private lateinit var view: View

    @Test
    fun accessibilityNodesHideTheTypedSecret() {
        show()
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
            assertEquals(mask(Secret.length), info.text?.toString())
            val exposed = tree.ids().mapNotNull(provider::createAccessibilityNodeInfo).map { it.describe() }
            assertTrue(exposed.any { Label in it })
            assertFalse(exposed.any { Secret in it })
        }
    }

    @Test
    fun textChangeEventsCarryOnlyTheMask() {
        // Connecting UiAutomation turns accessibility on, so events reach it.
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        show()
        sendEventsWithoutAService()
        compose.onNode(hasSetTextAction()).performTextInput(Secret)
        compose.waitForIdle()

        listOf(1 to 0, 0 to 1).forEachIndexed { step, (added, removed) ->
            val before = state.text.toString()
            val event = automation.executeAndWaitForEvent(
                {
                    compose.runOnIdle {
                        if (step == 0) state.edit { replace(2, 2, "X") } else state.edit { replace(1, 2, "") }
                    }
                },
                { it.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED },
                EventTimeoutMillis,
            )
            assertTrue(event.isPassword)
            assertEquals(added, event.addedCount)
            assertEquals(removed, event.removedCount)
            assertEquals(mask(before.length), event.beforeText?.toString())
            assertEquals(listOf(mask(state.text.length)), event.text.map(CharSequence::toString))
            listOf(before, state.text.toString()).forEach { assertNoEventSecret(event, it) }
        }
    }

    /**
     * Compose sends events only while an accessibility service is on, and doesn't count UiAutomation as one.
     * A phone often has such a service, a new emulator has none. Compose keeps its own switch for tests internal.
     */
    private fun sendEventsWithoutAService() = compose.runOnIdle {
        val delegate = view.javaClass.getDeclaredField("composeAccessibilityDelegate").apply { isAccessible = true }.get(view)
        delegate.javaClass
            .getMethod("setAccessibilityForceEnabledForTesting\$androidx_compose_ui_ui", Boolean::class.javaPrimitiveType)
            .invoke(delegate, true)
    }

    private fun assertNoEventSecret(event: AccessibilityEvent, secret: String) {
        val records: List<AccessibilityRecord> = listOf(event) + (0 until event.recordCount).map(event::getRecord)
        records.forEach { record ->
            listOfNotNull(record.beforeText, record.contentDescription).plus(record.text).forEach {
                assertFalse("event text exposes the secret", secret in it)
                assertTrue("event text is not masked", it.all { char -> char == SecretMaskCharacter })
            }
            assertNull(record.parcelableData)
        }
    }

    private fun show() {
        compose.setContent {
            view = LocalView.current
            HestiaSecretTextField(state, label = { Text(Label) }, enabled = true)
        }
    }

    private fun SemanticsNode.ids(): List<Int> = listOf(id) + children.flatMap { it.ids() }

    private fun AccessibilityNodeInfo.describe(): String = listOf(
        text, contentDescription, hintText, stateDescription, tooltipText, paneTitle, error,
    ).joinToString("|")

    private companion object {
        const val Label = "Synthetic password"
        const val Secret = "k7Q2m9"
        const val EventTimeoutMillis = 5_000L

        fun mask(length: Int) = SecretMaskCharacter.toString().repeat(length)
    }
}
