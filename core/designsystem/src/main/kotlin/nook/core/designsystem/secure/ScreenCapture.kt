package nook.core.designsystem.secure

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.core.content.edit
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Screenshot and screen-recording policy (ADR-059, FR-SEC-2 as revised).
 *
 * Each person chooses in Settings whether this phone may capture Nook's screens ([allowed], on by default at the
 * owner's request). Some content is protected whatever that choice: while any [protect] handle is open, the window
 * carries the secure flag. Holders are view-once media, media the sender marked as protected, Intimacy Mode, Private
 * call, and screens that show a secret (pairing invitation, secret fields).
 *
 * Until [load] has read the choice the policy is "blocked", so no frame is capturable before the choice is known.
 * The choice is not personal data (one switch), so it lives in an app-private SharedPreferences file like the
 * updater's; backups are disabled app-wide and a wipe deletes every preferences file. All operations are O(1).
 */
object ScreenCapture {
    private const val FILE = "nook_privacy"
    private const val KEY_ALLOW = "allow_screen_capture"

    /** The default when the person has never chosen. */
    const val DEFAULT_ALLOWED = true

    private val allowedFlow = MutableStateFlow(false)
    private val protectors = MutableStateFlow(0)

    /** The person's choice for this phone; false until [load]. */
    val allowed: StateFlow<Boolean> = allowedFlow.asStateFlow()

    /** True while the window must carry the secure flag. */
    val blocked: Flow<Boolean> =
        combine(allowedFlow, protectors) { allowed, open -> isBlocked(allowed, open) }.distinctUntilChanged()

    /** Pure decision, unit-tested: capture is possible only when allowed and nothing on screen is protected. */
    fun isBlocked(allowed: Boolean, openProtectors: Int): Boolean = !allowed || openProtectors > 0

    /** Open [protect] handles; for tests. */
    internal val openProtections: Int get() = protectors.value

    /** Current decision, for code that cannot collect a flow (window setup). */
    fun isBlockedNow(): Boolean = isBlocked(allowedFlow.value, protectors.value)

    /** Reads the saved choice. Called once from Application.onCreate; a tiny private file, read synchronously. */
    fun load(context: Context) {
        allowedFlow.value = prefs(context).getBoolean(KEY_ALLOW, DEFAULT_ALLOWED)
    }

    fun setAllowed(context: Context, allowed: Boolean) {
        prefs(context).edit { putBoolean(KEY_ALLOW, allowed) }
        allowedFlow.value = allowed
    }

    /** Forces the secure flag until the returned handle is closed; closing twice is harmless. */
    fun protect(): AutoCloseable {
        protectors.update { it + 1 }
        val closed = AtomicBoolean(false)
        return AutoCloseable { if (closed.compareAndSet(false, true)) protectors.update { maxOf(0, it - 1) } }
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
}

/** Keeps the window protected from screenshots and recording while this composable is on screen (ADR-059). */
@Composable
fun ProtectFromCapture() {
    DisposableEffect(Unit) {
        val handle = ScreenCapture.protect()
        onDispose { handle.close() }
    }
}
