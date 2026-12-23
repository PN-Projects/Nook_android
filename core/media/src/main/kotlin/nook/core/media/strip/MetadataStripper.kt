// Byte offsets and field widths below are those of the format specifications cited in each KDoc.
@file:Suppress("MagicNumber")

package nook.core.media.strip

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** The container formats Nook can clean without re-encoding (INTIMATE_MEDIA_PROTECTION.md FR-MEDIA-2, ADR-068). */
enum class StripFormat { Jpeg, Png, WebP, Gif, IsoMedia }

/** What a strip pass removed: counts only, never the content (it may hold a location). */
data class StripReport(val removedBlocks: Int, val bytesOut: Long)

/**
 * Removes metadata from a media file while copying it, without touching the encoded pixels or samples.
 *
 * Every stripper is total: malformed input yields MEDIA_UNSUPPORTED_FORMAT (or MEDIA_SIZE_LIMIT_EXCEEDED), never a
 * crash, and memory stays bounded by [maxBuffered] whatever the input claims. The caller must discard [OutputStream]
 * contents on failure (the vault does: a failed write is shredded).
 */
object MetadataStripper {
    /** The largest structure held in memory at once (an MP4 moov box, a whole WebP file). */
    const val DEFAULT_MAX_BUFFERED = 64L * 1024 * 1024

    /** The format by magic bytes, or null when it is none Nook can clean. Reads nothing past [head]. */
    fun detect(head: ByteArray): StripFormat? = when {
        head.startsWith(JPEG_MAGIC) -> StripFormat.Jpeg
        head.startsWith(PNG_MAGIC) -> StripFormat.Png
        head.size >= WEBP_HEAD && head.startsWith(RIFF) && head.copyOfRange(8, 12).contentEquals(WEBP) ->
            StripFormat.WebP
        head.startsWith(GIF87) || head.startsWith(GIF89) -> StripFormat.Gif
        IsoMediaStripper.looksLikeMovie(head) -> StripFormat.IsoMedia
        else -> null
    }

    fun strip(
        format: StripFormat,
        input: InputStream,
        output: OutputStream,
        maxBytes: Long,
        maxBuffered: Long = DEFAULT_MAX_BUFFERED,
    ): Outcome<StripReport> {
        // Byte-wise parsers read and write through buffers, never one system call per byte.
        val source = BoundedInput(BufferedInputStream(input, IO_BUFFER), maxBytes)
        val sink = CountingOutput(BufferedOutputStream(output, IO_BUFFER))
        return try {
            val removed = when (format) {
                StripFormat.Jpeg -> JpegStripper.strip(source, sink)
                StripFormat.Png -> PngStripper.strip(source, sink)
                StripFormat.WebP -> WebPStripper.strip(source, sink, maxBuffered)
                StripFormat.Gif -> GifStripper.strip(source, sink)
                StripFormat.IsoMedia -> IsoMediaStripper.strip(source, sink, maxBuffered)
            }
            sink.flush()
            Outcome.Success(StripReport(removed, sink.count))
        } catch (tooLarge: TooLarge) {
            failure(ErrorCode.MEDIA_SIZE_LIMIT_EXCEEDED, cause = tooLarge)
        } catch (malformed: Malformed) {
            failure(ErrorCode.MEDIA_UNSUPPORTED_FORMAT, cause = malformed)
        } catch (eof: EOFException) {
            failure(ErrorCode.MEDIA_UNSUPPORTED_FORMAT, cause = eof)
        } catch (io: IOException) {
            failure(ErrorCode.STORAGE_IO, cause = io)
        }
    }

    private fun ByteArray.startsWith(prefix: ByteArray): Boolean =
        size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }

    private const val IO_BUFFER = 64 * 1024

    /** Bytes [detect] wants to see. */
    const val HEAD_SIZE = 32
    private const val WEBP_HEAD = 12
    private val JPEG_MAGIC = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
    private val PNG_MAGIC = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte())
    private val RIFF = "RIFF".toByteArray(Charsets.US_ASCII)
    private val WEBP = "WEBP".toByteArray(Charsets.US_ASCII)
    private val GIF87 = "GIF87a".toByteArray(Charsets.US_ASCII)
    private val GIF89 = "GIF89a".toByteArray(Charsets.US_ASCII)
}

/** Input that is not the format it claims to be. Stackless: malformed input is expected and fuzzed. */
internal class Malformed(what: String) : IOException(what, null) {
    override fun fillInStackTrace(): Throwable = this
}

/** Throws [Malformed] unless [valid]: one place for the parsers' structural checks. */
internal fun ensure(valid: Boolean, what: String) {
    if (!valid) throw Malformed(what)
}

/** More input than the caller allowed. */
internal class TooLarge : IOException("size limit") {
    override fun fillInStackTrace(): Throwable = this
}

/** Reads with a hard cap on the total, and with exact-length helpers that fail on a short input. */
internal class BoundedInput(private val input: InputStream, private val limit: Long) {
    var position = 0L
        private set
    private var peeked = -1

    /** One byte, or -1 at the end. */
    fun read(): Int {
        if (peeked >= 0) return peeked.also { peeked = -1 }.also { position++ }
        val b = input.read()
        if (b >= 0) count(1)
        return b
    }

    fun peek(): Int {
        if (peeked < 0) peeked = input.read()
        return peeked
    }

    fun byte(): Int {
        val b = read()
        if (b < 0) throw EOFException()
        return b
    }

    fun readFully(target: ByteArray, offset: Int = 0, length: Int = target.size) {
        var done = 0
        if (length > 0 && peeked >= 0) {
            target[offset] = peeked.toByte()
            peeked = -1
            position++
            done = 1
        }
        while (done < length) {
            val n = input.read(target, offset + done, length - done)
            if (n < 0) throw EOFException()
            count(n.toLong())
            done += n
        }
    }

    fun exact(length: Int): ByteArray = ByteArray(length).also { readFully(it) }

    /** Copies exactly [length] bytes through a bounded buffer. */
    fun copy(length: Long, out: OutputStream?) {
        var left = length
        val buffer = ByteArray(BUFFER)
        while (left > 0) {
            val n = minOf(left, BUFFER.toLong()).toInt()
            readFully(buffer, 0, n)
            out?.write(buffer, 0, n)
            left -= n
        }
    }

    /** Copies everything left. */
    fun copyRest(out: OutputStream) {
        if (peeked >= 0) out.write(read())
        val buffer = ByteArray(BUFFER)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) return
            count(n.toLong())
            out.write(buffer, 0, n)
        }
    }

    /** Reads and discards everything left; returns how many bytes that was. */
    fun skipRest(): Long {
        // OutputStream.nullOutputStream() needs API 33; minSdk is 26.
        val counter = CountingOutput(Discard)
        copyRest(counter)
        return counter.count
    }

    private object Discard : OutputStream() {
        override fun write(b: Int) = Unit

        override fun write(b: ByteArray, off: Int, len: Int) = Unit
    }

    /** True when nothing is left. */
    fun atEnd(): Boolean = peek() < 0

    private fun count(n: Long) {
        position += n
        if (position > limit) throw TooLarge()
    }

    private companion object {
        const val BUFFER = 64 * 1024
    }
}

internal class CountingOutput(private val out: OutputStream) : OutputStream() {
    var count = 0L
        private set

    override fun write(b: Int) {
        out.write(b)
        count++
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        out.write(b, off, len)
        count += len
    }

    override fun flush() = out.flush()
}

internal fun u16be(b: ByteArray, at: Int): Int = (b[at].toInt() and 0xFF shl 8) or (b[at + 1].toInt() and 0xFF)

internal fun u32be(b: ByteArray, at: Int): Long =
    (0 until 4).fold(0L) { acc, i -> (acc shl 8) or (b[at + i].toLong() and 0xFF) }

internal fun u32le(b: ByteArray, at: Int): Long =
    (3 downTo 0).fold(0L) { acc, i -> (acc shl 8) or (b[at + i].toLong() and 0xFF) }

internal fun putU32le(b: ByteArray, at: Int, value: Long) {
    for (i in 0 until 4) b[at + i] = (value shr (8 * i) and 0xFF).toByte()
}
