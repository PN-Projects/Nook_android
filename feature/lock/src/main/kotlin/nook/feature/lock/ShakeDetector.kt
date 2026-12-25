package nook.feature.lock

import kotlin.math.sqrt

/**
 * Recognises a deliberate shake in accelerometer samples (FR-SEC-6, ADR-098 item 3).
 *
 * A sample whose total acceleration exceeds [joltG] times standard gravity is a jolt. Jolts closer together than
 * [minGapNanos] count once (one swing produces many samples). [jolts] jolts within [windowNanos] make a shake, and
 * after a shake nothing counts for [cooldownNanos], so one long shake never fires twice. A phone lying still, walking,
 * a bump in a pocket or a dropped phone (one jolt) does not reach it.
 *
 * Total: non-finite values or a timestamp that goes backwards are ignored. O(1) time per sample and O([jolts])
 * space (a ring of jolt times). Not thread-safe: the sensor delivers on one thread.
 */
class ShakeDetector(
    private val joltG: Float = DEFAULT_JOLT_G,
    private val jolts: Int = DEFAULT_JOLTS,
    private val windowNanos: Long = DEFAULT_WINDOW_NANOS,
    private val minGapNanos: Long = DEFAULT_MIN_GAP_NANOS,
    private val cooldownNanos: Long = DEFAULT_COOLDOWN_NANOS,
) {
    init {
        require(jolts in 1..MAX_JOLTS) { "jolts out of range" }
        require(joltG > 1f && windowNanos > 0 && minGapNanos >= 0 && cooldownNanos >= 0) { "bad shake parameters" }
    }

    private val times = LongArray(jolts)
    private var count = 0
    private var next = 0
    private var lastSample = Long.MIN_VALUE
    private var lastJolt = Long.MIN_VALUE
    private var quietUntil = Long.MIN_VALUE

    /** Feeds one sample (m/s² on each axis, sensor timestamp in nanoseconds); true when it completes a shake. */
    fun onSample(x: Float, y: Float, z: Float, timestampNanos: Long): Boolean {
        val finite = x.isFinite() && y.isFinite() && z.isFinite()
        if (!finite || timestampNanos < lastSample) return false
        lastSample = timestampNanos
        if (timestampNanos < quietUntil) return false
        val g = sqrt(x * x + y * y + z * z) / STANDARD_GRAVITY
        if (g < joltG) return false
        if (lastJolt != Long.MIN_VALUE && timestampNanos - lastJolt < minGapNanos) return false
        lastJolt = timestampNanos
        times[next] = timestampNanos
        next = (next + 1) % jolts
        if (count < jolts) count++
        // The oldest of the last [jolts] jolts sits where the next one will be written.
        val oldest = times[next]
        if (count == jolts && timestampNanos - oldest <= windowNanos) {
            reset()
            quietUntil = timestampNanos + cooldownNanos
            return true
        }
        return false
    }

    /** Forgets every jolt (the listener stopped, or a shake fired). */
    fun reset() {
        count = 0
        next = 0
        lastJolt = Long.MIN_VALUE
    }

    companion object {
        const val STANDARD_GRAVITY = 9.80665f
        const val DEFAULT_JOLT_G = 2.5f
        const val DEFAULT_JOLTS = 3
        const val DEFAULT_WINDOW_NANOS = 1_200_000_000L
        const val DEFAULT_MIN_GAP_NANOS = 120_000_000L
        const val DEFAULT_COOLDOWN_NANOS = 2_000_000_000L
        private const val MAX_JOLTS = 16
    }
}
