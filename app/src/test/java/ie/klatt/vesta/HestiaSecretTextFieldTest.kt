package ie.klatt.vesta

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityRecord
import androidx.compose.foundation.text.input.TextFieldBuffer
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.placeCursorAtEnd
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
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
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
    fun maskOffsetsKeepSurrogatePairsWhole() {
        show()
        val field = compose.onNode(hasSetTextAction())
        // A synthetic secret with one emoji: 7 UTF-16 units, 6 code points.
        field.performTextInput(EmojiSecret)
        val node = field.fetchSemanticsNode()
        assertEquals(mask(6), node.config[SemanticsProperties.EditableText].text)
        assertEquals(TextRange(6), node.config[SemanticsProperties.TextSelectionRange])
        listOf(SemanticsActions.SetText, SemanticsActions.InsertTextAtCursor, SemanticsActions.PasteText,
            SemanticsActions.OnImeAction).forEach { field.assert(SemanticsMatcher.keyIsDefined(it)) }

        compose.runOnIdle {
            val provider = requireNotNull(view.accessibilityNodeProvider)
            val info = requireNotNull(provider.createAccessibilityNodeInfo(node.id))
            assertEquals(mask(6), info.text?.toString())
            assertEquals(6, info.textSelectionEnd)

            // Mask offset 3 is after the emoji, which is text offset 4.
            assertTrue(provider.performAction(node.id, AccessibilityNodeInfo.ACTION_SET_SELECTION, selection(3, 3)))
            assertEquals(TextRange(4), state.selection)
            // Selecting the emoji's bullet selects the whole pair.
            assertTrue(provider.performAction(node.id, AccessibilityNodeInfo.ACTION_SET_SELECTION, selection(2, 3)))
            assertEquals(TextRange(2, 4), state.selection)
            // Out-of-range mask offsets are refused.
            assertFalse(provider.performAction(node.id, AccessibilityNodeInfo.ACTION_SET_SELECTION, selection(0, 7)))
            assertEquals(TextRange(2, 4), state.selection)

            assertTrue(provider.performAction(node.id, AccessibilityNodeInfo.ACTION_SET_SELECTION, selection(2, 2)))
        }
        // Character traversal steps over the emoji as one character.
        compose.runOnIdle {
            val provider = requireNotNull(view.accessibilityNodeProvider)
            assertTrue(provider.performAction(node.id, AccessibilityNodeInfo.ACTION_NEXT_AT_MOVEMENT_GRANULARITY, characters()))
            assertEquals(TextRange(4), state.selection)
        }
        compose.runOnIdle {
            val provider = requireNotNull(view.accessibilityNodeProvider)
            assertTrue(provider.performAction(node.id, AccessibilityNodeInfo.ACTION_PREVIOUS_AT_MOVEMENT_GRANULARITY, characters()))
            assertEquals(TextRange(2), state.selection)
        }
        compose.onNode(hasSetTextAction()).assert(
            SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, TextRange(2)),
        )

        // Typing at the accessibility cursor still inserts at a code point boundary.
        compose.runOnIdle {
            val provider = requireNotNull(view.accessibilityNodeProvider)
            assertTrue(provider.performAction(node.id, AccessibilityNodeInfo.ACTION_SET_SELECTION, selection(3, 3)))
        }
        field.performTextInput("Z")
        compose.runOnIdle { assertEquals("ab😀Zcd9", state.text.toString()) }
        field.performTextReplacement("p4")
        compose.runOnIdle { assertEquals("p4", state.text.toString()) }
    }

    @Test
    fun maskOffsetsMapBetweenTextAndMask() {
        assertEquals(mask(6), SecretMask.of(EmojiSecret))
        assertEquals(listOf(0, 1, 2, 2, 3, 4, 5, 6), (0..7).map { SecretMask.maskOffset(EmojiSecret, it) })
        assertEquals(listOf(0, 1, 2, 4, 5, 6, 7), (0..6).map { SecretMask.textOffset(EmojiSecret, it) })
        assertEquals(0, SecretMask.maskOffset(EmojiSecret, -1))
        assertEquals(6, SecretMask.maskOffset(EmojiSecret, 99))
        assertEquals(7, SecretMask.textOffset(EmojiSecret, 99))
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
        assertEquals(listOf(TextChange(from = 6, added = 1, removed = 0)), edit(events) { replace(2, 2, "X") })
        assertEquals(listOf(TextChange(from = 6, added = 0, removed = 1)), edit(events) { replace(1, 2, "") })
        assertEquals(emptyList<TextChange>(), edit(events) { replace(3, 4, "Z") })
        assertEquals(emptyList<TextChange>(), edit(events) { replace(0, length, Retyped); placeCursorAtEnd() })
        compose.runOnIdle { assertEquals(Retyped, state.text.toString()) }
    }

    private fun edit(events: MutableList<AccessibilityEvent>, change: TextFieldBuffer.() -> Unit): List<TextChange> {
        val before = state.text.toString()
        compose.runOnIdle { state.edit(change) }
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
        return sent.filter { it.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED }
            .map { TextChange(it.fromIndex, it.addedCount, it.removedCount) }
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

    private fun selection(start: Int, end: Int) = Bundle().apply {
        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, start)
        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, end)
    }

    private fun characters() = Bundle().apply {
        putInt(
            AccessibilityNodeInfo.ACTION_ARGUMENT_MOVEMENT_GRANULARITY_INT,
            AccessibilityNodeInfo.MOVEMENT_GRANULARITY_CHARACTER,
        )
        putBoolean(AccessibilityNodeInfo.ACTION_ARGUMENT_EXTEND_SELECTION_BOOLEAN, false)
    }

    private data class TextChange(val from: Int, val added: Int, val removed: Int)

    private companion object {
        const val Label = "Synthetic password"
        const val Secret = "k7Q2m9"
        const val Retyped = "p4W8n1"
        const val EmojiSecret = "ab😀cd9"

        fun mask(length: Int) = SecretMaskCharacter.toString().repeat(length)
    }
}
