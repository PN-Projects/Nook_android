package nook.core.rtc.quality

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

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
    fun theStartEstimateFitsItsRungOnWifiOnly() {
        // Protocol review 2: an estimate at the seed must hold the rung, or the call steps down right after warm-up.
        for (audio in AudioProfile.entries) {
            val conditions = wifi.copy(audio = audio)
            for (step in VideoStep.entries.filter { it != VideoStep.Paused }) {
                val seed = AdaptationController.startEstimateBps(step, conditions)
                val budget = ((seed - audio.maxBps) * AdaptationController.VIDEO_SHARE).toInt()
                assertTrue("$step $audio: $budget", budget >= step.minBps)
            }
        }
        val start = AdaptationController(wifi).target()
        assertEquals(AdaptationController.startEstimateBps(start.videoStep, wifi), start.startEstimateBps)
        assertEquals(null, AdaptationController(wifi.copy(network = NetworkKind.Cellular)).target().startEstimateBps)
        assertEquals(null, AdaptationController(wifi.copy(network = NetworkKind.Other)).target().startEstimateBps)
    }

    /** Past the start-up warm-up: one unknown second, then the warm-up's length of silence. */
    private fun AdaptationController.warm(): AdaptationController = apply {
        onSample(second(null, null, null))
        now += AdaptationController.WARMUP_MS
    }

    private val warmupSeconds = (AdaptationController.WARMUP_MS / 1_000).toInt()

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
        val controller = AdaptationController(wifi).warm()
        assertEquals(VideoStep.Hd, controller.run(1, mbps = 0.7).videoStep) // One bad second is noise.
        // 0.7 Mbps less 40 kbps audio, at 90 percent, is about 0.59 Mbps: the 640 by 360 at 30 rung.
        assertEquals(VideoStep.Sd, controller.run(1, mbps = 0.7).videoStep)
    }

    @Test
    fun aLowEstimateWhileItRampsUpLowersNothingButLossDoes() {
        val controller = AdaptationController(wifi)
        assertEquals(VideoStep.Hd, controller.run(warmupSeconds, mbps = 0.3).videoStep) // Seconds 1 to 6.
        assertEquals(VideoStep.Tiny, controller.run(2, mbps = 0.3).videoStep) // Trusted now: straight down.
        val fresh = AdaptationController(wifi)
        assertEquals(VideoStep.Qhd, fresh.run(2, mbps = 10.0, loss = 0.3).videoStep) // Loss: one rung, at once.
        // Loss also ends the warm-up: the link has shown itself, so a low estimate counts straight away.
        val lossy = AdaptationController(wifi)
        assertEquals(VideoStep.Tiny, lossy.run(2, mbps = 0.3, loss = 0.3).videoStep)
    }

    @Test
    fun anUpStepIsGivenTheWarmUpToProveItself() {
        val controller = AdaptationController(wifi).warm()
        controller.run(AdaptationController.UP_HOLD_SECONDS) // Up to 1080p.
        assertEquals(VideoStep.Fhd, controller.run(warmupSeconds - 1, mbps = 2.0).videoStep)
        assertEquals(VideoStep.Hd, controller.run(2, mbps = 2.0).videoStep)
    }

    @Test
    fun theEncoderLimitLeavesRoomToProveTheNextRung() {
        val controller = AdaptationController(wifi)
        assertEquals((VideoStep.Fhd.minBps * AdaptationController.UP_MARGIN).toInt(), controller.target().videoMaxBps)
        controller.run(AdaptationController.UP_HOLD_SECONDS)
        assertEquals(VideoStep.Fhd.maxBps, controller.target().videoMaxBps) // At the ceiling: nothing to prove.
        val capped = AdaptationController(wifi.copy(lowData = true))
        val tiny = QualityTarget(VideoStep.Tiny, AudioProfile.SpeechStandard.minBps)
        // Low data on Wi-Fi: the start estimate is the smallest rung's, below the library's default.
        assertEquals(tiny, capped.target().copy(startEstimateBps = null))
        val tinyStart = AdaptationController.startEstimateBps(VideoStep.Tiny, capped.conditions)
        assertEquals(tinyStart, capped.target().startEstimateBps)
    }

    @Test
    fun pausedVideoIsTriedAgainWhenTheEstimateOnlyEchoesTheAudio() {
        val controller = AdaptationController(wifi).warm()
        controller.run(2, mbps = 0.1)
        assertEquals(VideoStep.Paused, controller.target().videoStep)
        // 70 kbps estimated while 40 kbps of audio is sent: libwebrtc could not say more, so video is tried.
        var target = controller.target()
        repeat(AdaptationController.UP_HOLD_SECONDS) {
            target = controller.onSample(second(mbps = 0.07).copy(sentBps = 40_000))
        }
        assertEquals(VideoStep.Tiny, target.videoStep)
        // An estimate well above what is sent is a real measure: then it must leave room for the rung.
        val measured = AdaptationController(wifi).warm()
        measured.run(2, mbps = 0.1)
        repeat(60) { target = measured.onSample(second(mbps = 0.18).copy(sentBps = 40_000)) }
        assertEquals(VideoStep.Paused, target.videoStep)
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
        val controller = AdaptationController(wifi).warm()
        assertEquals(VideoStep.Paused, controller.run(2, mbps = 0.1).videoStep)
        // 0.18 Mbps leaves about 0.13 for video: above the smallest rung's 0.12 but under its 25 percent margin.
        assertEquals(VideoStep.Paused, controller.run(60, mbps = 0.18).videoStep)
        assertEquals(VideoStep.Tiny, controller.run(AdaptationController.UP_HOLD_SECONDS, mbps = 0.3).videoStep)
    }

    @Test
    fun lossWhilePausedNeverResumesVideo() {
        val controller = AdaptationController(wifi).warm()
        controller.run(2, mbps = 0.1)
        assertEquals(VideoStep.Paused, controller.run(30, mbps = null, loss = 0.3).videoStep)
        assertEquals(VideoStep.Paused, controller.run(30, mbps = 0.18, loss = 0.3).videoStep)
    }

    @Test
    fun unknownMetricsNeverMoveAnything() {
        val controller = AdaptationController(wifi)
        val start = controller.target()
        assertEquals(VideoStep.Hd, start.videoStep)
        assertEquals(start, controller.run(300, null, null))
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
        controller.run(warmupSeconds + 1, mbps = 2.0) // Reversed as soon as the warm-up ends: back to 720p.
        assertEquals(VideoStep.Hd, controller.target().videoStep)
        assertEquals(VideoStep.Hd, controller.run(2 * AdaptationController.UP_HOLD_SECONDS - 1).videoStep)
        assertEquals(VideoStep.Fhd, controller.run(1).videoStep)
    }

    @Test
    fun anUpStepThatHoldsResetsTheHold() {
        val controller = AdaptationController(wifi)
        controller.run(AdaptationController.UP_HOLD_SECONDS)
        controller.run(warmupSeconds + 1, mbps = 2.0) // Doubled hold.
        controller.run(2 * AdaptationController.UP_HOLD_SECONDS) // Up again, and it holds past the window.
        controller.run((AdaptationController.REVERSAL_WINDOW_MS / 1_000).toInt() + 1)
        controller.run(2, mbps = 2.0) // A later drop: not a quick reversal (and long past the warm-up).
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
        val controller = AdaptationController(wifi.copy(audio = AudioProfile.HighFidelity)).warm()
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

    /** Protocol review M5: a link that fails a while after each up-step must not keep the hold short. */
    @Test
    fun aLinkThatFailsLateAfterAnUpStepStillDoublesTheHold() {
        val controller = AdaptationController(wifi).warm()
        controller.run(AdaptationController.UP_HOLD_SECONDS) // Up to 1080p.
        controller.run(35) // Holds 35 s: past the old 30 s window, inside the new one.
        assertEquals(VideoStep.Hd, controller.run(2, mbps = 2.0).videoStep)
        assertEquals(VideoStep.Hd, controller.run(2 * AdaptationController.UP_HOLD_SECONDS - 1).videoStep)
        assertEquals(VideoStep.Fhd, controller.run(1).videoStep)
    }

    /**
     * Protocol re-review 5: a 65 kbps link that cannot carry even 180p. Each resume overloads it (loss), the loss
     * ends the warm-up at once, video pauses again within seconds, and the tries back off to minutes apart.
     */
    @Test
    fun aLinkTooSmallForVideoIsTriedRarelyAndBriefly() {
        val controller = AdaptationController(wifi).warm()
        var target = controller.target()
        var tries = 0
        var videoSeconds = 0
        repeat(3_600) {
            val sending = target.videoStep != VideoStep.Paused
            if (sending) videoSeconds++
            val sample = second(mbps = 0.065, loss = if (sending) 0.2 else 0.0).copy(sentBps = 40_000)
            val next = controller.onSample(sample)
            if (target.videoStep == VideoStep.Paused && next.videoStep != VideoStep.Paused) tries++
            target = next
        }
        assertTrue("tries in an hour: $tries", tries <= 12)
        assertTrue("seconds of video in an hour: $videoSeconds", videoSeconds <= tries * 4)
    }

    /** Protocol re-review: a resume the estimate proved keeps the usual 120 s cap, however often it fails. */
    @Test
    fun aProvenResumeNeverWaitsLongerThanTheUsualCap() {
        val controller = AdaptationController(wifi).warm()
        controller.run(2, mbps = 0.1) // Paused.
        repeat(6) {
            var waited = 0
            while (controller.target().videoStep == VideoStep.Paused) {
                controller.run(1, mbps = 0.3) // 0.3 Mbps leaves room for 180p: a proven resume.
                waited++
                assertTrue("waited $waited s", waited <= AdaptationController.MAX_UP_HOLD_SECONDS + 1)
            }
            controller.run(warmupSeconds + 2, mbps = 0.1) // It fails as soon as the warm-up ends.
            assertEquals(VideoStep.Paused, controller.target().videoStep)
        }
    }

    @Test
    fun anotherNetworkForgetsTheLongHold() {
        val controller = AdaptationController(wifi).warm()
        controller.run(AdaptationController.UP_HOLD_SECONDS) // Up to 1080p.
        controller.run(warmupSeconds + 1, mbps = 2.0) // Reversed: the next hold is doubled.
        controller.update(wifi.copy(network = NetworkKind.Cellular))
        controller.update(wifi)
        assertEquals(VideoStep.Fhd, controller.run(AdaptationController.UP_HOLD_SECONDS).videoStep)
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
