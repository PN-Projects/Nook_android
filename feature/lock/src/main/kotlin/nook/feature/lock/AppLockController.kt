package nook.feature.lock

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import nook.core.common.platform.DispatcherProvider
import nook.core.common.platform.NookClock
import nook.core.common.platform.PICKER_TRIP_MILLIS
import nook.core.common.platform.PickerTrips
import nook.core.common.result.Outcome

/** Whether the phone has a secure lock screen (PIN, pattern, password or biometric with one of those). */
fun interface DeviceSecurity {
    fun isDeviceSecure(): Boolean
}

/** What the controller needs from storage; StorageSession in production, a fake in tests. */
interface LockableStorage {
    suspend fun unlock(): Outcome<Unit>

    suspend fun lock()

    /** Runs once per process after the first unlock (startup sweeper, FR-MEDIA-18). Failures do not block unlock. */
    suspend fun afterFirstUnlock()

    /** Runs after every unlock, before anything is shown (view-once and temporary sweep). Failures do not block. */
    suspend fun afterUnlock()

    /** The stored lock delay, read while unlocked; null when unset or unreadable. */
    suspend fun storedLockDelay(): String?
}

/**
 * App lock policy (FR-SEC-1, FR-MEDIA-10; SECURITY_AND_THREAT_MODEL.md sections 4.5 and 5; ADR-037).
 *
 * - The process starts locked. Content exists only in [LockState.Unlocked].
 * - Locking switches the state first (so the UI removes content), then closes storage and zeroes keys.
 * - Background time is measured with the boot-elapsed clock, which keeps counting in deep sleep, and is checked again
 *   on return, synchronously, so no frame of content is drawn after the delay has passed even if the timer was late.
 * - While the system prompt is showing (device credential screens are separate activities), background transitions
 *   are ignored, so authenticating cannot lock the app again.
 * - A phone without a secure lock screen never unlocks.
 * - A system picker Nook opens for the person ([PickerTrips], ADR-077) is one trip that counts as still being in
 *   Nook, for at most [PICKER_TRIP_MILLIS] from its opening: the lock waits that long (or the chosen delay, if
 *   longer). The trip ends at the next return, whichever way the person came back, or when the screen turns off
 *   ([screenOff]), since timers do not count while the phone sleeps.
 *
 * Process events are started undispatched on the caller's thread and serialized by a fair (FIFO) mutex, so they take
 * effect in the order they happened. Thread-safe.
 */
class AppLockController(
    private val storage: LockableStorage,
    private val deviceSecurity: DeviceSecurity,
    private val clock: NookClock,
    dispatchers: DispatcherProvider,
) : PickerTrips {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.default)
    private val transitions = Mutex()
    private val mutableState = MutableStateFlow(initialState())

    @Volatile
    private var lockDelay = LockDelay.DEFAULT

    /** Boot-elapsed time of the last successful authentication (unlock or re-authentication); null while locked. */
    @Volatile
    private var authenticatedAt: Long? = null

    /**
     * Whether the person authenticated within [windowMillis] (UX_SPEC.md 3.7: opening a vault item needs a fresh
     * lock). Boot-elapsed time, so changing the wall clock cannot stretch the window.
     */
    fun authenticatedWithin(windowMillis: Long): Boolean {
        val at = authenticatedAt ?: return false
        return mutableState.value == LockState.Unlocked && clock.bootElapsedMillis() - at in 0..windowMillis
    }

    /** A re-authentication prompt succeeded while unlocked (vault, export). */
    fun noteAuthenticated() {
        if (mutableState.value == LockState.Unlocked) authenticatedAt = clock.bootElapsedMillis()
    }

    @Volatile
    private var backgroundedAt: Long? = null

    /** Boot-elapsed end of the current picker trip; null when none was announced (ADR-077). */
    @Volatile
    private var pickerUntil: Long? = null

    override fun opening() {
        if (mutableState.value == LockState.Unlocked) pickerUntil = clock.bootElapsedMillis() + PICKER_TRIP_MILLIS
    }

    override fun returned() {
        pickerUntil = null
    }

    override fun screenOff() {
        scope.launch(start = CoroutineStart.UNDISPATCHED) { transitions.withLock { onScreenOffLocked() } }
    }

    private var pendingLock: Job? = null
    private var sweptThisProcess = false

    val state: StateFlow<LockState> = mutableState.asStateFlow()

    /** ProcessLifecycleOwner ON_STOP (main thread). */
    fun processStopped() {
        scope.launch(start = CoroutineStart.UNDISPATCHED) { transitions.withLock { onBackgroundLocked() } }
    }

    /** ProcessLifecycleOwner ON_START (main thread, before the first frame of the returning activity). */
    fun processStarted() {
        // Synchronous part: hide content now if the delay has passed; keys are zeroed in order just below.
        if (mutableState.value == LockState.Unlocked && delayElapsed()) mutableState.value = LockState.Locked
        scope.launch(start = CoroutineStart.UNDISPATCHED) { transitions.withLock { onForegroundLocked() } }
    }

    /** Called by the lock screen before it shows the system prompt; false means the prompt must not be shown. */
    suspend fun beginAuthentication(): Boolean = transitions.withLock {
        if (!deviceSecurity.isDeviceSecure()) {
            mutableState.value = LockState.DeviceNotSecure
            return@withLock false
        }
        when (mutableState.value) {
            LockState.Locked, is LockState.Failed, LockState.DeviceNotSecure -> {
                mutableState.value = LockState.Authenticating
                true
            }
            else -> false
        }
    }

    /**
     * Entry point for the system prompt's callback. Runs in the controller's own scope, never in an activity scope,
     * so a configuration change cannot cancel the result half-way and leave the lock stuck in Opening.
     */
    fun authenticationFinished(result: AuthenticationResult) {
        scope.launch { onAuthenticationResult(result) }
    }

    /** The system prompt finished. Only a success opens storage. */
    suspend fun onAuthenticationResult(result: AuthenticationResult) = transitions.withLock {
        if (mutableState.value != LockState.Authenticating) return@withLock
        when (result) {
            AuthenticationResult.Success -> open()
            AuthenticationResult.Cancelled -> mutableState.value = LockState.Locked
            AuthenticationResult.LockedOut -> mutableState.value = LockState.Failed(FailureReason.LockedOut)
            AuthenticationResult.Error -> mutableState.value = LockState.Failed(FailureReason.AuthenticationError)
        }
    }

    /**
     * The system prompt's result can no longer arrive (the lock screen resumed with no prompt in front): back to
     * Locked so Unlock works again. A result that still arrives afterwards is ignored, so nothing opens by it.
     */
    suspend fun promptLost() = transitions.withLock {
        if (mutableState.value == LockState.Authenticating) mutableState.value = LockState.Locked
    }

    /** Immediate lock (panic lock FR-SEC-6, wipe, an explicit "Lock now"). */
    suspend fun lockNow() = transitions.withLock {
        cancelPendingLock()
        lockLocked()
    }

    private suspend fun onBackgroundLocked() {
        if (mutableState.value != LockState.Unlocked) return
        backgroundedAt = clock.bootElapsedMillis()
        cancelPendingLock()
        val wait = effectiveDelay()
        if (wait == 0L) {
            lockLocked()
            return
        }
        scheduleLock(wait)
    }

    /**
     * A trip ends when the screen turns off (security review M-1): the lock timer does not count while the phone
     * sleeps, so a picker left open on a dark phone would otherwise keep the keys in memory far beyond the bound.
     * Away from Nook, the chosen delay then applies from the moment Nook left, as though no trip had been announced.
     */
    private suspend fun onScreenOffLocked() {
        if (pickerUntil == null) return
        pickerUntil = null
        val since = backgroundedAt ?: return
        if (mutableState.value != LockState.Unlocked) return
        cancelPendingLock()
        val wait = (lockDelay.millis - (clock.bootElapsedMillis() - since)).coerceAtLeast(0)
        if (wait == 0L) lockLocked() else scheduleLock(wait)
    }

    /** Caller holds [transitions]. */
    private fun scheduleLock(wait: Long) {
        pendingLock = scope.launch {
            delay(wait)
            transitions.withLock {
                // Detach first: once locking starts, nothing may cancel this job half-way.
                pendingLock = null
                lockLocked()
            }
        }
    }

    private suspend fun onForegroundLocked() {
        cancelPendingLock()
        val expired = delayElapsed()
        backgroundedAt = null
        // One trip only: whichever way the person came back, the next departure locks as chosen.
        pickerUntil = null
        when {
            !deviceSecurity.isDeviceSecure() -> {
                // The screen lock was removed while away: lock and refuse to reopen.
                lockLocked()
                mutableState.value = LockState.DeviceNotSecure
            }
            expired -> lockLocked()
            mutableState.value == LockState.DeviceNotSecure -> mutableState.value = LockState.Locked
        }
    }

    private suspend fun open() {
        pickerUntil = null
        mutableState.value = LockState.Opening
        when (val opened = storage.unlock()) {
            is Outcome.Failure -> mutableState.value = LockState.Failed(FailureReason.of(opened.error.code))
            is Outcome.Success -> {
                if (!sweptThisProcess) {
                    sweptThisProcess = true
                    storage.afterFirstUnlock()
                }
                storage.afterUnlock()
                lockDelay = LockDelay.parse(storage.storedLockDelay())
                authenticatedAt = clock.bootElapsedMillis()
                mutableState.value = LockState.Unlocked
            }
        }
    }

    /** Caller holds [transitions]. State changes first so content leaves the screen before keys are zeroed. */
    private suspend fun lockLocked() {
        authenticatedAt = null
        pickerUntil = null // A stale announcement never outlives a lock (security review L1).
        if (mutableState.value != LockState.DeviceNotSecure) mutableState.value = LockState.Locked
        storage.lock()
    }

    private fun cancelPendingLock() {
        pendingLock?.cancel()
        pendingLock = null
    }

    private fun delayElapsed(): Boolean {
        val since = backgroundedAt ?: return false
        return clock.bootElapsedMillis() - since >= effectiveDelay(since)
    }

    /** The chosen delay, or what is left of an announced picker trip measured from [from], whichever is longer. */
    private fun effectiveDelay(from: Long = clock.bootElapsedMillis()): Long {
        val trip = pickerUntil?.let { (it - from).coerceIn(0, PICKER_TRIP_MILLIS) } ?: 0L
        return maxOf(lockDelay.millis, trip)
    }

    private fun initialState(): LockState =
        if (deviceSecurity.isDeviceSecure()) LockState.Locked else LockState.DeviceNotSecure
}

enum class AuthenticationResult { Success, Cancelled, LockedOut, Error }
