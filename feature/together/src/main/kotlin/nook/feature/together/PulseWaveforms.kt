package nook.feature.together

import nook.core.protocol.together.PulsePattern

/**
 * One soft haptic pattern, ready for `VibrationEffect.createWaveform(timings, amplitudes, -1)`: alternating off and on
 * segments in milliseconds, each with an amplitude (0 is off, 1 to 255 on), starting with an off segment. Because off
 * and on alternate, a motor without amplitude control plays the same rhythm from the timings alone. Never repeats.
 */
class Waveform(timings: LongArray, amplitudes: IntArray) {
    private val times = timings.copyOf()
    private val levels = amplitudes.copyOf()

    val timings: LongArray get() = times.copyOf()
    val amplitudes: IntArray get() = levels.copyOf()

    val totalMillis: Long get() = times.sum()

    init {
        require(times.size == levels.size && times.isNotEmpty()) { "Invariant: one amplitude per segment" }
    }
}

/**
 * The pulse patterns' haptics (COUPLE_FEATURES.md B4, UX_SPEC.md section 1: "soft pulse"). A fixed table, one entry
 * per [PulsePattern], so nothing the partner sends can make the phone vibrate longer or harder than these: the wire
 * carries only the pattern's number. Every waveform is bounded by [MAX_SEGMENTS], [MAX_TOTAL_MILLIS] and
 * [MAX_AMPLITUDE] (soft, well below the motor's 255), which a test checks. Lookup is O(1).
 */
object PulseWaveforms {
    const val MAX_SEGMENTS = 12
    const val MAX_TOTAL_MILLIS = 1_600L
    const val MAX_AMPLITUDE = 160

    private val table: Map<PulsePattern, Waveform> = mapOf(
        // One gentle swell.
        PulsePattern.Tap to Waveform(longArrayOf(0, 60, 40, 120), intArrayOf(0, 70, 0, 110)),
        // Lub-dub, twice.
        PulsePattern.Heartbeat to Waveform(
            longArrayOf(0, 70, 90, 110, 420, 70, 90, 110),
            intArrayOf(0, 120, 0, 150, 0, 120, 0, 150),
        ),
        // A short, light peck.
        PulsePattern.Kiss to Waveform(longArrayOf(0, 40, 60, 40), intArrayOf(0, 90, 0, 60)),
        // Three crisp knocks.
        PulsePattern.Knock to Waveform(
            longArrayOf(0, 35, 140, 35, 140, 35),
            intArrayOf(0, 150, 0, 150, 0, 150),
        ),
        // A long, slow squeeze that rises and eases off.
        PulsePattern.Hug to Waveform(
            longArrayOf(0, 220, 40, 320, 40, 220),
            intArrayOf(0, 60, 0, 120, 0, 70),
        ),
    )

    fun of(pattern: PulsePattern): Waveform = table.getValue(pattern)

    /** Every entry, for the bounds test. */
    val all: Map<PulsePattern, Waveform> get() = table
}
