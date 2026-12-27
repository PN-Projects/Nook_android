package nook.core.designsystem.component

import android.view.inputmethod.EditorInfo
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuKeys
import androidx.compose.foundation.text.contextmenu.modifier.filterTextContextMenuComponents
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.KeyboardActionHandler
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.maxLengthTrim
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentDataType
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.semantics.contentDataType
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.isSensitiveData
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import nook.core.designsystem.secure.ProtectFromCapture
import nook.core.designsystem.theme.Nook

/**
 * The only text field for secrets (invitations now; recovery codes and passphrases later). Raw Compose text fields are
 * forbidden outside this package by :checkForbiddenApis, so every secret input gets all of this:
 *
 * - **Never offered to autofill** (TEST_REPORT F1, ADR-050). Compose's semantic autofill marks its root view
 *   important for autofill and reports any focused field whose content data type is not None to the system autofill
 *   service (a password manager, often a cloud one). [ContentDataType.None] makes the field not autofillable, so no
 *   autofill session starts and nothing can offer to save the secret. The window-level exclusion in [SecureWindow]
 *   does not reach Compose's virtual views, which is why this is set per field. The text menu offers only Paste:
 *   its "Autofill" item would ask the autofill service directly, ignoring the content data type (security review
 *   M1), and "process text" items would hand the text to other apps.
 * - **Sensitive data** for the platform (API 35+ hides it during screen sharing and from content capture).
 * - **Always masked**: [TextObfuscationMode.Hidden], so not even the last typed character is shown (TEST_REPORT F5).
 * - **No clipboard export**: a secure field offers no Copy or Cut.
 * - **Password keyboard** without suggestions or autocorrect, and the IME is asked not to learn from it
 *   (IME_FLAG_NO_PERSONALIZED_LEARNING, which Compose does not set by itself). Keyboards that ignore the flag are
 *   outside Nook's control.
 * - **Bounded** at [maxLength] characters.
 */
@Composable
fun NookSecretTextField(
    state: TextFieldState,
    label: String,
    maxLength: Int,
    modifier: Modifier = Modifier,
    imeAction: ImeAction = ImeAction.Done,
) {
    // A secret on screen is never capturable, whatever the person chose for screenshots (ADR-059).
    ProtectFromCapture()
    InterceptPlatformTextInput(NoPersonalizedLearning) {
        SecretField(state, label, maxLength, modifier, imeAction)
    }
}

@Composable
private fun SecretField(
    state: TextFieldState,
    label: String,
    maxLength: Int,
    modifier: Modifier,
    imeAction: ImeAction
) {
    OutlinedSecureTextField(
        state = state,
        inputTransformation = InputTransformation.maxLengthTrim(maxLength),
        textObfuscationMode = TextObfuscationMode.Hidden,
        label = { Text(label, style = Nook.type.label) },
        textStyle = Nook.type.body,
        keyboardOptions = KeyboardOptions(
            autoCorrectEnabled = false,
            keyboardType = KeyboardType.Password,
            imeAction = imeAction,
        ),
        shape = Nook.shapes.input,
        colors = OutlinedTextFieldDefaults.colors(
            focusedTextColor = Nook.colors.textPrimary,
            unfocusedTextColor = Nook.colors.textPrimary,
            focusedBorderColor = Nook.colors.textPrimary,
            unfocusedBorderColor = Nook.colors.hairline,
            focusedLabelColor = Nook.colors.textPrimary,
            unfocusedLabelColor = Nook.colors.textSecondary,
            cursorColor = Nook.colors.textPrimary,
        ),
        modifier = modifier
            .excludedFromAutofill()
            .labelledBy(label)
            .filterTextContextMenuComponents { it.key == TextContextMenuKeys.PasteKey },
    )
}

/**
 * The only plain text field: for configuration the person types and may read back, such as a TURN server address
 * or user name. Visible, but otherwise as careful as [NookSecretTextField]: never offered to autofill, no
 * personalised keyboard learning, no autocorrect, Paste as the only menu item, and bounded at [maxLength].
 */
@Composable
fun NookTextField(
    state: TextFieldState,
    label: String,
    maxLength: Int,
    modifier: Modifier = Modifier,
    keyboardType: KeyboardType = KeyboardType.Uri,
    imeAction: ImeAction = ImeAction.Next,
    /** Runs on the keyboard's action key instead of its default (for example, adding a list item on Done). */
    onImeAction: (() -> Unit)? = null,
) {
    InterceptPlatformTextInput(NoPersonalizedLearning) {
        OutlinedTextField(
            state = state,
            inputTransformation = InputTransformation.maxLengthTrim(maxLength),
            onKeyboardAction = onImeAction?.let { action -> KeyboardActionHandler { action() } },
            label = { Text(label, style = Nook.type.label) },
            textStyle = Nook.type.body,
            lineLimits = TextFieldLineLimits.SingleLine,
            keyboardOptions = KeyboardOptions(
                autoCorrectEnabled = false,
                keyboardType = keyboardType,
                imeAction = imeAction,
            ),
            shape = Nook.shapes.input,
            colors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = Nook.colors.textPrimary,
                unfocusedTextColor = Nook.colors.textPrimary,
                focusedBorderColor = Nook.colors.textPrimary,
                unfocusedBorderColor = Nook.colors.hairline,
                focusedLabelColor = Nook.colors.textPrimary,
                unfocusedLabelColor = Nook.colors.textSecondary,
                cursorColor = Nook.colors.textPrimary,
            ),
            modifier = modifier
                .excludedFromAutofill()
                .labelledBy(label)
                .filterTextContextMenuComponents { it.key == TextContextMenuKeys.PasteKey },
        )
    }
}

/**
 * The chat composer (FR-CHAT-8): what the person writes to their partner. Visible and multi-line, and as private as
 * the platform allows: the keyboard is asked not to learn from it (IME_FLAG_NO_PERSONALIZED_LEARNING), it is never
 * offered to autofill, it is sensitive data for screen sharing and content capture (API 35+), Paste is the only menu
 * item (no "process text" hand-off to other apps), and it is bounded at [maxLength] characters. Autocorrect stays on:
 * corrections happen on the phone; learning from them is what the flag forbids.
 */
@Composable
fun NookMessageField(
    state: TextFieldState,
    label: String,
    maxLength: Int,
    modifier: Modifier = Modifier,
    filled: Boolean = false,
    trailing: (@Composable () -> Unit)? = null,
) {
    // The composer's look (ADR-074): a filled pill with no outline; elsewhere the outlined field of the other forms.
    val colors = if (filled) {
        OutlinedTextFieldDefaults.colors(
            focusedTextColor = Nook.colors.textPrimary,
            unfocusedTextColor = Nook.colors.textPrimary,
            focusedContainerColor = Nook.colors.surfaceRaised,
            unfocusedContainerColor = Nook.colors.surfaceRaised,
            focusedBorderColor = Nook.colors.surfaceRaised,
            unfocusedBorderColor = Nook.colors.surfaceRaised,
            cursorColor = Nook.colors.textPrimary,
        )
    } else {
        OutlinedTextFieldDefaults.colors(
            focusedTextColor = Nook.colors.textPrimary,
            unfocusedTextColor = Nook.colors.textPrimary,
            focusedBorderColor = Nook.colors.textPrimary,
            unfocusedBorderColor = Nook.colors.hairline,
            cursorColor = Nook.colors.textPrimary,
        )
    }
    InterceptPlatformTextInput(NoPersonalizedLearning) {
        OutlinedTextField(
            state = state,
            inputTransformation = InputTransformation.maxLengthTrim(maxLength),
            trailingIcon = trailing,
            placeholder = { Text(label, style = Nook.type.body, color = Nook.colors.textSecondary) },
            textStyle = Nook.type.body,
            lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = COMPOSER_MAX_LINES),
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.Sentences,
                keyboardType = KeyboardType.Text,
                imeAction = ImeAction.Default,
            ),
            shape = if (filled) COMPOSER_SHAPE else Nook.shapes.input,
            colors = colors,
            modifier = modifier
                .excludedFromAutofill()
                .labelledBy(label)
                .filterTextContextMenuComponents { it.key == TextContextMenuKeys.PasteKey },
        )
    }
}

/**
 * A one-line composer over a film or a call (ADR-113, UX_SPEC.md 3.5): the same privacy as [NookMessageField] (no
 * personalised learning, no autofill, sensitive data, Paste the only menu item), on one line, with the keyboard's
 * action key sending. [fits] bounds what can be typed (for example a byte count): an edit that would not fit is undone
 * as it happens, so the person sees exactly what will go. O(length) per edit.
 */
@Composable
fun NookLineField(
    state: TextFieldState,
    label: String,
    fits: (CharSequence) -> Boolean,
    onSend: () -> Unit,
    modifier: Modifier = Modifier,
) {
    InterceptPlatformTextInput(NoPersonalizedLearning) {
        OutlinedTextField(
            state = state,
            inputTransformation = InputTransformation { if (!fits(asCharSequence())) revertAllChanges() },
            placeholder = { Text(label, style = Nook.type.body, color = Nook.colors.textSecondary) },
            textStyle = Nook.type.body,
            lineLimits = TextFieldLineLimits.SingleLine,
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.Sentences,
                keyboardType = KeyboardType.Text,
                imeAction = ImeAction.Send,
            ),
            onKeyboardAction = KeyboardActionHandler { onSend() },
            shape = COMPOSER_SHAPE,
            colors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = Nook.colors.textPrimary,
                unfocusedTextColor = Nook.colors.textPrimary,
                focusedContainerColor = Nook.colors.surfaceRaised,
                unfocusedContainerColor = Nook.colors.surfaceRaised,
                focusedBorderColor = Nook.colors.surfaceRaised,
                unfocusedBorderColor = Nook.colors.surfaceRaised,
                cursorColor = Nook.colors.textPrimary,
            ),
            modifier = modifier
                .excludedFromAutofill()
                .labelledBy(label)
                .filterTextContextMenuComponents { it.key == TextContextMenuKeys.PasteKey },
        )
    }
}

private const val COMPOSER_MAX_LINES = 5
private val COMPOSER_SHAPE = RoundedCornerShape(24.dp)

/** Adds IME_FLAG_NO_PERSONALIZED_LEARNING to every input session the secret field starts (threat model section 5). */
@OptIn(ExperimentalComposeUiApi::class)
private val NoPersonalizedLearning = PlatformTextInputInterceptor { request, nextHandler ->
    val noLearning = PlatformTextInputMethodRequest { outAttributes ->
        request.createInputConnection(outAttributes).also {
            outAttributes.imeOptions = outAttributes.imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        }
    }
    nextHandler.startInputMethod(noLearning)
}

/** Not autofillable and sensitive (see [NookSecretTextField]). */
fun Modifier.excludedFromAutofill(): Modifier = semantics {
    contentDataType = ContentDataType.None
    isSensitiveData = true
}

/**
 * Names the field after its visible label for accessibility services, so an empty field is never announced or
 * listed without a name. Only the label is exposed; the typed value never is.
 */
private fun Modifier.labelledBy(label: String): Modifier = semantics { contentDescription = label }
