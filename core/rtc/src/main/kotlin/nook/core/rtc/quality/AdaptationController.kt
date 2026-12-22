package nook.core.rtc.quality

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
 *   [MAX_UP_HOLD_SECONDS]) and one that holds resets it, so a link on the edge settles instead of oscillating.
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

    fun target(): QualityTarget = QualityTarget(step, audioBps)

    /** The highest rung allowed now, whatever the network does. */
    fun ceiling(): VideoStep = ceilingOf(conditions)

    /** New conditions take effect at once; lowering the ceiling lowers the rung, raising it waits for the network. */
    fun update(next: QualityConditions): QualityTarget {
        val audioChanged = next.audio != conditions.audio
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
        settleUpHold(sample.atMillis)
        adaptVideo(sample)
        adaptAudio(sample)
        return target()
    }

    private fun adaptVideo(sample: QualitySample) {
        val budget = videoBudget(sample)
        val loss = sample.outgoingLoss
        val rtt = sample.roundTripMs
        val congested = (loss != null && loss >= DOWN_LOSS) ||
            (budget != null && budget < step.minBps) ||
            (rtt != null && rtt >= DOWN_RTT_MS)
        val next = step.higher()
        val healthy = !congested && loss != null && loss < UP_LOSS && budget != null &&
            budget >= next.minBps * UP_MARGIN && (rtt == null || rtt < UP_RTT_MS)
        badRun = if (congested) badRun + 1 else 0
        goodRun = if (healthy) goodRun + 1 else 0
        when {
            badRun >= DOWN_SAMPLES -> stepDown(budget, sample.atMillis)
            goodRun >= upHold && next != step && next.atOrBelow(ceiling()) -> stepUp(next, sample.atMillis)
        }
    }

    private fun stepDown(budget: Int?, atMillis: Long) {
        val fitting = if (budget == null) step.lower() else fitting(budget)
        val lowered = lowest(lowest(fitting, step.lower()), ceilingOf(conditions))
        // Video pauses only for want of bandwidth, never for loss alone: the smallest rung survives loss.
        val starved = budget != null && budget < VideoStep.Tiny.minBps
        // A down-step never raises: video that is already paused stays paused until the up rule resumes it.
        val next = if (lowered == VideoStep.Paused && !starved && step != VideoStep.Paused) VideoStep.Tiny else lowered
        if (next != step) {
            val up = lastUpAt
            if (up != null && atMillis - up <= REVERSAL_WINDOW_MS) upHold = minOf(upHold * 2, MAX_UP_HOLD_SECONDS)
            lastUpAt = null
            step = next
        }
        restartVideoRuns()
    }

    private fun stepUp(next: VideoStep, atMillis: Long) {
        step = next
        lastUpAt = atMillis
        restartVideoRuns()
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
        const val AUDIO_UP_SECONDS = 20
        const val REVERSAL_WINDOW_MS = 30_000L
        const val GAP_MS = 3_000L
        const val DOWN_LOSS = 0.05
        const val UP_LOSS = 0.02
        const val DOWN_RTT_MS = 600
        const val UP_RTT_MS = 300
        const val UP_MARGIN = 1.25
        const val VIDEO_SHARE = 0.9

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
            return ceiling
        }

        /** The highest rung whose minimum fits [budget]; [VideoStep.Paused] when none does. */
        fun fitting(budget: Int): VideoStep =
            VideoStep.entries.firstOrNull { it != VideoStep.Paused && it.minBps <= budget } ?: VideoStep.Paused

        private fun lowest(a: VideoStep, b: VideoStep): VideoStep = if (a.ordinal >= b.ordinal) a else b
    }
}
