package nook.core.rtc.quality

/** What the phone itself reports, from the platform (app module): network kind, heat and battery. */
data class DeviceState(
    val network: NetworkKind = NetworkKind.Other,
    val thermal: Thermal = Thermal.Normal,
    /** Below 10 percent (CALL_QUALITY.md section 5): the call offers Data Saver; nothing changes by itself. */
    val batteryLow: Boolean = false,
)

/** The person's choices for this call (Quality Lab and the call screen). */
data class QualityChoices(
    val preset: VideoPreset = VideoPreset.Balanced,
    val audio: AudioProfile = AudioProfile.SpeechStandard,
    /** Low-data mode (FR-CALL-2) is the Data saver preset for video; audio is untouched. */
    val lowData: Boolean = false,
    /** This phone serves a film in Stream mode (CALL_QUALITY.md section 4.4, ADR-076). */
    val streaming: Boolean = false,
)

/** The live Quality Lab view (CALL_QUALITY.md section 6): on this phone only, never sent, never stored. */
data class QualityView(
    val samples: List<QualitySample> = emptyList(),
    val target: QualityTarget,
    val ceiling: VideoStep,
    val conditions: QualityConditions,
)

/**
 * One call's quality state: the stats reader, the adaptation and the last minute of samples. Driven by the session
 * on its single dispatcher, so it needs no locks. Each method returns the target to apply when it changed (null
 * otherwise), so senders are only reconfigured on decisions, never every second.
 *
 * O(1) per sample apart from [view], which copies the bounded ring (O(capacity)).
 */
class CallQuality(choices: QualityChoices, device: DeviceState, start: VideoStep = VideoStep.Hd) {
    private var choices = choices
    private var device = device
    private var localHardware = true
    private var sendingCodec: VideoCodec? = null

    /** Codecs the partner decodes in hardware (Caps); null until known, and unknown is never hardware. */
    private var partnerDecode: Set<VideoCodec>? = null
    private val reader = StatsReader()
    private val ring = QualityRing()
    private val controller = AdaptationController(conditions(), start)
    private var applied: QualityTarget? = null

    /** The target to apply when the connection opens; afterwards changes come from the other methods. */
    fun initial(): QualityTarget = controller.target().also { applied = it }

    /**
     * What a film streamed during this call may use, in bits per second (ADR-076, rule 16): 80 percent of the
     * congestion controller's estimate left after the media actually sent, between [MIN_BULK_BPS] and [MAX_BULK_BPS].
     * The floor applies when this phone's packets are being lost (over 5 percent) or the round trip passes 500 ms, so
     * the film backs off first, before audio suffers. [START_BULK_BPS] until the first estimate.
     */
    var bulkBudgetBps: Long = START_BULK_BPS
        private set

    fun onReport(atMillis: Long, report: Map<String, StatEntry>): QualityTarget? {
        val sample = reader.read(atMillis, report)
        ring.add(sample)
        bulkBudgetBps = bulkBudget(sample)
        sample.hardwareEncoder?.let { localHardware = it }
        sample.videoCodec?.let(VideoCodec::ofName)?.let { sendingCodec = it }
        // A new cap (a software encoder, another codec) must reach the sender even when the sample changes nothing.
        val capped = reconsider()
        return changed(controller.onSample(sample)) ?: capped
    }

    fun onChoices(next: QualityChoices): QualityTarget? {
        choices = next
        return reconsider()
    }

    fun onDevice(next: DeviceState): QualityTarget? {
        device = next
        return reconsider()
    }

    /** The partner's capabilities arrived (Caps, section 3.3 of PROTOCOL.md). */
    fun onPartnerVideo(decode: Set<VideoCodec>): QualityTarget? {
        partnerDecode = decode
        return reconsider()
    }

    /** Repeating the same conditions restarts nothing (protocol review L4): only a change reaches the controller. */
    private fun reconsider(): QualityTarget? {
        val next = conditions()
        if (next == controller.conditions) return null
        return changed(controller.update(next))
    }

    /**
     * 1080p only when this phone encodes and the partner decodes the codec in use in hardware (section 4.2): the
     * partner's side counts too (protocol review L3), and a codec without a capability bit (VP8) is never assumed.
     */
    private fun hardwareVideo(): Boolean {
        val codec = sendingCodec
        return localHardware && codec != null && partnerDecode?.contains(codec) == true
    }

    /** The last target was refused by the library: the next sample applies it again. */
    fun retry() {
        applied = null
    }

    fun view(): QualityView = QualityView(ring.snapshot(), controller.target(), controller.ceiling(), conditions())

    private fun conditions() = QualityConditions(
        preset = if (choices.lowData) VideoPreset.DataSaver else choices.preset,
        audio = choices.audio,
        network = device.network,
        thermal = device.thermal,
        batteryLow = device.batteryLow,
        hardwareVideo = hardwareVideo(),
        lowData = choices.lowData,
        streaming = choices.streaming,
    )

    private fun bulkBudget(sample: QualitySample): Long {
        val troubled = (sample.outgoingLoss ?: 0.0) > BULK_LOSS_LIMIT || (sample.roundTripMs ?: 0) > BULK_RTT_LIMIT_MS
        if (troubled) return MIN_BULK_BPS
        val available = sample.availableOutgoingBps ?: return bulkBudgetBps
        val media = (sample.sentBps ?: 0).toLong()
        return ((available - media) * BULK_SHARE_PERCENT / PERCENT).coerceIn(MIN_BULK_BPS, MAX_BULK_BPS)
    }

    private fun changed(target: QualityTarget): QualityTarget? =
        if (target == applied) null else target.also { applied = it }

    companion object {
        const val MIN_BULK_BPS = 256_000L
        const val START_BULK_BPS = 2_000_000L
        const val MAX_BULK_BPS = 12_000_000L
        private const val BULK_SHARE_PERCENT = 80L
        private const val PERCENT = 100L
        private const val BULK_LOSS_LIMIT = 0.05
        private const val BULK_RTT_LIMIT_MS = 500
    }
}
