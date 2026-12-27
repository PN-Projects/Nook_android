package nook.core.rtc.quality.lab

/** Why a recording was refused. */
enum class MediaError { NotY4m, NotWav, BadHeader, Unsupported, Truncated, TooLarge }

/** A parse result: a value or a typed error, never an exception (CLAUDE.md rule 6). */
sealed interface MediaParse<out T> {
    data class Ok<T>(val value: T) : MediaParse<T>

    data class Refused(val error: MediaError) : MediaParse<Nothing>
}

/** Mono audio at [sampleRate], samples in -1..1. */
class Pcm(val sampleRate: Int, val samples: FloatArray)

/**
 * Readers for recordings the harness can compare (ADR-123): YUV4MPEG2 video (the luma of 8-bit 4:2:0 or mono
 * frames) and RIFF WAVE audio (16-bit PCM, mixed to mono). Both are total and bounded: any bytes yield a value or a
 * [MediaError]; at most [MAX_FRAMES] frames of at most [Plane.MAX_PIXELS] pixels, at most [MAX_AUDIO_SECONDS] of
 * audio. O(n) in the input.
 */
object MediaFiles {
    const val MAX_FRAMES = 300
    const val MAX_AUDIO_SECONDS = 600
    private const val MAX_HEADER = 256
    private const val MIN_RATE = 8_000
    private const val MAX_RATE = 192_000
    private const val PCM16 = 16
    private const val FORMAT_PCM = 1
    private const val Y4M_MAGIC = "YUV4MPEG2 "
    private const val FRAME_MAGIC = "FRAME"
    private const val NEWLINE = '\n'.code.toByte()
    private const val PCM_SCALE = 32_768f
    private const val BYTE = 0xFF
    private const val CHUNK_HEADER = 8
    private const val FMT_MIN = 16
    private const val RIFF_HEADER = 12

    /** The luma planes of a YUV4MPEG2 stream. */
    @Suppress("ReturnCount", "CyclomaticComplexMethod") // One typed refusal per malformed field.
    fun y4m(bytes: ByteArray): MediaParse<List<Plane>> {
        val headerEnd = lineEnd(bytes, 0) ?: return MediaParse.Refused(MediaError.NotY4m)
        val header = String(bytes, 0, headerEnd, Charsets.US_ASCII)
        if (!header.startsWith(Y4M_MAGIC)) return MediaParse.Refused(MediaError.NotY4m)
        var width = 0
        var height = 0
        var chroma = "420jpeg"
        header.removePrefix(Y4M_MAGIC).split(' ').filter { it.isNotEmpty() }.forEach { token ->
            val value = token.substring(1)
            when (token[0]) {
                'W' -> width = value.toIntOrNull() ?: return MediaParse.Refused(MediaError.BadHeader)
                'H' -> height = value.toIntOrNull() ?: return MediaParse.Refused(MediaError.BadHeader)
                'C' -> chroma = value
                else -> Unit
            }
        }
        if (width <= 0 || height <= 0) return MediaParse.Refused(MediaError.BadHeader)
        if (width.toLong() * height > Plane.MAX_PIXELS) return MediaParse.Refused(MediaError.TooLarge)
        val lumaSize = width * height
        val chromaSize = when (chroma) {
            "420", "420jpeg", "420paldv", "420mpeg2" -> 2 * ((width + 1) / 2) * ((height + 1) / 2)
            "mono" -> 0
            else -> return MediaParse.Refused(MediaError.Unsupported)
        }
        val frames = ArrayList<Plane>()
        var at = headerEnd + 1
        while (at < bytes.size) {
            if (frames.size >= MAX_FRAMES) return MediaParse.Refused(MediaError.TooLarge)
            val end = lineEnd(bytes, at) ?: return MediaParse.Refused(MediaError.Truncated)
            if (!String(bytes, at, end - at, Charsets.US_ASCII).startsWith(FRAME_MAGIC)) {
                return MediaParse.Refused(MediaError.BadHeader)
            }
            at = end + 1
            val left = bytes.size.toLong() - at
            if (left < lumaSize.toLong() + chromaSize) return MediaParse.Refused(MediaError.Truncated)
            frames += Plane(width, height, FloatArray(lumaSize) { (bytes[at + it].toInt() and BYTE).toFloat() })
            at += lumaSize + chromaSize
        }
        return MediaParse.Ok(frames)
    }

    /** 16-bit PCM WAVE, channels averaged to mono. */
    @Suppress("ReturnCount", "CyclomaticComplexMethod") // One typed refusal per malformed field.
    fun wav(bytes: ByteArray): MediaParse<Pcm> {
        if (bytes.size < RIFF_HEADER || ascii(bytes, 0) != "RIFF" || ascii(bytes, 8) != "WAVE") {
            return MediaParse.Refused(MediaError.NotWav)
        }
        var at = RIFF_HEADER
        var channels = 0
        var rate = 0
        var bits = 0
        var format = 0
        while (at.toLong() + CHUNK_HEADER <= bytes.size) {
            val id = ascii(bytes, at)
            val size = le32(bytes, at + 4)
            val body = at + CHUNK_HEADER
            if (size < 0 || body.toLong() + size > bytes.size) return MediaParse.Refused(MediaError.Truncated)
            when (id) {
                "fmt " -> {
                    if (size < FMT_MIN) return MediaParse.Refused(MediaError.BadHeader)
                    format = le16(bytes, body)
                    channels = le16(bytes, body + 2)
                    rate = le32(bytes, body + 4)
                    bits = le16(bytes, body + 14)
                }
                "data" -> {
                    if (format != FORMAT_PCM || bits != PCM16 || channels !in 1..2) {
                        return MediaParse.Refused(MediaError.Unsupported)
                    }
                    if (rate !in MIN_RATE..MAX_RATE) return MediaParse.Refused(MediaError.BadHeader)
                    val frames = size / (2 * channels)
                    if (frames.toLong() > rate.toLong() * MAX_AUDIO_SECONDS) {
                        return MediaParse.Refused(MediaError.TooLarge)
                    }
                    val samples = FloatArray(frames) { frame ->
                        var sum = 0f
                        for (c in 0 until channels) sum += le16signed(bytes, body + (frame * channels + c) * 2)
                        sum / channels / PCM_SCALE
                    }
                    return MediaParse.Ok(Pcm(rate, samples))
                }
            }
            at = body + size + (size and 1) // Chunks are padded to even sizes.
        }
        return MediaParse.Refused(if (format == 0) MediaError.BadHeader else MediaError.Truncated)
    }

    /** The index of the newline ending the line at [from], within [MAX_HEADER] bytes, or null. */
    private fun lineEnd(bytes: ByteArray, from: Int): Int? {
        val limit = minOf(bytes.size, from + MAX_HEADER)
        for (i in from until limit) if (bytes[i] == NEWLINE) return i
        return null
    }

    private fun ascii(bytes: ByteArray, at: Int): String =
        if (at + 4 <= bytes.size) String(bytes, at, 4, Charsets.US_ASCII) else ""

    private fun le16(bytes: ByteArray, at: Int): Int =
        (bytes[at].toInt() and BYTE) or ((bytes[at + 1].toInt() and BYTE) shl 8)

    private fun le16signed(bytes: ByteArray, at: Int): Float = le16(bytes, at).toShort().toFloat()

    private fun le32(bytes: ByteArray, at: Int): Int = le16(bytes, at) or (le16(bytes, at + 2) shl 16)
}
