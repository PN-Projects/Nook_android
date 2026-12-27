package nook.feature.lock

import android.app.KeyguardManager
import android.content.Context
import android.os.Build
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import nook.core.storage.StorageSession

class AndroidDeviceSecurity(private val context: Context) : DeviceSecurity {
    override fun isDeviceSecure(): Boolean =
        context.getSystemService(KeyguardManager::class.java)?.isDeviceSecure == true
}

/** Adapts [StorageSession] to what the lock policy needs. */
class StorageSessionLockable(private val session: StorageSession) : LockableStorage {
    override suspend fun unlock() = session.unlock()

    override suspend fun lock() = session.lock()

    override fun veil(on: Boolean) = session.veil(on)

    override suspend fun shredWhileVeiled() = session.shredWhileVeiled()

    override fun showUntil(bootElapsedMillis: Long?) = session.showUntil(bootElapsedMillis)

    override suspend fun afterFirstUnlock() {
        // A sweep failure is retried at the next process start; it never blocks opening the app.
        session.sweepOnStart()
    }

    // Best effort, as documented: an unexpected failure is retried at the next unlock and never blocks this one.
    @Suppress("TooGenericExceptionCaught")
    override suspend fun afterUnlock() {
        try {
            session.sweepAfterUnlock()
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: RuntimeException) {
            // Nothing about the failure is logged: it could name a file (rule 2).
        }
    }

    override suspend fun storedLockDelay(): String? =
        when (val value = session.withStorage { it.database.settingDao().get(LockDelay.SETTING_KEY) }) {
            is nook.core.common.result.Outcome.Success -> value.value
            is nook.core.common.result.Outcome.Failure -> null
        }
}

/**
 * The system authentication prompt (UX_SPEC.md 3.9: biometric with device credential fallback). Must be constructed
 * in the activity's onCreate, as androidx.biometric requires, so results survive configuration changes.
 *
 * Authenticators (ADR-037): a strong biometric or the device credential on API 30+. API 28 and 29 cannot combine a
 * strong biometric with the credential, so they accept the platform's biometric class with the credential; below
 * API 28 androidx.biometric uses the fingerprint dialog and keyguard confirmation.
 */
class BiometricAuthenticator(activity: FragmentActivity, private val onResult: (AuthenticationResult) -> Unit) {
    private val context = activity.applicationContext
    private val prompt = BiometricPrompt(
        activity,
        ContextCompat.getMainExecutor(activity),
        object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) =
                onResult(AuthenticationResult.Success)

            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) = onResult(mapError(errorCode))

            // A single failed attempt (unrecognized finger) keeps the prompt open; the system shows the retry.
            override fun onAuthenticationFailed() = Unit
        },
    )

    /** True when the prompt can run with the allowed authenticators; false means no secure lock screen. */
    fun canAuthenticate(): Boolean =
        BiometricManager.from(context).canAuthenticate(authenticators()) == BiometricManager.BIOMETRIC_SUCCESS

    fun authenticate(title: String) {
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle(title)
            .setAllowedAuthenticators(authenticators())
            .setConfirmationRequired(false)
            .build()
        prompt.authenticate(info)
    }

    private fun authenticators(): Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        BIOMETRIC_STRONG or DEVICE_CREDENTIAL
    } else {
        BIOMETRIC_WEAK or DEVICE_CREDENTIAL
    }

    private fun mapError(code: Int): AuthenticationResult = when (code) {
        BiometricPrompt.ERROR_USER_CANCELED,
        BiometricPrompt.ERROR_CANCELED,
        BiometricPrompt.ERROR_NEGATIVE_BUTTON,
        -> AuthenticationResult.Cancelled
        BiometricPrompt.ERROR_LOCKOUT, BiometricPrompt.ERROR_LOCKOUT_PERMANENT -> AuthenticationResult.LockedOut
        else -> AuthenticationResult.Error
    }
}
