package nook.app

import android.os.Bundle
import androidx.activity.compose.ReportDrawn
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import nook.app.perf.FrameWatch
import nook.app.pip.PipBlank
import nook.app.pip.PipHost
import nook.app.root.AppRoot
import nook.core.common.log.NookLogger
import nook.core.designsystem.motion.rememberSystemReduceMotion
import nook.core.designsystem.pip.LocalPictureInPicture
import nook.core.designsystem.secure.CaptureWatch
import nook.core.designsystem.secure.SecureWindow
import nook.core.designsystem.secure.SensitiveClipboard
import nook.core.designsystem.theme.NookTheme
import nook.core.rtc.webrtc.CallVideo
import nook.feature.call.CallCoordinator
import nook.feature.call.mode.CallConsentGate
import nook.feature.call.mode.CallModes
import nook.feature.lock.AppLockController
import nook.feature.lock.BiometricAuthenticator
import nook.feature.lock.LockGate
import nook.feature.lock.LockState
import nook.feature.lock.PanicLeave
import nook.feature.lock.PanicLock
import nook.feature.lock.PanicRecentsGuard
import nook.feature.lock.PanicSettings
import nook.feature.lock.ShakeToLock
import nook.feature.watch.WatchCoordinator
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

    @Inject
    lateinit var recentsGuard: PanicRecentsGuard

    /** The panic lock's way off the screen while this activity lives (ADR-098); unbound in onDestroy. */
    private var leave: AutoCloseable? = null

    // ADR-097: picture in picture joins the call, the film and the lock here.
    @Inject
    lateinit var callCoordinator: CallCoordinator

    @Inject
    lateinit var callModes: CallModes

    @Inject
    lateinit var callConsent: CallConsentGate

    @Inject
    lateinit var callVideo: CallVideo

    @Inject
    lateinit var watchCoordinator: WatchCoordinator

    /** ADR-111: debug builds log frame counts (JankStats) through it; release binds the no-op logger. */
    @Inject
    lateinit var logger: NookLogger

    private var frames: AutoCloseable? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        SecureWindow.apply(this)
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // Created in onCreate, as androidx.biometric requires, so prompt results survive configuration changes.
        val authenticator = BiometricAuthenticator(this, lockController::authenticationFinished)
        // A panic ends by moving Nook's task behind whatever was open before (the home screen, usually). Below
        // Android 13 the secure flag goes on first and the task leaves only after the next frames were drawn, so the
        // recents thumbnail is blank, never the content the person was hiding (ADR-098 item 2f).
        val panicLeave = PanicLeave(recentsGuard, PanicLeave::afterTwoFrames)
        leave = panicLock.bindLeave {
            panicLeave.leave { if (!isFinishing && !isDestroyed) moveTaskToBack(true) }
        }
        // The panic's secure flag lasts until the person is back and has unlocked; then the ordinary policy applies.
        lifecycleScope.launch {
            lockController.state.collect { state -> if (state == LockState.Unlocked) recentsGuard.release() }
        }
        val pip = PipHost(this, lockController, callCoordinator, callModes, callVideo, watchCoordinator, callConsent)
        pip.start()
        setContent {
            // ADR-122: the system's "Remove animations" reaches every screen through Nook.motion.reduceMotion.
            NookTheme(reduceMotion = rememberSystemReduceMotion()) {
                // ADR-111: start-up is fully drawn when the lock screen shows; an unlocked start reports it when the
                // conversation's first window is on screen (ChatScreen), so the measured start includes that read.
                val lock by lockController.state.collectAsStateWithLifecycle()
                if (lock != LockState.Unlocked) ReportDrawn()
                CompositionLocalProvider(LocalPictureInPicture provides pip.inPictureInPicture) {
                    LockGate(lockController, authenticator) {
                        // Inside the gate: the accelerometer is read only while the app is unlocked and on screen.
                        ShakeToLock(panicLock, panicSettings)
                        AppRoot()
                    }
                    // ADR-097 item 4: a window being closed draws nothing but black until the activity is gone.
                    if (pip.closing) PipBlank()
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        captureWatch = CaptureWatch.attach(this)
        frames = FrameWatch.attach(this, logger)
    }

    override fun onStop() {
        frames?.close()
        frames = null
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
