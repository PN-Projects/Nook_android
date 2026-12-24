package nook.feature.watch

import android.content.ContentResolver
import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import nook.core.media.watch.RandomRead
import nook.core.media.watch.WatchFingerprint
import nook.core.protocol.watch.WatchCodec
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer

/** A local copy picked for Watch Together, with what the partner's copy must match. */
internal class PickedFile(
    val uri: Uri,
    val name: String,
    val size: Long,
    val fingerprint: ByteArray,
    val durationMillis: Long
)

/** Why a picked file cannot be used. */
internal enum class PickProblem { Unreadable, Empty, TooLarge }

/**
 * Reads a picked video's name, size and duration and fingerprints it (PROTOCOL.md section 8.1) with constant cost.
 * Blocking: call on an IO dispatcher. Nothing is copied, cached or logged; the name stays in memory for the session.
 */
internal class WatchFiles(private val context: Context) {
    private val resolver: ContentResolver get() = context.contentResolver

    fun inspect(uri: Uri): Result {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) return Result.Failed(PickProblem.Unreadable)
        return try {
            val name = displayName(uri)
            resolver.openFileDescriptor(uri, "r")?.use { descriptor ->
                val size = descriptor.statSize
                when {
                    size <= 0 -> Result.Failed(PickProblem.Empty)
                    size > WatchCodec.MAX_SIZE -> Result.Failed(PickProblem.TooLarge)
                    else -> FileInputStream(descriptor.fileDescriptor).use { stream ->
                        val channel = stream.channel
                        val fingerprint = WatchFingerprint.of(
                            size,
                            RandomRead { offset, buffer, length ->
                                channel.read(ByteBuffer.wrap(buffer, 0, length), offset)
                            }
                        )
                        Result.Picked(PickedFile(uri, name, size, fingerprint, duration(uri)))
                    }
                }
            } ?: Result.Failed(PickProblem.Unreadable)
        } catch (_: IOException) {
            Result.Failed(PickProblem.Unreadable)
        } catch (_: SecurityException) {
            Result.Failed(PickProblem.Unreadable)
        } catch (_: IllegalArgumentException) {
            Result.Failed(PickProblem.Unreadable)
        }
    }

    private fun displayName(uri: Uri): String {
        val raw = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getString(0) else null
        }
        return WatchNames.clean(raw ?: "").ifEmpty { FALLBACK_NAME }
    }

    private fun duration(uri: Uri): Long {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
                ?.coerceIn(0, WatchCodec.MAX_POSITION_MILLIS) ?: 0
        } catch (_: RuntimeException) {
            0
        } finally {
            retriever.release()
        }
    }

    sealed interface Result {
        class Picked(val file: PickedFile) : Result

        data class Failed(val problem: PickProblem) : Result
    }

    private companion object {
        const val FALLBACK_NAME = "Video"
    }
}

/**
 * Names cross to the partner's screen (security review L2): control, format (direction overrides, joiners, tags),
 * line and paragraph separators, private-use, unassigned and lone surrogate code points are removed, runs of
 * combining marks are cut to [MAX_MARKS], and the length is bounded in UTF-8 bytes. O(n).
 */
internal object WatchNames {
    fun clean(raw: String): String {
        val visible = StringBuilder()
        var marks = 0
        var at = 0
        while (at < raw.length) {
            val point = raw.codePointAt(at)
            at += Character.charCount(point)
            val type = Character.getType(point)
            val mark = type == Character.NON_SPACING_MARK.toInt() || type == Character.ENCLOSING_MARK.toInt() ||
                type == Character.COMBINING_SPACING_MARK.toInt()
            val hidden = type in HIDDEN_TYPES
            if (!hidden) marks = if (mark) marks + 1 else 0
            if (!hidden && marks <= MAX_MARKS) {
                visible.appendCodePoint(if (Character.isWhitespace(point)) ' '.code else point)
            }
        }
        return bound(visible.toString().trim())
    }

    private fun bound(visible: String): String {
        // One pass, by code point, so a pair is never split and the UTF-8 bound is exact. O(n).
        val bounded = StringBuilder()
        var bytes = 0
        var index = 0
        while (index < visible.length) {
            val point = visible.codePointAt(index)
            val size = when {
                point < ONE_BYTE -> 1
                point < TWO_BYTES -> 2
                point < THREE_BYTES -> THREE
                else -> FOUR
            }
            if (bytes + size > WatchCodec.MAX_NAME_BYTES) break
            bounded.appendCodePoint(point)
            bytes += size
            index += Character.charCount(point)
        }
        return bounded.toString()
    }

    private const val MAX_MARKS = 2
    private val HIDDEN_TYPES = setOf(
        Character.CONTROL,
        Character.FORMAT,
        Character.LINE_SEPARATOR,
        Character.PARAGRAPH_SEPARATOR,
        Character.PRIVATE_USE,
        Character.UNASSIGNED,
        Character.SURROGATE,
    ).map { it.toInt() }.toSet()
    private const val ONE_BYTE = 0x80
    private const val TWO_BYTES = 0x800
    private const val THREE_BYTES = 0x10000
    private const val THREE = 3
    private const val FOUR = 4
}
