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
    private var hardwareVideo = true
    private val reader = StatsReader()
    private val ring = QualityRing()
    private val controller = AdaptationController(conditions(), start)
    private var applied: QualityTarget? = null

    /** The target to apply when the connection opens; afterwards changes come from the other methods. */
    fun initial(): QualityTarget = controller.target().also { applied = it }

    fun onReport(atMillis: Long, report: Map<String, StatEntry>): QualityTarget? {
        val sample = reader.read(atMillis, report)
        ring.add(sample)
        val hardware = sample.hardwareEncoder
        if (hardware != null && hardware != hardwareVideo) {
            hardwareVideo = hardware
            controller.update(conditions())
        }
        return changed(controller.onSample(sample))
    }

    fun onChoices(next: QualityChoices): QualityTarget? {
        choices = next
        return changed(controller.update(conditions()))
    }

    fun onDevice(next: DeviceState): QualityTarget? {
        device = next
        return changed(controller.update(conditions()))
    }

    fun view(): QualityView = QualityView(ring.snapshot(), controller.target(), controller.ceiling(), conditions())

    private fun conditions() = QualityConditions(
        preset = if (choices.lowData) VideoPreset.DataSaver else choices.preset,
        audio = choices.audio,
        network = device.network,
        thermal = device.thermal,
        batteryLow = device.batteryLow,
        hardwareVideo = hardwareVideo,
    )

    private fun changed(target: QualityTarget): QualityTarget? =
        if (target == applied) null else target.also { applied = it }
}
