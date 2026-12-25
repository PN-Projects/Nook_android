package nook.core.designsystem.secure

import android.Manifest
import android.app.Activity
import android.os.Build
import android.os.Looper
import android.view.WindowManager
import androidx.annotation.RequiresApi
import androidx.annotation.RequiresPermission
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.function.Consumer

/** What Android reported about Nook's screen (ADR-101, FR-MEDIA-11). */
enum class ScreenCaptureKind { Screenshot, Recording }

/**
 * What this Android version tells apps (ADR-101): screenshots from Android 14 (Activity.ScreenCaptureCallback), screen
 * recordings that show the app from Android 15 (WindowManager screen recording callback). Below Android 14 Android
 * says nothing, and Nook says so plainly instead of pretending.
 */
enum class CaptureSupport {
    None,
    Screenshots,
    ScreenshotsAndRecordings,
    ;

    fun detects(kind: ScreenCaptureKind): Boolean = when (kind) {
        ScreenCaptureKind.Screenshot -> this != None
        ScreenCaptureKind.Recording -> this == ScreenshotsAndRecordings
    }

    companion object {
        /** Android 14: Activity.registerScreenCaptureCallback. */
        const val SCREENSHOT_API = 34

        /** Android 15: WindowManager.addScreenRecordingCallback. */
        const val RECORDING_API = 35

        fun of(sdk: Int): CaptureSupport = when {
            sdk >= RECORDING_API -> ScreenshotsAndRecordings
            sdk >= SCREENSHOT_API -> Screenshots
            else -> None
        }
    }
}

/**
 * The decision table of ADR-101, pure and unit-tested. Whether a screen is secure is [ScreenCapture.isBlocked]: the
 * person turned screenshots off (ADR-059), or protected content is open (view-once, sender-protected media, Intimacy
 * Mode, Private call, secrets). A secure window is left out of screenshots and recordings by Android, so a capture
 * then shows nothing of Nook and is not reported. On a screen the person allowed to be captured, a capture Android
 * reports becomes a notice: shown to this person and sent to the partner as a chat line. O(1).
 */
object CaptureDecision {
    fun notice(kind: ScreenCaptureKind, support: CaptureSupport, secure: Boolean): Boolean =
        support.detects(kind) && !secure
}

/**
 * A capture whose banner the person has not seen yet (ADR-097 amendment L3). [serial] tells two captures of the same
 * kind apart, so a newer one is never taken for one already shown.
 */
data class UndisplayedCapture(val kind: ScreenCaptureKind, val serial: Long)

/**
 * Screen recordings arrive as a state, not an event: one notice per recording, at the first moment it shows Nook while
 * nothing on screen is secure (a recording that starts over a protected photo is noticed when the photo closes). The
 * state is only known while Nook listens: when it stops listening ([detach]) the state is forgotten, so a policy
 * change while Nook is not on screen notices nothing, and a recording reported at the next attach is judged afresh.
 * A recording that lasts across leaving and returning may therefore be noticed again; the chat's own bounds (rate
 * limit, one waiting notice per kind, the partner's coalescing) keep that bounded. O(1).
 */
class RecordingTracker {
    private var visible = false
    private var noticed = false

    /** Android reported the recording state; true when a notice is due now. */
    fun onRecording(visible: Boolean, secure: Boolean): Boolean {
        this.visible = visible
        if (!visible) {
            noticed = false
            return false
        }
        return due(secure)
    }

    /** The secure policy changed; true when a recording that shows Nook now captures it for the first time. */
    fun onPolicy(secure: Boolean): Boolean = visible && due(secure)

    /** Nook stopped listening: what Android last said no longer holds (ADR-101, security review). */
    fun detach() {
        visible = false
        noticed = false
    }

    private fun due(secure: Boolean): Boolean {
        if (noticed || secure) return false
        noticed = true
        return true
    }
}

/**
 * Screenshot and screen-recording detection (ADR-101, FR-MEDIA-11, INTIMATE_MEDIA_PROTECTION.md section 4). Best
 * effort: it depends on callbacks only recent Android versions offer, and no software notices another camera
 * photographing the screen. Detection never blocks anything; the secure flag ([ScreenCapture]) does that.
 *
 * The activity [attach]es itself while started. Every capture that [CaptureDecision] keeps is emitted on [events]
 * (bounded: the newest [EVENT_BUFFER], older ones dropped), which the chat turns into a rate-limited note for the
 * partner. The newest one is also kept in [undisplayed] until the banner shows it ([displayed]): the banner is not
 * composed in picture in picture (ADR-097) or behind the lock, and a capture noticed meanwhile is shown when it next
 * is, never lost (ADR-097 amendment L3). Nothing about the content is read or kept: Android tells only that a
 * capture happened. All state is UI state on the main thread, like [ScreenCapture].
 */
object CaptureWatch {
    /** Captures to tell about; a slow collector loses the oldest, never blocks the main thread. */
    const val EVENT_BUFFER = 8

    private val eventsFlow = MutableSharedFlow<ScreenCaptureKind>(
        extraBufferCapacity = EVENT_BUFFER,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    private val recording = RecordingTracker()

    /** Open [attach] handles; the recording state and policy changes count only while one is open. */
    private var attached = 0

    val events: SharedFlow<ScreenCaptureKind> = eventsFlow.asSharedFlow()

    private val undisplayedFlow = MutableStateFlow<UndisplayedCapture?>(null)
    private var serial = 0L

    /** The newest capture whose banner has not been shown; one at most, so bounded. */
    val undisplayed: StateFlow<UndisplayedCapture?> = undisplayedFlow.asStateFlow()

    /** The banner showed [capture]: cleared unless a newer capture arrived meanwhile. O(1). */
    fun displayed(capture: UndisplayedCapture) {
        undisplayedFlow.compareAndSet(capture, null)
    }

    /** What this phone's Android reports. */
    val support: CaptureSupport get() = CaptureSupport.of(Build.VERSION.SDK_INT)

    /**
     * Listens while [activity] is started (call from onStart, close from onStop). Below Android 14 it registers
     * nothing. Closing forgets the recording state, so nothing is noticed while Nook is not listening (security
     * review). Closing twice is harmless. O(1).
     */
    fun attach(activity: Activity): AutoCloseable {
        val closers = ArrayList<() -> Unit>(2)
        if (Build.VERSION.SDK_INT >= CaptureSupport.SCREENSHOT_API) closers += Api34.screenshots(activity)
        if (Build.VERSION.SDK_INT >= CaptureSupport.RECORDING_API) closers += Api35.recordings(activity)
        // Counted once the callbacks are in place: a registration that throws leaves nothing marked as listening.
        val listening = listen()
        return AutoCloseable {
            closers.forEach { it() }
            closers.clear()
            listening.close()
        }
    }

    /**
     * Marks Nook as listening until the handle is closed; the last close forgets the recording state. Separate from
     * [attach] so JVM tests can drive it without an activity. Main thread, like the rest. O(1).
     */
    internal fun listen(): AutoCloseable {
        attached++
        var open = true
        return AutoCloseable {
            if (open) {
                open = false
                attached = maxOf(0, attached - 1)
                if (attached == 0) recording.detach()
            }
        }
    }

    /** Android reported a screenshot while a Nook window was on screen. */
    internal fun onScreenshot(secure: Boolean, on: CaptureSupport = support) {
        if (CaptureDecision.notice(ScreenCaptureKind.Screenshot, on, secure)) emit(ScreenCaptureKind.Screenshot)
    }

    internal fun onRecording(visible: Boolean, secure: Boolean) {
        if (recording.onRecording(visible, secure)) emit(ScreenCaptureKind.Recording)
    }

    /**
     * Called by [ScreenCapture] whenever the secure decision changes, including while the activity is stopped or being
     * destroyed: only while Nook listens can a recording be showing it, so otherwise nothing is noticed.
     */
    internal fun onPolicy(secure: Boolean) {
        if (attached > 0 && recording.onPolicy(secure)) emit(ScreenCaptureKind.Recording)
    }

    private fun emit(kind: ScreenCaptureKind) {
        eventsFlow.tryEmit(kind)
        undisplayedFlow.value = UndisplayedCapture(kind, ++serial)
    }

    @RequiresApi(CaptureSupport.SCREENSHOT_API)
    private object Api34 {
        @RequiresPermission(Manifest.permission.DETECT_SCREEN_CAPTURE)
        fun screenshots(activity: Activity): () -> Unit {
            val callback = Activity.ScreenCaptureCallback { onScreenshot(ScreenCapture.isBlockedNow()) }
            activity.registerScreenCaptureCallback(activity.mainExecutor, callback)
            return { activity.unregisterScreenCaptureCallback(callback) }
        }
    }

    @RequiresApi(CaptureSupport.RECORDING_API)
    private object Api35 {
        @RequiresPermission(Manifest.permission.DETECT_SCREEN_RECORDING)
        fun recordings(activity: Activity): () -> Unit {
            val manager = activity.windowManager
            val callback = Consumer<Int> { state -> onMainRecording(state) }
            val initial = manager.addScreenRecordingCallback(activity.mainExecutor, callback)
            onMainRecording(initial)
            return { manager.removeScreenRecordingCallback(callback) }
        }

        private fun onMainRecording(state: Int) {
            check(Looper.getMainLooper().isCurrentThread) { "Invariant: recording state on the main thread" }
            onRecording(state == WindowManager.SCREEN_RECORDING_STATE_VISIBLE, ScreenCapture.isBlockedNow())
        }
    }
}
