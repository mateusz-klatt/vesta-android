package ie.klatt.vesta

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.TextFieldLabelScope
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.editableText
import androidx.compose.ui.semantics.password
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setSelection
import androidx.compose.ui.semantics.textSelectionRange
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange

/** The bullet that the platform password transformation shows for each hidden character. */
internal const val SecretMaskCharacter = '•'

/**
 * A text field for a password, token or code. Use it for every secret input.
 *
 * Why the mask exists (vesta-android#38): a secure Compose field (foundation 1.13) hides its
 * text only on screen. It still reports the plaintext as its editable text, and
 * `AndroidComposeView` copies that value into `AccessibilityNodeInfo.text`, text-change
 * accessibility events and content capture, so any accessibility service or UI dump could read
 * the password as it was typed. [secretSemantics] replaces the editable text with one bullet per
 * code point, as drawn on screen, and keeps the platform `textPassword` behaviour: the node is a
 * password, and accessibility clients see only bullets. Autofill still receives the real value
 * through the field's own input text and fillable data.
 *
 * Known limitation (accepted residual of #38): Compose builds `TYPE_VIEW_TEXT_CHANGED` by
 * comparing the old and new editable text one character at a time. With a uniform mask, an
 * insert or delete in the middle of the field is reported at the end of the field (the added and
 * removed counts are right), and a same-length replacement, such as replacing one character or
 * selecting all and retyping, sends no text-change event. `HestiaSecretTextFieldTest` pins this
 * behaviour, so a fix in Compose shows up as a test change.
 */
@Composable
internal fun HestiaSecretTextField(
    state: TextFieldState,
    label: @Composable TextFieldLabelScope.() -> Unit,
    enabled: Boolean,
    modifier: Modifier = Modifier,
) {
    OutlinedSecureTextField(
        state = state,
        label = label,
        textObfuscationMode = TextObfuscationMode.Hidden,
        enabled = enabled,
        modifier = modifier.secretSemantics(state, enabled),
    )
}

/**
 * Marks a secret field as a password and exposes only its mask to accessibility clients.
 *
 * The editable text, the selection range and the set-selection action all use mask offsets, one
 * per code point, so a surrogate pair is never split. Put it on the text field's own modifier:
 * these semantics then override the values the field reports. The field's label, text-entry,
 * paste and IME actions are unchanged.
 */
private fun Modifier.secretSemantics(state: TextFieldState, enabled: Boolean): Modifier {
    val text = state.text.toString()
    val selection = state.selection
    return semantics {
        password()
        editableText = AnnotatedString(SecretMask.of(text))
        textSelectionRange = TextRange(
            SecretMask.maskOffset(text, selection.start),
            SecretMask.maskOffset(text, selection.end),
        )
        setSelection { start, end, _ ->
            // Accessibility traversal and ACTION_SET_SELECTION both use offsets into the mask.
            val length = SecretMask.length(text)
            if (!enabled || start !in 0..length || end !in 0..length) return@setSelection false
            state.edit {
                this.selection = TextRange(
                    SecretMask.textOffset(text, start),
                    SecretMask.textOffset(text, end),
                )
            }
            true
        }
    }
}

/** Converts between offsets in a secret and offsets in its mask of one bullet per code point. */
internal object SecretMask {
    fun of(text: String): String = SecretMaskCharacter.toString().repeat(length(text))

    fun length(text: String): Int = text.codePointCount(0, text.length)

    /** The mask offset of a text offset. An offset inside a surrogate pair moves to its start. */
    fun maskOffset(text: String, offset: Int): Int {
        val bounded = offset.coerceIn(0, text.length)
        val count = text.codePointCount(0, bounded)
        val splitsPair = bounded in 1 until text.length &&
            Character.isHighSurrogate(text[bounded - 1]) && Character.isLowSurrogate(text[bounded])
        return if (splitsPair) count - 1 else count
    }

    /** The text offset of a mask offset. It always falls on a code point boundary. */
    fun textOffset(text: String, offset: Int): Int =
        text.offsetByCodePoints(0, offset.coerceIn(0, length(text)))
}
