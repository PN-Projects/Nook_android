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
import nook.core.designsystem.pip.PipAction
import nook.core.designsystem.pip.PipAspect
import nook.core.designsystem.pip.PipDecision
import nook.core.designsystem.pip.PipInputs
import nook.core.designsystem.pip.PipMode
import nook.core.designsystem.pip.PipPolicy
import nook.core.designsystem.secure.ScreenCapture
import nook.core.rtc.PeerState
import nook.core.rtc.webrtc.CallVideo
import nook.feature.call.CallCoordinator
import nook.feature.call.CallPresence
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
 *   content changes: auto-enter on API 31+, `onUserLeaveHint` below. Parameters are sent only when they change.
 * - Entering tells the lock that Nook left ([AppLockController.pictureInPicture]); an expanded window is a return,
 *   reported at the next resume with [AppLockController.processStarted] (a closed window never resumes: ON_STOP
 *   follows instead).
 * - An open window that may no longer stay ([PipPolicy.keepsWindow]: the lock fired, protected content, Cover, a
 *   Private or Sleep call, or nothing left to show) is closed by finishing the activity and its task.
 * - Remote actions are immutable broadcasts to a receiver registered here, not exported, for the activity's
 *   lifetime; an action is carried out only while in PiP and only if it is among the actions currently offered.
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
) {
    /** Read by the composition as LocalPictureInPicture. */
    var inPictureInPicture by mutableStateOf(false)
        private set

    private val supported = activity.packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
    private val actionName = activity.packageName + ACTION_SUFFIX

    /** The actions now offered; a broadcast for any other is ignored. */
    private var offered: List<PipAction> = emptyList()
    private var sent: Sent? = null

    /** The window was left; the next resume is an expansion (a return), unless ON_STOP comes first. */
    private var leftWindow = false
    private var closing = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != actionName) return
            PipAction.ofCode(intent.getIntExtra(EXTRA_CODE, 0))?.let(::perform)
        }
    }

    /** From the activity's onCreate. */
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
                    Lifecycle.Event.ON_RESUME -> resumed()
                    Lifecycle.Event.ON_STOP -> leftWindow = false
                    Lifecycle.Event.ON_DESTROY -> activity.unregisterReceiver(receiver)
                    else -> Unit
                }
            },
        )
        activity.lifecycleScope.launch {
            merge(
                calls.view,
                modes.state,
                lock.state,
                watch.ui,
                ScreenCapture.protecting,
                video.remoteFrameSize,
            ).collect { refresh() }
        }
    }

    private fun inputs(): PipInputs {
        val view = calls.view.value
        val mode = modes.state.value.active
        return PipInputs(
            supported = supported,
            unlocked = lock.state.value == LockState.Unlocked,
            locksOnLeave = lock.locksOnLeave,
            protectedContent = ScreenCapture.protecting.value,
            privateCall = mode == CallMode.Private,
            covered = view.covered,
            sleepCall = mode == CallMode.Sleep,
            callActive = view.presence() == CallPresence.InCall,
            partnerVideo = view.state == PeerState.Connected && view.partner?.cameraOn == true,
            filmRunning = watch.ui.value.filmForPictureInPicture,
        )
    }

    private fun refresh() {
        val inputs = inputs()
        if (inPictureInPicture) {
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

    /** Sends the parameters for [mode] (none: PiP off) when they differ from the last ones sent. */
    private fun send(mode: PipMode?, autoEnter: Boolean) {
        if (!supported) return
        val next = mode?.let { sentFor(it, autoEnter) } ?: Sent(null, null, null, emptyList(), autoEnter = false)
        offered = next.actions
        if (next == sent) return
        sent = next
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

    private fun apply(sent: Sent) {
        try {
            activity.setPictureInPictureParams(params(sent))
        } catch (_: IllegalArgumentException) {
            // A manufacturer's narrower ratio range or fewer actions: no PiP rather than a crash (fail closed).
            this.sent = null
        } catch (_: IllegalStateException) {
            this.sent = null
        }
    }

    private fun params(sent: Sent): PictureInPictureParams {
        val builder = PictureInPictureParams.Builder()
            .setActions(sent.actions.map(::remoteAction))
        sent.aspect?.let { builder.setAspectRatio(Rational(it.width, it.height)) }
        sent.rect?.let(builder::setSourceRectHint)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) builder.setAutoEnterEnabled(sent.autoEnter)
        return builder.build()
    }

    /** API 26 to 30: Home or Recents. Decided again now, with fresh state; API 31+ enters by itself. */
    private fun userLeaving() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S || inPictureInPicture) return
        val inputs = inputs()
        val mode = (PipPolicy.decide(inputs) as? PipDecision.Allowed)?.mode ?: return
        val next = sentFor(mode, autoEnter = false)
        try {
            sent = next
            offered = next.actions
            activity.enterPictureInPictureMode(params(next))
        } catch (_: IllegalArgumentException) {
            sent = null
        } catch (_: IllegalStateException) {
            sent = null
        }
    }

    private fun modeChanged(inPip: Boolean) {
        // Closing: the composition stays in its picture-in-picture form until the activity is gone, so nothing (the
        // lock's prompt above all) starts from a window that is going away.
        if (closing) return
        inPictureInPicture = inPip
        // ADR-097 item 4: the small window counts as having left Nook; the lock delay starts at its opening.
        lock.pictureInPicture(entered = inPip)
        // An expanded window resumes: a return, reported then (or now, if the resume came first). A closed one
        // stops instead, and ON_STOP keeps the departure time of the window's opening.
        val state = activity.lifecycle.currentState
        leftWindow = false
        if (!inPip && state.isAtLeast(Lifecycle.State.RESUMED)) {
            lock.processStarted()
        } else if (!inPip && state.isAtLeast(Lifecycle.State.STARTED)) {
            leftWindow = true
        }
        refresh()
    }

    private fun resumed() {
        if (!leftWindow) return
        leftWindow = false
        // Expanded back to full screen: a return, checked on the boot clock before the next frame shows content.
        lock.processStarted()
    }

    /** Closes the window: content never outlives the lock or a protected state in a small window (ADR-097 item 4). */
    private fun close() {
        if (closing) return
        closing = true
        offered = emptyList()
        // The window ends here; ON_STOP follows and keeps the departure time of its opening.
        lock.pictureInPicture(entered = false)
        activity.finishAndRemoveTask()
    }

    private fun perform(action: PipAction) {
        if (!inPictureInPicture || action !in offered) return
        when (action) {
            PipAction.Mute -> calls.setMicrophone(false)
            PipAction.Unmute -> calls.setMicrophone(true)
            PipAction.HangUp -> calls.hangup()
            PipAction.Play, PipAction.Pause -> watch.togglePlay()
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
        const val ACTION_SUFFIX = ".pip.ACTION"
        const val EXTRA_CODE = "code"
        val ICON_MIC = nook.core.assets.R.drawable.ic_pip_mic
        val ICON_MIC_OFF = nook.core.assets.R.drawable.ic_pip_mic_off
        val ICON_CALL_END = nook.core.assets.R.drawable.ic_pip_call_end
        val ICON_PLAY = nook.core.assets.R.drawable.ic_pip_play
        val ICON_PAUSE = nook.core.assets.R.drawable.ic_pip_pause
    }
}
