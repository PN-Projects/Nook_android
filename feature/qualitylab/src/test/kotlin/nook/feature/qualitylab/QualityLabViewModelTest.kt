package nook.feature.qualitylab

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import nook.core.rtc.CallView
import nook.core.rtc.quality.AudioProfile
import nook.core.rtc.quality.QualityConditions
import nook.core.rtc.quality.QualityControls
import nook.core.rtc.quality.QualitySample
import nook.core.rtc.quality.QualityTarget
import nook.core.rtc.quality.QualityView
import nook.core.rtc.quality.Verdict
import nook.core.rtc.quality.VideoPreset
import nook.core.rtc.quality.VideoStep
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class QualityLabViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    private class Controls : QualityControls {
        override val call = MutableStateFlow(CallView())
        override val quality = MutableStateFlow<QualityView?>(null)
        val presets = ArrayList<VideoPreset>()
        val profiles = ArrayList<AudioProfile>()
        val lowData = ArrayList<Boolean>()

        override fun setPreset(preset: VideoPreset) {
            presets += preset
        }

        override fun setAudioProfile(profile: AudioProfile) {
            profiles += profile
        }

        override fun setLowData(on: Boolean) {
            lowData += on
        }

        fun samples(seconds: IntRange, mbps: Double) {
            quality.value = QualityView(
                samples = seconds.map {
                    QualitySample(
                        atMillis = it * 1_000L,
                        availableOutgoingBps = (mbps * 1_000_000).toInt(),
                        roundTripMs = 40,
                        outgoingLoss = 0.0,
                    )
                },
                target = QualityTarget(VideoStep.Hd, AudioProfile.SpeechStandard.minBps),
                ceiling = VideoStep.Fhd,
                conditions = QualityConditions(),
            )
        }
    }

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun theTestJudgesTheNextTenSecondsOfTheCall() = runTest(dispatcher) {
        val controls = Controls()
        val model = QualityLabViewModel(controls)
        controls.samples(1..5, mbps = 0.2) // Before the test: a weak link that must not count.
        model.runTest()
        assertEquals(TestState.Running(5_000), model.test.value)
        controls.samples(1..10, mbps = 6.0)
        runCurrent()
        assertTrue(model.test.value is TestState.Running)
        controls.samples(1..15, mbps = 6.0)
        runCurrent()
        val done = model.test.value as TestState.Done
        assertEquals(Verdict.Excellent, done.report.verdict)
        model.useRecommendation(done.report)
        assertEquals(listOf(VideoPreset.MaxQuality), controls.presets)
        assertEquals(listOf(AudioProfile.SpeechHd), controls.profiles)
    }

    @Test
    fun aTestWithoutSamplesEndsUnknownAndAStalledOneEndsOnTime() = runTest(dispatcher) {
        val controls = Controls()
        val model = QualityLabViewModel(controls)
        model.runTest()
        assertEquals(Verdict.Unknown, (model.test.value as TestState.Done).report.verdict)
        controls.samples(1..3, mbps = 6.0)
        model.runTest()
        advanceTimeBy(14_000)
        runCurrent()
        assertEquals(Verdict.Unknown, (model.test.value as TestState.Done).report.verdict)
    }

    @Test
    fun aRecommendationLeavesLowDataWhenItAsksForMore() = runTest(dispatcher) {
        val controls = Controls()
        controls.call.value = CallView(lowData = true)
        val model = QualityLabViewModel(controls)
        controls.samples(1..1, mbps = 6.0)
        model.runTest()
        controls.samples(1..12, mbps = 6.0)
        runCurrent()
        model.useRecommendation((model.test.value as TestState.Done).report)
        assertEquals(listOf(false), controls.lowData)
    }
}
