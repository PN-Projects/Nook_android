package nook.app.pip

import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Rect
import android.graphics.drawable.Icon
import android.os.Build
import android.util.Rational
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import nook.app.R
import nook.core.designsystem.pip.DialogWindows
import nook.core.designsystem.pip.PipAction
import nook.core.designsystem.pip.PipAspect
import nook.core.designsystem.pip.PipDecision
import nook.core.designsystem.pip.PipInputs
import nook.core.designsystem.pip.PipMode
import nook.core.designsystem.pip.PipPolicy
import nook.core.designsystem.secure.DiscreetMode
import nook.core.designsystem.secure.ScreenCapture
import nook.core.rtc.PeerState
import nook.core.rtc.webrtc.CallVideo
import nook.feature.call.CallCoordinator
import nook.feature.call.CallPresence
import nook.feature.call.mode.CallConsentGate
import nook.feature.call.mode.CallMode
import nook.feature.call.mode.CallModes
import nook.feature.call.presence
import nook.feature.lock.AppLockController
import nook.feature.lock.LockState
import nook.feature.watch.WatchCoordinator
import nook.feature.watch.filmForPictureInPicture
import nook.feature.watch.pictureSize
import nook.feature.watch.playingForPictureInPicture

/**
 * Picture in picture for the single activity (ADR-097). The app joins the call, the film and the lock here, since
 * features never import each other.
 *
 * - The activity's PiP parameters follow [PipPolicy] whenever the call, its mode, the lock, the film or protected
 *   content changes: auto-enter on API 31+, `onUserLeaveHint` below. Parameters are sent only when they change, and
 *   recorded as sent only once the platform took them; a refusal turns auto-enter off (fail closed).
 * - Entering tells the lock that Nook left ([AppLockController.pictureInPicture]); an expanded window is a return,
 *   reported with [AppLockController.processStarted] before the composition leaves its picture-in-picture form, so
 *   no full-screen frame is drawn after the lock delay passed. A closed window never resumes: ON_STOP follows.
 * - An activity created inside a window that is already open (a configuration change the manifest does not handle)
 *   takes the window over as it is: the lock keeps the departure time of its opening, and the policy is checked at
 *   once.
 * - An open window that may no longer stay ([PipPolicy.keepsWindow]: the lock fired, discreet mode, protected
 *   content, Cover, a Private or Sleep call, an open dialog or popup window, or nothing left to show) is closed by
 *   finishing the activity and its task. [closing] is set first and kept until the activity is gone, so every frame
 *   drawn meanwhile is blank.
 * - Dialog and popup windows are windows of their own, out of reach of the blank: the design system's wrappers
 *   compose none in the window, and one open refuses the window or closes it (ADR-097 amendment M1).
 * - Remote actions are immutable broadcasts to a receiver registered here, not exported, for the activity's
 *   lifetime; an action is carried out only while the window is open, and every action is explicit (Mute, Unmute,
 *   Hang up, Play, Pause), so a press made against a state that changed meanwhile never does the opposite of its label.
 *
 * Main thread only. Every step is O(1).
 */
internal class PipHost(
    private val activity: ComponentActivity,
    private val lock: AppLockController,
    private val calls: CallCoordinator,
    private val modes: CallModes,
    private val video: CallVideo,
    private val watch: WatchCoordinator,
    /** ADR-121: an Intimacy call's Pause veils the partner's picture; PiP never shows it, Private or not. */
    private val gate: CallConsentGate,
) {
    /**
     * Read by the composition as LocalPictureInPicture: the picture-in-picture form (no chrome, the screens under a
     * call never drawn). Raised when the window opens; lowered only after the return check of an expansion.
     */
    var inPictureInPicture by mutableStateOf(false)
        private set

    /**
     * The window is being closed (ADR-097 item 4): set before the activity is finished and kept until it is gone. The
     * composition then draws an opaque blank over everything, since the window outlives the call that closes it.
     */
    var closing by mutableStateOf(false)
        private set

    private val supported = activity.packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
    private val actionName = activity.packageName + ACTION_SUFFIX

    /** The platform's view: the activity is in a picture-in-picture window now. */
    private var inWindow = false
    private var sent: Sent? = null

    /** The window was expanded; the next resume is a return, unless ON_STOP comes first. */
    private var leftWindow = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != actionName) return
            PipAction.ofCode(intent.getIntExtra(EXTRA_CODE, 0))?.let(::perform)
        }
    }

    /** From the activity's onCreate, before its content is set. */
    fun start() {
        ContextCompat.registerReceiver(
            activity,
            receiver,
            IntentFilter(actionName),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        activity.addOnPictureInPictureModeChangedListener { info -> modeChanged(info.isInPictureInPictureMode) }
        activity.addOnUserLeaveHintListener(::userLeaving)
        activity.lifecycle.addObserver(
            LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_START -> adoptWindow()
                    Lifecycle.Event.ON_RESUME -> resumed()
                    Lifecycle.Event.ON_STOP -> stopped()
                    Lifecycle.Event.ON_DESTROY -> destroyed()
                    else -> Unit
                }
            },
        )
        // Security review (Medium): no mode-change callback reports a window that was open before this activity.
        if (activity.isInPictureInPictureMode) adoptWindow() else endUnseenWindow()
        activity.lifecycleScope.launch {
            merge(
                calls.view,
                modes.state,
                lock.state,
                watch.ui,
                ScreenCapture.protecting,
                DiscreetMode.on,
                DialogWindows.open,
                video.remoteFrameSize,
                gate.veiled,
            ).collect { refresh() }
        }
    }

    private fun inputs(): PipInputs {
        val view = calls.view.value
        val mode = modes.state.value.active
        // A veiled call (a Pause) is protected content whatever its mode: the partner's picture is never drawn.
        val veiled = gate.veiled.value
        return PipInputs(
            supported = supported,
            unlocked = lock.state.value == LockState.Unlocked,
            locksOnLeave = lock.locksOnLeave,
            discreet = DiscreetMode.on.value,
            protectedContent = ScreenCapture.protecting.value || veiled,
            privateCall = mode == CallMode.Private,
            covered = view.covered,
            sleepCall = mode == CallMode.Sleep,
            dialogOpen = DialogWindows.open.value,
            callActive = view.presence() == CallPresence.InCall,
            partnerVideo = view.state == PeerState.Connected && view.partner?.cameraOn == true && !veiled,
            filmRunning = watch.ui.value.filmForPictureInPicture,
        )
    }

    private fun refresh() {
        if (closing) return
        val inputs = inputs()
        if (inWindow) {
            if (!PipPolicy.keepsWindow(inputs)) {
                close()
                return
            }
            send(PipPolicy.modeInWindow(inputs), autoEnter = false)
            return
        }
        val decision = PipPolicy.decide(inputs)
        val mode = (decision as? PipDecision.Allowed)?.mode
        send(mode, autoEnter = mode != null)
    }

    /** Sends the parameters for [mode] (none: PiP off) when they differ from the last ones the platform took. */
    private fun send(mode: PipMode?, autoEnter: Boolean) {
        if (!supported) return
        val next = mode?.let { sentFor(it, autoEnter) } ?: OFF
        if (next == sent) return
        apply(next)
    }

    private fun sentFor(mode: PipMode, autoEnter: Boolean): Sent {
        val aspect = when (mode) {
            PipMode.Watch -> watch.pictureSize().let { size ->
                PipPolicy.aspect(size?.first ?: 0, size?.second ?: 0, PipPolicy.FILM_FALLBACK)
            }
            PipMode.Call -> video.remoteFrameSize.value.let { size ->
                PipPolicy.aspect(size?.width ?: 0, size?.height ?: 0, PipPolicy.CALL_FALLBACK)
            }
        }
        val decor = activity.window.decorView
        val rect = PipPolicy.sourceRect(decor.width, decor.height, aspect)
        val view = calls.view.value
        val actions = PipPolicy.actions(
            mode,
            microphoneOn = view.local.microphoneOn,
            playing = watch.ui.value.playingForPictureInPicture,
        )
        return Sent(mode, aspect, rect?.let { Rect(it.left, it.top, it.right, it.bottom) }, actions, autoEnter)
    }

    /**
     * Gives [next] to the platform. Recorded as sent only once taken. A refusal (a manufacturer's narrower ratio range
     * or fewer actions) must not leave earlier parameters with auto-enter on registered (security review): auto-enter
     * is then turned off with parameters that set nothing else and so pass every range check. No crash either way.
     */
    private fun apply(next: Sent) {
        if (tryParams { params(next) }) {
            sent = next
            return
        }
        // Only auto-enter is known to be off now, not the rest, so nothing counts as sent: the next change tries again.
        sent = null
        tryParams(::offParams)
    }

    private inline fun tryParams(build: () -> PictureInPictureParams): Boolean = try {
        activity.setPictureInPictureParams(build())
        true
    } catch (_: IllegalArgumentException) {
        false
    } catch (_: IllegalStateException) {
        false
    }

    /**
     * The platform's parameters for [sent]. [autoEnterOnly]: auto-enter and nothing else; the platform merges only
     * what is set, so no range check can refuse that.
     */
    private fun params(sent: Sent, autoEnterOnly: Boolean = false): PictureInPictureParams {
        val builder = PictureInPictureParams.Builder()
        if (!autoEnterOnly) {
            builder.setActions(sent.actions.map(::remoteAction))
            sent.aspect?.let { builder.setAspectRatio(Rational(it.width, it.height)) }
            sent.rect?.let { builder.setSourceRectHint(it) }
        }
        // Spelled out per value: Android lint's PictureInPictureIssue looks for a literal setAutoEnterEnabled(true).
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (sent.autoEnter) builder.setAutoEnterEnabled(true) else builder.setAutoEnterEnabled(false)
        }
        return builder.build()
    }

    /** Auto-enter off and nothing else. */
    private fun offParams(): PictureInPictureParams = params(OFF, autoEnterOnly = true)

    /** API 26 to 30: Home or Recents. Decided again now, with fresh state; API 31+ enters by itself. */
    private fun userLeaving() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S || inWindow || closing) return
        val mode = (PipPolicy.decide(inputs()) as? PipDecision.Allowed)?.mode ?: return
        val next = sentFor(mode, autoEnter = false)
        val entered = try {
            activity.enterPictureInPictureMode(params(next))
        } catch (_: IllegalArgumentException) {
            false
        } catch (_: IllegalStateException) {
            false
        }
        sent = if (entered) next else null
    }

    private fun modeChanged(inPip: Boolean) {
        // Closing: the composition stays blank in its picture-in-picture form until the activity is gone, so nothing
        // (the lock's prompt above all) starts from a window that is going away.
        if (closing) return
        if (inPip) enteredWindow() else windowEnded()
    }

    /** A new activity in a window an earlier one opened: taken over as if it had just opened (idempotent). */
    private fun adoptWindow() {
        if (closing || inWindow || !activity.isInPictureInPictureMode) return
        enteredWindow()
    }

    /**
     * A new activity outside any window (security review L-4). The previous activity may have been destroyed in a
     * window for a configuration change ([destroyed] leaves the window to its successor then) and the window ended
     * before this one was created, with no callback to either: the lock would otherwise still think Nook is in the
     * window. Ending it is a no-op when Nook was not in one. When it was, the window ended unseen, so the next resume
     * (an expansion) is a return, checked as after any expansion before the full screen is drawn; a stop first (a
     * closed window) clears that, and the next process start is the return, as after any closed window.
     */
    private fun endUnseenWindow() {
        if (!lock.pictureInPicture(entered = false)) return
        inPictureInPicture = true
        leftWindow = true
    }

    private fun enteredWindow() {
        inWindow = true
        leftWindow = false
        inPictureInPicture = true
        // ADR-097 item 4: the small window counts as having left Nook; the lock delay starts at its opening. Told again
        // (a recreated activity), the lock keeps that first departure time.
        lock.pictureInPicture(entered = true)
        // Checked at once: a window that may not stay closes before its first frame shows anything.
        refresh()
    }

    private fun windowEnded() {
        inWindow = false
        leftWindow = false
        lock.pictureInPicture(entered = false)
        // An expanded window resumes: a return, checked now if the resume came first, else at the resume. Until then
        // the composition keeps its picture-in-picture form, so the full screen never draws before the check. A
        // closed window stops instead, and ON_STOP keeps the departure time of the window's opening.
        val state = activity.lifecycle.currentState
        when {
            state.isAtLeast(Lifecycle.State.RESUMED) -> returned()
            state.isAtLeast(Lifecycle.State.STARTED) -> leftWindow = true
            else -> inPictureInPicture = false
        }
        refresh()
    }

    private fun resumed() {
        if (!leftWindow) return
        leftWindow = false
        returned()
    }

    /**
     * Expanded back to full screen: a return, checked synchronously on the boot clock (content is hidden now if the
     * delay passed), and only then does the composition draw the full screen.
     */
    private fun returned() {
        lock.processStarted()
        if (!closing) inPictureInPicture = false
    }

    private fun stopped() {
        leftWindow = false
        // A closed window: nothing is drawn while stopped, and the next start is a process start the lock checks.
        if (!inWindow && !closing) inPictureInPicture = false
    }

    /**
     * The activity is going away (security review L1). Destroyed inside an open window without the mode-change
     * callback (the system finishing it, a crash of the task), the lock would otherwise still think Nook is in the
     * window, and every later process start would skip the return check (prompt hold, delivery hold, pending lock,
     * device security). A configuration change is not an end: the next activity adopts the window and tells the lock
     * again. A closing window already told the lock in [close].
     */
    private fun destroyed() {
        activity.unregisterReceiver(receiver)
        if (inWindow && !closing && !activity.isChangingConfigurations) {
            inWindow = false
            lock.pictureInPicture(entered = false)
        }
    }

    /** Closes the window: content never outlives the lock or a protected state in a small window (ADR-097 item 4). */
    private fun close() {
        if (closing) return
        // The blank first: finishing is asynchronous and the window keeps drawing until it is gone.
        closing = true
        // The window ends here; ON_STOP follows and keeps the departure time of its opening.
        lock.pictureInPicture(entered = false)
        activity.finishAndRemoveTask()
    }

    private fun perform(action: PipAction) {
        // Only from the open window. Each action does what its label says whatever the state now is, so a stale
        // button can never do the opposite (security review): no gate on the set last offered is needed.
        if (!inWindow || closing) return
        when (action) {
            PipAction.Mute -> calls.setMicrophone(false)
            PipAction.Unmute -> calls.setMicrophone(true)
            PipAction.HangUp -> calls.hangup()
            PipAction.Play -> watch.play()
            PipAction.Pause -> watch.pause()
        }
    }

    private fun remoteAction(action: PipAction): RemoteAction {
        val (icon, title, description) = when (action) {
            PipAction.Mute -> Triple(ICON_MIC_OFF, R.string.pip_mute, R.string.pip_mute_description)
            PipAction.Unmute -> Triple(ICON_MIC, R.string.pip_unmute, R.string.pip_unmute_description)
            PipAction.HangUp -> Triple(ICON_CALL_END, R.string.pip_hang_up, R.string.pip_hang_up_description)
            PipAction.Play -> Triple(ICON_PLAY, R.string.pip_play, R.string.pip_play_description)
            PipAction.Pause -> Triple(ICON_PAUSE, R.string.pip_pause, R.string.pip_pause_description)
        }
        // Immutable and limited to this package; only the receiver registered above (not exported) takes it.
        val intent = Intent(actionName).setPackage(activity.packageName).putExtra(EXTRA_CODE, action.code)
        val pending = PendingIntent.getBroadcast(
            activity,
            action.code,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return RemoteAction(
            Icon.createWithResource(activity, icon),
            activity.getString(title),
            activity.getString(description),
            pending,
        )
    }

    /** What was last sent to the platform; equal values are not sent again. */
    private data class Sent(
        val mode: PipMode?,
        val aspect: PipAspect?,
        val rect: Rect?,
        val actions: List<PipAction>,
        val autoEnter: Boolean,
    )

    private companion object {
        /** PiP off: no ratio, no hint, no action, no auto-enter. */
        val OFF = Sent(null, null, null, emptyList(), autoEnter = false)
        const val ACTION_SUFFIX = ".pip.ACTION"
        const val EXTRA_CODE = "code"
        val ICON_MIC = nook.core.assets.R.drawable.ic_pip_mic
        val ICON_MIC_OFF = nook.core.assets.R.drawable.ic_pip_mic_off
        val ICON_CALL_END = nook.core.assets.R.drawable.ic_pip_call_end
        val ICON_PLAY = nook.core.assets.R.drawable.ic_pip_play
        val ICON_PAUSE = nook.core.assets.R.drawable.ic_pip_pause
    }
}
