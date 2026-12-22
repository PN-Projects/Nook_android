package nook.core.rtc.quality

import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptationControllerTest {
    private var now = 0L

    /** One second of statistics: [mbps] of estimated uplink, [loss] of this phone's packets lost. */
    private fun second(mbps: Double? = 10.0, loss: Double? = 0.0, rtt: Int? = 50): QualitySample {
        now += 1_000
        return QualitySample(
            atMillis = now,
            availableOutgoingBps = mbps?.let { (it * 1_000_000).toInt() },
            outgoingLoss = loss,
            roundTripMs = rtt,
        )
    }

    private fun AdaptationController.run(seconds: Int, mbps: Double? = 10.0, loss: Double? = 0.0): QualityTarget {
        var target = target()
        repeat(seconds) { target = onSample(second(mbps, loss)) }
        return target
    }

    private val wifi = QualityConditions(network = NetworkKind.Wifi)

    @Test
    fun ceilingsFollowPresetNetworkCodecHeatAndStreaming() {
        assertEquals(VideoStep.Fhd, AdaptationController.ceilingOf(wifi))
        assertEquals(VideoStep.Hd, AdaptationController.ceilingOf(QualityConditions(network = NetworkKind.Cellular)))
        assertEquals(VideoStep.Sd, AdaptationController.ceilingOf(wifi.copy(preset = VideoPreset.DataSaver)))
        assertEquals(VideoStep.Fhd, AdaptationController.ceilingOf(QualityConditions(preset = VideoPreset.MaxQuality)))
        assertEquals(VideoStep.Hd, AdaptationController.ceilingOf(wifi.copy(hardwareVideo = false)))
        assertEquals(VideoStep.Hd, AdaptationController.ceilingOf(wifi.copy(thermal = Thermal.Moderate)))
        assertEquals(VideoStep.Sd, AdaptationController.ceilingOf(wifi.copy(thermal = Thermal.Severe)))
        assertEquals(VideoStep.Sd, AdaptationController.ceilingOf(wifi.copy(streaming = true)))
        assertEquals(
            VideoStep.SdLow,
            AdaptationController.ceilingOf(wifi.copy(preset = VideoPreset.DataSaver, thermal = Thermal.Moderate)),
        )
    }

    @Test
    fun aGoodLinkClimbsOneRungPerHoldToTheCeiling() {
        val controller = AdaptationController(wifi)
        assertEquals(VideoStep.Hd, controller.target().videoStep)
        assertEquals(VideoStep.Hd, controller.run(AdaptationController.UP_HOLD_SECONDS - 1).videoStep)
        assertEquals(VideoStep.Fhd, controller.run(1).videoStep)
        assertEquals(VideoStep.Fhd, controller.run(300).videoStep)
    }

    @Test
    fun theStartingRungNeverExceedsTheCeiling() {
        val controller = AdaptationController(wifi.copy(preset = VideoPreset.DataSaver), start = VideoStep.Fhd)
        assertEquals(VideoStep.Sd, controller.target().videoStep)
        assertEquals(VideoStep.Sd, controller.run(300).videoStep)
    }

    @Test
    fun aCollapseDropsStraightToTheRungThatFitsAfterTwoSeconds() {
        val controller = AdaptationController(wifi)
        assertEquals(VideoStep.Hd, controller.run(1, mbps = 0.7).videoStep) // One bad second is noise.
        // 0.7 Mbps less 40 kbps audio, at 90 percent, is about 0.59 Mbps: the 640 by 360 at 30 rung.
        assertEquals(VideoStep.Sd, controller.run(1, mbps = 0.7).videoStep)
    }

    @Test
    fun lossLowersOneRungAtATimeButNeverPausesVideo() {
        val controller = AdaptationController(wifi)
        var target = controller.run(2, loss = 0.3)
        assertEquals(VideoStep.Qhd, target.videoStep)
        target = controller.run(60, loss = 0.3)
        assertEquals(VideoStep.Tiny, target.videoStep)
    }

    @Test
    fun videoPausesOnlyWhenNotEvenTheSmallestRungFitsAndResumesWithMargin() {
        val controller = AdaptationController(wifi)
        assertEquals(VideoStep.Paused, controller.run(2, mbps = 0.1).videoStep)
        // 0.18 Mbps leaves about 0.13 for video: above the smallest rung's 0.12 but under its 25 percent margin.
        assertEquals(VideoStep.Paused, controller.run(60, mbps = 0.18).videoStep)
        assertEquals(VideoStep.Tiny, controller.run(AdaptationController.UP_HOLD_SECONDS, mbps = 0.3).videoStep)
    }

    @Test
    fun lossWhilePausedNeverResumesVideo() {
        val controller = AdaptationController(wifi)
        controller.run(2, mbps = 0.1)
        assertEquals(VideoStep.Paused, controller.run(30, mbps = null, loss = 0.3).videoStep)
        assertEquals(VideoStep.Paused, controller.run(30, mbps = 0.18, loss = 0.3).videoStep)
    }

    @Test
    fun unknownMetricsNeverMoveAnything() {
        val controller = AdaptationController(wifi)
        assertEquals(QualityTarget(VideoStep.Hd, AudioProfile.SpeechStandard.minBps), controller.run(300, null, null))
    }

    @Test
    fun aGapRestartsTheRuns() {
        val controller = AdaptationController(wifi)
        controller.run(AdaptationController.UP_HOLD_SECONDS - 1)
        now += AdaptationController.GAP_MS
        assertEquals(VideoStep.Hd, controller.run(1).videoStep)
        assertEquals(VideoStep.Fhd, controller.run(AdaptationController.UP_HOLD_SECONDS - 1).videoStep)
    }

    @Test
    fun samplesOutOfOrderAreIgnored() {
        val controller = AdaptationController(wifi)
        controller.onSample(second(mbps = 0.1))
        now -= 2_000
        controller.onSample(second(mbps = 0.1)) // Older than the last one: dropped.
        assertEquals(VideoStep.Hd, controller.target().videoStep)
    }

    @Test
    fun anUpStepUndoneQuicklyDoublesTheNextHold() {
        val controller = AdaptationController(wifi)
        controller.run(AdaptationController.UP_HOLD_SECONDS) // Up to 1080p.
        controller.run(2, mbps = 2.0) // Reversed at once: back to 720p.
        assertEquals(VideoStep.Hd, controller.target().videoStep)
        assertEquals(VideoStep.Hd, controller.run(2 * AdaptationController.UP_HOLD_SECONDS - 1).videoStep)
        assertEquals(VideoStep.Fhd, controller.run(1).videoStep)
    }

    @Test
    fun anUpStepThatHoldsResetsTheHold() {
        val controller = AdaptationController(wifi)
        controller.run(AdaptationController.UP_HOLD_SECONDS)
        controller.run(2, mbps = 2.0) // Doubled hold.
        controller.run(2 * AdaptationController.UP_HOLD_SECONDS) // Up again, and it holds past the window.
        controller.run((AdaptationController.REVERSAL_WINDOW_MS / 1_000).toInt() + 1)
        controller.run(2, mbps = 2.0) // A later drop: not a quick reversal.
        assertEquals(VideoStep.Hd, controller.target().videoStep)
        assertEquals(VideoStep.Fhd, controller.run(AdaptationController.UP_HOLD_SECONDS).videoStep)
    }

    @Test
    fun aLowerCeilingAppliesAtOnceAndARaisedOneWaitsForTheNetwork() {
        val controller = AdaptationController(wifi)
        controller.run(AdaptationController.UP_HOLD_SECONDS)
        assertEquals(VideoStep.Sd, controller.update(wifi.copy(thermal = Thermal.Severe)).videoStep)
        assertEquals(VideoStep.Sd, controller.update(wifi).videoStep)
        assertEquals(VideoStep.Qhd, controller.run(AdaptationController.UP_HOLD_SECONDS).videoStep)
    }

    @Test
    fun audioEscalatesAfterTwentyHealthySecondsAndDropsAtOnceOnLoss() {
        val controller = AdaptationController(wifi)
        val profile = AudioProfile.SpeechStandard
        assertEquals(profile.minBps, controller.run(AdaptationController.AUDIO_UP_SECONDS - 1).audioBps)
        assertEquals(profile.maxBps, controller.run(1).audioBps)
        assertEquals(profile.maxBps, controller.run(1, loss = 0.1).audioBps)
        assertEquals(profile.minBps, controller.run(1, loss = 0.1).audioBps)
    }

    @Test
    fun audioStaysInItsProfileAndAChangedProfileRestartsAtItsMinimum() {
        val controller = AdaptationController(wifi)
        controller.run(60)
        val target = controller.update(wifi.copy(audio = AudioProfile.HighFidelity))
        assertEquals(AudioProfile.HighFidelity.minBps, target.audioBps)
        assertEquals(AudioProfile.HighFidelity.maxBps, controller.run(60).audioBps)
    }

    @Test
    fun audioIsBudgetedBeforeVideo() {
        // 1.6 Mbps: 720p's 1.5 Mbps minimum fits only if audio is ignored, so video must not take it.
        val controller = AdaptationController(wifi.copy(audio = AudioProfile.HighFidelity))
        assertEquals(VideoStep.Qhd, controller.run(2, mbps = 1.6).videoStep)
    }

    @Test
    fun anyNetworkNeverOscillatesFasterThanTheHolds() {
        val random = Random(SEED)
        repeat(RUNS) {
            val controller = AdaptationController(wifi)
            var lastChange = Long.MIN_VALUE / 2
            var step = controller.target().videoStep
            var mbps = random.nextDouble(0.05, 8.0)
            repeat(SECONDS) {
                if (random.nextInt(10) == 0) mbps = random.nextDouble(0.05, 8.0) // A new network, now and then.
                val loss = if (random.nextInt(5) == 0) random.nextDouble(0.0, 0.4) else random.nextDouble(0.0, 0.01)
                val target = controller.onSample(second(mbps * random.nextDouble(0.8, 1.2), loss))
                val ceiling = controller.ceiling()
                assertTrue(target.videoStep.atOrBelow(ceiling))
                assertTrue(target.audioBps in AudioProfile.SpeechStandard.minBps..AudioProfile.SpeechStandard.maxBps)
                if (target.videoStep != step) {
                    val gap = now - lastChange
                    val minimum = if (target.videoStep.atOrBelow(step)) {
                        AdaptationController.DOWN_SAMPLES
                    } else {
                        AdaptationController.UP_HOLD_SECONDS
                    }
                    assertTrue("changed after ${gap}ms", gap >= minimum * 1_000L)
                    lastChange = now
                    step = target.videoStep
                }
            }
        }
    }

    @Test
    fun aSteadyNetworkSettlesAndStays() {
        val random = Random(SEED)
        repeat(RUNS) {
            val mbps = random.nextDouble(0.05, 8.0)
            val controller = AdaptationController(wifi)
            controller.run(600, mbps = mbps)
            val settled = controller.target()
            assertEquals(settled, controller.run(600, mbps = mbps))
        }
    }

    private companion object {
        const val SEED = 63
        const val RUNS = 200
        const val SECONDS = 900
    }
}
