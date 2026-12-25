package nook.feature.lock

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import nook.core.common.log.LogEvent
import nook.core.common.log.LogField
import nook.core.common.log.LogLevel
import nook.core.common.log.LogTag
import nook.core.common.log.NookLogger
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** The order in which panic participants run (ADR-098 item 2). Cover is always first. */
enum class PanicStage {
    /** Blank the camera and mute the microphone of a running call, so the partner sees the neutral placeholder. */
    Cover,

    /** Pause what plays (a film) and stop what records. */
    Media,

    /** Drop decrypted bytes held in memory (sticker and thumbnail caches). */
    Memory,
}

/**
 * One thing a panic lock does before the app lock engages. Features never import feature:lock, so the app module
 * contributes these (DI multibinding) from the features it joins.
 *
 * [onPanic] runs on the caller's thread (the main thread for every trigger), must be fast and idempotent, and must
 * not block. A throw is caught and counted; it never stops the lock.
 */
interface PanicParticipant {
    val stage: PanicStage

    fun onPanic()
}

/** What the panic needs from the app lock; [AppLockController] in production, a fake in tests. */
interface PanicTarget {
    /** Content leaves the screen now, synchronously. Idempotent. */
    fun hideNow()

    /** Closes storage and zeroes keys, in order, in a scope no screen can cancel. */
    fun lockInOrder(): Job

    /** Whether content may be on screen now; when false there is nothing to cover or pause. */
    fun contentMayShow(): Boolean
}

/** How a panic was started; logged as a name only. */
enum class PanicTrigger { LongPress, Shake, Tile }

/**
 * Panic lock (FR-SEC-6, FR-MEDIA-16, INTIMATE_MEDIA_PROTECTION.md row 14, ADR-098).
 *
 * The sequence, all of it synchronous on the caller's thread up to the key zeroing, so the next frame drawn is the
 * lock screen:
 * 1. [PanicStage.Cover] participants: a running call's camera and microphone go off first.
 * 2. [PanicStage.Media] participants: a film pauses, a recording stops.
 * 3. [PanicStage.Memory] participants: decrypted caches are dropped.
 * 4. The app lock hides content ([PanicTarget.hideNow]); then keys are zeroed in order ([PanicTarget.lockInOrder]).
 *    Locking ends a running call, as every app lock does (ADR-061 item 2).
 * 5. Nook leaves the screen: the bound [bindLeave] handler ([PanicLeave]) forces the secure flag below Android 13,
 *    so the recents thumbnail is blank, and moves the task to the back once the lock screen has been drawn.
 *
 * Fail closed: a participant that throws is skipped and counted, never allowed to stop the lock; the lock and the
 * leave always run. Idempotent: a trigger while one runs is coalesced into it (participants run once), and a
 * trigger while already locked only locks again, which changes nothing.
 *
 * Cost: participants are sorted once per trigger, O(p log p) for p participants (a handful, fixed by the app's
 * wiring); everything else is O(1). The only wait is the bounded [LOCK_WAIT_MILLIS] for the lock to finish, off the
 * caller's thread, after which the panic can run again; the lock itself is never cancelled by that bound.
 */
class PanicLock(
    private val target: PanicTarget,
    /** Read on each trigger, so participants (and the features behind them) are built only when needed. */
    private val participants: () -> Collection<PanicParticipant>,
    private val scope: CoroutineScope,
    private val logger: NookLogger? = null,
) {
    private val running = AtomicBoolean(false)
    private val leave = AtomicReference<LeaveBinding?>(null)

    /** True while a panic runs; a trigger then is coalesced into it. */
    val inProgress: Boolean get() = running.get()

    /**
     * Runs the panic sequence. Returns false when coalesced into one already running. Call on the main thread (the
     * cover and the screen state are UI state).
     */
    fun trigger(trigger: PanicTrigger): Boolean {
        if (!running.compareAndSet(false, true)) return false
        var failures = 0
        try {
            if (target.contentMayShow()) {
                var ordered: List<PanicParticipant> = emptyList()
                if (!runGuarded { ordered = participants().sortedBy { it.stage.ordinal } }) failures++
                ordered.forEach { participant -> if (!runGuarded(participant::onPanic)) failures++ }
            }
        } finally {
            // Whatever happened above, the lock and the leave run (fail closed).
            if (!runGuarded(target::hideNow)) failures++
            var locking: Job? = null
            if (!runGuarded { locking = target.lockInOrder() }) logger?.log(LogLevel.Error, TAG, LOCK_FAILED)
            leave.get()?.let { binding -> if (!runGuarded(binding.leave)) failures++ }
            log(trigger, failures)
            awaitThenRelease(locking)
        }
        return true
    }

    /**
     * The activity's way to leave the screen (moveTaskToBack); the handle's close unbinds it only if no newer binding
     * replaced it. One binding at a time, so at most one activity is referenced.
     */
    fun bindLeave(leave: () -> Unit): AutoCloseable {
        val binding = LeaveBinding(leave)
        this.leave.set(binding)
        return AutoCloseable { this.leave.compareAndSet(binding, null) }
    }

    private fun awaitThenRelease(locking: Job?) {
        if (locking == null) {
            running.set(false)
            return
        }
        scope.launch {
            try {
                // The lock is never cancelled here: only the wait for it is bounded.
                if (withTimeoutOrNull(LOCK_WAIT_MILLIS) { locking.join() } == null) {
                    logger?.log(LogLevel.Warn, TAG, LOCK_SLOW)
                }
            } finally {
                running.set(false)
            }
        }
    }

    private fun log(trigger: PanicTrigger, failures: Int) {
        logger?.log(
            LogLevel.Info,
            TAG,
            PANIC,
            listOf(LogField.Name("trigger", trigger), LogField.Number("failures", failures.toLong())),
        )
    }

    private class LeaveBinding(val leave: () -> Unit)

    companion object {
        /** How long a panic waits for the lock before it may run again; the lock itself carries on regardless. */
        const val LOCK_WAIT_MILLIS = 5_000L

        private val TAG = LogTag.of("PanicLock")
        private val PANIC = LogEvent.of("panic.run")
        private val LOCK_SLOW = LogEvent.of("panic.lockSlow")
        private val LOCK_FAILED = LogEvent.of("panic.lockFailed")

        /** Runs [step], swallowing anything but cancellation; true when it returned normally. */
        @Suppress("TooGenericExceptionCaught")
        internal inline fun runGuarded(step: () -> Unit): Boolean = try {
            step()
            true
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: RuntimeException) {
            false
        }
    }
}
