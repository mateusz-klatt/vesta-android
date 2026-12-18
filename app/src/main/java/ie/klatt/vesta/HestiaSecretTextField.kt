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
import androidx.compose.ui.text.AnnotatedString

/** The bullet that the platform password transformation shows for each hidden character. */
internal const val SecretMaskCharacter = '•'

/**
 * A text field for a password, token or code. Use it for every secret input.
 *
 * Why the mask exists (vesta-android#38): a secure Compose field (foundation 1.13) hides its
 * text only on screen. It still reports the plaintext as its editable text, and
 * `AndroidComposeView` copies that value into `AccessibilityNodeInfo.text`, text-change
 * accessibility events and content capture, so any accessibility service or UI dump could read
 * the password as it was typed. [secretSemantics] keeps the platform `textPassword` behaviour:
 * the node is a password, and accessibility clients see only bullets. Autofill still receives the
 * real value through the field's own input text and fillable data.
 *
 * Known limitations:
 * - Compose builds `TYPE_VIEW_TEXT_CHANGED` by comparing the old and new editable text one
 *   character at a time. With a uniform mask, an insert or delete in the middle of the field is
 *   reported at the end of the field (the added and removed counts are right), and a same-length
 *   replacement, such as replacing one character or selecting all and retyping, sends no
 *   text-change event. This is an accepted residual of #38. `HestiaSecretTextFieldTest` pins
 *   it, so a fix in Compose shows up as a test change.
 * - The mask has one bullet per UTF-16 unit, so that Compose's own selection, traversal and
 *   editing offsets stay valid. A supplementary character, such as an emoji, therefore shows as
 *   two mask positions to accessibility, and traversal may step inside it (#54).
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
        modifier = modifier.secretSemantics(state.text.length),
        colors = hestiaTextFieldColors(),
    )
}

/**
 * Marks a secret field as a password and replaces its editable text with one bullet per UTF-16
 * unit.
 *
 * Put it on the text field's own modifier. Its semantics then override the editable text that the
 * field reports. The field keeps its label, selection, actions and autofill data.
 */
private fun Modifier.secretSemantics(length: Int): Modifier = semantics {
    password()
    editableText = AnnotatedString(SecretMaskCharacter.toString().repeat(length))
}
