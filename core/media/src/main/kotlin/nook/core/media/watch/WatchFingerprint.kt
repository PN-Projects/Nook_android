package nook.core.media.watch

import java.io.IOException
import java.security.MessageDigest

/** Reads up to [length] bytes at [offset] into [buffer]; returns how many it read, or -1 at the end. */
fun interface RandomRead {
    @Throws(IOException::class)
    fun read(offset: Long, buffer: ByteArray, length: Int): Int
}

/**
 * The file fingerprint (PROTOCOL.md section 8.1): SHA-256 over a domain label, the size, the first, middle and last
 * [EDGE] bytes and [SAMPLES] evenly spaced [SAMPLE] byte blocks. Constant cost whatever the size: at most
 * 3 x 64 KiB + 16 x 4 KiB read, one buffer. It proves two copies are the same file with overwhelming likelihood for
 * real media files; it is not a security boundary (both files are each person's own, and the content never moves).
 */
object WatchFingerprint {
    const val SIZE = 32
    const val EDGE = 64 * 1024
    const val SAMPLE = 4 * 1024
    const val SAMPLES = 16
    private val LABEL = "nook/v1/watch/fingerprint".encodeToByteArray()

    /** The fingerprint of a file of [size] bytes; IOException when it cannot be read (gone, permission lost). */
    @Throws(IOException::class)
    fun of(size: Long, source: RandomRead): ByteArray {
        require(size > 0) { "Invariant: a media file is never empty" }
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(LABEL)
        digest.update(longBytes(size))
        val buffer = ByteArray(EDGE)
        hashRange(digest, source, 0, EDGE, size, buffer)
        hashRange(digest, source, (size / 2 - EDGE / 2).coerceAtLeast(0), EDGE, size, buffer)
        hashRange(digest, source, (size - EDGE).coerceAtLeast(0), EDGE, size, buffer)
        for (i in 0 until SAMPLES) {
            // Evenly spaced across the file, the first at 1/17 and the last at 16/17: never the edges again.
            val offset = size / (SAMPLES + 1) * (i + 1)
            hashRange(digest, source, offset, SAMPLE, size, buffer)
        }
        return digest.digest()
    }

    private fun hashRange(
        digest: MessageDigest,
        source: RandomRead,
        offset: Long,
        length: Int,
        size: Long,
        buffer: ByteArray,
    ) {
        val wanted = minOf(length.toLong(), size - offset).toInt()
        var done = 0
        while (done < wanted) {
            val read = source.read(offset + done, buffer, wanted - done)
            if (read <= 0) throw IOException("short read")
            digest.update(buffer, 0, read)
            done += read
        }
    }

    private fun longBytes(value: Long) =
        ByteArray(Long.SIZE_BYTES) { i -> (value ushr (Long.SIZE_BITS - Byte.SIZE_BITS * (i + 1))).toByte() }
}
