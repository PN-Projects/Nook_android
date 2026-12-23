package nook.core.media

import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * Whether the person unlocked Nook (or re-authenticated) within a window, and how to record a re-authentication;
 * the app lock answers both (UX_SPEC.md 3.7, ADR-069 point 2).
 */
class LockFreshness(val isFresh: (windowMillis: Long) -> Boolean, val onAuthenticated: () -> Unit)

/** UX_SPEC.md 3.7 "fresh": the lock or a re-authentication within the last five minutes (ADR-069). */
const val FRESH_WINDOW_MILLIS = 5 * 60 * 1000L

/**
 * True when the lock is fresh, or after the person re-authenticates now (which then counts as fresh). Every private
 * viewer opens through this: the vault grid, and the chat's view-once and protected items (security review M6).
 */
suspend fun freshEnough(freshness: LockFreshness, context: Context, title: String): Boolean {
    if (freshness.isFresh(FRESH_WINDOW_MILLIS)) return true
    return reauthenticate(context, title).also { if (it) freshness.onAuthenticated() }
}

/**
 * Asks the person to prove it is them again: biometrics or the device credential, the same authenticators as the
 * app lock (ADR-037). True only on success; a cancel, a lockout, no secure lock screen or no host activity is false,
 * so every caller fails closed.
 */
suspend fun reauthenticate(context: Context, title: String): Boolean {
    val activity = context.findActivity() ?: return false
    val allowed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        BIOMETRIC_STRONG or DEVICE_CREDENTIAL
    } else {
        BIOMETRIC_WEAK or DEVICE_CREDENTIAL
    }
    if (BiometricManager.from(activity).canAuthenticate(allowed) != BiometricManager.BIOMETRIC_SUCCESS) return false
    return suspendCancellableCoroutine { continuation ->
        val prompt = BiometricPrompt(
            activity,
            ContextCompat.getMainExecutor(activity),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    if (continuation.isActive) continuation.resume(true)
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    if (continuation.isActive) continuation.resume(false)
                }

                // One unrecognized finger keeps the prompt open; the system shows the retry.
                override fun onAuthenticationFailed() = Unit
            },
        )
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle(title)
            .setAllowedAuthenticators(allowed)
            .setConfirmationRequired(false)
            .build()
        continuation.invokeOnCancellation { prompt.cancelAuthentication() }
        prompt.authenticate(info)
    }
}

private tailrec fun Context.findActivity(): FragmentActivity? = when (this) {
    is FragmentActivity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
