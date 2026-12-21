package nook.core.designsystem.secure

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle

/**
 * The one reviewed clipboard helper (ADR-046 item 3, threat model section 5), and the only file exempt from the
 * clipboard rule in config/forbidden-apis.txt.
 *
 * - Writes only on an explicit "Copy" tap; the app never reads the clipboard for its own use.
 * - Marks the clip sensitive, which hides it from the clipboard preview on API 33 and later (the extra is ignored
 *   below that).
 * - Clears it after [CLEAR_AFTER_MILLIS], and when the caller says the secret is no longer valid. The clip carries a
 *   per-copy label; when the clipboard still shows that label it is cleared. When Android does not let the app look
 *   (a backgrounded app cannot read the clipboard on API 29 and later) it is cleared anyway: wiping an unrelated
 *   clip is a smaller harm than leaving a live secret behind (more private, then robust).
 *
 * Main thread only. O(1) per call; at most one pending clear exists at a time.
 */
object SensitiveClipboard {
    const val CLEAR_AFTER_MILLIS: Long = 60_000

    private val handler by lazy { Handler(Looper.getMainLooper()) }
    private var ownLabel: String? = null
    private var pendingClear: Runnable? = null

    fun copy(context: Context, text: String) {
        val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return
        val label = LABEL_PREFIX + System.nanoTime().toString(RADIX)
        val clip = ClipData.newPlainText(label, text)
        clip.description.extras = PersistableBundle().apply {
            putBoolean(SENSITIVE_EXTRA, true)
        }
        clipboard.setPrimaryClip(clip)
        ownLabel = label
        pendingClear?.let(handler::removeCallbacks)
        val appContext = context.applicationContext
        val clear = Runnable { clearIfOurs(appContext) }
        pendingClear = clear
        handler.postDelayed(clear, CLEAR_AFTER_MILLIS)
    }

    /** Clears the clip this helper placed, if any. Called on the timer and when the copied secret stops being valid. */
    fun clearIfOurs(context: Context) {
        val label = ownLabel ?: return
        pendingClear?.let(handler::removeCallbacks)
        pendingClear = null
        ownLabel = null
        val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return
        // Null when the app may not look (backgrounded on API 29+) or when the clipboard is empty.
        val current = runCatching { clipboard.primaryClipDescription?.label?.toString() }.getOrNull()
        if (current != null && current != label) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            clipboard.clearPrimaryClip()
        } else {
            clipboard.setPrimaryClip(ClipData.newPlainText("", ""))
        }
    }

    /**
     * Once per process, when the app first has window focus (Android lets only the focused app look): clears a clip
     * this helper placed in an earlier process. The 60-second timer is in memory, so a process death would otherwise
     * leave the secret behind (re-review L10). Only clips with this helper's label are touched.
     */
    fun clearLeftoverFromEarlierRun(context: Context) {
        if (leftoverChecked) return
        leftoverChecked = true
        if (ownLabel != null) return
        val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return
        val current = runCatching { clipboard.primaryClipDescription?.label?.toString() }.getOrNull() ?: return
        if (!current.startsWith(LABEL_PREFIX)) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            clipboard.clearPrimaryClip()
        } else {
            clipboard.setPrimaryClip(ClipData.newPlainText("", ""))
        }
    }

    private var leftoverChecked = false

    private const val LABEL_PREFIX = "nook-"
    private const val RADIX = 36

    /** ClipDescription.EXTRA_IS_SENSITIVE (API 33); the string is used so the extra is also set on older devices. */
    private val SENSITIVE_EXTRA: String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ClipDescription.EXTRA_IS_SENSITIVE
        } else {
            "android.content.extra.IS_SENSITIVE"
        }
}
