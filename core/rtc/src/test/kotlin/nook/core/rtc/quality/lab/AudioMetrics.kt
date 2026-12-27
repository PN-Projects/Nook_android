package nook.core.rtc.quality.lab

import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow

/**
 * An audio quality proxy (CALL_QUALITY.md section 7.2, ADR-123), with no POLQA, PESQ or ViSQOL:
 * - segmental SNR between a reference and a received waveform, and
 * - a MOS estimate from the ITU-T G.107 E-model for the measured loss and delay.
 *
 * Neither is a perceptual metric. Segmental SNR is a waveform match: concealment that sounds natural but does not
 * match the lost samples scores low, and it says nothing about the codec's own coding noise. The E-model is a planning
 * tool that predicts from loss and delay only, never from the signal. Both are honest stand-ins until a perceptual
 * metric can run on recordings from real phones.
 */
object AudioMetrics {
    /** Per-frame SNR limits (Quackenbush, Barnwell and Clements, "Objective Measures of Speech Quality", 1988). */
    const val SEG_MIN_DB = -10.0
    const val SEG_MAX_DB = 35.0

    /** Frames whose reference energy is this far below the loudest frame are silence and skipped. */
    const val SILENCE_BELOW_PEAK_DB = 40.0

    /**
     * Segmental SNR in dB: the mean over frames of [frameSamples] samples of 10 log10(signal / error energy), each
     * frame clamped to [SEG_MIN_DB]..[SEG_MAX_DB], skipping silent reference frames. The signals are compared sample
     * by sample (they must already be aligned). Null when no frame carries speech. O(n) time, O(frames) memory.
     */
    fun segmentalSnr(reference: FloatArray, received: FloatArray, frameSamples: Int): Double? {
        require(reference.size == received.size) { "Invariant: aligned signals" }
        require(frameSamples > 0) { "Invariant: frame length" }
        val frames = reference.size / frameSamples
        if (frames == 0) return null
        val energies = DoubleArray(frames)
        val errors = DoubleArray(frames)
        for (frame in 0 until frames) {
            var signal = 0.0
            var error = 0.0
            for (i in frame * frameSamples until (frame + 1) * frameSamples) {
                signal += reference[i].toDouble() * reference[i]
                val d = (reference[i] - received[i]).toDouble()
                error += d * d
            }
            energies[frame] = signal
            errors[frame] = error
        }
        val peak = energies.max()
        if (peak <= 0.0) return null
        val floor = peak * 10.0.pow(-SILENCE_BELOW_PEAK_DB / 10)
        var sum = 0.0
        var counted = 0
        for (frame in 0 until frames) {
            if (energies[frame] < floor) continue
            val snr = if (errors[frame] == 0.0) SEG_MAX_DB else 10 * log10(energies[frame] / errors[frame])
            sum += snr.coerceIn(SEG_MIN_DB, SEG_MAX_DB)
            counted++
        }
        return if (counted == 0) null else sum / counted
    }
}

/**
 * The ITU-T G.107 E-model (06/2015), narrowband, with default values for everything but delay and loss, as a simple
 * MOS estimate. The codec parameters are a stated assumption: ITU-T G.113 lists no Opus values that this project
 * has verified, so the defaults are G.113 Appendix I's G.711 with packet loss concealment (Ie 0, Bpl 25.1), which
 * describes a full-quality codec with basic concealment and no forward error correction. Opus with in-band FEC is
 * expected to do better under loss; that is unmeasured.
 */
object EModel {
    /** G.107's default basic signal-to-noise ratio term Ro less the default simultaneous impairment Is. */
    const val R_DEFAULT = 93.2
    const val IE_DEFAULT = 0.0
    const val BPL_DEFAULT = 25.1

    /**
     * The transmission rating R for random packet loss [lossPercent] (0..100), burst ratio [burstR] (1 for random
     * loss) and one-way mouth-to-ear delay [oneWayDelayMs]. The delay impairment Id uses the simplification of Cole
     * and Rosenbluth ("Voice over IP performance monitoring", ACM CCR 2001), Id = 0.024 d + 0.11 (d - 177.3) for d
     * over 177.3 ms, which tracks G.107's Idd closely for an echo-free path. O(1).
     */
    fun rating(
        lossPercent: Double,
        oneWayDelayMs: Double,
        ie: Double = IE_DEFAULT,
        bpl: Double = BPL_DEFAULT,
        burstR: Double = 1.0,
    ): Double {
        require(lossPercent in 0.0..PERCENT && oneWayDelayMs >= 0 && burstR >= 1.0) { "Invariant: E-model inputs" }
        val ieEff = ie + (MAX_IE - ie) * lossPercent / (lossPercent / burstR + bpl)
        val id = DELAY_SLOPE * oneWayDelayMs + DELAY_KNEE_SLOPE * max(0.0, oneWayDelayMs - DELAY_KNEE_MS)
        return R_DEFAULT - id - ieEff
    }

    /** G.107 Annex B: R to the estimated conversational MOS (1 to 4.5). O(1). */
    fun mos(r: Double): Double = when {
        r <= 0 -> 1.0
        r >= PERCENT -> MOS_MAX
        else -> 1 + MOS_LINEAR * r + r * (r - MOS_KNEE) * (PERCENT - r) * MOS_CUBIC
    }

    private const val PERCENT = 100.0
    private const val MAX_IE = 95.0
    private const val DELAY_SLOPE = 0.024
    private const val DELAY_KNEE_SLOPE = 0.11
    private const val DELAY_KNEE_MS = 177.3
    private const val MOS_MAX = 4.5
    private const val MOS_LINEAR = 0.035
    private const val MOS_KNEE = 60.0
    private const val MOS_CUBIC = 7e-6
}
