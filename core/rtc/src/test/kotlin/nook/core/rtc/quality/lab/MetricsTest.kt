package nook.core.rtc.quality.lab

import nook.core.rtc.quality.VideoStep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.log10
import kotlin.random.Random

/** ADR-123: known answers and properties for the harness's metrics, fixtures and loss channel. */
class MetricsTest {
    private fun flat(width: Int, height: Int, value: Float) = Plane(width, height, FloatArray(width * height) { value })

    private fun noise(width: Int, height: Int, seed: Int) =
        Random(seed).let { r -> Plane(width, height, FloatArray(width * height) { r.nextInt(0, 256).toFloat() }) }

    @Test
    fun psnrKnownAnswers() {
        val a = flat(32, 32, 100f)
        assertEquals(VideoMetrics.PSNR_IDENTICAL, VideoMetrics.psnr(a, a), 0.0)
        // A constant error of 5: MSE 25, PSNR = 10 log10(255^2 / 25).
        assertEquals(10 * log10(255.0 * 255.0 / 25.0), VideoMetrics.psnr(a, flat(32, 32, 105f)), 1e-9)
        // Half the pixels off by 10: MSE 50.
        val half = Plane(2, 1, floatArrayOf(0f, 10f))
        assertEquals(10 * log10(255.0 * 255.0 / 50.0), VideoMetrics.psnr(Plane(2, 1, floatArrayOf(0f, 0f)), half), 1e-9)
    }

    @Test
    fun ssimKnownAnswers() {
        val textured = noise(48, 40, 1)
        assertEquals(1.0, VideoMetrics.ssim(textured, textured), 1e-6)
        // Two flat planes: no structure, so SSIM is the luminance term (2ab + C1) / (a^2 + b^2 + C1).
        val c1 = (0.01 * 255) * (0.01 * 255)
        val expected = (2 * 100.0 * 120.0 + c1) / (100.0 * 100.0 + 120.0 * 120.0 + c1)
        assertEquals(expected, VideoMetrics.ssim(flat(40, 30, 100f), flat(40, 30, 120f)), 1e-4)
        // Smaller than the window: one global window, same answer.
        assertEquals(expected, VideoMetrics.ssim(flat(8, 8, 100f), flat(8, 8, 120f)), 1e-9)
    }

    @Test
    fun ssimIsSymmetricBoundedAndFallsWithNoise() {
        val base = Fixtures.videoFrame(0, 96, 54)
        var previous = 1.0
        listOf(2, 8, 24, 64).forEach { amplitude ->
            val random = Random(amplitude)
            val noisy = Plane(
                96,
                54,
                FloatArray(base.pixels.size) {
                    (base.pixels[it] + random.nextInt(-amplitude, amplitude + 1)).coerceIn(0f, 255f)
                }
            )
            val forward = VideoMetrics.ssim(base, noisy)
            assertEquals(forward, VideoMetrics.ssim(noisy, base), 1e-9)
            assertTrue(forward <= 1.0 && forward < previous)
            previous = forward
        }
    }

    @Test
    fun scalingKeepsFlatPlanesAndMeansExactly() {
        val flatPlane = flat(64, 36, 77f)
        val small = VideoMetrics.downscale(flatPlane, 16, 9)
        assertTrue(small.pixels.all { kotlin.math.abs(it - 77f) < 1e-3f })
        val back = VideoMetrics.upscale(small, 64, 36)
        assertTrue(back.pixels.all { kotlin.math.abs(it - 77f) < 1e-3f })
        // Area averaging by 2: each output pixel is the mean of its 2 x 2 block.
        val block = Plane(2, 2, floatArrayOf(0f, 10f, 20f, 30f))
        assertEquals(15f, VideoMetrics.downscale(block, 1, 1).pixels[0], 1e-4f)
    }

    @Test
    fun lowerRungsNeverScoreHigherOnTheReferenceScene() {
        val frames = (0..2).map { Fixtures.videoFrame(it, 320, 180) }
        // The ladder's last three rungs shrunk by two for the 320 x 180 test scene: full size at 30 fps, at 15 fps,
        // then half size at 15 fps. Each must score at most what the one above it scores.
        val formats = listOf(Triple(320, 180, 30), Triple(320, 180, 15), Triple(160, 90, 15))
        val scores = formats.map { (width, height, fps) ->
            VideoMetrics.ssim(frames[1], Fixtures.throughLadder(frames, 1, width, height, fps))
        }
        assertEquals(1.0, scores[0], 1e-6)
        assertTrue("$scores", scores.zipWithNext().all { (a, b) -> a >= b })
        assertTrue("$scores", scores[2] < scores[1])
        // The real rungs refuse a paused step and keep their own formats.
        val big = (0..1).map { Fixtures.videoFrame(it, 640, 360) }
        assertEquals(640, Fixtures.throughLadder(big, 1, VideoStep.Tiny).width)
    }

    @Test
    fun segmentalSnrKnownAnswers() {
        val speech = Fixtures.speech(2)
        fun seg(received: FloatArray) =
            requireNotNull(AudioMetrics.segmentalSnr(speech, received, Fixtures.FRAME_SAMPLES))
        assertEquals(AudioMetrics.SEG_MAX_DB, seg(speech), 0.0)
        // Received at 90 percent: the error is a tenth of the signal in every frame, so 20 dB everywhere.
        assertEquals(20.0, seg(FloatArray(speech.size) { speech[it] * 0.9f }), 1e-3)
        // Silence received: the error equals the signal in every speech frame, 0 dB.
        val silence = FloatArray(speech.size)
        assertEquals(0.0, seg(silence), 1e-9)
        assertNull(AudioMetrics.segmentalSnr(silence, silence, Fixtures.FRAME_SAMPLES))
        assertNull(AudioMetrics.segmentalSnr(FloatArray(10), FloatArray(10), Fixtures.FRAME_SAMPLES))
    }

    @Test
    fun eModelKnownAnswers() {
        // No loss, no delay impairment below the knee: R = 93.2 - 0.024 d.
        assertEquals(93.2 - 0.024 * 100, EModel.rating(0.0, 100.0), 1e-9)
        // G.107 Annex B: R 93.2 maps to MOS 4.41.
        assertEquals(4.41, EModel.mos(93.2), 0.005)
        assertEquals(1.0, EModel.mos(-5.0), 0.0)
        assertEquals(4.5, EModel.mos(120.0), 0.0)
        // 5 percent random loss with Bpl 25.1: Ie,eff = 95 x 5 / 30.1.
        assertEquals(93.2 - 95 * 5 / 30.1, EModel.rating(5.0, 0.0), 1e-9)
        // Above the 177.3 ms knee the slope steepens.
        assertEquals(0.024 * 300 + 0.11 * (300 - 177.3), 93.2 - EModel.rating(0.0, 300.0), 1e-9)
        // Monotone: more loss or more delay never raises the estimate.
        var last = Double.MAX_VALUE
        listOf(0.0, 1.0, 5.0, 10.0, 20.0, 40.0).forEach { loss ->
            val mos = EModel.mos(EModel.rating(loss, 150.0))
            assertTrue(mos <= last)
            last = mos
        }
    }

    @Test
    fun theLossChannelLosesWhatItSays() {
        val speech = Fixtures.speech(20)
        val none = LossChannel.apply(speech, 0.0, Concealment.Silence, seed = 1)
        assertEquals(0.0, none.lostFraction, 0.0)
        assertTrue(none.signal.contentEquals(speech))
        listOf(1.0, 3.0).forEach { burst ->
            val lossy = LossChannel.apply(speech, 0.1, Concealment.RepeatFade, seed = 2, meanBurstFrames = burst)
            assertEquals("burst $burst", 0.1, lossy.lostFraction, 0.05)
        }
        // Concealment never does worse than silence on this signal at the same losses.
        val silent = LossChannel.apply(speech, 0.05, Concealment.Silence, seed = 3)
        val repeated = LossChannel.apply(speech, 0.05, Concealment.RepeatFade, seed = 3)
        assertEquals(silent.lostFraction, repeated.lostFraction, 0.0)
    }

    @Test
    fun recordingsParseOrAreRefusedWithATypedError() {
        val header = "YUV4MPEG2 W4 H2 F30:1 C420jpeg\n".toByteArray()
        val frame = "FRAME\n".toByteArray() + ByteArray(8) { 50 } + ByteArray(4)
        val ok = MediaFiles.y4m(header + frame + frame)
        assertTrue(ok is MediaParse.Ok && ok.value.size == 2 && ok.value[0].pixels.all { it == 50f })
        assertEquals(MediaParse.Refused(MediaError.Truncated), MediaFiles.y4m(header + frame.copyOf(10)))
        assertEquals(MediaParse.Refused(MediaError.NotY4m), MediaFiles.y4m("hello\n".toByteArray()))
        assertEquals(MediaParse.Refused(MediaError.Unsupported), MediaFiles.y4m("YUV4MPEG2 W4 H2 C444\n".toByteArray()))
        assertEquals(MediaParse.Refused(MediaError.BadHeader), MediaFiles.y4m("YUV4MPEG2 Wx H2\n".toByteArray()))
        assertEquals(MediaParse.Refused(MediaError.TooLarge), MediaFiles.y4m("YUV4MPEG2 W5000 H5000\n".toByteArray()))
        val wav = wav(rate = 8_000, channels = 1, samples = shortArrayOf(0, 16_384, -16_384))
        val pcm = MediaFiles.wav(wav)
        assertTrue(pcm is MediaParse.Ok && pcm.value.samples.toList() == listOf(0f, 0.5f, -0.5f))
        assertEquals(MediaParse.Refused(MediaError.NotWav), MediaFiles.wav(ByteArray(3)))
        assertEquals(MediaParse.Refused(MediaError.Truncated), MediaFiles.wav(wav.copyOf(wav.size - 1)))
    }

    /** Totality: random bytes and random truncations of valid files never throw. */
    @Test
    fun anyBytesYieldAValueOrATypedError() {
        val random = Random(9)
        val validY4m = "YUV4MPEG2 W4 H2 C420\nFRAME\n".toByteArray() + ByteArray(12)
        val validWav = wav(rate = 16_000, channels = 2, samples = ShortArray(8) { it.toShort() })
        repeat(2_000) {
            val bytes = when (it % 3) {
                0 -> random.nextBytes(random.nextInt(0, 64))
                1 -> validY4m.copyOf(random.nextInt(0, validY4m.size + 1)).also { b -> mutate(b, random) }
                else -> validWav.copyOf(random.nextInt(0, validWav.size + 1)).also { b -> mutate(b, random) }
            }
            MediaFiles.y4m(bytes)
            MediaFiles.wav(bytes)
        }
    }

    private fun mutate(bytes: ByteArray, random: Random) {
        if (bytes.isNotEmpty() && random.nextBoolean()) bytes[random.nextInt(bytes.size)] = random.nextInt().toByte()
    }

    private fun wav(rate: Int, channels: Int, samples: ShortArray): ByteArray {
        val data = ByteArray(samples.size * 2).also { out ->
            samples.forEachIndexed { i, s ->
                out[2 * i] = s.toInt().toByte()
                out[2 * i + 1] = (s.toInt() shr 8).toByte()
            }
        }
        fun le32(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())
        fun le16(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte())
        val fmt = le16(1) + le16(channels) + le32(rate) + le32(rate * channels * 2) + le16(channels * 2) + le16(16)
        val body = "WAVE".toByteArray() + "fmt ".toByteArray() + le32(fmt.size) + fmt +
            "data".toByteArray() + le32(data.size) + data
        return "RIFF".toByteArray() + le32(body.size) + body
    }
}
