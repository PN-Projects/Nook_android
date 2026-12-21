package nook.core.signaling

import java.util.TreeSet
import kotlin.math.abs

/**
 * Replay protection for one sender (PROTOCOL.md section 2.6): the most recent [capacity] accepted counters. A
 * counter is fresh when it is not among them and, once the window is full, above its minimum, which gives strict
 * monotonicity with a small reorder window for multi-broker arrival. O(log capacity) per check, bounded memory.
 * Thread-safe.
 */
class ReplayWindow(private val capacity: Int = DEFAULT_CAPACITY) {
    init {
        require(capacity > 0) { "Invariant: replay window capacity" }
    }

    private val accepted = TreeSet<Long>()

    /** Accepts and records [counter] if fresh; false for a replay or a counter older than the window. */
    @Synchronized
    fun tryAccept(counter: Long): Boolean {
        if (counter in accepted) return false
        if (accepted.size >= capacity && counter < accepted.first()) return false
        accepted += counter
        if (accepted.size > capacity) accepted.pollFirst()
        return true
    }

    companion object {
        const val DEFAULT_CAPACITY = 128
    }
}

/**
 * Replay protection for pairing frames (ADR-047 item 5). Anyone holding the invitation can seal authentic frames with
 * any counter, and the counter travels in the clear, so nothing here may depend on the counter alone: a floor taken
 * from frames let forged far-future counters lock the honest sender out (re-review H1), and a set of counters let a
 * forged frame that wins a race "use up" an honest frame's counter (re-review 4, H-A).
 *
 * - A frame is identified by its counter **and the SHA-256 of the whole frame**; only an exact replay of the same
 *   frame is refused. A different frame with the same counter is fresh. Not the AEAD tag: every holder of the
 *   invitation knows the Poly1305 key, so they can make a different frame with the same tag (re-review 5, H-1).
 * - Entries age out by the **local clock**: [PairingCipher] only accepts a counter that agrees with its frame's
 *   timestamp, and a timestamp that is fresh, so no counter below [floorFor] can ever be accepted again; those
 *   entries are dropped and such counters refused. The floor comes from this phone's clock, never from a frame.
 * - The set holds at most [capacity] live entries and never evicts to make room: [Verdict.Full] tells the caller to
 *   accept only frames the handshake secret authenticates and to count the rest as security events.
 *
 * O(log capacity) per check, bounded memory. Thread-safe.
 */
class PairingReplayGuard(
    private val capacity: Int = DEFAULT_CAPACITY,
    private val horizonMillis: Long = DEFAULT_HORIZON_MILLIS,
    private val countersPerMilli: Long = DEFAULT_COUNTERS_PER_MILLI,
) {
    init {
        require(capacity > 0 && horizonMillis > 0 && countersPerMilli > 0) { "Invariant: replay guard bounds" }
    }

    enum class Verdict { Accepted, Replayed, Full }

    private class Entry(val counter: Long, val identity: String)

    private val accepted = TreeSet<Entry>(compareBy<Entry> { it.counter }.thenBy { it.identity })

    /**
     * [identity] is a collision-resistant digest of the whole frame (public bytes); it tells two frames with the same
     * counter apart.
     */
    @Synchronized
    fun check(counter: Long, identity: ByteArray, nowMillis: Long): Verdict {
        val floor = floorFor(nowMillis)
        while (accepted.isNotEmpty() && accepted.first().counter < floor) accepted.pollFirst()
        val entry = Entry(counter, identity.joinToString("") { "%02x".format(it.toInt() and BYTE_MASK) })
        return when {
            counter < floor || entry in accepted -> Verdict.Replayed
            accepted.size >= capacity -> Verdict.Full
            else -> {
                accepted += entry
                Verdict.Accepted
            }
        }
    }

    /** The smallest counter that could still be fresh at [nowMillis]; saturates instead of overflowing. */
    fun floorFor(nowMillis: Long): Long {
        val oldest = nowMillis - horizonMillis
        return if (oldest <= 0) 0 else oldest.coerceAtMost(Long.MAX_VALUE / countersPerMilli) * countersPerMilli
    }

    companion object {
        const val DEFAULT_CAPACITY = 256

        /**
         * Oldest timestamp a fresh frame can carry (window plus the largest learned skew) plus the counter-timestamp
         * tolerance (one more window): 2 × 120 s + 60 s.
         */
        const val DEFAULT_HORIZON_MILLIS = 2 * ClockSkew.DEFAULT_WINDOW_MILLIS + ClockSkew.DEFAULT_MAX_SKEW_MILLIS
        const val DEFAULT_COUNTERS_PER_MILLI = 1024L
        private const val BYTE_MASK = 0xFF
    }
}

/**
 * Timestamp window with a learned skew (PROTOCOL.md section 2.6): accept |timestamp - now - skew| <= [windowMillis],
 * where skew is a moving average (weight 1/4) of accepted messages' offsets, clamped to ±[maxSkewMillis]. Learning
 * only from accepted messages means a replayed old frame can never drag the window. O(1). Thread-safe.
 */
class ClockSkew(
    private val windowMillis: Long = DEFAULT_WINDOW_MILLIS,
    private val maxSkewMillis: Long = DEFAULT_MAX_SKEW_MILLIS,
) {
    init {
        require(windowMillis > 0 && maxSkewMillis >= 0) { "Invariant: freshness window bounds" }
    }

    @Volatile
    var skewMillis: Long = 0
        private set

    fun isFresh(timestampMillis: Long, nowMillis: Long): Boolean =
        abs(timestampMillis - nowMillis - skewMillis) <= windowMillis

    /**
     * Stateless pre-check: could [timestampMillis] be fresh for any learnable skew? Lets a receiver drop frames that
     * can never be accepted before doing keyed work for them (PROTOCOL.md section 2.6). Implied by [isFresh]. O(1).
     */
    fun isPlausible(timestampMillis: Long, nowMillis: Long): Boolean =
        abs(timestampMillis - nowMillis) <= windowMillis + maxSkewMillis

    @Synchronized
    fun observe(timestampMillis: Long, nowMillis: Long) {
        val offset = (timestampMillis - nowMillis).coerceIn(-maxSkewMillis, maxSkewMillis)
        skewMillis = (skewMillis * (SMOOTHING - 1) + offset) / SMOOTHING
    }

    companion object {
        const val DEFAULT_WINDOW_MILLIS = 120_000L
        const val DEFAULT_MAX_SKEW_MILLIS = 60_000L
        private const val SMOOTHING = 4
    }
}
