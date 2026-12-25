package nook.core.media.voice

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import nook.core.common.error.ErrorCode
import nook.core.common.platform.DispatcherProvider
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.media.VaultMedia
import nook.core.media.VaultRef
import java.io.IOException

/** A voice note's bars (0..1 each) and the length its decoded audio actually has. */
class VoiceWaveform(peaks: FloatArray, val durationMillis: Long) {
    private val bars = peaks.copyOf()

    val size: Int get() = bars.size

    operator fun get(index: Int): Float = bars[index]

    fun peaks(): FloatArray = bars.copyOf()

    override fun toString(): String = "VoiceWaveform(${bars.size} bars)"
}

/**
 * Waveforms of vault voice notes (ADR-091), computed on this phone from the vault file: the decrypting stream feeds
 * the platform decoder, whose PCM goes straight into a [PeakEnvelope]. No plaintext file is written and no audio is
 * held: only the bars survive, in a bounded in-memory LRU of [capacity] entries, keyed by the attachment's random id.
 *
 * One decode runs at a time (a list scrolling past many notes queues them; a bubble that leaves the screen cancels
 * its own), each bounded by [DECODE_TIMEOUT_MILLIS]. The owner calls [clear] when content may no longer be shown
 * (lock, cover) and when it goes away, so no derived data stays in the heap behind the lock.
 */
class VoiceWaveforms(
    private val media: VaultMedia,
    private val dispatchers: DispatcherProvider,
    private val capacity: Int = DEFAULT_CAPACITY,
) {
    private val cache = StampedLru<VoiceWaveform>(capacity)
    private val decoding = Mutex()

    /** Cached bars, or null. O(1). */
    fun cached(ref: VaultRef): VoiceWaveform? = cache[ref.attachmentId]

    /**
     * The bars for [ref], decoded once. MEDIA_DECODER_FAILURE for audio that does not decode (or takes longer than
     * the bound), MEDIA_UNSUPPORTED_FORMAT for a file without audio, STORAGE_LOCKED while locked or when [clear]
     * ran while it decoded: bars decoded across a lock are dropped, never cached or returned (security review L1).
     */
    suspend fun waveform(ref: VaultRef, bars: Int = PeakEnvelope.DEFAULT_BARS): Outcome<VoiceWaveform> {
        cached(ref)?.let { return Outcome.Success(it) }
        return decoding.withLock {
            cached(ref)?.let { return@withLock Outcome.Success(it) }
            val stamp = cache.stamp()
            val decoded = when (val source = media.playback(ref)) {
                is Outcome.Failure -> source
                is Outcome.Success -> withTimeoutOrNull(DECODE_TIMEOUT_MILLIS) {
                    withContext(dispatchers.io) { WaveformDecoder.decode(source.value, bars) }
                } ?: failure(ErrorCode.MEDIA_DECODER_FAILURE).also { source.value.close() }
            }
            when {
                decoded !is Outcome.Success -> decoded
                cache.putIfCurrent(stamp, ref.attachmentId, decoded.value) -> decoded
                else -> failure(ErrorCode.STORAGE_LOCKED)
            }
        }
    }

    /** Drops every cached waveform; a decode still running then caches nothing. O(entries). */
    fun clear() = cache.clear()

    companion object {
        const val DEFAULT_CAPACITY = 128
        const val DECODE_TIMEOUT_MILLIS = 20_000L
    }
}

/**
 * A bounded LRU of [capacity] entries whose [clear] starts a new generation: a value computed from a [stamp] taken
 * before the clear is refused by [putIfCurrent], so a slow producer cannot refill the cache after it was emptied
 * (for example a decode that finishes just after the lock). Thread-safe; every operation O(1) except [clear],
 * O(entries).
 */
internal class StampedLru<V : Any>(private val capacity: Int) {
    private val map = object : LinkedHashMap<String, V>(capacity, LOAD_FACTOR, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, V>?) = size > capacity
    }
    private var generation = 0L

    init {
        require(capacity > 0) { "capacity must be positive" }
    }

    @Synchronized
    operator fun get(key: String): V? = map[key]

    /** The current generation, taken before computing a value to put. */
    @Synchronized
    fun stamp(): Long = generation

    /** Stores [value] only when no [clear] ran since [stamp] was taken; true when stored. */
    @Synchronized
    fun putIfCurrent(stamp: Long, key: String, value: V): Boolean {
        if (stamp != generation) return false
        map[key] = value
        return true
    }

    @Synchronized
    fun clear() {
        generation++
        map.clear()
    }

    val size: Int
        @Synchronized get() = map.size

    private companion object {
        const val LOAD_FACTOR = 0.75f
    }
}

/**
 * Decodes one audio track to 16-bit PCM and folds it into a [PeakEnvelope]: O(n) in the samples, O(bars) memory
 * plus the codec's own buffers. Total: every failure is a typed outcome. Cancellation is checked on every turn of
 * the loop (each turn waits at most [DEQUEUE_MICROS]).
 */
internal object WaveformDecoder {
    private const val DEQUEUE_MICROS = 10_000L
    private const val MILLIS_PER_SECOND = 1000L

    /** A codec reports problems as several exception types; each maps to one typed failure. */
    suspend fun decode(source: MediaDataSource, bars: Int): Outcome<VoiceWaveform> {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        return try {
            extractor.setDataSource(source)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: return failure(ErrorCode.MEDIA_UNSUPPORTED_FORMAT)
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return failure(ErrorCode.MEDIA_UNSUPPORTED_FORMAT)
            val started = MediaCodec.createDecoderByType(mime).also { codec = it }
            started.configure(format, null, null, 0)
            started.start()
            run(extractor, started, format, bars)
        } catch (error: IOException) {
            failure(ErrorCode.MEDIA_DECODER_FAILURE, cause = error)
        } catch (error: IllegalStateException) {
            failure(ErrorCode.MEDIA_DECODER_FAILURE, cause = error)
        } catch (error: IllegalArgumentException) {
            failure(ErrorCode.MEDIA_DECODER_FAILURE, cause = error)
        } finally {
            codec?.let { releaseQuietly(it) }
            extractor.release()
            source.close()
        }
    }

    private suspend fun run(
        extractor: MediaExtractor,
        codec: MediaCodec,
        format: MediaFormat,
        bars: Int,
    ): Outcome<VoiceWaveform> {
        val envelope = PeakEnvelope(bars, channelsOf(format))
        var sampleRate = format.integer(MediaFormat.KEY_SAMPLE_RATE)
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var outputDone = false
        while (!outputDone) {
            currentCoroutineContext().ensureActive()
            if (!inputDone) inputDone = feedInput(extractor, codec)
            val index = codec.dequeueOutputBuffer(info, DEQUEUE_MICROS)
            if (index >= 0) {
                val buffer = codec.getOutputBuffer(index)
                if (buffer != null && info.size > 0) {
                    buffer.position(info.offset)
                    buffer.limit(info.offset + info.size)
                    envelope.feedPcm16(buffer)
                }
                codec.releaseOutputBuffer(index, false)
                outputDone = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
            } else if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val output = codec.outputFormat
                val encoding = output.integer(MediaFormat.KEY_PCM_ENCODING) ?: AudioFormat.ENCODING_PCM_16BIT
                if (encoding != AudioFormat.ENCODING_PCM_16BIT) return failure(ErrorCode.MEDIA_UNSUPPORTED_FORMAT)
                envelope.channels = channelsOf(output)
                sampleRate = output.integer(MediaFormat.KEY_SAMPLE_RATE) ?: sampleRate
            }
        }
        val rate = sampleRate?.takeIf { it > 0 } ?: return failure(ErrorCode.MEDIA_UNSUPPORTED_FORMAT)
        return Outcome.Success(VoiceWaveform(envelope.finish(), envelope.frames * MILLIS_PER_SECOND / rate))
    }

    /** Queues one compressed sample, or the end of stream; true once the end is queued. */
    private fun feedInput(extractor: MediaExtractor, codec: MediaCodec): Boolean {
        val index = codec.dequeueInputBuffer(DEQUEUE_MICROS)
        if (index < 0) return false
        val buffer = codec.getInputBuffer(index) ?: return false
        val size = extractor.readSampleData(buffer, 0)
        return if (size < 0) {
            codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            true
        } else {
            codec.queueInputBuffer(index, 0, size, extractor.sampleTime, 0)
            extractor.advance()
            false
        }
    }

    private fun channelsOf(format: MediaFormat): Int =
        (format.integer(MediaFormat.KEY_CHANNEL_COUNT) ?: 1).coerceIn(1, PeakEnvelope.MAX_CHANNELS)

    private fun MediaFormat.integer(key: String): Int? = if (containsKey(key)) getInteger(key) else null

    private fun releaseQuietly(codec: MediaCodec) {
        try {
            codec.stop()
        } catch (_: IllegalStateException) {
            // Never started or already failed: released below either way.
        }
        codec.release()
    }
}
