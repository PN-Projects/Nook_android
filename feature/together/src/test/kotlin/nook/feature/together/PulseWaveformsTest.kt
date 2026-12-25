package nook.feature.together

import nook.core.protocol.together.PulsePattern
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The haptic table is fixed and bounded: nothing a partner sends can make the phone vibrate longer or harder. */
class PulseWaveformsTest {
    @Test
    fun `every pattern has exactly one waveform`() {
        assertEquals(PulsePattern.entries.toSet(), PulseWaveforms.all.keys)
        PulsePattern.entries.forEach { PulseWaveforms.of(it) }
    }

    @Test
    fun `every waveform is short, soft and bounded`() {
        PulseWaveforms.all.forEach { (pattern, wave) ->
            val timings = wave.timings
            val amplitudes = wave.amplitudes
            assertEquals(pattern.name, timings.size, amplitudes.size)
            assertTrue(pattern.name, timings.size in 2..PulseWaveforms.MAX_SEGMENTS)
            assertTrue(pattern.name, timings.all { it >= 0 })
            assertTrue(pattern.name, wave.totalMillis in 1..PulseWaveforms.MAX_TOTAL_MILLIS)
            assertTrue(pattern.name, amplitudes.all { it in 0..PulseWaveforms.MAX_AMPLITUDE })
            assertTrue("soft, well below the motor's maximum", PulseWaveforms.MAX_AMPLITUDE < MOTOR_MAX)
        }
    }

    @Test
    fun `segments alternate off and on so a motor without amplitude control keeps the rhythm`() {
        PulseWaveforms.all.forEach { (pattern, wave) ->
            wave.amplitudes.forEachIndexed { index, amplitude ->
                if (index % 2 == 0) {
                    assertEquals("${pattern.name} segment $index is off", 0, amplitude)
                } else {
                    assertTrue("${pattern.name} segment $index is on", amplitude > 0)
                }
            }
        }
    }

    @Test
    fun `the table hands out copies`() {
        val wave = PulseWaveforms.of(PulsePattern.Hug)
        wave.timings[1] = Long.MAX_VALUE
        wave.amplitudes[1] = Int.MAX_VALUE
        assertTrue(PulseWaveforms.of(PulsePattern.Hug).totalMillis <= PulseWaveforms.MAX_TOTAL_MILLIS)
        assertTrue(PulseWaveforms.of(PulsePattern.Hug).amplitudes.all { it <= PulseWaveforms.MAX_AMPLITUDE })
    }

    private companion object {
        const val MOTOR_MAX = 255
    }
}
