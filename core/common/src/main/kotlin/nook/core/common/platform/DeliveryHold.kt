package nook.core.common.platform

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * What is on its way while the phones are linked (ADR-084). [owed]: an own message not yet stored on the partner's
 * phone, or an accepted file still arriving. [progress]: any value that changes when delivery moves (chunks
 * acknowledged or received, messages stored); a hold whose progress stands still ends.
 */
data class Delivery(val owed: Boolean, val progress: Long)

/**
 * Reads [Delivery] (ADR-084). Bound by the chat feature: one indexed count, O(log n + k), never a scan. Nothing owed
 * when storage is locked or the phones have no link.
 */
fun interface DeliveryProbe {
    suspend fun check(): Delivery
}

/**
 * The delivery hold (ADR-084): leaving Nook while something is on its way keeps storage open, behind the lock
 * screen, and the linked session up, so a photo sent just before switching apps still arrives. Content is never
 * shown in a hold: the screen locks as chosen and content flows go empty; only keys and the session remain.
 *
 * A hold starts at [left] only while [unlocked] says storage is open, and it fails closed. It ends at the first of:
 * - the first probe finding nothing owed (leaving with nothing in flight changes nothing);
 * - nothing owed for [SETTLE_MILLIS] (a gap between two items does not end it);
 * - no progress for [STALL_MILLIS] (a partner or path that stops acknowledging cannot stretch it);
 * - [GRACE_MILLIS] from its start, measured on the boot-elapsed clock as well as by the timer;
 * - the keep-alive service not confirming ([promoted]) within [PROMOTE_MILLIS] of delivery being found: without it
 *   Android may freeze the process, and no timer would then run to end the hold;
 * - the screen turning off before that confirmation ([screenOff]); a hold never starts with the screen off;
 * - [returned] (Nook is on screen again) or [end] (an explicit lock, a refused service).
 *
 * O(1) memory: one job and three flags. At most GRACE / PROBE probes per hold. Thread-safe. The bound assumes each
 * probe returns: it is one indexed COUNT, which the timer cannot interrupt mid-query (security review round 3, L5).
 */
@Suppress("TooManyFunctions") // Small lifecycle entry points, each one line of state.
class DeliveryHold(
    private val probe: DeliveryProbe,
    private val clock: NookClock,
    private val scope: CoroutineScope,
    /** Storage is open now: a hold never starts while it is locked. */
    private val unlocked: () -> Boolean,
    /**
     * The screen is on now. Leaving with the screen already off (the power button pressed inside Nook, whose screen-off
     * usually arrives before the app's stop) starts no hold: a sleeping phone runs no timer (security review round 3,
     * M2).
     */
    private val interactive: () -> Boolean = { true },
) {
    private val holdingState = MutableStateFlow(false)
    private val deliveringState = MutableStateFlow(false)
    private var job: Job? = null

    @Volatile
    private var promotedNow = false

    /** A hold lasts: storage stays open and the linked session stays up, with no content shown. */
    val holding: StateFlow<Boolean> = holdingState.asStateFlow()

    /** Within a hold, something was found on its way: the keep-alive service runs exactly while this is true. */
    val delivering: StateFlow<Boolean> = deliveringState.asStateFlow()

    /** Nook left the screen. Idempotent: a running hold keeps its own deadline. */
    @Synchronized
    fun left() {
        if (holdingState.value || !unlocked() || !interactive()) return
        promotedNow = false
        holdingState.value = true
        val started = clock.bootElapsedMillis()
        // Lazy, so the job is assigned before it can finish and compare itself with [job].
        val launched = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            // This hold's own job: the timeout below runs its block under a child job of its own.
            val own = coroutineContext[Job]
            // Released on every path, an Error from the probe included (security review round 3, L3).
            try {
                withTimeoutOrNull(GRACE_MILLIS) { awaitSettled(started, own) }
            } finally {
                release(own)
            }
        }
        job = launched
        launched.start()
    }

    /** Nook is on screen again: the foreground covers everything a hold does. */
    @Synchronized
    fun returned() = stop()

    /** Storage must close now: an explicit lock, or the keep-alive service was refused. */
    @Synchronized
    fun end() = stop()

    /** The keep-alive service runs in the foreground and holds its wake lock: the bound is real time from here. */
    @Synchronized
    fun promoted() {
        if (holdingState.value) promotedNow = true
    }

    /** The screen turned off: a hold the service has not confirmed ends, since a sleeping phone runs no timer. */
    @Synchronized
    fun screenOff() {
        if (!promotedNow) stop()
    }

    private suspend fun awaitSettled(started: Long, own: Job?) {
        var quietSince: Long? = null
        var foundAt: Long? = null
        var lastProgress: Long? = null
        var movedAt = started
        while (true) {
            val now = clock.bootElapsedMillis()
            // Backstop: boot-elapsed time keeps counting while the phone sleeps; the timer around this does not.
            if (now - started >= GRACE_MILLIS) return
            if (foundAt != null && !promotedNow && now - foundAt >= PROMOTE_MILLIS) return
            val delivery = checked()
            when {
                delivery.owed -> {
                    if (foundAt == null) {
                        // A stop that raced the probe already ended this hold: never mark it delivering afterwards.
                        if (!markDelivering(own)) return
                        foundAt = now
                    }
                    quietSince = null
                    if (delivery.progress != lastProgress) {
                        lastProgress = delivery.progress
                        movedAt = now
                    } else if (now - movedAt >= STALL_MILLIS) {
                        return
                    }
                }
                // Nothing was on its way when Nook left: storage closes as it would have without a hold.
                foundAt == null -> return
                else -> {
                    val since = quietSince ?: now.also { quietSince = it }
                    if (now - since >= SETTLE_MILLIS) return
                }
            }
            delay(PROBE_MILLIS)
        }
    }

    /**
     * A probe that fails (storage closing under it, a bug) counts as nothing owed: the hold ends at once when nothing
     * was found yet, or after [SETTLE_MILLIS] otherwise.
     */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun checked(): Delivery = try {
        probe.check()
    } catch (cancelled: CancellationException) {
        // A cancellation that is not this hold's own (an inner timeout, a cancelled deferred) counts as a failed
        // probe, never as the hold ending without its release (protocol review round 3, M2).
        if (currentCoroutineContext().isActive) NOTHING else throw cancelled
    } catch (_: Exception) {
        NOTHING
    }

    /** Only the live, current hold's job marks it delivering (protocol review M2): a stopped one returns false. */
    @Synchronized
    private fun markDelivering(running: Job?): Boolean {
        if (running == null || running !== job || !running.isActive) return false
        deliveringState.value = true
        return true
    }

    @Synchronized
    private fun release(finished: Job?) {
        // Only the current hold's own job ends it: one that [returned] let go never ends a newer hold.
        if (finished != null && finished === job) clear()
    }

    private fun stop() {
        job?.cancel()
        clear()
    }

    private fun clear() {
        job = null
        promotedNow = false
        deliveringState.value = false
        holdingState.value = false
    }

    companion object {
        /** The longest a hold lasts: the bound on keys staying in memory behind Nook's lock screen. */
        const val GRACE_MILLIS = 120_000L

        /** Nothing owed for this long ends the hold (a gap between two items does not). */
        const val SETTLE_MILLIS = 2_000L

        /** Something owed but nothing moving for this long ends the hold. */
        const val STALL_MILLIS = 10_000L

        /** The keep-alive service must confirm within this long of delivery being found, or the hold ends. */
        const val PROMOTE_MILLIS = 5_000L

        /** How often the probe runs while a hold lasts. */
        const val PROBE_MILLIS = 1_000L

        private val NOTHING = Delivery(owed = false, progress = 0)
    }
}
