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
 * A text field for a password, token or code.
 *
 * Use it for every secret input. A secure Compose field hides its text only on screen: it still
 * reports the plaintext as its editable text, and Compose copies that value into
 * `AccessibilityNodeInfo.text`, accessibility events and content capture. [secretSemantics] masks
 * it the way a platform `EditText` with `textPassword` does.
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
    )
}

/**
 * Marks a secret field as a password and replaces its editable text with one bullet per UTF-16
 * unit, so selection offsets and the character count stay correct for TalkBack.
 *
 * Put it on the text field's own modifier. Its semantics then override the editable text that the
 * field reports. The field keeps its label, actions and autofill data.
 */
internal fun Modifier.secretSemantics(length: Int): Modifier = semantics {
    password()
    editableText = AnnotatedString(SecretMaskCharacter.toString().repeat(length))
}
