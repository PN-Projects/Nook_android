package nook.feature.lock

import nook.core.common.error.ErrorCode

/** App lock state (FR-SEC-1). Content is composed only in [Unlocked]. */
sealed interface LockState {
    /** Keys are not in memory; the lock screen shows. */
    data object Locked : LockState

    /** The system authentication prompt is showing; background transitions are ignored meanwhile. */
    data object Authenticating : LockState

    /** Authentication succeeded and the storage keys are being unwrapped. */
    data object Opening : LockState

    data object Unlocked : LockState

    /** The phone has no secure lock screen, so the app refuses to open (FR-MEDIA-10, ADR-037). */
    data object DeviceNotSecure : LockState

    /** The last attempt failed; the lock screen explains it and offers to try again. */
    data class Failed(val reason: FailureReason) : LockState
}

enum class FailureReason {
    /** Too many attempts; the system locked biometrics for a while. */
    LockedOut,

    /** Authentication passed but the storage keys could not be opened. */
    StorageUnavailable,

    /** Any other authentication error. */
    AuthenticationError,
    ;

    companion object {
        fun of(code: ErrorCode): FailureReason = when (code.family) {
            nook.core.common.error.ErrorFamily.Storage, nook.core.common.error.ErrorFamily.Crypto -> StorageUnavailable
            else -> AuthenticationError
        }
    }
}

/**
 * How long the app may stay in the background before it locks (FR-SEC-1). Stored as its [storageValue] in the
 * encrypted settings table; [parse] is total, so an unknown stored value falls back to the most private choice.
 */
enum class LockDelay(val millis: Long, val storageValue: String) {
    Immediately(0, "0"),
    ThirtySeconds(30_000, "30"),
    OneMinute(60_000, "60"),
    FiveMinutes(300_000, "300"),
    ;

    companion object {
        /** Default per ADR-037: the most private option. */
        val DEFAULT = Immediately
        const val SETTING_KEY = "lock.delay_seconds"

        fun parse(value: String?): LockDelay = entries.firstOrNull { it.storageValue == value } ?: DEFAULT
    }
}
