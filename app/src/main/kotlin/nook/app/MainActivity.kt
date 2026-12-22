package nook.app

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import nook.app.root.AppRoot
import nook.core.designsystem.secure.ScreenCapture
import nook.core.designsystem.secure.SecureWindow
import nook.core.designsystem.secure.SensitiveClipboard
import nook.core.designsystem.theme.NookTheme
import nook.feature.lock.AppLockController
import nook.feature.lock.BiometricAuthenticator
import nook.feature.lock.LockGate
import javax.inject.Inject

/**
 * Single activity. The secure window policy is applied before any content is set, and the secure flag then follows
 * the screenshot choice and any protected content on screen (FR-SEC-2 as revised by ADR-059).
 */
@AndroidEntryPoint
class MainActivity : FragmentActivity() {
    @Inject
    lateinit var lockController: AppLockController

    override fun onCreate(savedInstanceState: Bundle?) {
        SecureWindow.apply(this)
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // Main.immediate: the first value is applied synchronously, before the first frame.
        lifecycleScope.launch { ScreenCapture.blocked.collect { SecureWindow.setCaptureBlocked(window, it) } }
        // Created in onCreate, as androidx.biometric requires, so prompt results survive configuration changes.
        val authenticator = BiometricAuthenticator(this, lockController::authenticationFinished)
        setContent {
            NookTheme {
                LockGate(lockController, authenticator) {
                    AppRoot()
                }
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // Only a focused app may look at the clipboard (API 29+): the first focus is when a leftover can be cleared.
        if (hasFocus) SensitiveClipboard.clearLeftoverFromEarlierRun(this)
    }
}
