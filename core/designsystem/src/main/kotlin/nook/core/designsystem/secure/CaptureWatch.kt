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
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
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
 * Screen recordings arrive as a state, not an event: one notice per recording, at the first moment it shows Nook while
 * nothing on screen is secure (a recording that starts over a protected photo is noticed when the photo closes). The
 * activity's coming and going does not reset it; only Android saying the recording no longer shows Nook does. O(1).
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
 * partner and the app shows as a short notice. Nothing about the content is read or kept: Android tells only that a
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

    val events: SharedFlow<ScreenCaptureKind> = eventsFlow.asSharedFlow()

    /** What this phone's Android reports. */
    val support: CaptureSupport get() = CaptureSupport.of(Build.VERSION.SDK_INT)

    /**
     * Listens while [activity] is started (call from onStart, close from onStop). Below Android 14 it registers
     * nothing. O(1).
     */
    fun attach(activity: Activity): AutoCloseable {
        val closers = ArrayList<() -> Unit>(2)
        if (Build.VERSION.SDK_INT >= CaptureSupport.SCREENSHOT_API) closers += Api34.screenshots(activity)
        if (Build.VERSION.SDK_INT >= CaptureSupport.RECORDING_API) closers += Api35.recordings(activity)
        return AutoCloseable { closers.forEach { it() } }
    }

    /** Android reported a screenshot while a Nook window was on screen. */
    internal fun onScreenshot(secure: Boolean, on: CaptureSupport = support) {
        if (CaptureDecision.notice(ScreenCaptureKind.Screenshot, on, secure)) emit(ScreenCaptureKind.Screenshot)
    }

    internal fun onRecording(visible: Boolean, secure: Boolean) {
        if (recording.onRecording(visible, secure)) emit(ScreenCaptureKind.Recording)
    }

    /** Called by [ScreenCapture] whenever the secure decision changes. */
    internal fun onPolicy(secure: Boolean) {
        if (recording.onPolicy(secure)) emit(ScreenCaptureKind.Recording)
    }

    private fun emit(kind: ScreenCaptureKind) {
        eventsFlow.tryEmit(kind)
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
