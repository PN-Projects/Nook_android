package nook.core.media.voice

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * A voice note's waveform (ADR-091): exactly [bars] peak levels from 16-bit PCM, computed in one streaming pass
 * without knowing the length in advance and without holding the audio.
 *
 * How: frames (one sample per channel) are folded into buckets of `bucketFrames` frames each, keeping only each
 * bucket's peak. When the 2 × [bars] bucket slots are full, neighbouring pairs merge (their max) and the bucket size
 * doubles, so the slots always cover the whole note at a uniform resolution. [finish] maps the k ≤ 2 × [bars]
 * buckets onto [bars] bars (max over each bar's share, or stretched when the note is shorter than [bars] frames).
 *
 * The result depends only on the sequence of frames, never on how the bytes were chunked: a sample or a frame split
 * across two [feedPcm16] calls is carried over.
 *
 * Cost: O(n) time for n samples (each merge is O(bars) and happens O(log n) times), O(bars) memory. Not thread-safe:
 * one decoder feeds one envelope.
 */
class PeakEnvelope(val bars: Int = DEFAULT_BARS, channels: Int = 1) {
    init {
        require(bars in 1..MAX_BARS) { "bars out of range" }
        require(channels in 1..MAX_CHANNELS) { "channels out of range" }
    }

    private val buckets = IntArray(bars * 2)
    private var count = 0
    private var bucketFrames = 1L
    private var bucketFill = 0L
    private var bucketPeak = 0
    private var framePeak = 0
    private var frameFill = 0
    private var carry = -1

    /** Channels per frame; changed only at a frame boundary (a partial frame is dropped, as a decoder would). */
    var channels: Int = channels
        set(value) {
            require(value in 1..MAX_CHANNELS) { "channels out of range" }
            field = value
            frameFill = 0
            framePeak = 0
        }

    /** Frames folded in so far (a partial last frame is not counted until [finish]). */
    var frames: Long = 0
        private set

    /** Little-endian signed 16-bit samples, interleaved by channel. An odd byte waits for the next call. */
    fun feedPcm16(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset) {
        require(offset >= 0 && length >= 0 && offset + length <= bytes.size) { "range out of bounds" }
        var i = offset
        val end = offset + length
        if (carry >= 0 && i < end) {
            sample(carry or (bytes[i].toInt() shl BYTE_BITS))
            carry = -1
            i++
        }
        while (i + 1 < end) {
            sample((bytes[i].toInt() and BYTE_MASK) or (bytes[i + 1].toInt() shl BYTE_BITS))
            i += 2
        }
        if (i < end) carry = bytes[i].toInt() and BYTE_MASK
    }

    /** The remaining bytes of [buffer] as little-endian 16-bit PCM; the buffer's position moves to its limit. */
    fun feedPcm16(buffer: ByteBuffer) {
        val ordered = buffer.slice().order(ByteOrder.LITTLE_ENDIAN)
        if (carry >= 0 && ordered.hasRemaining()) {
            sample(carry or (ordered.get().toInt() shl BYTE_BITS))
            carry = -1
        }
        while (ordered.remaining() >= 2) sample(ordered.getShort().toInt())
        if (ordered.hasRemaining()) carry = ordered.get().toInt() and BYTE_MASK
        buffer.position(buffer.limit())
    }

    /** Samples already decoded to shorts, interleaved by channel. */
    fun feedSamples(samples: ShortArray, offset: Int = 0, length: Int = samples.size - offset) {
        require(offset >= 0 && length >= 0 && offset + length <= samples.size) { "range out of bounds" }
        for (i in offset until offset + length) sample(samples[i].toInt())
    }

    /**
     * The bars, each in 0..1 (full scale is 1; -32768 counts as full scale). All zeros when nothing was fed. The
     * envelope may still be fed afterwards; this only reads.
     */
    fun finish(): FloatArray {
        val out = FloatArray(bars)
        val k = count + if (bucketFill > 0 || frameFill > 0) 1 else 0
        if (k == 0) return out
        val tail = maxOf(bucketPeak, framePeak)
        fun bucket(index: Int): Int = if (index < count) buckets[index] else tail
        for (bar in 0 until bars) {
            val peak = if (k >= bars) {
                val from = (bar.toLong() * k / bars).toInt()
                val to = ((bar + 1L) * k / bars).toInt()
                var max = 0
                for (j in from until to) max = maxOf(max, bucket(j))
                max
            } else {
                bucket((bar.toLong() * k / bars).toInt())
            }
            out[bar] = (peak.toFloat() / FULL_SCALE).coerceAtMost(1f)
        }
        return out
    }

    private fun sample(value: Int) {
        val magnitude = if (value < 0) -value else value
        if (magnitude > framePeak) framePeak = magnitude
        frameFill++
        if (frameFill == channels) {
            frame(framePeak)
            frameFill = 0
            framePeak = 0
        }
    }

    private fun frame(peak: Int) {
        frames++
        if (peak > bucketPeak) bucketPeak = peak
        bucketFill++
        if (bucketFill == bucketFrames) {
            buckets[count++] = bucketPeak
            bucketPeak = 0
            bucketFill = 0
            if (count == buckets.size) halve()
        }
    }

    /** Pairs merge and the bucket size doubles: O(bars). */
    private fun halve() {
        for (i in 0 until bars) buckets[i] = maxOf(buckets[2 * i], buckets[2 * i + 1])
        buckets.fill(0, bars, buckets.size)
        count = bars
        bucketFrames *= 2
    }

    companion object {
        /** Bars a bubble draws. */
        const val DEFAULT_BARS = 48
        const val MAX_BARS = 1024
        const val MAX_CHANNELS = 8
        private const val FULL_SCALE = 32768f
        private const val BYTE_BITS = 8
        private const val BYTE_MASK = 0xFF

        /**
         * Heights for drawing: scaled so the loudest bar fills the height, every bar at least [floor] so silence
         * still reads as a line. O(bars).
         */
        fun display(peaks: FloatArray, floor: Float = DISPLAY_FLOOR): FloatArray {
            val max = peaks.maxOrNull() ?: 0f
            return FloatArray(peaks.size) { i ->
                val scaled = if (max > 0f) peaks[i] / max else 0f
                scaled.coerceIn(floor, 1f)
            }
        }

        const val DISPLAY_FLOOR = 0.08f
    }
}
