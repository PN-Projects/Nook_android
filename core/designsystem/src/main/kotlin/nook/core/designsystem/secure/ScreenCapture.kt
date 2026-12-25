package nook.core.designsystem.secure

import android.content.Context
import android.os.Looper
import android.view.View
import android.view.ViewParent
import android.view.Window
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Screenshot and screen-recording policy (ADR-059, FR-SEC-2 as revised).
 *
 * Each person chooses in Settings whether this phone may capture Nook's screens ([allowed], on by default at the
 * owner's request). Some content is protected whatever that choice: while any [protect] handle is open, every
 * attached window carries the secure flag. Holders are view-once media, media the sender marked as protected,
 * Intimacy Mode, Private call, and screens that show a secret (pairing invitation, secret fields).
 *
 * Windows follow the policy synchronously: [attach]ed windows are updated before [setAllowed], [protect] or a
 * handle's close returns, never through a later dispatch, so the flag is set in the same frame as the change.
 * All of this runs on the main thread (it is UI state); calls from elsewhere are refused.
 *
 * Until [load] has read the choice the policy is "blocked", so no frame is capturable before the choice is known.
 * The choice is one switch, not personal data, so it lives in an app-private SharedPreferences file like the
 * updater's; it is written synchronously (a lost write must not fail open), backups are disabled app-wide and a wipe
 * deletes every preferences file. Each operation is O(attached windows), at most one per activity.
 */
object ScreenCapture {
    private const val FILE = "nook_privacy"
    private const val KEY_ALLOW = "allow_screen_capture"

    /** The default when the person has never chosen. */
    const val DEFAULT_ALLOWED = true

    private val allowedFlow = MutableStateFlow(false)
    private var protectors = 0
    private val windows = LinkedHashSet<Window>()

    /** The person's choice for this phone; false until [load]. */
    val allowed: StateFlow<Boolean> = allowedFlow.asStateFlow()

    private val blockedFlow = MutableStateFlow(true)

    /**
     * The current decision as a flow, for surfaces the window flag does not reliably cover (a video SurfaceView has
     * its own secure flag): it changes with the person's choice and whenever protected content opens or closes.
     */
    val blocked: StateFlow<Boolean> = blockedFlow.asStateFlow()

    private val protectingFlow = MutableStateFlow(false)

    /**
     * Whether any [protect] handle is open, whatever the person's choice: protected content is on screen. Picture in
     * picture is refused meanwhile (ADR-097).
     */
    val protecting: StateFlow<Boolean> = protectingFlow.asStateFlow()

    /** Pure decision, unit-tested: capture is possible only when allowed and nothing on screen is protected. */
    fun isBlocked(allowed: Boolean, openProtectors: Int): Boolean = !allowed || openProtectors > 0

    /** Current decision. */
    fun isBlockedNow(): Boolean = isBlocked(allowedFlow.value, protectors)

    /** Open [protect] handles; for tests. */
    internal val openProtections: Int get() = protectors

    /** Reads the saved choice. Called once from Application.onCreate; a tiny private file, read synchronously. */
    fun load(context: Context) {
        val stored = prefs(context).getBoolean(KEY_ALLOW, DEFAULT_ALLOWED)
        onMain {
            allowedFlow.value = stored
            applyAll()
        }
    }

    fun setAllowed(context: Context, allowed: Boolean) = onMain {
        // commit, not apply: if the process died before an asynchronous write, "off" would silently turn back on.
        prefs(context).edit(commit = true) { putBoolean(KEY_ALLOW, allowed) }
        allowedFlow.value = allowed
        applyAll()
    }

    /** Makes [window] follow the policy from now on, starting immediately. Close the handle when the window dies. */
    fun attach(window: Window): AutoCloseable = onMain {
        windows += window
        SecureWindow.setCaptureBlocked(window, isBlockedNow())
        AutoCloseable { onMain { windows -= window } }
    }

    /** Forces the secure flag on every attached window until the handle is closed; closing twice is harmless. */
    fun protect(): AutoCloseable = onMain {
        protectors++
        applyAll()
        val closed = AtomicBoolean(false)
        AutoCloseable {
            if (closed.compareAndSet(false, true)) {
                onMain {
                    protectors = maxOf(0, protectors - 1)
                    applyAll()
                }
            }
        }
    }

    private fun applyAll() {
        val blocked = isBlockedNow()
        protectingFlow.value = protectors > 0
        blockedFlow.value = blocked
        windows.forEach { SecureWindow.setCaptureBlocked(it, blocked) }
        // ADR-101: a recording that started over protected content is noticed once nothing is protected.
        CaptureWatch.onPolicy(blocked)
    }

    private inline fun <T> onMain(block: () -> T): T {
        // UI state: the window flags and the counter are only touched on the main thread. JVM unit tests have no
        // main looper, so they run inline.
        val main = runCatching { Looper.getMainLooper() }.getOrNull()
        check(main == null || main.isCurrentThread) { "Invariant: ScreenCapture is used on the main thread" }
        return block()
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
}

/**
 * Keeps protected content safe from screenshots and recording while this composable is on screen (ADR-059): the
 * activity windows through [ScreenCapture.protect], and the window this content is actually drawn in (a dialog or
 * popup has its own window) directly, before the effect returns.
 */
@Composable
fun ProtectFromCapture() {
    val view = LocalView.current
    DisposableEffect(view) {
        val handle = ScreenCapture.protect()
        val ownWindow = hostDialogWindow(view)
        ownWindow?.let { SecureWindow.setCaptureBlocked(it, true) }
        onDispose {
            handle.close()
            ownWindow?.let { SecureWindow.setCaptureBlocked(it, ScreenCapture.isBlockedNow()) }
        }
    }
}

/** The dialog window [view] is drawn in, or null when it is in the activity window (already attached). */
private fun hostDialogWindow(view: View): Window? {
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
