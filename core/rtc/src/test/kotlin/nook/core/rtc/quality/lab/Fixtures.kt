package nook.core.rtc.quality.lab

import nook.core.rtc.quality.VideoStep
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * The harness's built-in reference material (ADR-123), generated in code so no third-party clip or recording needs a
 * licence entry (rule 14): a synthetic video scene and a synthetic speech-like signal, both deterministic. They are
 * not natural video or speech; they exercise the metrics and the ladder's scaling the same way every run.
 */
object Fixtures {
    const val REFERENCE_WIDTH = 1920
    const val REFERENCE_HEIGHT = 1080
    const val SOURCE_FPS = 30
    const val SAMPLE_RATE = 48_000
    const val FRAME_MS = 20
    const val FRAME_SAMPLES = SAMPLE_RATE * FRAME_MS / 1_000

    /**
     * Frame [index] of the reference scene at [width] x [height]: a lit backdrop with fine stripes, a face-sized oval
     * with skin-like texture swaying sideways, and a hand-sized bar crossing the frame, so both detail and motion
     * matter. O(width x height).
     */
    fun videoFrame(index: Int, width: Int = REFERENCE_WIDTH, height: Int = REFERENCE_HEIGHT): Plane {
        val t = index.toDouble() / SOURCE_FPS
        val faceX = width * (HALF + SWAY * sin(2 * PI * t / SWAY_PERIOD_S))
        val faceY = height * FACE_Y
        val rx = width * FACE_RX
        val ry = height * FACE_RY
        val barX = width * ((t / BAR_PERIOD_S) % 1.0)
        val pixels = FloatArray(width * height)
        for (y in 0 until height) {
            val v = y.toDouble() / height
            for (x in 0 until width) {
                val u = x.toDouble() / width
                var value = BACKDROP + BACKDROP_RAMP * u + STRIPES * sin(2 * PI * (u * STRIPE_CYCLES + v * 3))
                val dx = (x - faceX) / rx
                val dy = (y - faceY) / ry
                if (dx * dx + dy * dy <= 1.0) {
                    value = FACE + SKIN * sin(x * SKIN_FREQ) * cos(y * SKIN_FREQ) - SHADE * dx
                }
                if (x >= barX && x < barX + width * BAR_WIDTH && v > BAR_TOP) value = BAR
                pixels[y * width + x] = value.coerceIn(0.0, MAX_LUMA).toFloat()
            }
        }
        return Plane(width, height, pixels)
    }

    /**
     * What a receiver shows for source frame [index] on [step], as far as the ladder alone decides: the newest frame
     * the rung's frame rate keeps, downscaled to the rung and upscaled back to the reference size. No codec is
     * involved, so this is an upper bound on the rung's quality; real coding loss can only lower it.
     */
    fun throughLadder(frames: List<Plane>, index: Int, step: VideoStep): Plane {
        require(step != VideoStep.Paused) { "Invariant: a paused rung shows no frames" }
        return throughLadder(frames, index, step.width, step.height, step.fps)
    }

    /** [throughLadder] for any [width] x [height] at [fps] (a divisor of [SOURCE_FPS]). */
    fun throughLadder(frames: List<Plane>, index: Int, width: Int, height: Int, fps: Int): Plane {
        require(fps in 1..SOURCE_FPS && SOURCE_FPS % fps == 0) { "Invariant: frame rate" }
        val keepEvery = SOURCE_FPS / fps
        val shown = frames[index - index % keepEvery]
        val small = VideoMetrics.downscale(shown, width, height)
        return VideoMetrics.upscale(small, shown.width, shown.height)
    }

    /**
     * [seconds] of a speech-like signal at [SAMPLE_RATE]: phrases of five syllables, each voiced with a gliding pitch
     * of 110 to 190 Hz and harmonics shaped by two moving resonances up to 4 kHz, with a syllable envelope and pauses
     * between phrases. Amplitude within -1..1. Deterministic for [seed]. O(samples x harmonics).
     */
    fun speech(seconds: Int, seed: Int = SPEECH_SEED): FloatArray {
        val random = Random(seed)
        val out = FloatArray(seconds * SAMPLE_RATE)
        var at = 0
        var phase = 0.0
        while (at < out.size) {
            repeat(SYLLABLES_PER_PHRASE) {
                val length = (SAMPLE_RATE * random.nextDouble(SYLLABLE_MIN_S, SYLLABLE_MAX_S)).toInt()
                val f0Start = random.nextDouble(PITCH_LOW, PITCH_HIGH)
                val f0End = random.nextDouble(PITCH_LOW, PITCH_HIGH)
                val formant1 = random.nextDouble(F1_LOW, F1_HIGH)
                val formant2 = random.nextDouble(F2_LOW, F2_HIGH)
                for (i in 0 until length) {
                    if (at >= out.size) return out
                    val progress = i.toDouble() / length
                    val f0 = f0Start + (f0End - f0Start) * progress
                    phase += 2 * PI * f0 / SAMPLE_RATE
                    var sample = 0.0
                    var harmonic = 1
                    while (harmonic * f0 < MAX_HARMONIC_HZ) {
                        val f = harmonic * f0
                        val gain = resonance(f, formant1) + RESONANCE_2 * resonance(f, formant2)
                        sample += gain * sin(harmonic * phase) / harmonic
                        harmonic++
                    }
                    val envelope = sin(PI * progress)
                    out[at++] = (LEVEL * envelope * sample).toFloat()
                }
            }
            at += (SAMPLE_RATE * random.nextDouble(PAUSE_MIN_S, PAUSE_MAX_S)).toInt()
        }
        return out
    }

    private fun resonance(f: Double, centre: Double): Double {
        val d = (f - centre) / RESONANCE_WIDTH_HZ
        return 1.0 / (1.0 + d * d)
    }

    private const val HALF = 0.5
    private const val SWAY = 0.08
    private const val SWAY_PERIOD_S = 2.0
    private const val FACE_Y = 0.45
    private const val FACE_RX = 0.12
    private const val FACE_RY = 0.3
    private const val BAR_PERIOD_S = 3.0
    private const val BAR_WIDTH = 0.04
    private const val BAR_TOP = 0.7
    private const val BACKDROP = 70.0
    private const val BACKDROP_RAMP = 60.0
    private const val STRIPES = 18.0
    private const val STRIPE_CYCLES = 90.0
    private const val FACE = 150.0
    private const val SKIN = 12.0
    private const val SKIN_FREQ = 0.9
    private const val SHADE = 25.0
    private const val BAR = 225.0
    private const val MAX_LUMA = 255.0
    private const val SPEECH_SEED = 7
    private const val SYLLABLES_PER_PHRASE = 5
    private const val SYLLABLE_MIN_S = 0.14
    private const val SYLLABLE_MAX_S = 0.28
    private const val PITCH_LOW = 110.0
    private const val PITCH_HIGH = 190.0
    private const val F1_LOW = 300.0
    private const val F1_HIGH = 800.0
    private const val F2_LOW = 900.0
    private const val F2_HIGH = 2_400.0
    private const val MAX_HARMONIC_HZ = 4_000.0
    private const val RESONANCE_2 = 0.6
    private const val RESONANCE_WIDTH_HZ = 150.0
    private const val LEVEL = 0.25
    private const val PAUSE_MIN_S = 0.2
    private const val PAUSE_MAX_S = 0.5
}

/** How a lost 20 ms audio frame is filled in the harness's loss channel. */
enum class Concealment {
    /** Silence: the worst case, no concealment at all. */
    Silence,

    /**
     * The last good frame repeated, halving in level with each further loss: a basic concealment, far simpler than
     * Opus's own (which, with in-band FEC, can rebuild a lost frame from the next packet). Not modelled here.
     */
    RepeatFade,
}

/**
 * The harness's packet channel for audio: whole 20 ms frames lost at random ([lossFraction], independent losses) or
 * in bursts (a two-state Gilbert model with mean burst [meanBurstFrames]), filled per [Concealment]. Deterministic for
 * [seed]. O(samples).
 */
object LossChannel {
    fun apply(
        signal: FloatArray,
        lossFraction: Double,
        concealment: Concealment,
        seed: Int,
        meanBurstFrames: Double = 1.0,
    ): LossResult {
        require(lossFraction in 0.0..MAX_LOSS && meanBurstFrames >= 1.0) { "Invariant: loss channel" }
        val random = Random(seed)
        val out = signal.copyOf()
        val frames = signal.size / Fixtures.FRAME_SAMPLES
        // Gilbert model: from good, lose with p; from bad, recover with r = 1 / burst. Stationary loss = p / (p + r).
        val recover = 1.0 / meanBurstFrames
        val enter = (lossFraction * recover / (1.0 - lossFraction)).coerceAtMost(1.0)
        var bad = false
        var lost = 0
        for (frame in 0 until frames) {
            bad = if (bad) random.nextDouble() >= recover else random.nextDouble() < enter
            val from = frame * Fixtures.FRAME_SAMPLES
            if (!bad) continue
            lost++
            for (i in 0 until Fixtures.FRAME_SAMPLES) {
                out[from + i] = when (concealment) {
                    Concealment.Silence -> 0f
                    Concealment.RepeatFade -> {
                        val previous = from - Fixtures.FRAME_SAMPLES + i
                        if (previous >= 0) out[previous] * FADE else 0f
                    }
                }
            }
        }
        return LossResult(out, if (frames == 0) 0.0 else lost.toDouble() / frames)
    }

    private const val MAX_LOSS = 0.99
    private const val FADE = 0.5f
}

/** The received signal and the fraction of frames actually lost. */
class LossResult(val signal: FloatArray, val lostFraction: Double)
