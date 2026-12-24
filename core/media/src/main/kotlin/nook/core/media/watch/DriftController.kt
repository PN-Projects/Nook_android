package nook.core.media.watch

import kotlin.math.abs

/**
 * Steady-state drift correction for the phone that follows (ARCHITECTURE.md section 6.3, ADR-075, ADR-079): within
 * the soft band a small speed change closes the gap smoothly; beyond the hard threshold a seek does. Hysteresis keeps
 * it from oscillating: a correction starts beyond [startMillis] and stops inside [stopMillis].
 *
 * A seek is not free: an exact seek decodes from the previous key frame, and the leader plays on meanwhile, so a seek
 * aimed at where the leader is now lands behind it. The controller learns that latency (the residual gap measured
 * [settleNanos] after each seek, halved into a bounded estimate) and aims ahead by it. A seek is not repeated within
 * the cooldown, and seeks that miss and keep coming double the cooldown (up to [maxCooldownNanos]), so a phone that
 * cannot hold the timeline converges by speed instead of seeking in a loop. A seek that landed (once settled, not
 * behind the leader by more than the seek threshold) keeps the base cooldown: landing behind is this phone's slow
 * seek, but a gap that opens ahead of the leader afterwards is the leader's doing (a leader that plays slowly), and
 * the follower keeps up with it (ADR-081). O(1), no allocation per call.
 */
class DriftController(
    private val startMillis: Long = START_MILLIS,
    private val stopMillis: Long = STOP_MILLIS,
    private val seekMillis: Long = SEEK_MILLIS,
    private val seekCooldownNanos: Long = SEEK_COOLDOWN_NANOS,
    private val maxCooldownNanos: Long = MAX_COOLDOWN_NANOS,
    private val settleNanos: Long = SETTLE_NANOS,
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
    private var cooldownNanos = seekCooldownNanos
    private var measuring = false

    /** The last seek was measured and did not land more than [seekMillis] behind the leader. */
    private var landed = false

    /** The learned seek latency, in milliseconds of the leader's timeline; 0 until a seek has been measured. */
    var leadMillis: Long = 0
        private set

    /**
     * [actualMillis] is where this player is and [expectedMillis] where the leader's timeline says it should be,
     * both at [nowNanos]. Positive drift means this player is ahead.
     */
    fun decide(actualMillis: Long, expectedMillis: Long, nowNanos: Long): Decision {
        val drift = actualMillis - expectedMillis
        val seeked = lastSeekNanos != Long.MIN_VALUE
        if (measuring && nowNanos - lastSeekNanos >= settleNanos) {
            measuring = false
            landed = drift >= -seekMillis
            // Behind after the seek (negative drift): aim further ahead next time; ahead: less. Halved, so one noisy
            // measurement cannot swing it, and bounded.
            leadMillis = (leadMillis - drift / 2).coerceIn(0, MAX_LEAD_MILLIS)
        }
        val size = abs(drift)
        val cooling = seeked && nowNanos - lastSeekNanos < cooldownNanos
        return when {
            size > seekMillis && !cooling -> {
                // Seeks that miss and follow each other closely back off; a seek that landed, or a quiet spell,
                // restores the base cooldown.
                val missedAgain = seeked && !landed && nowNanos - lastSeekNanos < cooldownNanos * REPEAT_FACTOR
                cooldownNanos = if (missedAgain) {
                    (cooldownNanos * 2).coerceAtMost(maxCooldownNanos)
                } else {
                    seekCooldownNanos
                }
                lastSeekNanos = nowNanos
                measuring = true
                landed = false
                correcting = false
                Decision.Seek((expectedMillis + leadMillis).coerceAtLeast(0))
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

    /** After any explicit seek or pause: start fresh. The learned seek latency is a property of the phone; it stays. */
    fun reset() {
        correcting = false
        lastSeekNanos = Long.MIN_VALUE
        cooldownNanos = seekCooldownNanos
        measuring = false
        landed = false
    }

    companion object {
        const val START_MILLIS = 40L
        const val STOP_MILLIS = 15L
        const val SEEK_MILLIS = 300L
        const val SEEK_COOLDOWN_NANOS = 2_000_000_000L
        const val MAX_COOLDOWN_NANOS = 16_000_000_000L
        const val SETTLE_NANOS = 1_000_000_000L
        const val MAX_LEAD_MILLIS = 3_000L
        private const val REPEAT_FACTOR = 4
        private const val GAIN_MILLIS = 6_000.0
        private const val MIN_NUDGE = 0.01
        private const val MAX_NUDGE = 0.05
    }
}
