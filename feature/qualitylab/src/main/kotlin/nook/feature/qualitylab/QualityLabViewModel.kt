package nook.feature.qualitylab

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import nook.core.rtc.CallView
import nook.core.rtc.quality.AudioProfile
import nook.core.rtc.quality.ConnectionReport
import nook.core.rtc.quality.ConnectionTest
import nook.core.rtc.quality.QualityControls
import nook.core.rtc.quality.QualityView
import nook.core.rtc.quality.VideoPreset
import javax.inject.Inject

/** The connection test's progress. */
sealed interface TestState {
    data object Idle : TestState

    /** Waiting for [ConnectionTest.DURATION_MS] of samples after [startMillis] (the sample clock). */
    data class Running(val startMillis: Long) : TestState

    data class Done(val report: ConnectionReport) : TestState
}

/**
 * The Quality Lab (CALL_QUALITY.md section 6, FR-QUAL-7): the live statistics of the current call, the person's
 * quality choices, and "Test our connection". Everything is on this phone, in memory, without addresses.
 */
@HiltViewModel
class QualityLabViewModel @Inject constructor(private val controls: QualityControls) : ViewModel() {
    val quality: StateFlow<QualityView?> = controls.quality
    val call: StateFlow<CallView> = controls.call
    private val testState = MutableStateFlow<TestState>(TestState.Idle)
    val test: StateFlow<TestState> = testState.asStateFlow()
    private var running: Job? = null

    fun setPreset(preset: VideoPreset) = controls.setPreset(preset)

    fun setAudioProfile(profile: AudioProfile) = controls.setAudioProfile(profile)

    fun setLowData(on: Boolean) = controls.setLowData(on)

    /**
     * Judges the next ten seconds of the call's own statistics. Bounded: if samples stop (the call ended or the
     * path is down) it judges what arrived by [ConnectionTest.DURATION_MS] plus a grace period, which may be Unknown.
     */
    fun runTest() {
        if (running?.isActive == true) return
        val start = quality.value?.samples?.lastOrNull()?.atMillis ?: run {
            testState.value = TestState.Done(ConnectionTest.judge(emptyList()))
            return
        }
        testState.value = TestState.Running(start)
        running = viewModelScope.launch {
            val end = start + ConnectionTest.DURATION_MS
            withTimeoutOrNull(ConnectionTest.DURATION_MS + GRACE_MS) {
                quality.first { view -> (view?.samples?.lastOrNull()?.atMillis ?: 0L) >= end }
            }
            val samples = ConnectionTest.window(quality.value?.samples.orEmpty(), start)
            testState.value = TestState.Done(ConnectionTest.judge(samples))
        }
    }

    /** Takes the test's recommendation for this call (video at once; audio bitrate at once, stereo next call). */
    fun useRecommendation(report: ConnectionReport) {
        controls.setPreset(report.preset)
        controls.setAudioProfile(report.audio)
        if (call.value.lowData && report.preset != VideoPreset.DataSaver) controls.setLowData(false)
    }

    private companion object {
        const val GRACE_MS = 3_000L
    }
}
