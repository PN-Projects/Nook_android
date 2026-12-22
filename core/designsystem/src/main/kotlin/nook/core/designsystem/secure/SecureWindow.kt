package nook.core.designsystem.secure

import android.app.Activity
import android.app.Dialog
import android.os.Build
import android.view.View
import android.view.Window
import android.view.WindowManager

/**
 * Secure window policy (FR-SEC-2 as revised by ADR-059, FR-MEDIA-15, INTIMATE_MEDIA_PROTECTION.md leak path 11).
 *
 * Applied to every activity window: the view tree is always excluded from content capture, autofill and assistant
 * context, and recents screenshots are always disabled on API 33+. The secure flag itself (which blocks screenshots,
 * screen recording and, below API 33, the recents thumbnail) follows [ScreenCapture]: the person's choice, overridden
 * by protected content on screen. Dialogs inherit the flag from the activity window.
 *
 * Compose's semantics-based autofill does not honour the view-level autofill exclusion (TEST_REPORT F1): its
 * AndroidComposeView opts back in. Secret fields must therefore also opt out per node, which NookSecretTextField
 * does, and raw text fields are banned outside the design system (ADR-050).
 */
object SecureWindow {

    /**
     * Flags only, without touching the decor view. Safe before an activity's onCreate (touching the decor that early
     * would make a later requestWindowFeature call throw).
     */
    fun applyFlags(activity: Activity) {
        setCaptureBlocked(activity.window, ScreenCapture.isBlockedNow())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            activity.setRecentsScreenshotEnabled(false)
        }
    }

    fun apply(activity: Activity) {
        applyToWindow(activity.window)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            activity.setRecentsScreenshotEnabled(false)
        }
    }

    /** Dialogs and bottom sheets create their own windows and must be secured separately. */
    fun apply(dialog: Dialog) {
        dialog.window?.let(::applyToWindow)
    }

    fun applyToWindow(window: Window) {
        setCaptureBlocked(window, ScreenCapture.isBlockedNow())
        val decor = window.decorView
        decor.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            decor.importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
        }
    }

    /** Sets or clears the secure flag; called whenever [ScreenCapture.blocked] changes. O(1). */
    fun setCaptureBlocked(window: Window, blocked: Boolean) {
        if (blocked) {
            window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    /** True when the window currently carries the secure flag (used by tests and debug assertions). */
    fun isSecure(window: Window): Boolean =
        window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0
}
