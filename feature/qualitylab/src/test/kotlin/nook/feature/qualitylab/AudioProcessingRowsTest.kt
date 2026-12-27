package nook.feature.qualitylab

import nook.core.rtc.quality.AudioPath
import nook.core.rtc.quality.AudioProcessing
import org.junit.Assert.assertEquals
import org.junit.Test

class AudioProcessingRowsTest {
    @Test
    fun anUnlistedPhoneShowsSoftwareForAllThreeAndSaysWhy() {
        val rows = AudioProcessingRows.rows(AudioProcessing.SOFTWARE)
        assertEquals(
            listOf(R.string.quality_echo, R.string.quality_noise, R.string.quality_gain),
            rows.map { it.label }
        )
        assertEquals(List(3) { R.string.quality_path_software }, rows.map { it.value })
        assertEquals(R.string.quality_processing_default, AudioProcessingRows.note(AudioProcessing.SOFTWARE))
    }

    @Test
    fun aListedPhoneShowsEachPathAsChosen() {
        val processing = AudioProcessing(AudioPath.Hardware, AudioPath.Software, AudioPath.Software, listed = true)
        val values = AudioProcessingRows.rows(processing).map { it.value }
        assertEquals(
            listOf(R.string.quality_path_hardware, R.string.quality_path_software, R.string.quality_path_software),
            values,
        )
        assertEquals(R.string.quality_processing_listed, AudioProcessingRows.note(processing))
    }
}
