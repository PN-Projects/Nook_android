package nook.feature.lock

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import nook.core.common.platform.DeliveryHold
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

    /** ADR-084: content flows go empty while storage stays open behind the lock screen (or show again). */
    fun veil(on: Boolean)

    /** ADR-084: behind the lock screen of a hold, plaintext temporary files are shredded at once. */
    suspend fun shredWhileVeiled() = Unit

    /**
     * ADR-114: the boot-elapsed time after which content counts as hidden even if the lock is late (a coroutine delay
     * counts neither deep sleep nor a frozen process); null while Nook is in front. StorageSession.contentShownUntil.
     */
    fun showUntil(bootElapsedMillis: Long?) = Unit

    /** Runs once per process after the first unlock (startup sweeper, FR-MEDIA-18). Failures do not block unlock. */
    suspend fun afterFirstUnlock()

    /** Runs after every unlock, before anything is shown (view-once and temporary sweep). Failures do not block. */
    suspend fun afterUnlock()

    /** The stored lock delay, read while unlocked; null when unset or unreadable. */
    suspend fun storedLockDelay(): String?
}

/**
 * A last write that must reach storage after content is hidden and before a lock closes storage (ADR-109 item 5: an
 * Intimacy Mode activity is paused for the partner). Supplied by the app module, which joins the features; feature:lock
 * never imports them. [run] gets at most [AppLockController.BEFORE_CLOSE_MILLIS] in all and is never waited for longer:
 * a hook that fails, hangs or blocks its thread cannot keep storage open (the lock always wins).
 */
fun interface BeforeStorageCloses {
    suspend fun run()
}

/**
 * App lock policy (FR-SEC-1, FR-MEDIA-10; SECURITY_AND_THREAT_MODEL.md sections 4.5 and 5; ADR-037).
 *
 * - The process starts locked. Content exists only in [LockState.Unlocked].
 * - Locking veils storage first (content flows empty, ADR-102), then switches the state (so the UI removes content),
 *   then closes storage and zeroes keys.
 * - Background time is measured with the boot-elapsed clock, which keeps counting in deep sleep, and is checked again
 *   on return, synchronously, so no frame of content is drawn after the delay has passed even if the timer was late.
 * - While the system prompt is showing (device credential screens are separate activities), background transitions
 *   are ignored, so authenticating cannot lock the app again.
 * - A phone without a secure lock screen never unlocks.
 * - A system picker Nook opens for the person ([PickerTrips], ADR-077) is one trip that counts as still being in
 *   Nook, for at most [PICKER_TRIP_MILLIS] from its opening: the lock waits that long (or the chosen delay, if
 *   longer). The trip ends at the next return, whichever way the person came back, or when the screen turns off
 *   ([screenOff]), since timers do not count while the phone sleeps.
 * - A lock that comes from leaving Nook (the chosen delay, a picker trip's end) hides content at once but closes
 *   storage only when the [DeliveryHold] ends (ADR-084): at most [DeliveryHold.GRACE_MILLIS] later, and only while
 *   something is on its way. An explicit lock, panic, wipe or a removed screen lock ends the hold and closes storage
 *   at once; returning to Nook ends it too, so a person who comes back meets the lock as before.
 * - Between hiding content and closing storage, the [BeforeStorageCloses] hooks run, bounded to
 *   [BEFORE_CLOSE_MILLIS] together, in the controller's own scope; storage closes when they finish or the bound passes,
 *   whichever is first, and whatever they throw.
 *
 * Process events are started undispatched on the caller's thread and serialized by a fair (FIFO) mutex, so they take
 * effect in the order they happened. Thread-safe.
 */
class AppLockController(
    private val storage: LockableStorage,
    private val deviceSecurity: DeviceSecurity,
    private val clock: NookClock,
    dispatchers: DispatcherProvider,
    /** ADR-084: keeps storage open behind the lock screen while something is on its way; null: never. */
    private val delivery: DeliveryHold? = null,
    /** Asked for at each lock that closes storage (lazily: the app's hooks may depend on storage themselves). */
    private val beforeClose: () -> Collection<BeforeStorageCloses> = { emptyList() },
) : PickerTrips, PanicTarget {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.default)
    private val transitions = Mutex()
    private val mutableState = MutableStateFlow(initialState())

    /**
     * Orders [hideNow] against [open]'s last step (security review L, ADR-098 item 5): the re-check that nothing hid
     * the content, showing it again and publishing Unlocked happen as one step, so a panic can never land between
     * them and leave content shown behind a Locked state. Held only for O(1) work that never suspends.
     */
    private val hideLock = Any()

    private val promptHeldFlow = MutableStateFlow(false)

    /**
     * True from a panic until Nook next comes back to the foreground ([processStarted]) or opens (ADR-098 item 2):
     * the lock screen then must not open the system prompt by itself, since Nook is leaving the screen and a prompt
     * would show (or bring Nook back) in front of the person the panic hides from. Unlock still works on a tap.
     */
    val promptHeld: StateFlow<Boolean> = promptHeldFlow.asStateFlow()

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

    /** Closes storage when the delivery hold ends, after a lock that hid content first (ADR-084). */
    private var deferredClose: Job? = null
    private var sweptThisProcess = false

    val state: StateFlow<LockState> = mutableState.asStateFlow()

    /** ProcessLifecycleOwner ON_STOP (main thread). */
    fun processStopped() {
        // Synchronous, before anything else hears that Nook left: the session must not end before the hold starts.
        if (mutableState.value == LockState.Unlocked) delivery?.left()
        scope.launch(start = CoroutineStart.UNDISPATCHED) { transitions.withLock { onBackgroundLocked() } }
    }

    /** ProcessLifecycleOwner ON_START (main thread, before the first frame of the returning activity). */
    fun processStarted() {
        // Synchronous part: hide content now if the delay has passed; keys are zeroed in order just below. Veiled
        // first, so contentShown is false before anything that follows the state can react (ADR-102).
        if (mutableState.value == LockState.Unlocked && delayElapsed()) {
            storage.veil(true)
            mutableState.value = LockState.Locked
        }
        if (inPictureInPicture) {
            // Still in the small window (the screen came back on): not a return, so the delay keeps running from
            // the window's opening (ADR-097). A delay that passed meanwhile locks now.
            scope.launch(start = CoroutineStart.UNDISPATCHED) { transitions.withLock { onStartedInPictureLocked() } }
            return
        }
        // Back in Nook after a panic: the lock screen may offer the prompt by itself again.
        promptHeldFlow.value = false
        // Back in Nook: the hold ends here, synchronously, so a queued foreground step can never end a hold that a
        // quick leave started after it (protocol review round 3, L2). A lock that already hid content then closes
        // storage below, as without a hold.
        delivery?.returned()
        scope.launch(start = CoroutineStart.UNDISPATCHED) { transitions.withLock { onForegroundLocked() } }
    }

    /**
     * Whether leaving Nook would lock it at once (the lock delay is Immediately): picture in picture is then refused,
     * since the lock would engage the moment the window shrinks (ADR-097).
     */
    val locksOnLeave: Boolean get() = lockDelay.millis == 0L

    /** Nook is in a picture-in-picture window (ADR-097): a process start meanwhile is not a return. */
    @Volatile
    private var inPictureInPicture = false

    /**
     * Picture in picture started ([entered]) or ended (ADR-097). Entering counts as leaving Nook for the lock: the
     * chosen delay starts now, as at ON_STOP, but no delivery hold starts, since the process is still in front and
     * nothing is cut off. While in the window, a process stop and start (the screen off and on again) never restart
     * or cancel that delay: the departure time of entering is kept. Ending reports nothing by itself: a window
     * expanded to full screen is a return the caller reports with [processStarted] when the activity resumes, and a
     * closed one is followed by ON_STOP, which keeps the departure time too. Main thread.
     *
     * Returns whether Nook was in the window before this call. Ending a window that was never entered (or already
     * ended) changes nothing, so a caller may end one it is unsure of (security review L-4): the departure time, a
     * pending lock and the state are left as they are.
     */
    fun pictureInPicture(entered: Boolean): Boolean {
        val wasIn = inPictureInPicture
        inPictureInPicture = entered
        if (entered) scope.launch(start = CoroutineStart.UNDISPATCHED) { transitions.withLock { onBackgroundLocked() } }
        return wasIn
    }

    /**
     * A process start while still in the window (the screen came back on). Not a return, but the screen lock may have
     * been removed meanwhile (security review L1): that locks and refuses, exactly as [onForegroundLocked] does.
     */
    private suspend fun onStartedInPictureLocked() {
        if (!deviceSecurity.isDeviceSecure()) {
            cancelPendingLock()
            lockLocked()
            mutableState.value = LockState.DeviceNotSecure
            return
        }
        if (backgroundedAt == null || !delayElapsed()) return
        cancelPendingLock()
        lockLocked(holdStorage = true)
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

    /**
     * Panic lock, first half (FR-SEC-6, ADR-098): content leaves the screen now, on the caller's thread, without
     * waiting for [transitions]. Unlocked content is veiled (every flow that follows StorageSession.contentShown
     * empties, memory caches clear); an unlock in progress ([LockState.Authenticating], [LockState.Opening]) is
     * abandoned, and [open] closes storage again instead of showing it. Compare-and-set, so a concurrent [open] can
     * never publish Unlocked over it. The keys are zeroed by [lockInOrder] right after. O(1); idempotent.
     */
    override fun hideNow() {
        synchronized(hideLock) {
            authenticatedAt = null
            pickerUntil = null
            // Before the state changes, so the lock screen this composes never opens the prompt by itself; under
            // hideLock, so an unlock finishing at this moment cannot clear it after the panic set it.
            promptHeldFlow.value = true
            hideLocked()
        }
    }

    /** Caller holds [hideLock]. */
    private fun hideLocked() {
        // Bounded: each failed compare-and-set means another transition won, and there are only so many states.
        repeat(HIDE_ATTEMPTS) {
            val current = mutableState.value
            when (current) {
                LockState.Unlocked, LockState.Authenticating, LockState.Opening -> Unit
                else -> return
            }
            // Veiled before Locked is published, so contentShown is false before the UI can react (ADR-102), also
            // while Opening, when storage may already be open (security review L5). Should the compare-and-set lose,
            // the state moved only towards a lock; the veil stays until the next unlock lifts it (fail closed).
            storage.veil(true)
            if (mutableState.compareAndSet(current, LockState.Locked)) return
        }
        // Still contended after every attempt: hide anyway (fail closed); the lock that follows settles the state.
        storage.veil(true)
        mutableState.value = LockState.Locked
    }

    /** Panic lock, second half: [lockNow] in the controller's own scope, so no screen going away can cancel it. */
    override fun lockInOrder(): Job = scope.launch { lockNow() }

    /** Whether content may be on screen now (unlocked or opening): only then has a panic anything to cover. */
    override fun contentMayShow(): Boolean = when (mutableState.value) {
        LockState.Unlocked, LockState.Opening -> true
        else -> false
    }

    private suspend fun onBackgroundLocked() {
        if (mutableState.value != LockState.Unlocked) return
        val now = clock.bootElapsedMillis()
        // Already away (picture in picture, ADR-097): the delay runs from that departure, never from a later one.
        val since = backgroundedAt ?: now
        backgroundedAt = since
        cancelPendingLock()
        // Published before the timer starts, on the boot clock: whatever happens to the timer, a surface outside
        // Nook stops showing content at this time (ADR-114).
        storage.showUntil(since + effectiveDelay(since))
        val wait = (effectiveDelay(since) - (now - since)).coerceAtLeast(0)
        if (wait == 0L) {
            lockLocked(holdStorage = true)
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
        storage.showUntil(since + lockDelay.millis)
        val wait = (lockDelay.millis - (clock.bootElapsedMillis() - since)).coerceAtLeast(0)
        if (wait == 0L) lockLocked(holdStorage = true) else scheduleLock(wait)
    }

    /** Caller holds [transitions]. */
    private fun scheduleLock(wait: Long) {
        pendingLock = scope.launch {
            delay(wait)
            transitions.withLock {
                // Detach first: once locking starts, nothing may cancel this job half-way.
                pendingLock = null
                lockLocked(holdStorage = true)
            }
        }
    }

    private suspend fun onForegroundLocked() {
        cancelPendingLock()
        val expired = delayElapsed()
        backgroundedAt = null
        storage.showUntil(null)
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
        // A panic between the prompt's result and here (ADR-098) wins: nothing opens.
        if (!mutableState.compareAndSet(LockState.Authenticating, LockState.Opening)) return
        pickerUntil = null
        // Authentication happens in front: no departure is pending, so the next one is measured afresh.
        backgroundedAt = null
        storage.showUntil(null)
        inPictureInPicture = false

        // Veiled before storage opens: StorageSession publishes contentShown as storage opens, and the unlock sweeps
        // run after that, so only showIfStillOpening may show content (security review L5). The sweeps use the
        // unlocked storage, not the veiled content view, so they still run.
        storage.veil(true)
        // Storage may still be open behind the lock screen (ADR-084): unlocking keeps it, and the hold is over.
        deferredClose?.cancel()
        deferredClose = null
        delivery?.returned()
        when (val opened = storage.unlock()) {
            is Outcome.Failure -> mutableState.compareAndSet(
                LockState.Opening,
                LockState.Failed(FailureReason.of(opened.error.code)),
            )
            is Outcome.Success -> {
                if (!sweptThisProcess) {
                    sweptThisProcess = true
                    storage.afterFirstUnlock()
                }
                storage.afterUnlock()
                lockDelay = LockDelay.parse(storage.storedLockDelay())
                // One step against a panic (hideLock): either the panic came first and nothing shows, or the
                // content shows and Unlocked is published before the panic can hide it again.
                val shown = synchronized(hideLock) { showIfStillOpening() }
                // A panic while opening (ADR-098) abandoned this unlock: close again, show nothing.
                if (!shown) return lockLocked()
            }
        }
    }

    /**
     * Caller holds [transitions] and [hideLock]. Content shows again only after the unlock sweep (view-once, temporary
     * files: security review L1) and only while nothing hid it meanwhile. O(1), never suspends.
     */
    private fun showIfStillOpening(): Boolean {
        if (mutableState.value != LockState.Opening) return false
        authenticatedAt = clock.bootElapsedMillis()
        storage.veil(false)
        val shown = mutableState.compareAndSet(LockState.Opening, LockState.Unlocked)
        if (shown) {
            promptHeldFlow.value = false
        } else {
            // Unreachable while hideLock orders every hide; kept fail closed.
            authenticatedAt = null
            storage.veil(true)
        }
        return shown
    }

    /**
     * Caller holds [transitions]. Storage is veiled first, so StorageSession.contentShown is false before anything that
     * follows the state can react (ADR-102: a capture reported while protected views go away must not find content
     * still shown), then the state changes so content leaves the screen before keys are zeroed. Veiling twice changes
     * nothing; closing open storage clears the veil, and one left on closed storage stays until the next unlock lifts
     * it in [showIfStillOpening] (fail closed). With
     * [holdStorage] (a lock that comes from leaving Nook) and a delivery hold running, storage closes when the hold
     * ends instead (ADR-084); every other lock ends any hold and closes storage now.
     */
    private suspend fun lockLocked(holdStorage: Boolean = false) {
        authenticatedAt = null
        pickerUntil = null // A stale announcement never outlives a lock (security review L1).
        // Content flows empty before Locked is published (ADR-102), as on the hold and panic paths.
        storage.veil(true)
        if (mutableState.value != LockState.DeviceNotSecure) mutableState.value = LockState.Locked
        val hold = delivery
        if (holdStorage && hold != null && hold.holding.value) {
            // Content leaves memory now (veiled above); only keys and the session wait for the delivery (ADR-084).
            storage.shredWhileVeiled()
            closeAfterHold(hold)
            return
        }
        deferredClose?.cancel()
        deferredClose = null
        delivery?.end()
        // Security review: storage closes whatever the hooks do, an Error from the hook provider included.
        try {
            beforeStorageCloses()
        } finally {
            storage.lock()
        }
    }

    /**
     * Caller holds [transitions]; content is already hidden. Runs every [BeforeStorageCloses] hook in the controller's
     * own scope and waits for them at most [BEFORE_CLOSE_MILLIS], in a context nothing cancels, so the caller's
     * cancellation cannot skip the lock that follows. Hooks still running then are cancelled; one that blocks its
     * thread is left to finish on its own, without holding the lock back. A hook's failure is dropped (fail closed:
     * storage closes regardless). No suspension at all when there is no hook.
     */
    @Suppress("TooGenericExceptionCaught") // A hook path must never stop or delay the lock past its bound.
    private suspend fun beforeStorageCloses() {
        val hooks = try {
            beforeClose()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            return
        }
        if (hooks.isEmpty()) return
        val running = hooks.map { hook ->
            scope.launch {
                try {
                    hook.run()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    // Nothing to report and nothing to undo: the lock goes ahead (an Error included).
                }
            }
        }
        withContext(NonCancellable) { withTimeoutOrNull(BEFORE_CLOSE_MILLIS) { running.joinAll() } }
        running.forEach { it.cancel() }
    }

    /** Caller holds [transitions]. */
    private fun closeAfterHold(hold: DeliveryHold) {
        if (deferredClose?.isActive == true) return
        deferredClose = scope.launch {
            hold.holding.first { !it }
            transitions.withLock {
                deferredClose = null
                // Reopened meanwhile (the person unlocked within the hold): storage stays open, as it should.
                if (mutableState.value != LockState.Unlocked) {
                    // Security review: storage closes whatever the hooks do, an Error from the hook provider included.
                    try {
                        beforeStorageCloses()
                    } finally {
                        storage.lock()
                    }
                }
            }
        }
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

    companion object {
        /** The most a lock waits for [BeforeStorageCloses] hooks before it closes storage. */
        const val BEFORE_CLOSE_MILLIS = 400L
    }
}

enum class AuthenticationResult { Success, Cancelled, LockedOut, Error }

/** Compare-and-set attempts of [AppLockController.hideNow] before it hides unconditionally. */
private const val HIDE_ATTEMPTS = 8
