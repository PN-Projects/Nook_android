package nook.core.common.retry

import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Circuit breaker for one failing dependency such as a broker (ARCHITECTURE.md section 8, ADR-041).
 *
 * Closed: calls allowed; [failureThreshold] consecutive failures open it. Open: calls refused until the cool-down
 * ends. Then one trial call is allowed (half-open): success closes the breaker and resets the cool-down; failure
 * re-opens it with the cool-down doubled, up to [maxCooldown].
 *
 * Driven by an injected monotonic time so it is deterministic in tests. O(1) per call. Thread-safe.
 */
class CircuitBreaker(
    private val failureThreshold: Int = 3,
    private val baseCooldown: Duration = 15.seconds,
    private val maxCooldown: Duration = 5.minutes,
) {
    init {
        require(failureThreshold >= 1 && baseCooldown.isPositive() && maxCooldown >= baseCooldown) {
            "Invariant: breaker parameters"
        }
    }

    enum class State { Closed, Open, HalfOpen }

    /** What [acquire] granted: nothing, an ordinary call, or the single half-open trial. */
    sealed interface Permit {
        data object Refused : Permit

        data object Call : Permit

        /** The half-open trial; [epoch] identifies it, so only its holder can abandon it. */
        class Trial internal constructor(internal val epoch: Long) : Permit
    }

    private var state = State.Closed
    private var consecutiveFailures = 0
    private var openings = 0
    private var openUntilNanos = 0L
    private var trialInFlight = false
    private var trialEpoch = 0L

    @Synchronized
    fun state(nowNanos: Long): State {
        if (state == State.Open && nowNanos - openUntilNanos >= 0) state = State.HalfOpen
        return state
    }

    /** True when a call may proceed now. In half-open state exactly one trial is let through until it reports. */
    fun tryAcquire(nowNanos: Long): Boolean = acquire(nowNanos) != Permit.Refused

    /**
     * Like [tryAcquire], but says whether the caller holds the half-open trial. A trial must end in [onSuccess],
     * [onFailure] or, when its call was cancelled without an outcome, [abandonTrial].
     */
    @Synchronized
    fun acquire(nowNanos: Long): Permit = when (state(nowNanos)) {
        State.Closed -> Permit.Call
        State.Open -> Permit.Refused
        State.HalfOpen -> if (trialInFlight) {
            Permit.Refused
        } else {
            trialInFlight = true
            Permit.Trial(++trialEpoch)
        }
    }

    /**
     * The holder of the half-open [trial] was cancelled before it had an outcome. The trial is released, without
     * counting a failure, so the next caller may try. Without this a cancelled trial would block every later call
     * for good (E2E finding: a closed subscription left its broker unusable for the others). A stale permit (the
     * trial already reported, or the breaker was reset and granted a newer trial) changes nothing, so there is never
     * more than one trial in flight.
     */
    @Synchronized
    fun abandonTrial(trial: Permit.Trial) {
        if (state == State.HalfOpen && trialInFlight && trial.epoch == trialEpoch) trialInFlight = false
    }

    /** Nanoseconds until a call may be attempted; zero when one may proceed now. */
    @Synchronized
    fun remainingCooldownNanos(nowNanos: Long): Long =
        if (state(nowNanos) == State.Open) (openUntilNanos - nowNanos).coerceAtLeast(0) else 0

    /** Forgets past failures, for example after the device's network changed: the next call is allowed. */
    @Synchronized
    fun reset() = onSuccess()

    @Synchronized
    fun onSuccess() {
        state = State.Closed
        trialInFlight = false
        consecutiveFailures = 0
        openings = 0
    }

    @Synchronized
    fun onFailure(nowNanos: Long) {
        consecutiveFailures++
        val trialFailed = state == State.HalfOpen
        trialInFlight = false
        if (trialFailed || consecutiveFailures >= failureThreshold) {
            val shift = openings.coerceAtMost(MAX_SHIFT)
            val cooldown = minOf(baseCooldown.inWholeNanoseconds shl shift, maxCooldown.inWholeNanoseconds)
            openings++
            state = State.Open
            openUntilNanos = nowNanos + cooldown
        }
    }

    private companion object {
        const val MAX_SHIFT = 16
    }
}
