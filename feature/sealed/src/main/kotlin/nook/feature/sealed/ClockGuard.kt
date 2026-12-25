package nook.feature.sealed

/**
 * One reading of the phone's clocks: wall time, time since boot (counts through deep sleep), and Android's boot count
 * (null where the platform does not give one).
 */
data class ClockReading(val wallMillis: Long, val elapsedMillis: Long, val bootCount: Int?)

/**
 * What the guard remembers between readings, in the encrypted database (ADR-089).
 * - [highWater]: the latest trusted wall time ever seen; a wall clock well below it was moved back.
 * - [anchorWall] at [anchorElapsed] in boot [anchorBoot]: the time at a known point of this boot, so later readings
 *   in the same boot can be checked against the monotonic clock. [anchorTrusted]: the anchor came from a trusted
 *   time; a wall clock found rewound right after a reboot gives an untrusted anchor, which never holds a later
 *   reading back as "ahead" (setting the clock right must end the hold).
 * - [heldSinceElapsed]: when, in boot [anchorBoot], the clock first looked inconsistent (moved back or ahead); null
 *   while it is consistent.
 */
data class ClockState(
    val highWater: Long,
    val anchorWall: Long,
    val anchorElapsed: Long,
    val anchorBoot: Int?,
    val heldSinceElapsed: Long?,
    val anchorTrusted: Boolean = true,
)

/** The guard's answer for one reading. */
sealed interface ClockVerdict {
    /** Letters may open by [now]. */
    data class Trusted(val now: Long) : ClockVerdict

    /**
     * The wall clock ran ahead of what has really passed in this boot (someone moved it forward). Letters open by
     * [now], the monotonic estimate, not by the wall clock.
     */
    data class Ahead(val now: Long, val aheadMillis: Long) : ClockVerdict

    /** The wall clock went back past the high-water mark: nothing opens until it is consistent again. */
    data class Rewound(val behindMillis: Long) : ClockVerdict
}

/** The instant letters may open by, or null while the clock is rewound. */
val ClockVerdict.openBy: Long?
    get() = when (this) {
        is ClockVerdict.Trusted -> now
        is ClockVerdict.Ahead -> now
        is ClockVerdict.Rewound -> null
    }

/**
 * Tamper evidence for sealed letters (COUPLE_FEATURES.md C1, ADR-089): compares the wall clock with the monotonic
 * clock and with the latest trusted time ever seen. A playful lock, not a security boundary: the receiving phone holds
 * the letter, and across a reboot only the high-water mark survives (a clock moved forward before a reboot is
 * trusted).
 *
 * Rules, with [TOLERANCE_MILLIS] for network time corrections:
 * - same boot (same boot count, elapsed time not gone back): time can run at most the monotonic estimate plus the
 *   tolerance; a wall clock beyond that is [ClockVerdict.Ahead] and the estimate is used;
 * - any boot: a time more than the tolerance below the high-water mark is [ClockVerdict.Rewound];
 * - a rewind that lasts [RELEASE_AFTER_MILLIS] of real time in one boot is accepted as the new truth (a phone whose
 *   clock was genuinely wrong is not stuck for ever); a reboot restarts that count. Releasing a rewind can only make
 *   letters open later, never earlier;
 * - a clock ahead is never released within the boot: letters keep opening by the monotonic estimate, late by at most
 *   the old clock error and never early, until the clock is put right or the phone restarts (security review M1:
 *   releasing it would let a clock moved forward for a day open every letter in between early).
 *
 * O(1) time and space per reading.
 */
object ClockGuard {
    /** Network time corrections and small drift are not tampering. */
    const val TOLERANCE_MILLIS = 2L * 60 * 1000

    /** A rewind this old (in real time, one boot) is accepted. */
    const val RELEASE_AFTER_MILLIS = 24L * 60 * 60 * 1000

    /** The verdict for [reading] and the state to remember after it. [state] null: the first reading ever. */
    fun observe(state: ClockState?, reading: ClockReading): Pair<ClockVerdict, ClockState> {
        val wall = reading.wallMillis
        val elapsed = reading.elapsedMillis
        if (state == null) return ClockVerdict.Trusted(wall) to fresh(wall, reading)
        val sameBoot = sameBoot(state, reading)
        // The trusted time now by the monotonic clock, when this boot's anchor allows one.
        val expected = if (sameBoot && state.anchorTrusted) state.anchorWall + (elapsed - state.anchorElapsed) else null
        val ahead = expected != null && wall > expected + TOLERANCE_MILLIS
        val candidate = if (ahead) checkNotNull(expected) else wall
        val rewound = candidate < state.highWater - TOLERANCE_MILLIS
        if (!ahead && !rewound) {
            // Within one boot the anchor stays where it was: re-anchoring on every reading would let a clock moved
            // forward a little at a time (under the tolerance each time) creep ahead without limit.
            val kept = if (expected != null) {
                state.copy(highWater = maxOf(state.highWater, wall), heldSinceElapsed = null)
            } else {
                ClockState(maxOf(state.highWater, wall), wall, elapsed, reading.bootCount, heldSinceElapsed = null)
            }
            return ClockVerdict.Trusted(wall) to kept
        }
        val heldSince = state.heldSinceElapsed?.takeIf { sameBoot } ?: elapsed
        if (!ahead && elapsed - heldSince >= RELEASE_AFTER_MILLIS) {
            // A rewind held long enough: the wall clock is the truth again, and the high-water mark follows it down.
            // Only a rewind: this makes letters open later, never earlier. A clock ahead is never released here.
            return ClockVerdict.Trusted(wall) to fresh(wall, reading)
        }
        // Keep the anchor on the best estimate of real time, so putting the clock right ends the hold at once.
        val held = ClockState(
            highWater = state.highWater,
            anchorWall = expected ?: wall,
            anchorElapsed = elapsed,
            anchorBoot = reading.bootCount,
            heldSinceElapsed = heldSince,
            anchorTrusted = expected != null,
        )
        return if (rewound) {
            ClockVerdict.Rewound(state.highWater - candidate) to held
        } else {
            ClockVerdict.Ahead(candidate, wall - candidate) to held.copy(highWater = maxOf(state.highWater, candidate))
        }
    }

    private fun fresh(wall: Long, reading: ClockReading) =
        ClockState(wall, wall, reading.elapsedMillis, reading.bootCount, heldSinceElapsed = null)

    /**
     * Same boot: the boot counts match (when both are known) and elapsed time has not gone back. Without a boot count,
     * elapsed time alone decides, which misses a reboot that outlasted the anchor (documented in ADR-089).
     */
    private fun sameBoot(state: ClockState, reading: ClockReading): Boolean {
        val counts = state.anchorBoot == null || reading.bootCount == null || state.anchorBoot == reading.bootCount
        return counts && reading.elapsedMillis >= state.anchorElapsed
    }
}
