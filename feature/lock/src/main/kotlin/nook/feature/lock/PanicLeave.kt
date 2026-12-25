package nook.feature.lock

import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Choreographer
import nook.core.designsystem.secure.ScreenCapture

/**
 * The recents thumbnail of a panic (ADR-098 item 2f, security review H).
 *
 * Below Android 13 the secure flag is the only thing that blanks the snapshot Android takes when a task leaves the
 * screen, and that flag follows the person's screenshot choice (allowed by default). Without it, the snapshot of a
 * panic could be the last frame before the lock screen: the very photo, chat or film the person was hiding. So a
 * panic forces the secure flag before Nook leaves, and keeps it until the next successful unlock, when the person is
 * back and the ordinary policy applies again. Android 13 and later never take one (ADR-059): nothing to do there.
 *
 * Process-wide (a singleton), so an activity recreated in between neither leaks nor drops the handle. Main thread
 * only, as [ScreenCapture] is. O(1) per call.
 */
class PanicRecentsGuard(
    private val sdk: Int,
    private val protect: () -> AutoCloseable,
) {
    private var handle: AutoCloseable? = null

    /** Whether the panic's secure flag is held now. */
    val engaged: Boolean get() = handle != null

    /** Forces the secure flag on every attached window now, synchronously. Idempotent. */
    fun engage() {
        if (sdk < Build.VERSION_CODES.TIRAMISU && handle == null) handle = protect()
    }

    /** Back to the ordinary policy; called once Nook is unlocked again. Idempotent. */
    fun release() {
        val held = handle ?: return
        handle = null
        held.close()
    }

    companion object {
        /** The guard for this phone's Android version, over [ScreenCapture]. */
        fun forThisPhone(): PanicRecentsGuard = PanicRecentsGuard(Build.VERSION.SDK_INT, ScreenCapture::protect)
    }
}

/**
 * How a panic leaves the screen (ADR-098 item 2f): first the secure flag ([PanicRecentsGuard.engage]), synchronously,
 * then the task moves to the back only once the window has been laid out and drawn again ([afterLockDrawn]), so the
 * flag (and the lock screen) have reached the window manager before Android takes the snapshot.
 */
class PanicLeave(
    private val guard: PanicRecentsGuard,
    private val afterLockDrawn: (action: () -> Unit) -> Unit,
) {
    fun leave(moveToBack: () -> Unit) {
        guard.engage()
        afterLockDrawn(moveToBack)
    }

    companion object {
        /**
         * Two frames on the main thread's Choreographer: the first frame applies the secure flag (a relayout) and
         * draws the lock screen, the callback of the second runs after that frame was drawn. A bounded fallback
         * ([LEAVE_FALLBACK_MILLIS]) leaves anyway if frames do not come (a window that is not visible); [action] runs
         * once. Main thread only.
         */
        fun afterTwoFrames(action: () -> Unit) {
            var done = false
            val once = {
                if (!done) {
                    done = true
                    action()
                }
            }
            val choreographer = Choreographer.getInstance()
            choreographer.postFrameCallback { choreographer.postFrameCallback { once() } }
            Handler(Looper.getMainLooper()).postDelayed({ once() }, LEAVE_FALLBACK_MILLIS)
        }

        /** Longest wait for two frames before leaving anyway (about 15 frames at 60 Hz). */
        const val LEAVE_FALLBACK_MILLIS = 250L
    }
}
