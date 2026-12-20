package nook.core.common.retry

import kotlinx.coroutines.delay
import nook.core.common.error.NookError
import nook.core.common.error.safeContext
import nook.core.common.platform.NookClock
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import kotlin.math.min
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Retry policy (ENGINEERING_STANDARDS.md section 2 rule 5): exponential back-off with full jitter, an upper cap on each
 * delay, a maximum number of attempts and a maximum elapsed time. Only errors flagged retryable are retried.
 */
data class RetryPolicy(
    val maxAttempts: Int,
    val initialDelay: Duration,
    val maxDelay: Duration,
    val maxElapsed: Duration,
) {
    init {
        require(maxAttempts >= 1) { "Invariant: at least one attempt" }
        require(initialDelay.isPositive() && maxDelay >= initialDelay) { "Invariant: delays must be ordered" }
    }

    /** Upper bound of the jitter window for the given zero-based retry index; capped, never overflows. */
    fun ceilingFor(retryIndex: Int): Duration {
        val shift = min(retryIndex, MAX_SHIFT)
        val scaled = initialDelay.inWholeMilliseconds * (1L shl shift)
        return min(scaled, maxDelay.inWholeMilliseconds).milliseconds
    }

    companion object {
        private const val MAX_SHIFT = 30

        /**
         * Reconnect policy from PROTOCOL.md section 3: back-off with jitter capped at 60 seconds, bounded in attempts
         * and elapsed time (ENGINEERING_STANDARDS.md 2.5). When exhausted the session surfaces "can't reach partner"
         * and a user action or a network change starts a fresh policy run.
         */
        val Reconnect = RetryPolicy(
            maxAttempts = 40,
            initialDelay = 500.milliseconds,
            maxDelay = 60.seconds,
            maxElapsed = 30.minutes,
        )

        /** Short operations such as a single broker publish. */
        val Quick = RetryPolicy(
            maxAttempts = 4,
            initialDelay = 200.milliseconds,
            maxDelay = 2.seconds,
            maxElapsed = 10.seconds,
        )
    }
}

/**
 * Runs [block] until it succeeds, fails with a non-retryable error, or the policy is exhausted. The last failure is
 * returned with the attempt count attached. Cancellation propagates immediately because [sleep] is a suspending
 * delay by default.
 */
suspend fun <T> retrying(
    policy: RetryPolicy,
    clock: NookClock,
    random: SecureRandomSource,
    sleep: suspend (Duration) -> Unit = { delay(it) },
    block: suspend (attempt: Int) -> Outcome<T>,
): Outcome<T> {
    val startNanos = clock.monotonicNanos()
    var attempt = 0
    while (true) {
        attempt++
        val outcome = block(attempt)
        if (outcome is Outcome.Success) return outcome
        val error = (outcome as Outcome.Failure).error
        val elapsed = (clock.monotonicNanos() - startNanos).toDuration()
        val exhausted = attempt >= policy.maxAttempts || elapsed >= policy.maxElapsed
        if (!error.retryable || exhausted) {
            return Outcome.Failure(
                NookError(
                    error.code,
                    safeContext { int("attempts", attempt) },
                    error.cause,
                ),
            )
        }
        val ceilingMillis = policy.ceilingFor(attempt - 1).inWholeMilliseconds
        sleep(random.nextLong(ceilingMillis + 1).milliseconds)
    }
}

private fun Long.toDuration(): Duration = (this / NANOS_PER_MILLI).milliseconds

private const val NANOS_PER_MILLI = 1_000_000L
