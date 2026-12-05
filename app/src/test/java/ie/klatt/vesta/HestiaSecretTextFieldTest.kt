package ie.klatt.vesta

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityRecord
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.Text
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.TextRange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class HestiaSecretTextFieldTest {
    @get:Rule val compose = createComposeRule()

    private val state = TextFieldState()
    private lateinit var view: View

    @Test
    fun secretFieldIsAPasswordAndExposesOnlyMaskedText() {
        show()
        val field = compose.onNode(hasSetTextAction())
        field.assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
        field.performTextInput(Secret)
        compose.runOnIdle { assertEquals(Secret, state.text.toString()) }

        field.assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
        val node = field.fetchSemanticsNode()
        assertEquals(mask(Secret.length), node.config.getOrNull(SemanticsProperties.EditableText)?.text)
        val tree = compose.onRoot(useUnmergedTree = true).fetchSemanticsNode()
        assertNoSemanticSecret(tree)
        assertNoSemanticSecret(compose.onRoot().fetchSemanticsNode())

        compose.runOnIdle {
            val provider = requireNotNull(view.accessibilityNodeProvider)
            val info = requireNotNull(provider.createAccessibilityNodeInfo(node.id))
            assertTrue(info.isPassword)
            assertTrue(info.isEditable)
            assertEquals("android.widget.EditText", info.className)
            assertEquals(mask(Secret.length), info.text?.toString())
            val exposed = tree.ids().mapNotNull(provider::createAccessibilityNodeInfo).map { it.describe() }
            assertTrue(exposed.any { Label in it })
            assertFalse(exposed.any { Secret in it })
        }
    }

    @Test
    fun textChangeEventsCarryOnlyTheMask() {
        val manager = RuntimeEnvironment.getApplication()
            .getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
        shadowOf(manager).setEnabled(true)
        shadowOf(manager).setTouchExplorationEnabled(true)
        shadowOf(manager).setEnabledAccessibilityServiceList(listOf(AccessibilityServiceInfo()))
        show()
        val events = mutableListOf<AccessibilityEvent>()
        compose.runOnIdle {
            (view.parent as ViewGroup).setAccessibilityDelegate(object : View.AccessibilityDelegate() {
                override fun onRequestSendAccessibilityEvent(
                    host: ViewGroup,
                    child: View,
                    event: AccessibilityEvent,
                ): Boolean {
                    events += AccessibilityEvent(event)
                    return super.onRequestSendAccessibilityEvent(host, child, event)
                }
            })
        }
        compose.onNode(hasSetTextAction()).performTextInput(Secret)
        settle()
        events.clear()

        // Residual of vesta-android#38: Compose diffs the uniform mask, so a mid-field edit is
        // reported at the end of the field and a same-length replacement sends no text change.
        // If Compose reports the real positions, these expectations change.
        assertEquals(
            listOf(TextChange(from = 6, added = 1, removed = 0, before = mask(6), after = mask(7))),
            edit(events) {
                select(2, 2)
                compose.onNode(hasSetTextAction()).performTextInput("X")
            },
        )
        val inserted = Secret.substring(0, 2) + "X" + Secret.substring(2)
        compose.runOnIdle { assertEquals(inserted, state.text.toString()) }
        assertEquals(
            listOf(TextChange(from = 6, added = 0, removed = 1, before = mask(7), after = mask(6))),
            edit(events) { compose.runOnIdle { state.edit { replace(1, 2, "") } } },
        )
        val deleted = inserted.removeRange(1, 2)
        compose.runOnIdle { assertEquals(deleted, state.text.toString()) }
        assertEquals(
            emptyList<TextChange>(),
            edit(events) {
                select(3, 4)
                compose.onNode(hasSetTextAction()).performTextInput("Z")
            },
        )
        // The replacement must actually have happened, so "no event" is not just a dropped edit.
        compose.runOnIdle { assertEquals(deleted.replaceRange(3, 4, "Z"), state.text.toString()) }
        assertEquals(
            emptyList<TextChange>(),
            edit(events) {
                select(0, Secret.length)
                compose.onNode(hasSetTextAction()).performTextInput(Retyped)
            },
        )
        compose.runOnIdle { assertEquals(Retyped, state.text.toString()) }
    }

    private fun select(start: Int, end: Int) {
        compose.onNode(hasSetTextAction()).performSemanticsAction(SemanticsActions.SetSelection) {
            it(start, end, true)
        }
        compose.runOnIdle { assertEquals(TextRange(start, end), state.selection) }
    }

    private fun edit(events: MutableList<AccessibilityEvent>, change: () -> Unit): List<TextChange> {
        val before = state.text.toString()
        change()
        settle()
        val after = state.text.toString()
        val sent = events.toList()
        events.clear()
        sent.forEach { event ->
            listOf(before, after).forEach { secret -> assertNoEventSecret(event, secret) }
            if (event.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED ||
                event.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED
            ) {
                assertTrue(event.isPassword)
            }
        }
        return sent.filter { it.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED }.map {
            TextChange(it.fromIndex, it.addedCount, it.removedCount, it.beforeText?.toString(), it.text.joinToString())
        }
    }

    private fun assertNoEventSecret(event: AccessibilityEvent, secret: String) {
        val records: List<AccessibilityRecord> = listOf(event) + (0 until event.recordCount).map(event::getRecord)
        records.forEach { record ->
            listOfNotNull(record.beforeText, record.contentDescription).plus(record.text).forEach {
                assertFalse("event text exposes the secret: $it", secret in it)
                if (event.isPassword) {
                    assertTrue("event text is not masked: $it", it.all { char -> char == SecretMaskCharacter })
                }
            }
            assertNull(record.parcelableData)
        }
    }

    private fun settle() {
        compose.mainClock.advanceTimeBy(500)
        compose.waitForIdle()
    }

    private fun show() {
        compose.setContent {
            view = LocalView.current
            HestiaSecretTextField(state, label = { Text(Label) }, enabled = true)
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

    private data class TextChange(
        val from: Int,
        val added: Int,
        val removed: Int,
        val before: String?,
        val after: String,
    )

    private companion object {
        const val Label = "Synthetic password"
        const val Secret = "k7Q2m9"
        const val Retyped = "p4W8n1"

        fun mask(length: Int) = SecretMaskCharacter.toString().repeat(length)
    }
}
