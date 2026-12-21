package nook.core.designsystem.secure

import android.app.Activity
import android.app.Dialog
import android.os.Build
import android.view.View
import android.view.Window
import android.view.WindowManager

/**
 * Secure window policy (FR-SEC-2, FR-MEDIA-15, INTIMATE_MEDIA_PROTECTION.md leak path 11).
 *
 * Nook treats every screen as private, so the policy is applied to every activity window and every dialog window:
 * the secure flag blocks screenshots, screen recording and the recents thumbnail; recents screenshots are disabled on
 * API 33+; the view tree is excluded from content capture, autofill and assistant context.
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
        activity.window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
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
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        val decor = window.decorView
        decor.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            decor.importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
        }
    }

    /** True when the window currently carries the secure flag (used by tests and debug assertions). */
    fun isSecure(window: Window): Boolean =
        window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0
}
