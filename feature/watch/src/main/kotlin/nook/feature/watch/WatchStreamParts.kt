package nook.feature.watch

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import nook.core.media.watch.StreamClient
import nook.core.media.watch.StreamSource
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/**
 * The host's picked film read at any offset (ADR-076): one read-only descriptor from the picker's grant and a
 * positional file channel, so concurrent reads never move a shared position. Nothing is copied or cached.
 */
internal class ContentStreamSource private constructor(
    private val descriptor: ParcelFileDescriptor,
    private val stream: FileInputStream,
) : StreamSource {
    private val channel: FileChannel = stream.channel

    override fun size(): Long = channel.size()

    override fun readFully(offset: Long, target: ByteArray, length: Int) {
        val buffer = ByteBuffer.wrap(target, 0, length)
        var at = offset
        while (buffer.hasRemaining()) {
            val read = channel.read(buffer, at)
            if (read < 0) throw IOException("short file")
            at += read
        }
    }

    override fun close() {
        runCatching { stream.close() }
        runCatching { descriptor.close() }
    }

    companion object {
        /** Null when the file cannot be opened any more (gone, permission lost). */
        fun open(context: Context, uri: Uri): ContentStreamSource? = try {
            val descriptor = context.contentResolver.openFileDescriptor(uri, "r")
            descriptor?.let { ContentStreamSource(it, FileInputStream(it.fileDescriptor)) }
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}

/**
 * The guest player's only data source in Stream mode (ADR-076): every read goes to [client], which asks the host
 * over the session's stream channel. No HTTP or other network source exists in the player, so nothing can leave the
 * phone from here. Reads block the player's loading thread and answer its interrupt (a seek or a release) at once.
 */
@OptIn(UnstableApi::class)
internal class StreamDataSource(private val client: StreamClient) : BaseDataSource(true) {
    private var uri: Uri? = null
    private var position = 0L
    private var remaining = 0L
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        if (dataSpec.position > client.size) {
            throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        }
        transferInitializing(dataSpec)
        uri = dataSpec.uri
        position = dataSpec.position
        val rest = client.size - position
        remaining = if (dataSpec.length == C.LENGTH_UNSET.toLong()) rest else minOf(dataSpec.length, rest)
        opened = true
        transferStarted(dataSpec)
        return remaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val count = client.read(position, buffer, offset, minOf(length.toLong(), remaining).toInt())
        if (count == StreamClient.END_OF_INPUT) return C.RESULT_END_OF_INPUT
        position += count
        remaining -= count
        bytesTransferred(count)
        return count
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        uri = null
        if (opened) {
            opened = false
            transferEnded()
        }
    }

    companion object {
        /** A name for the player's media item; it is never resolved (only [StreamDataSource] reads). */
        val FILM: Uri = "nook-stream:film".toUri()
    }
}
