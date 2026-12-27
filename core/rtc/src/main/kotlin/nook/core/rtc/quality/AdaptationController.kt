package nook.core.rtc.quality

import kotlin.math.ceil
import kotlin.math.ln

/**
 * In-call adaptation (CALL_QUALITY.md sections 3.2, 4.3 and 5; FR-QUAL-3, FR-QUAL-4, FR-QUAL-6). Fed one
 * [QualitySample] a second, it picks the video ladder rung and the audio bitrate the senders should use. The
 * library's own congestion control still adapts below these limits frame by frame; this controller sets the ceiling
 * it works under, so its decisions must be few and stable.
 *
 * Rules:
 * - Audio first: the video budget is what the congestion estimate leaves after the audio profile's maximum.
 * - Down quickly: [DOWN_SAMPLES] consecutive congested seconds lower the rung, straight to the highest rung that
 *   fits the budget (at least one rung). Video pauses (audio only) only when the budget is below the lowest rung.
 * - Up slowly (hysteresis): one rung after a run of healthy seconds with a margin above the next rung's minimum.
 *   The run starts at [UP_HOLD_SECONDS]; an up-step undone within [REVERSAL_WINDOW_MS] doubles it (to at most
 *   [MAX_UP_HOLD_SECONDS]) and one that holds resets it, so a link on the edge settles instead of oscillating. The
 *   window is as long as the longest hold, so a link that fails some time after each up-step cannot keep the hold
 *   short (protocol review M5).
 * - The estimate only proves what has been tried (protocol review H3): the encoder limit of a rung leaves room to
 *   probe the next one ([QualityTarget.videoMaxBps]); paused video is resumed by trying when the estimate is only
 *   an echo of the audio being sent ([APP_LIMITED_FACTOR]), because then it cannot prove anything; and for
 *   [WARMUP_MS] after the call starts and after each up-step a low estimate (still ramping up) lowers nothing; loss
 *   and round trip still do. A resume that was only tried waits as long as the library's ramp needs (ADR-123).
 *   These rules follow libwebrtc's documented behaviour and need measuring on real phones (CALL_QUALITY.md
 *   section 7); unit tests cannot show the library's estimate.
 * - The ceiling from the person's preset, the network kind, the codec, heat and Stream mode applies at once.
 * - Audio escalates within its profile only after [AUDIO_UP_SECONDS] healthy seconds and drops at once on
 *   sustained loss (section 3.2).
 * - A missing metric is unknown, never good: an unknown second neither raises nor lowers anything. A gap of more
 *   than [GAP_MS] between samples, or a sample out of order, restarts the runs.
 *
 * Pure and deterministic: time comes only from the samples. O(1) per sample and O(1) memory.
 */
class AdaptationController(conditions: QualityConditions = QualityConditions(), start: VideoStep = VideoStep.Hd) {
    var conditions: QualityConditions = conditions
        private set

    private var step: VideoStep = lowest(start, ceilingOf(conditions))
    private var audioBps: Int = conditions.audio.minBps
    private var badRun = 0
    private var goodRun = 0
    private var audioBadRun = 0
    private var audioGoodRun = 0
    private var upHold = UP_HOLD_SECONDS
    private var lastAt: Long? = null
    private var lastUpAt: Long? = null
    private var warmUntil: Long? = null

    /** The last resume from paused was a try (the estimate only echoed the audio), not proven by the estimate. */
    private var triedResume = false

    fun target(): QualityTarget {
        val next = step.higher()
        val headroom = if (step != VideoStep.Paused && next != step && next.atOrBelow(ceiling())) {
            maxOf(step.maxBps, (next.minBps * UP_MARGIN).toInt())
        } else {
            step.maxBps
        }
        return QualityTarget(step, audioBps, headroom, startEstimate())
    }

    /**
     * ADR-078: on Wi-Fi only, the estimate starts where the current rung fits [videoBudget] at once, so the call
     * opens at its rung instead of ramping from the library's default (about 300 kbit/s). Not on cellular or an
     * unknown network, where an uplink at the edge of a cell may carry less than the rung; not while paused.
     */
    private fun startEstimate(): Int? {
        if (conditions.network != NetworkKind.Wifi || step == VideoStep.Paused) return null
        return startEstimateBps(step, conditions)
    }

    /** The highest rung allowed now, whatever the network does. */
    fun ceiling(): VideoStep = ceilingOf(conditions)

    /** New conditions take effect at once; lowering the ceiling lowers the rung, raising it waits for the network. */
    fun update(next: QualityConditions): QualityTarget {
        val audioChanged = next.audio != conditions.audio
        // Another network is another link: what the last one taught about holds no longer applies.
        if (next.network != conditions.network) upHold = UP_HOLD_SECONDS
        conditions = next
        step = lowest(step, ceilingOf(next))
        if (audioChanged) audioBps = next.audio.minBps
        restartRuns()
        return target()
    }

    fun onSample(sample: QualitySample): QualityTarget {
        val previous = lastAt
        if (previous != null && sample.atMillis <= previous) return target() // Out of order: ignored.
        lastAt = sample.atMillis
        if (previous != null && sample.atMillis - previous > GAP_MS) restartRuns()
        if (previous == null) warmUntil = sample.atMillis + WARMUP_MS
        settleUpHold(sample.atMillis)
        adaptVideo(sample)
        adaptAudio(sample)
        return target()
    }

    private fun adaptVideo(sample: QualitySample) {
        // Loss or a long round trip ends the warm-up at once: the link has shown itself (protocol re-review 5).
        if (pathFailing(sample)) warmUntil = null
        val warming = warmUntil?.let { sample.atMillis < it } == true
        // While the estimate is still ramping up it proves nothing low, so it lowers nothing (it still raises).
        val budget = videoBudget(sample)
        val trusted = budget.takeUnless { warming }
        val congested = congested(sample, trusted)
        val next = step.higher()
        val healthy = !congested && healthyPath(sample) && roomy(sample, budget, next)
        badRun = if (congested) badRun + 1 else 0
        goodRun = if (healthy) goodRun + 1 else 0
        when {
            badRun >= DOWN_SAMPLES -> stepDown(trusted, sample.atMillis)
            goodRun >= upHold && next != step && next.atOrBelow(ceiling()) -> stepUp(
                next,
                sample.atMillis,
                proven = budget != null && budget >= next.minBps * UP_MARGIN,
                available = sample.availableOutgoingBps,
            )
        }
    }

    private fun congested(sample: QualitySample, trusted: Int?): Boolean =
        pathFailing(sample) || (trusted != null && trusted < step.minBps)

    private fun pathFailing(sample: QualitySample): Boolean {
        val loss = sample.outgoingLoss
        val rtt = sample.roundTripMs
        return (loss != null && loss >= DOWN_LOSS) || (rtt != null && rtt >= DOWN_RTT_MS)
    }

    /** Loss known and low, and a round trip that is short or unknown. */
    private fun healthyPath(sample: QualitySample): Boolean {
        val loss = sample.outgoingLoss
        val rtt = sample.roundTripMs
        return loss != null && loss < UP_LOSS && (rtt == null || rtt < UP_RTT_MS)
    }

    /** Paused video sends nothing, so an estimate that only echoes the audio cannot grow: resuming is tried. */
    private fun roomy(sample: QualitySample, budget: Int?, next: VideoStep): Boolean =
        budget != null && (budget >= next.minBps * UP_MARGIN || (step == VideoStep.Paused && echo(sample)))

    private fun stepDown(budget: Int?, atMillis: Long) {
        val fitting = if (budget == null) step.lower() else fitting(budget)
        val lowered = lowest(lowest(fitting, step.lower()), ceilingOf(conditions))
        // Video pauses only for want of bandwidth, never for loss alone: the smallest rung survives loss.
        val starved = budget != null && budget < VideoStep.Tiny.minBps
        // A down-step never raises: video that is already paused stays paused until the up rule resumes it.
        val next = if (lowered == VideoStep.Paused && !starved && step != VideoStep.Paused) VideoStep.Tiny else lowered
        if (next != step) {
            val up = lastUpAt
            if (up != null && atMillis - up <= REVERSAL_WINDOW_MS) {
                // A failed resume of paused video backs off much further: on a link that cannot carry even the
                // smallest rung, each try costs audio some seconds of congestion (rule 16).
                // Only a resume that was a try backs off that far; one the estimate proved keeps the usual cap.
                val cap = if (next == VideoStep.Paused && triedResume) MAX_RESUME_HOLD_SECONDS else MAX_UP_HOLD_SECONDS
                upHold = minOf(upHold * 2, cap)
            }
            lastUpAt = null
            step = next
        }
        restartVideoRuns()
    }

    private fun stepUp(next: VideoStep, atMillis: Long, proven: Boolean, available: Int?) {
        triedResume = step == VideoStep.Paused && !proven
        step = next
        lastUpAt = atMillis
        warmUntil = atMillis + if (triedResume) resumeWarmupMs(next, available) else WARMUP_MS
        restartVideoRuns()
    }

    /**
     * ADR-123: how long a resume that was only tried (the estimate echoed the audio) gives the estimate to ramp up
     * before a low estimate may pause video again. libwebrtc raises its estimate by at most about [LIBRARY_RAMP] a
     * second without probing, so from an echo of the audio it needs this long to reach what [next] needs; with the
     * plain [WARMUP_MS] the chaos harness showed video never returning after an outage on a fast link (the estimate
     * could not climb in time, and each failed try doubled the wait). Loss or a long round trip still end the
     * warm-up at once, so a link too small for video still pauses within seconds (rule 16). O(1).
     */
    private fun resumeWarmupMs(next: VideoStep, available: Int?): Long {
        val have = available ?: return WARMUP_MS
        val need = startEstimateBps(next, conditions)
        if (have >= need) return WARMUP_MS
        if (have <= 0) return MAX_RESUME_WARMUP_MS
        val seconds = ceil(ln(need.toDouble() / have) / ln(LIBRARY_RAMP)).toLong()
        return ((seconds + RAMP_MARGIN_SECONDS) * MILLIS_PER_SECOND).coerceIn(WARMUP_MS, MAX_RESUME_WARMUP_MS)
    }

    /** An up-step that held through the reversal window proves the link: the hold returns to its base. */
    private fun settleUpHold(atMillis: Long) {
        val up = lastUpAt ?: return
        if (atMillis - up > REVERSAL_WINDOW_MS) {
            upHold = UP_HOLD_SECONDS
            lastUpAt = null
        }
    }

    private fun adaptAudio(sample: QualitySample) {
        val profile = conditions.audio
        val loss = sample.outgoingLoss
        val available = sample.availableOutgoingBps
        val struggling = (loss != null && loss >= DOWN_LOSS) || (available != null && available < profile.maxBps * 2)
        val healthy = !struggling && loss != null && loss < UP_LOSS && available != null
        audioBadRun = if (struggling) audioBadRun + 1 else 0
        audioGoodRun = if (healthy) audioGoodRun + 1 else 0
        if (audioBadRun >= DOWN_SAMPLES) {
            audioBps = profile.minBps
            audioBadRun = 0
        } else if (audioGoodRun >= AUDIO_UP_SECONDS) {
            audioBps = profile.maxBps
            audioGoodRun = 0
        }
    }

    /** The estimate is no more than the library allows above what is sent: it says nothing about the path. */
    private fun echo(sample: QualitySample): Boolean {
        val available = sample.availableOutgoingBps ?: return false
        val sent = sample.sentBps ?: return false
        return available <= sent * APP_LIMITED_FACTOR + APP_LIMITED_SLACK_BPS
    }

    /** What video may use: the estimate, less the audio profile's maximum, with headroom for retransmission. */
    private fun videoBudget(sample: QualitySample): Int? = sample.availableOutgoingBps?.let { available ->
        ((available - conditions.audio.maxBps).coerceAtLeast(0) * VIDEO_SHARE).toInt()
    }

    /** Video and audio adapt independently: a video step leaves the audio runs alone. */
    private fun restartVideoRuns() {
        badRun = 0
        goodRun = 0
    }

    private fun restartRuns() {
        restartVideoRuns()
        audioBadRun = 0
        audioGoodRun = 0
    }

    companion object {
        const val DOWN_SAMPLES = 2
        const val UP_HOLD_SECONDS = 10
        const val MAX_UP_HOLD_SECONDS = 120
        const val MAX_RESUME_HOLD_SECONDS = 480
        const val AUDIO_UP_SECONDS = 20
        const val REVERSAL_WINDOW_MS = 120_000L
        const val WARMUP_MS = 6_000L

        /**
         * ADR-123: the most a tried resume waits for the estimate to ramp. The ramp is libwebrtc's documented
         * multiplicative increase (about 8 percent a second, draft-ietf-rmcat-gcc-02 section 5.5) plus a margin.
         */
        const val MAX_RESUME_WARMUP_MS = 30_000L
        const val LIBRARY_RAMP = 1.08
        const val RAMP_MARGIN_SECONDS = 2L
        private const val MILLIS_PER_SECOND = 1_000L

        /** libwebrtc's estimate stays within about 1.5 times what is acknowledged plus 10 kbps (with slack). */
        const val APP_LIMITED_FACTOR = 1.6
        const val APP_LIMITED_SLACK_BPS = 15_000
        const val GAP_MS = 3_000L
        const val DOWN_LOSS = 0.05
        const val UP_LOSS = 0.02
        const val DOWN_RTT_MS = 600
        const val UP_RTT_MS = 300
        const val UP_MARGIN = 1.25
        const val VIDEO_SHARE = 0.9

        /** The smallest estimate whose video budget holds [step]'s minimum (one bit of margin for rounding). */
        fun startEstimateBps(step: VideoStep, conditions: QualityConditions): Int =
            ceil(step.minBps / VIDEO_SHARE).toInt() + 1 + conditions.audio.maxBps

        /** The highest rung allowed by [conditions] (CALL_QUALITY.md sections 4.2 to 4.4 and 5). */
        fun ceilingOf(conditions: QualityConditions): VideoStep {
            var ceiling = conditions.preset.ceiling(conditions.network)
            if (!conditions.hardwareVideo) ceiling = lowest(ceiling, VideoStep.Hd) // Never software for 1080p.
            ceiling = when (conditions.thermal) {
                Thermal.Normal -> ceiling
                Thermal.Moderate -> ceiling.lower()
                Thermal.Severe -> lowest(ceiling, VideoStep.Sd)
            }
            if (conditions.streaming) ceiling = lowest(ceiling, VideoStep.Sd)
            if (conditions.lowData) ceiling = lowest(ceiling, VideoStep.Tiny)
            return ceiling
        }

        /** The highest rung whose minimum fits [budget]; [VideoStep.Paused] when none does. */
        fun fitting(budget: Int): VideoStep =
            VideoStep.entries.firstOrNull { it != VideoStep.Paused && it.minBps <= budget } ?: VideoStep.Paused

        private fun lowest(a: VideoStep, b: VideoStep): VideoStep = if (a.ordinal >= b.ordinal) a else b
    }
}
