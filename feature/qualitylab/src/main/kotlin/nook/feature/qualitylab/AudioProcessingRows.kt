package nook.feature.qualitylab

import androidx.annotation.StringRes
import nook.core.rtc.quality.AudioPath
import nook.core.rtc.quality.AudioProcessing

/** One line of the voice clean-up section: what it is and where it runs. */
internal data class ProcessingRow(@StringRes val label: Int, @StringRes val value: Int)

/**
 * The Quality Lab's voice clean-up lines (ADR-123, FR-QUAL-10): echo cancelling, noise reduction and level control,
 * each on the phone's own hardware or in WebRTC's built-in software, and a note when the phone is not on the tested
 * list. Pure, O(1).
 */
internal object AudioProcessingRows {
    fun rows(processing: AudioProcessing): List<ProcessingRow> = listOf(
        ProcessingRow(R.string.quality_echo, pathText(processing.echo)),
        ProcessingRow(R.string.quality_noise, pathText(processing.noise)),
        ProcessingRow(R.string.quality_gain, pathText(processing.gain)),
    )

    /** Shown under the lines: why every step runs in software on a phone that is not listed. */
    @StringRes
    fun note(processing: AudioProcessing): Int =
        if (processing.listed) R.string.quality_processing_listed else R.string.quality_processing_default

    @StringRes
    private fun pathText(path: AudioPath): Int = when (path) {
        AudioPath.Hardware -> R.string.quality_path_hardware
        AudioPath.Software -> R.string.quality_path_software
    }
}
