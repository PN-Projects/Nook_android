package nook.core.designsystem

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.ui.autofill.ContentDataType
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import nook.core.designsystem.component.NookSecretTextField
import nook.core.designsystem.theme.NookTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SecretTextFieldTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun secretFieldIsNotAutofillableIsSensitiveAndBounded() {
        // TEST_REPORT F1 (ADR-050): a text field's own semantics say ContentDataType.Text, which makes Compose report
        // it to the system autofill service. The design-system field must end up with None, or the invitation can be
        // offered to a password manager.
        val state = TextFieldState()
        compose.setContent {
            NookTheme { NookSecretTextField(state = state, label = "Invitation", maxLength = 8) }
        }
        val config = compose.onNode(hasSetTextAction()).fetchSemanticsNode().config
        assertEquals(ContentDataType.None, config.getOrNull(SemanticsProperties.ContentDataType))
        assertEquals(true, config.getOrNull(SemanticsProperties.IsSensitiveData))
        assertEquals(true, config.getOrNull(SemanticsProperties.Password) != null)

        compose.onNode(hasSetTextAction()).performTextInput("ABCDEFGHIJKL")
        compose.waitForIdle()
        assertEquals("input is trimmed to maxLength", "ABCDEFGH", state.text.toString())
    }
}
