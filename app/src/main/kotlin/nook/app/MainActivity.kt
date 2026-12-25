package nook.app

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.fragment.app.FragmentActivity
import dagger.hilt.android.AndroidEntryPoint
import nook.app.root.AppRoot
import nook.core.designsystem.secure.CaptureWatch
import nook.core.designsystem.secure.SecureWindow
import nook.core.designsystem.secure.SensitiveClipboard
import nook.core.designsystem.theme.NookTheme
import nook.feature.lock.AppLockController
import nook.feature.lock.BiometricAuthenticator
import nook.feature.lock.LockGate
import nook.feature.lock.PanicLock
import nook.feature.lock.PanicSettings
import nook.feature.lock.ShakeToLock
import javax.inject.Inject

/**
 * Single activity. The secure window policy is applied before any content is set, and the secure flag then follows
 * the screenshot choice and any protected content on screen (FR-SEC-2 as revised by ADR-059).
 */
@AndroidEntryPoint
class MainActivity : FragmentActivity() {
    @Inject
    lateinit var lockController: AppLockController

    /** ADR-101: Android's screenshot and recording callbacks, registered while this activity is started. */
    private var captureWatch: AutoCloseable? = null

    @Inject
    lateinit var panicLock: PanicLock

    @Inject
    lateinit var panicSettings: PanicSettings

    /** The panic lock's way off the screen while this activity lives (ADR-098); unbound in onDestroy. */
    private var leave: AutoCloseable? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        SecureWindow.apply(this)
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // Created in onCreate, as androidx.biometric requires, so prompt results survive configuration changes.
        val authenticator = BiometricAuthenticator(this, lockController::authenticationFinished)
        // A panic ends by moving Nook's task behind whatever was open before (the home screen, usually).
        leave = panicLock.bindLeave { moveTaskToBack(true) }
        setContent {
            NookTheme {
                LockGate(lockController, authenticator) {
                    // Inside the gate: the accelerometer is read only while the app is unlocked and on screen.
                    ShakeToLock(panicLock, panicSettings)
                    AppRoot()
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        captureWatch = CaptureWatch.attach(this)
    }

    override fun onStop() {
        captureWatch?.close()
        captureWatch = null
        super.onStop()
    }

    override fun onDestroy() {
        leave?.close()
        leave = null
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // Only a focused app may look at the clipboard (API 29+): the first focus is when a leftover can be cleared.
        if (hasFocus) SensitiveClipboard.clearLeftoverFromEarlierRun(this)
    }
}
