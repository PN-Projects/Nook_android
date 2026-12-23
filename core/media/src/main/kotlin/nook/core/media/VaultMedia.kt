package nook.core.media

import android.graphics.Bitmap
import android.media.MediaDataSource
import kotlinx.coroutines.withContext
import nook.core.common.error.ErrorCode
import nook.core.common.platform.DispatcherProvider
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.media.strip.MetadataStripper
import nook.core.storage.StorageSession
import nook.core.storage.UnlockedStorage
import nook.core.storage.vault.AttachmentVault
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import javax.inject.Inject
import javax.inject.Singleton

/** Where one vault file is: its row's id, random file name and wrapped key. Never logged. */
class VaultRef(val attachmentId: String, val fileName: String, wrappedFileKey: ByteArray) {
    val wrappedFileKey: ByteArray = wrappedFileKey.copyOf()

    override fun toString(): String = "VaultRef(redacted)"
}

/**
 * Reads vault files for viewing (FR-MEDIA-4): plaintext exists only in memory, decrypted as it is read through the
 * vault's streams, which are revoked when the app locks. No path to a plaintext file ever exists, and nothing is
 * cached here: callers drop bitmaps and players when they leave the screen.
 */
@Singleton
class VaultMedia @Inject constructor(
    private val session: StorageSession,
    private val dispatchers: DispatcherProvider,
) {
    /** A photo scaled to at most [maxSide] on its longer side; a corrupt or tampered file fails, never half-shows. */
    suspend fun image(ref: VaultRef, maxSide: Int): Outcome<Bitmap> = within { storage ->
        val open = {
            when (val opened = storage.vault.openStream(ref.attachmentId, ref.fileName, ref.wrappedFileKey)) {
                is Outcome.Success -> opened.value
                is Outcome.Failure -> throw IOException("vault stream refused")
            }
        }
        MediaImporter.decodeSampled(open, maxSide)?.let { Outcome.Success(it) }
            ?: failure(ErrorCode.MEDIA_DECODER_FAILURE)
    }

    /**
     * A whole file in memory, for a decoder that needs all of it (a GIF becoming a sticker, STICKERS.md section 3):
     * MEDIA_SIZE_LIMIT_EXCEEDED past [maxBytes], checked while reading, so the allocation never follows the file.
     */
    suspend fun bytes(ref: VaultRef, maxBytes: Int): Outcome<ByteArray> = within { storage ->
        when (val opened = storage.vault.openStream(ref.attachmentId, ref.fileName, ref.wrappedFileKey)) {
            is Outcome.Failure -> opened
            is Outcome.Success -> try {
                opened.value.use { input ->
                    val out = WipingOutput()
                    val buffer = ByteArray(AttachmentVault.BUFFER_SIZE)
                    // Plaintext copies are overwritten on every path (security review M6A L4). Copies the stream
                    // left behind while growing are only dropped: see ADR-070.
                    try {
                        var total = 0
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            total += read
                            if (total > maxBytes) return@use failure(ErrorCode.MEDIA_SIZE_LIMIT_EXCEEDED)
                            out.write(buffer, 0, read)
                        }
                        Outcome.Success(out.toByteArray())
                    } finally {
                        buffer.fill(0)
                        out.wipe()
                    }
                }
            } catch (error: IOException) {
                failure(AttachmentVault.readError(error), cause = error)
            }
        }
    }

    /** A growing buffer whose final backing array can be overwritten. */
    private class WipingOutput : java.io.ByteArrayOutputStream() {
        fun wipe() = buf.fill(0)
    }

    /** A source for the platform player (video, voice notes), reading the vault with random access. */
    suspend fun playback(ref: VaultRef): Outcome<MediaDataSource> = within { storage ->
        when (val opened = storage.vault.openSeekable(ref.attachmentId, ref.fileName, ref.wrappedFileKey)) {
            is Outcome.Failure -> opened
            is Outcome.Success -> Outcome.Success(VaultPlayback(opened.value))
        }
    }

    /**
     * Writes the plaintext to [target], a place the person chose after a warning and re-authentication (the export
     * flow, FR-MEDIA-17): the only way a file leaves the vault. Photos and videos go through the metadata stripper
     * again on the way out, so even a file a modified partner app sent uncleaned leaves without location or device
     * tags; other files are copied as they are. A photo or video ([media]) in a format the stripper does not know
     * is refused (MEDIA_UNSUPPORTED_FORMAT), never copied raw (security review M4). [maxBytes] is the item's recorded
     * size. Returns the bytes written.
     */
    suspend fun export(ref: VaultRef, target: OutputStream, maxBytes: Long, media: Boolean): Outcome<Long> =
        within { storage ->
            when (val opened = storage.vault.openStream(ref.attachmentId, ref.fileName, ref.wrappedFileKey)) {
                is Outcome.Failure -> opened
                is Outcome.Success -> try {
                    BufferedInputStream(opened.value, AttachmentVault.BUFFER_SIZE).use {
                        exportFrom(it, target, maxBytes, media)
                    }
                } catch (error: IOException) {
                    failure(AttachmentVault.readError(error), cause = error)
                }
            }
        }

    private fun exportFrom(
        input: BufferedInputStream,
        target: OutputStream,
        maxBytes: Long,
        media: Boolean,
    ): Outcome<Long> {
        input.mark(MetadataStripper.HEAD_SIZE)
        val head = ByteArray(MetadataStripper.HEAD_SIZE)
        val headLength = input.readNBytesCompat(head)
        input.reset()
        val format = MetadataStripper.detect(head.copyOf(headLength))
        head.fill(0)
        return if (format == null) {
            if (media) failure(ErrorCode.MEDIA_UNSUPPORTED_FORMAT) else Outcome.Success(copy(input, target))
        } else {
            when (val stripped = MetadataStripper.strip(format, input, target, maxBytes)) {
                is Outcome.Failure -> stripped
                is Outcome.Success -> Outcome.Success(stripped.value.bytesOut)
            }
        }
    }

    /** Reads until [buffer] is full or the stream ends (InputStream.readNBytes needs API 33). */
    private fun InputStream.readNBytesCompat(buffer: ByteArray): Int {
        var total = 0
        while (total < buffer.size) {
            val read = read(buffer, total, buffer.size - total)
            if (read < 0) break
            total += read
        }
        return total
    }

    private suspend fun <T> within(block: (UnlockedStorage) -> Outcome<T>): Outcome<T> {
        val outer = session.withStorage { storage ->
            withContext(dispatchers.io) {
                try {
                    block(storage)
                } catch (error: IOException) {
                    failure(AttachmentVault.readError(error), cause = error)
                }
            }
        }
        return when (outer) {
            is Outcome.Failure -> outer
            is Outcome.Success -> outer.value
        }
    }

    private fun copy(input: InputStream, output: OutputStream): Long {
        val buffer = ByteArray(AttachmentVault.BUFFER_SIZE)
        var total = 0L
        try {
            var read = input.read(buffer)
            while (read >= 0) {
                output.write(buffer, 0, read)
                total += read
                read = input.read(buffer)
            }
        } finally {
            buffer.fill(0)
        }
        return total
    }
}

/**
 * The platform player's view of a vault file: positional reads through the decrypting channel, serialized (the
 * player may call from more than one thread). After lock the channel is revoked and reads fail, so playback stops.
 */
private class VaultPlayback(private val channel: SeekableByteChannel) : MediaDataSource() {
    private val lock = Any()

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int = synchronized(lock) {
        if (size == 0) return 0
        val total = channel.size()
        if (position >= total) return -1
        channel.position(position)
        val target = ByteBuffer.wrap(buffer, offset, minOf(size.toLong(), total - position).toInt())
        var read = 0
        while (target.hasRemaining()) {
            val n = channel.read(target)
            if (n < 0) break
            read += n
        }
        if (read == 0) -1 else read
    }

    override fun getSize(): Long = synchronized(lock) { channel.size() }

    override fun close() = synchronized(lock) { channel.close() }
}
