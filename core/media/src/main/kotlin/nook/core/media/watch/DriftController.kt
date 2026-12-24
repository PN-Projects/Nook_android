package nook.core.media.watch

import kotlin.math.abs

/**
 * Steady-state drift correction for the phone that follows (ARCHITECTURE.md section 6.3, ADR-075): within the soft
 * band a small speed change closes the gap smoothly; beyond the hard threshold a seek does. Hysteresis keeps it from
 * oscillating: a correction starts beyond [startMillis] and stops inside [stopMillis]; a seek is not repeated within
 * [seekCooldownNanos] (a seek's own latency would otherwise look like new drift). O(1), no allocation per call.
 */
class DriftController(
    private val startMillis: Long = START_MILLIS,
    private val stopMillis: Long = STOP_MILLIS,
    private val seekMillis: Long = SEEK_MILLIS,
    private val seekCooldownNanos: Long = SEEK_COOLDOWN_NANOS,
) {
    sealed interface Decision {
        /** Play at the normal speed (times the session's own speed). */
        data object Hold : Decision

        /** Play at [factor] times the session's speed until aligned. */
        data class Nudge(val factor: Double) : Decision

        /** Jump to [positionMillis]. */
        data class Seek(val positionMillis: Long) : Decision
    }

    private var correcting = false
    private var lastSeekNanos = Long.MIN_VALUE

    /**
     * [actualMillis] is where this player is and [expectedMillis] where the leader's timeline says it should be,
     * both at [nowNanos]. Positive drift means this player is ahead.
     */
    fun decide(actualMillis: Long, expectedMillis: Long, nowNanos: Long): Decision {
        val drift = actualMillis - expectedMillis
        val size = abs(drift)
        val cooling = lastSeekNanos != Long.MIN_VALUE && nowNanos - lastSeekNanos < seekCooldownNanos
        return when {
            size > seekMillis && !cooling -> {
                lastSeekNanos = nowNanos
                correcting = false
                Decision.Seek(expectedMillis.coerceAtLeast(0))
            }
            size > startMillis || (correcting && size > stopMillis) -> {
                correcting = true
                // Proportional, bounded: 300 ms closes in about 6 s at the 5 % cap; 40 ms in about 4 s at 1 %.
                val strength = (size.toDouble() / GAIN_MILLIS).coerceIn(MIN_NUDGE, MAX_NUDGE)
                Decision.Nudge(if (drift > 0) 1.0 - strength else 1.0 + strength)
            }
            else -> {
                correcting = false
                Decision.Hold
            }
        }
    }

    /** After any explicit seek or pause: start fresh. */
    fun reset() {
        correcting = false
        lastSeekNanos = Long.MIN_VALUE
    }

    companion object {
        const val START_MILLIS = 40L
        const val STOP_MILLIS = 15L
        const val SEEK_MILLIS = 300L
        const val SEEK_COOLDOWN_NANOS = 2_000_000_000L
        private const val GAIN_MILLIS = 6_000.0
        private const val MIN_NUDGE = 0.01
        private const val MAX_NUDGE = 0.05
    }
}
