package nook.feature.watch.subtitle

import android.content.ContentResolver
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CancellationException

/**
 * Reads at most [max] bytes from [input]: the bytes, or null when the stream holds more (nothing past max + 1 bytes is
 * ever read or kept). O(n) time, O(max) space.
 */
internal fun readAtMost(input: InputStream, max: Int): ByteArray? {
    val out = ByteArrayOutputStream(minOf(max, INITIAL_CAPACITY))
    val buffer = ByteArray(CHUNK)
    var total = 0
    while (true) {
        val read = input.read(buffer, 0, minOf(buffer.size, max + 1 - total))
        if (read < 0) break
        total += read
        if (total > max) return null
        out.write(buffer, 0, read)
    }
    return out.toByteArray()
}

/**
 * The person's own subtitle file (ADR-105), read once from the content:// URI the system picker granted: through a
 * bounded stream, on the caller's IO dispatcher, straight into the parser. Nothing is copied to Nook's storage, cached
 * or logged; the grant is never taken as persistable, and the bytes are cleared once parsed. The film's player never
 * sees this URI (ADR-075 item 9 holds: it reads the film and nothing else).
 */
internal object SubtitleFiles {
    /** Total: any failure of the provider is Unreadable, never an exception (CLAUDE.md rule 6). */
    fun read(resolver: ContentResolver, uri: Uri): SubtitleResult {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) return SubtitleResult.Refused(SubtitleProblem.Unreadable)
        val bytes = readBounded { resolver.openInputStream(uri) }
            ?: return SubtitleResult.Refused(SubtitleProblem.Unreadable)
        if (bytes === TOO_LARGE) return SubtitleResult.Refused(SubtitleProblem.TooLarge)
        return try {
            SubtitleParser.parse(bytes)
        } finally {
            bytes.fill(0)
        }
    }

    /**
     * The bytes [open] gives, bounded at [SubtitleParser.MAX_BYTES] ([TOO_LARGE] past it), or null when it cannot be
     * read. A provider's own failure crosses Binder as any runtime exception (IllegalStateException,
     * NullPointerException, UnsupportedOperationException and others besides IO and security failures): every one is
     * "unreadable" here (security review). Cancellation is not a failure and passes through.
     */
    @Suppress("TooGenericExceptionCaught", "SwallowedException")
    internal fun readBounded(open: () -> InputStream?): ByteArray? = try {
        open()?.use { readAtMost(it, SubtitleParser.MAX_BYTES) ?: TOO_LARGE }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: IOException) {
        null
    } catch (_: RuntimeException) {
        null
    }

    /** Marks "more than the bound"; never parsed. */
    internal val TOO_LARGE = ByteArray(0)
}

private const val CHUNK = 16 * 1024
private const val INITIAL_CAPACITY = 64 * 1024
