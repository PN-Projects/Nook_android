package nook.core.designsystem.secure

import android.view.View
import android.view.ViewParent
import android.view.Window
import androidx.activity.ComponentActivity
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogWindowProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import nook.core.designsystem.component.NookSecretTextField
import nook.core.designsystem.theme.NookTheme
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** ADR-059: protected content is never capturable, in the activity window or in a dialog's own window. */
@RunWith(AndroidJUnit4::class)
class ProtectFromCaptureTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private var attachment: AutoCloseable? = null
    private var original = false

    @Before
    fun allowCaptureAndAttach() = compose.runOnUiThread {
        original = ScreenCapture.allowed.value
        ScreenCapture.setAllowed(compose.activity, true)
        attachment = ScreenCapture.attach(compose.activity.window)
    }

    @After
    fun restore() = compose.runOnUiThread {
        attachment?.close()
        ScreenCapture.setAllowed(compose.activity, original)
    }

    private fun secure(window: Window): Boolean {
        compose.waitForIdle()
        var secure = false
        compose.runOnUiThread { secure = SecureWindow.isSecure(window) }
        return secure
    }

    @Test
    fun aSecretFieldProtectsTheActivityWindowEvenWhenCaptureIsAllowed() {
        var shown by mutableStateOf(false)
        compose.setContent {
            NookTheme { if (shown) NookSecretTextField(TextFieldState(), label = "Code", maxLength = 8) }
        }
        assertFalse("allowed and nothing protected: capturable", secure(compose.activity.window))
        shown = true
        assertTrue("a secret on screen is never capturable", secure(compose.activity.window))
        shown = false
        assertFalse("protection ends with the secret", secure(compose.activity.window))
    }

    @Test
    fun aSecretFieldInADialogProtectsTheDialogWindow() {
        var dialogWindow: Window? = null
        compose.setContent {
            NookTheme {
                Dialog(onDismissRequest = {}) {
                    val view = LocalView.current
                    SideEffect { dialogWindow = dialogWindowOf(view) }
                    NookSecretTextField(TextFieldState(), label = "Code", maxLength = 8)
                }
            }
        }
        compose.waitForIdle()
        val window = dialogWindow
        assertNotNull("the dialog has its own window", window)
        assertTrue("the dialog's own window is protected", secure(window!!))
        assertTrue("and so is the activity window", secure(compose.activity.window))
    }

    private fun dialogWindowOf(view: View): Window? {
        var node: Any? = view
        while (node != null) {
            if (node is DialogWindowProvider) return node.window
            node = when (node) {
                is View -> node.parent
                is ViewParent -> node.parent
                else -> null
            }
        }
        return null
    }
}
