package nook.core.history.archive

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.crypto.primitive.StreamingFileCipher
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/** A typed stop inside the archive readers; converted to an Outcome at their boundary. No stack trace. */
internal class ArchiveStop(val code: ErrorCode) : IOException(null, null) {
    override fun fillInStackTrace(): Throwable = this
}

/**
 * Writes records as type (u8), payload length (u32) and payload (ADR-082 item 3). Every record but a Chunk is decoded
 * again before it is written, so the writer can never produce a record the reader refuses (protocol review H2); one
 * that would is a typed stop (STORAGE_CORRUPT), never an exception the caller does not expect. The payload is zeroed
 * once written: it may hold message text or file bytes.
 */
internal class RecordWriter(private val out: OutputStream) {
    fun write(record: ArchiveRecord) {
        val payload = ArchiveCodec.encode(record)
        try {
            if (!fits(record, payload)) throw ArchiveStop(ErrorCode.STORAGE_CORRUPT)
            val length = payload.size
            out.write(ArchiveCodec.type(record))
            out.write(ByteArray(Int.SIZE_BYTES) { (length ushr ((Int.SIZE_BYTES - 1 - it) * Byte.SIZE_BITS)).toByte() })
            out.write(payload)
        } finally {
            payload.fill(0)
        }
    }

    companion object {
        /** The reader would accept [record] as written. */
        fun fits(record: ArchiveRecord): Boolean = ArchiveCodec.encode(record).let { payload ->
            fits(record, payload).also { payload.fill(0) }
        }

        private fun fits(record: ArchiveRecord, payload: ByteArray): Boolean {
            if (payload.size > ArchiveLimits.MAX_RECORD_BYTES) return false
            if (record is ArchiveRecord.Chunk) return true
            return ArchiveCodec.decode(ArchiveCodec.type(record), payload) is Outcome.Success
        }
    }
}

/**
 * Reads records from the decrypted body. [next] returns null only at a clean end of stream (between records);
 * anything cut inside a record is STORAGE_ARCHIVE_INVALID. Failures are thrown as [ArchiveStop] with their code:
 * a failed segment (wrong passphrase, tampering, truncation) is STORAGE_ARCHIVE_UNREADABLE, a read error STORAGE_IO.
 * Memory: one payload of at most [ArchiveLimits.MAX_RECORD_BYTES], allocated only after its length was checked.
 */
internal class RecordReader(private val input: InputStream) {
    private val head = ByteArray(HEAD_BYTES)

    fun next(): ArchiveRecord? {
        val first = guarded { input.read() }
        if (first < 0) return null
        readFully(head, LENGTH_BYTES)
        var length = 0L
        for (i in 0 until LENGTH_BYTES) length = (length shl BYTE_BITS) or (head[i].toLong() and BYTE_MASK)
        if (length > ArchiveLimits.MAX_RECORD_BYTES) throw ArchiveStop(ErrorCode.STORAGE_ARCHIVE_INVALID)
        val payload = ByteArray(length.toInt())
        readFully(payload, payload.size)
        return when (val decoded = ArchiveCodec.decode(first, payload)) {
            is Outcome.Success -> decoded.value
            is Outcome.Failure -> throw ArchiveStop(decoded.error.code)
        }
    }

    private fun readFully(target: ByteArray, count: Int) {
        var filled = 0
        while (filled < count) {
            val n = guarded { input.read(target, filled, count - filled) }
            if (n < 0) throw ArchiveStop(ErrorCode.STORAGE_ARCHIVE_INVALID)
            filled += n
        }
    }

    private inline fun guarded(block: () -> Int): Int = try {
        block()
    } catch (stop: ArchiveStop) {
        throw stop
    } catch (_: StreamingFileCipher.AuthenticationFailedException) {
        throw ArchiveStop(ErrorCode.STORAGE_ARCHIVE_UNREADABLE)
    } catch (_: EOFException) {
        throw ArchiveStop(ErrorCode.STORAGE_ARCHIVE_UNREADABLE)
    } catch (_: IOException) {
        throw ArchiveStop(ErrorCode.STORAGE_IO)
    }

    private companion object {
        const val LENGTH_BYTES = 4
        const val HEAD_BYTES = 4
        const val BYTE_BITS = 8
        const val BYTE_MASK = 0xFFL
    }
}

/** One message of an archive with what belongs to it, as the walker hands it over. */
class ArchiveItem(
    val message: ArchiveRecord.Message,
    val reactions: List<ArchiveRecord.Reaction>,
    val attachment: ArchiveRecord.Attachment?,
) {
    override fun toString(): String = "ArchiveItem(${message.kind})"
}

/** What a walk sees; [file] must be read to its end or left alone (the walker drains it). */
internal interface ArchiveVisitor {
    suspend fun item(item: ArchiveItem, file: InputStream?)
    suspend fun watch(record: ArchiveRecord.Watch)
}

/**
 * Walks an archive's records and checks every rule of ADR-082 items 3 and 5 as it goes: one Manifest of content
 * version 1 first; messages in strictly increasing identifier order, each with at most one reaction per person and,
 * for media, exactly one attachment of its kind and identifier whose chunks add up to its size and hash to its
 * content hash; watch progress after the messages, in strictly increasing order; one End whose counts match; and
 * nothing after it. Any break is an [ArchiveStop] with STORAGE_ARCHIVE_INVALID (or the reader's code).
 *
 * Time O(archive size); memory one record plus one message's reactions (at most two).
 */
internal class ArchiveWalker(input: InputStream) {
    private val reader = RecordReader(input)
    private var ahead: ArchiveRecord? = null
    private var messages = 0L
    private var reactions = 0L
    private var attachments = 0L
    private var watched = 0L
    private var fileBytes = 0L
    lateinit var manifest: ArchiveRecord.Manifest
        private set

    suspend fun walk(visitor: ArchiveVisitor): ArchiveRecord.End {
        manifest = take() as? ArchiveRecord.Manifest ?: invalid()
        if (manifest.contentVersion != ArchiveLimits.CONTENT_VERSION) {
            throw ArchiveStop(
                ErrorCode.STORAGE_ARCHIVE_UNSUPPORTED
            )
        }
        var lastId: String? = null
        var lastWatch: String? = null
        while (true) {
            when (val record = take()) {
                is ArchiveRecord.Message -> {
                    if (lastWatch != null || (lastId != null && record.id <= lastId)) invalid()
                    lastId = record.id
                    message(record, visitor)
                }
                is ArchiveRecord.Watch -> {
                    if (lastWatch != null && record.fingerprint <= lastWatch) invalid()
                    lastWatch = record.fingerprint
                    watched++
                    visitor.watch(record)
                }
                is ArchiveRecord.End -> return finish(record)
                else -> invalid()
            }
        }
    }

    private suspend fun message(message: ArchiveRecord.Message, visitor: ArchiveVisitor) {
        messages++
        val found = mutableListOf<ArchiveRecord.Reaction>()
        while (peek() is ArchiveRecord.Reaction) {
            val reaction = take() as ArchiveRecord.Reaction
            if (found.any { it.mine == reaction.mine }) invalid()
            found += reaction
        }
        reactions += found.size
        if (message.attachmentId == null) {
            visitor.item(ArchiveItem(message, found, null), null)
            return
        }
        val attachment = take() as? ArchiveRecord.Attachment ?: invalid()
        if (attachment.id != message.attachmentId || attachment.kind != message.kind) invalid()
        attachments++
        fileBytes += attachment.byteSize
        val file = FileStream(attachment)
        try {
            visitor.item(ArchiveItem(message, found, attachment), file)
        } catch (failure: IOException) {
            // A visitor's read failed inside the file: the file's own stop (hash, size, segment) is the cause.
            throw file.stop ?: failure
        }
        file.stop?.let { throw it }
        file.drain()
    }

    private fun finish(end: ArchiveRecord.End): ArchiveRecord.End {
        val counted = ArchiveRecord.End(messages, reactions, attachments, watched, fileBytes)
        if (end != counted || reader.next() != null) invalid()
        return end
    }

    private fun take(): ArchiveRecord = ahead?.also { ahead = null } ?: reader.next() ?: invalid()

    private fun peek(): ArchiveRecord? = ahead ?: reader.next().also { ahead = it }

    private fun invalid(): Nothing = throw ArchiveStop(ErrorCode.STORAGE_ARCHIVE_INVALID)

    /**
     * The bytes of one attachment, read from its chunk records. At the declared size it checks the SHA-256 against
     * the content hash before reporting the end, so a reader that reached -1 holds the exact recorded file.
     */
    private inner class FileStream(private val attachment: ArchiveRecord.Attachment) : InputStream() {
        private val digest = MessageDigest.getInstance("SHA-256")
        private val one = ByteArray(1)
        private var chunk: ByteArray = EMPTY
        private var at = 0
        private var remaining = attachment.byteSize
        private var verified = false
        var stop: ArchiveStop? = null
            private set

        override fun read(): Int = if (read(one, 0, 1) < 0) -1 else one[0].toInt() and BYTE_MASK

        override fun read(target: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (at == chunk.size && !refill()) return -1
            val n = minOf(length, chunk.size - at)
            chunk.copyInto(target, offset, at, at + n)
            at += n
            return n
        }

        /** Reads what the visitor left, so the walk continues at the next record. */
        fun drain() {
            while (at < chunk.size || refill()) at = chunk.size
        }

        private fun refill(): Boolean = guard {
            if (remaining == 0L) {
                if (!verified) {
                    verified = true
                    if (!MessageDigest.isEqual(digest.digest(), attachment.contentHash)) invalid()
                }
                return@guard false
            }
            val next = reader.next() as? ArchiveRecord.Chunk ?: invalid()
            // Every chunk but the last is full: one encoding per file (protocol review L6).
            val size = next.bytes.size
            if (size > remaining || (size < ArchiveLimits.CHUNK_BYTES && size.toLong() != remaining)) invalid()
            remaining -= size
            digest.update(next.bytes)
            chunk.fill(0)
            chunk = next.bytes
            at = 0
            true
        }

        private inline fun <T> guard(block: () -> T): T = try {
            block()
        } catch (failure: ArchiveStop) {
            stop = stop ?: failure
            throw failure
        }
    }

    private companion object {
        val EMPTY = ByteArray(0)
        const val BYTE_MASK = 0xFF
    }
}
