package nook.core.media.voice

import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/** The voice note waveform (ADR-091): known signals, exact bar counts, and chunking that never changes the result. */
class PeakEnvelopeTest {

    private fun pcm(samples: ShortArray): ByteArray {
        val buffer = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        samples.forEach { buffer.putShort(it) }
        return buffer.array()
    }

    private fun sine(frames: Int, amplitude: Double, rate: Int = 8_000, hz: Double = 1_000.0) = ShortArray(frames) {
        (amplitude * Short.MAX_VALUE * sin(2 * PI * hz * it / rate)).roundToInt().toShort()
    }

    private fun envelopeOf(bytes: ByteArray, bars: Int = 48, channels: Int = 1, chunks: List<Int>? = null): FloatArray {
        val envelope = PeakEnvelope(bars, channels)
        if (chunks == null) {
            envelope.feedPcm16(bytes)
        } else {
            var at = 0
            for (size in chunks) {
                val take = minOf(size, bytes.size - at)
                envelope.feedPcm16(bytes, at, take)
                at += take
            }
            envelope.feedPcm16(bytes, at, bytes.size - at)
        }
        return envelope.finish()
    }

    @Test
    fun `silence gives zero bars`() {
        val bars = envelopeOf(pcm(ShortArray(44_100)))
        assertEquals(48, bars.size)
        assertTrue(bars.all { it == 0f })
    }

    @Test
    fun `nothing fed gives zero bars of the asked count`() {
        val bars = PeakEnvelope(bars = 64).finish()
        assertEquals(64, bars.size)
        assertTrue(bars.all { it == 0f })
    }

    @Test
    fun `a steady sine gives its amplitude in every bar`() {
        val bars = envelopeOf(pcm(sine(8_000, 0.5)))
        bars.forEach { assertEquals(0.5f, it, 0.002f) }
    }

    @Test
    fun `clipping reads as full scale, the negative limit included`() {
        val clipped = ShortArray(10_000) { if (it % 2 == 0) Short.MAX_VALUE else Short.MIN_VALUE }
        envelopeOf(pcm(clipped)).forEach { assertEquals(1f, it, 0.0001f) }
        val negative = ShortArray(500) { Short.MIN_VALUE }
        envelopeOf(pcm(negative)).forEach { assertEquals(1f, it, 0f) }
    }

    @Test
    fun `a loud half then silence shows in the right half of the bars`() {
        val samples = ShortArray(9_600) { if (it < 4_800) Short.MAX_VALUE else 0 }
        val bars = envelopeOf(pcm(samples))
        // 9,600 frames settle into 75 buckets of 128: the bar at the edge may hold the bucket that straddles it.
        for (i in 0 until 23) assertEquals(1f, bars[i], 0.001f)
        for (i in 26 until 48) assertEquals(0f, bars[i], 0f)
    }

    @Test
    fun `the bar count is exact for every length, shorter than the bars included`() = runTest {
        checkAll(PropTestConfig(seed = 91L, iterations = 300), Arb.int(1, 256), Arb.int(0, 20_000)) { bars, frames ->
            val envelope = PeakEnvelope(bars)
            envelope.feedSamples(ShortArray(frames) { 1_000 })
            val out = envelope.finish()
            assertEquals(bars, out.size)
            assertEquals(frames.toLong(), envelope.frames)
            if (frames > 0) out.forEach { assertEquals(1_000f / 32_768f, it, 0.00001f) }
        }
    }

    @Test
    fun `chunk boundaries never change the bars, split samples and frames included`() = runTest {
        val random = Random(2026)
        checkAll(PropTestConfig(seed = 1_225L, iterations = 120), Arb.long(), Arb.int(1, 2)) { seed, channels ->
            val local = Random(seed)
            val samples = ShortArray(local.nextInt(0, 6_000) * channels) { local.nextInt(-32_768, 32_768).toShort() }
            val bytes = pcm(samples)
            val whole = envelopeOf(bytes, channels = channels)
            val chunks = List(random.nextInt(1, 40)) { random.nextInt(0, 777) }
            assertArrayEquals(whole, envelopeOf(bytes, channels = channels, chunks = chunks), 0f)
            // One byte at a time: every sample is split.
            assertArrayEquals(whole, envelopeOf(bytes, channels = channels, chunks = List(bytes.size) { 1 }), 0f)
            // The ByteBuffer path, in odd-sized slices.
            val envelope = PeakEnvelope(48, channels)
            var at = 0
            while (at < bytes.size) {
                val take = minOf(bytes.size - at, 1 + 2 * random.nextInt(0, 300))
                envelope.feedPcm16(ByteBuffer.wrap(bytes, at, take))
                at += take
            }
            assertArrayEquals(whole, envelope.finish(), 0f)
            // Shorts directly.
            val direct = PeakEnvelope(48, channels).also { it.feedSamples(samples) }.finish()
            assertArrayEquals(whole, direct, 0f)
        }
    }

    @Test
    fun `stereo takes the louder channel of each frame`() {
        val frames = 4_800
        val samples = ShortArray(frames * 2) { if (it % 2 == 0) 0 else 16_384 }
        val bars = envelopeOf(pcm(samples), channels = 2)
        bars.forEach { assertEquals(0.5f, it, 0.0001f) }
    }

    @Test
    fun `a buffer is consumed to its limit`() {
        val buffer = ByteBuffer.wrap(pcm(ShortArray(100) { 5 }))
        PeakEnvelope().feedPcm16(buffer)
        assertEquals(buffer.limit(), buffer.position())
    }

    @Test
    fun `display heights scale to the loudest bar and keep a floor`() {
        val shown = PeakEnvelope.display(floatArrayOf(0f, 0.25f, 0.5f))
        assertArrayEquals(floatArrayOf(PeakEnvelope.DISPLAY_FLOOR, 0.5f, 1f), shown, 0.0001f)
        assertTrue(PeakEnvelope.display(FloatArray(4)).all { it == PeakEnvelope.DISPLAY_FLOOR })
    }

    @Test(expected = IllegalArgumentException::class)
    fun `zero bars are refused`() {
        PeakEnvelope(bars = 0)
    }
}
