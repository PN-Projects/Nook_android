package nook.core.rtc.quality

import kotlinx.coroutines.flow.StateFlow
import nook.core.rtc.CallView
import nook.core.rtc.PathKind

/**
 * What the Quality Lab (feature:qualitylab) may read and change about the current call, so it needs no other
 * feature. Implemented by the room connection; memory only.
 */
interface QualityControls {
    val call: StateFlow<CallView>
    val quality: StateFlow<QualityView?>

    fun setPreset(preset: VideoPreset)

    fun setAudioProfile(profile: AudioProfile)

    fun setLowData(on: Boolean)
}

/** A plain-language verdict on the link (CALL_QUALITY.md section 6, "Test our connection"). */
enum class Verdict { Excellent, Good, Fair, Poor, Unknown }

/** The test's result: the verdict, the settings it recommends and the medians it was judged on. */
data class ConnectionReport(
    val verdict: Verdict,
    val preset: VideoPreset,
    val audio: AudioProfile,
    val uplinkBps: Int?,
    val roundTripMs: Int?,
    val loss: Double?,
    val jitterMs: Int?,
    val relayed: Boolean,
)

/**
 * "Test our connection" (FR-QUAL-7): judges [DURATION_MS] of the live call's statistics: the congestion
 * controller's uplink estimate, round-trip time, loss in the worse direction and jitter. The thresholds are the
 * section 1 targets: 1080p needs about 4 Mbps, 720p about 1.8 Mbps; audio stays clear under a few percent loss.
 *
 * ADR-063: this reads the call's own statistics instead of sending a separate probe burst on the data channel, so
 * the test adds no traffic and no new message type; it needs a call in progress.
 *
 * Pure; O(n log n) in the samples (medians), n bounded by the ring.
 */
object ConnectionTest {
    const val DURATION_MS = 10_000L
    private const val MIN_SAMPLES = 5
    private const val EXCELLENT_BPS = 4_000_000
    private const val GOOD_BPS = 1_800_000
    private const val FAIR_BPS = 500_000
    private const val EXCELLENT_RTT_MS = 150
    private const val GOOD_RTT_MS = 250
    private const val FAIR_RTT_MS = 400
    private const val EXCELLENT_LOSS = 0.01
    private const val GOOD_LOSS = 0.03
    private const val FAIR_LOSS = 0.08

    /** The samples of the test window: those taken after [startMillis], within [DURATION_MS]. */
    fun window(samples: List<QualitySample>, startMillis: Long): List<QualitySample> =
        samples.filter { it.atMillis > startMillis && it.atMillis <= startMillis + DURATION_MS }

    fun judge(samples: List<QualitySample>): ConnectionReport {
        val uplink = median(samples.mapNotNull { it.availableOutgoingBps?.toDouble() })?.toInt()
        val rtt = median(samples.mapNotNull { it.roundTripMs?.toDouble() })?.toInt()
        val jitter = median(samples.mapNotNull { it.jitterMs?.toDouble() })?.toInt()
        val outgoing = samples.mapNotNull { it.outgoingLoss }.average().takeIf { !it.isNaN() }
        val incoming = samples.mapNotNull { it.incomingLoss }.average().takeIf { !it.isNaN() }
        val loss = listOfNotNull(outgoing, incoming).maxOrNull()
        val relayed = samples.any { it.path == PathKind.Relayed }
        // Unknown is never good (protocol review M4): every measure must be known before anything is judged.
        val known = samples.count { it.availableOutgoingBps != null } >= MIN_SAMPLES
        val verdict = when {
            !known || uplink == null || rtt == null || loss == null -> Verdict.Unknown
            meets(uplink, rtt, loss, EXCELLENT_BPS, EXCELLENT_RTT_MS, EXCELLENT_LOSS) -> Verdict.Excellent
            meets(uplink, rtt, loss, GOOD_BPS, GOOD_RTT_MS, GOOD_LOSS) -> Verdict.Good
            meets(uplink, rtt, loss, FAIR_BPS, FAIR_RTT_MS, FAIR_LOSS) -> Verdict.Fair
            else -> Verdict.Poor
        }
        val starved = (uplink != null && uplink < FAIR_BPS) || (loss != null && loss >= FAIR_LOSS)
        val (preset, audio) = when (verdict) {
            Verdict.Excellent -> VideoPreset.MaxQuality to AudioProfile.SpeechHd
            Verdict.Good, Verdict.Unknown -> VideoPreset.Balanced to AudioProfile.SpeechStandard
            Verdict.Fair -> VideoPreset.Balanced to AudioProfile.SpeechStandard
            // A slow or lossy link gets the small voice profile; a link that is only far away keeps clear speech,
            // because fewer bits do not shorten the round trip (protocol review M4).
            Verdict.Poor ->
                VideoPreset.DataSaver to if (starved) AudioProfile.DataSaver else AudioProfile.SpeechStandard
        }
        return ConnectionReport(verdict, preset, audio, uplink, rtt, loss, jitter, relayed)
    }

    // Each threshold is one of the section 1 targets; grouping them would hide which is which.
    @Suppress("LongParameterList")
    private fun meets(bps: Int, rtt: Int, loss: Double, minBps: Int, maxRtt: Int, maxLoss: Double): Boolean =
        bps >= minBps && rtt < maxRtt && loss < maxLoss

    private fun median(values: List<Double>): Double? {
        if (values.isEmpty()) return null
        val sorted = values.sorted()
        val middle = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[middle] else (sorted[middle - 1] + sorted[middle]) / 2
    }
}
