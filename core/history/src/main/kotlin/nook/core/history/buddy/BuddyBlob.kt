package nook.core.history.buddy

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.crypto.SecretBytes
import nook.core.crypto.buddy.BuddyCipher
import nook.core.crypto.buddy.BuddyHeader
import nook.core.crypto.primitive.StreamingFileCipher
import nook.core.stickers.webp.WebPContainer
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/** What a written blob holds, and [omitted] items left out (a sticker file the vault no longer has, a bad row). */
data class BuddyCounts(val settings: Int, val stickers: Int, val packs: Int, val memberships: Int, val omitted: Int)

/** A typed stop inside the blob readers and writer; converted to an Outcome at their boundary. No stack trace. */
internal class BuddyStop(val code: ErrorCode) : IOException(null, null) {
    override fun fillInStackTrace(): Throwable = this
}

/**
 * Writes a buddy backup blob (ADR-104 item 5): the header, then one streaming ciphertext of records in the order the
 * reader demands. Every record is decoded again before it is written, so the writer never produces a blob its reader
 * refuses; a row that would not fit is left out and counted. A sticker's bytes are read whole (at most 1.5 MiB),
 * checked against its hash and size, and only then written; no plaintext touches a file.
 *
 * Time O(blob size + n log n) for sorting n records; memory one sticker plus the snapshot's metadata.
 */
internal object BuddyBlobWriter {
    fun write(
        key: SecretBytes,
        header: BuddyHeader,
        snapshot: BuddySnapshot,
        parts: Int,
        builtAtMillis: Long,
        files: BuddyStickerFiles,
        target: OutputStream,
    ): Outcome<BuddyCounts> {
        // The cap is counted here, on the blob's own bytes, so an over-size blob fails as a size limit everywhere.
        val out = when (val opened = BuddyCipher.encrypting(key, header, Capped(target, BuddyLimits.MAX_BLOB_BYTES))) {
            is Outcome.Failure -> return opened
            is Outcome.Success -> opened.value
        }
        return try {
            out.use { Outcome.Success(Run(out, files).write(snapshot, parts, builtAtMillis)) }
        } catch (stop: BuddyStop) {
            failure(stop.code)
        } catch (_: IOException) {
            failure(ErrorCode.STORAGE_IO)
        }
    }

    /** Counts what reaches [target]; past [max] bytes it stops with MEDIA_SIZE_LIMIT_EXCEEDED. Leaves it open. */
    private class Capped(private val target: OutputStream, private val max: Long) : OutputStream() {
        private var count = 0L

        override fun write(b: Int) {
            grow(1)
            target.write(b)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            grow(len)
            target.write(b, off, len)
        }

        override fun flush() = target.flush()

        override fun close() = target.flush()

        private fun grow(by: Int) {
            count += by
            if (count > max) throw BuddyStop(ErrorCode.MEDIA_SIZE_LIMIT_EXCEEDED)
        }
    }

    private class Run(private val out: OutputStream, private val files: BuddyStickerFiles) {
        var omitted = 0

        fun write(snapshot: BuddySnapshot, parts: Int, builtAtMillis: Long): BuddyCounts {
            emit(BuddyRecord.Manifest(BuddyLimits.CONTENT_VERSION, builtAtMillis, parts))
            val settings = if (parts and BuddyLimits.PART_SETTINGS != 0) {
                snapshot.settings.filter { BuddySettings.allowed(it.key, it.value) && fits(it) }
                    .distinctBy { it.key }.sortedBy { it.key }.take(BuddyLimits.MAX_SETTINGS)
            } else {
                emptyList()
            }
            settings.forEach(::emit)
            val stickers = if (parts and BuddyLimits.PART_STICKERS != 0) stickers(snapshot) else emptySet()
            val packs = if (stickers.isEmpty() && parts and BuddyLimits.PART_STICKERS == 0) {
                emptyList()
            } else {
                snapshot.packs.filter(::fits).distinctBy { it.id }.sortedBy { it.id }.take(BuddyLimits.MAX_PACKS)
            }
            packs.forEach(::emit)
            val packIds = packs.mapTo(HashSet()) { it.id }
            val members = snapshot.memberships
                .filter { it.packId in packIds && Hex.of(it.hash) in stickers && fits(it) }
                .sortedWith(compareBy<BuddyRecord.Membership> { it.packId }.thenBy { Hex.of(it.hash) })
                .distinctBy { it.packId to Hex.of(it.hash) }
                .take(BuddyLimits.MAX_MEMBERSHIPS)
            omitted += snapshot.memberships.size - members.size
            members.forEach(::emit)
            emit(BuddyRecord.End(settings.size, stickers.size, packs.size, members.size, stickerBytes))
            return BuddyCounts(settings.size, stickers.size, packs.size, members.size, omitted)
        }

        private var stickerBytes = 0L

        /** Writes every sticker whose file still matches its row; returns the hex hashes written. */
        private fun stickers(snapshot: BuddySnapshot): Set<String> {
            val written = LinkedHashSet<String>()
            snapshot.stickers.distinctBy { Hex.of(it.record.hash) }.sortedBy { Hex.of(it.record.hash) }
                .take(BuddyLimits.MAX_STICKERS)
                .forEach { row ->
                    val bytes = read(row)
                    if (bytes == null || !fits(row.record)) {
                        omitted++
                        return@forEach
                    }
                    try {
                        emit(row.record)
                        var at = 0
                        while (at < bytes.size) {
                            val n = minOf(BuddyLimits.CHUNK_BYTES, bytes.size - at)
                            val chunk = bytes.copyOfRange(at, at + n)
                            try {
                                emit(BuddyRecord.Chunk(chunk))
                            } finally {
                                chunk.fill(0)
                            }
                            at += n
                        }
                    } finally {
                        bytes.fill(0)
                    }
                    stickerBytes += row.record.byteSize
                    written += Hex.of(row.record.hash)
                }
            return written
        }

        /** The sticker's bytes when the vault holds exactly the recorded file; null otherwise. */
        private fun read(row: BuddyStickerRow): ByteArray? {
            val input = files.open(row) ?: return null
            val bytes = ByteArray(row.record.byteSize)
            val whole = try {
                input.use { readFully(it, bytes) && it.read() < 0 }
            } catch (_: IOException) {
                false
            }
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            if (whole && MessageDigest.isEqual(digest, row.record.hash)) return bytes
            bytes.fill(0)
            return null
        }

        private fun emit(record: BuddyRecord) {
            val payload = BuddyRecordCodec.encode(record)
            try {
                if (payload.size > BuddyLimits.MAX_RECORD_BYTES) throw BuddyStop(ErrorCode.STORAGE_CORRUPT)
                out.write(BuddyRecordCodec.type(record))
                val length = payload.size
                out.write(ByteArray(Int.SIZE_BYTES) { (length ushr ((Int.SIZE_BYTES - 1 - it) * BYTE_BITS)).toByte() })
                out.write(payload)
            } finally {
                payload.fill(0)
            }
        }

        private fun fits(record: BuddyRecord): Boolean {
            val payload = BuddyRecordCodec.encode(record)
            return try {
                payload.size <= BuddyLimits.MAX_RECORD_BYTES &&
                    BuddyRecordCodec.decode(BuddyRecordCodec.type(record), payload) is Outcome.Success
            } finally {
                payload.fill(0)
            }
        }
    }

    private const val BYTE_BITS = 8
}

/** What a blob walk sees: each record after it was checked. A sticker's [bytes] are zeroed after the call. */
internal interface BuddyVisitor {
    suspend fun setting(record: BuddyRecord.Setting) {}
    suspend fun sticker(record: BuddyRecord.Sticker, bytes: ByteArray) {}
    suspend fun pack(record: BuddyRecord.Pack) {}
    suspend fun membership(record: BuddyRecord.Membership) {}
}

/** What a full check found: shown before anything is applied. */
data class BuddySummary(val builtAtMillis: Long, val parts: Int, val end: BuddyRecord.End)

/**
 * Reads and checks a whole blob (ADR-104 item 8). Every rule is checked as it goes: the header and every segment
 * authenticate under the key (a wrong code, tampering and truncation fail as STORAGE_ARCHIVE_UNREADABLE), one Manifest
 * of content version 1 and known parts first; then settings in strictly increasing key order; stickers in strictly
 * increasing hash order, each followed by chunks that add up to its size, hash to its hash and are a WebP of exactly
 * its shape; packs in increasing id order; memberships in increasing order naming an earlier pack and sticker; one
 * End whose counts match; and nothing after it. Anything else is STORAGE_ARCHIVE_INVALID.
 *
 * Time O(blob size); memory one record, one sticker (at most 1.5 MiB) and the sets of pack ids and sticker hashes
 * (bounded by [BuddyLimits]).
 */
internal object BuddyBlobReader {
    suspend fun walk(key: SecretBytes, header: BuddyHeader, source: InputStream, visitor: BuddyVisitor): BuddySummary {
        val body = when (val opened = BuddyCipher.decrypting(key, header, source)) {
            is Outcome.Failure -> throw BuddyStop(opened.error.code)
            is Outcome.Success -> opened.value
        }
        return Walk(body).run(visitor)
    }

    private class Walk(private val input: InputStream) {
        private val head = ByteArray(Int.SIZE_BYTES)
        private val packs = HashSet<String>()
        private val stickers = HashSet<String>()

        private var record: BuddyRecord? = null
        private var settings = 0
        private var memberships = 0
        private var bytes = 0L

        suspend fun run(visitor: BuddyVisitor): BuddySummary {
            val manifest = next() as? BuddyRecord.Manifest ?: invalid()
            if (manifest.contentVersion != BuddyLimits.CONTENT_VERSION) {
                throw BuddyStop(ErrorCode.STORAGE_ARCHIVE_UNSUPPORTED)
            }
            if (manifest.parts and BuddyLimits.ALL_PARTS.inv() != 0) invalid()
            record = next()
            settings(manifest.parts and BuddyLimits.PART_SETTINGS != 0, visitor)
            val library = manifest.parts and BuddyLimits.PART_STICKERS != 0
            stickers(library, visitor)
            packs(library, visitor)
            memberships(visitor)
            val end = record as? BuddyRecord.End ?: invalid()
            val counted = BuddyRecord.End(settings, stickers.size, packs.size, memberships, bytes)
            if (end != counted || next(allowEnd = true) != null) invalid()
            return BuddySummary(manifest.builtAtMillis, manifest.parts, end)
        }

        /** Settings in strictly increasing key order, only when the manifest names them. */
        private suspend fun settings(allowed: Boolean, visitor: BuddyVisitor) {
            var last = ""
            while (true) {
                val setting = record as? BuddyRecord.Setting ?: return
                if (!allowed || setting.key <= last || ++settings > BuddyLimits.MAX_SETTINGS) invalid()
                last = setting.key
                visitor.setting(setting)
                record = next()
            }
        }

        /** Stickers in strictly increasing hash order, each with its chunks. */
        private suspend fun stickers(allowed: Boolean, visitor: BuddyVisitor) {
            var last = ""
            while (true) {
                val sticker = record as? BuddyRecord.Sticker ?: return
                val hex = Hex.of(sticker.hash)
                if (!allowed || hex <= last || stickers.size >= BuddyLimits.MAX_STICKERS) invalid()
                last = hex
                stickers += hex
                sticker(sticker, visitor)
                bytes += sticker.byteSize
                record = next()
            }
        }

        /** Packs in strictly increasing id order. */
        private suspend fun packs(allowed: Boolean, visitor: BuddyVisitor) {
            var last = ""
            while (true) {
                val pack = record as? BuddyRecord.Pack ?: return
                if (!allowed || pack.id <= last || packs.size >= BuddyLimits.MAX_PACKS) invalid()
                last = pack.id
                packs += pack.id
                visitor.pack(pack)
                record = next()
            }
        }

        /**
         * Memberships in increasing (pack, hash) order, compared as a pair exactly as the writer sorts them (never as
         * one joined string: a pack id may sort below the separator), each naming an earlier pack and sticker.
         */
        private suspend fun memberships(visitor: BuddyVisitor) {
            var lastPack: String? = null
            var lastHex = ""
            while (true) {
                val member = record as? BuddyRecord.Membership ?: return
                val hex = Hex.of(member.hash)
                val pack = member.packId
                val ordered = lastPack == null || pack > lastPack || (pack == lastPack && hex > lastHex)
                if (!ordered || pack !in packs || hex !in stickers) invalid()
                if (++memberships > BuddyLimits.MAX_MEMBERSHIPS) invalid()
                lastPack = pack
                lastHex = hex
                visitor.membership(member)
                record = next()
            }
        }

        private suspend fun sticker(record: BuddyRecord.Sticker, visitor: BuddyVisitor) {
            val bytes = ByteArray(record.byteSize)
            try {
                var at = 0
                while (at < bytes.size) {
                    val chunk = next() as? BuddyRecord.Chunk ?: invalid()
                    val size = chunk.bytes.size
                    // Every chunk but the last is full: one encoding per sticker.
                    if (size > bytes.size - at || (size < BuddyLimits.CHUNK_BYTES && at + size != bytes.size)) {
                        chunk.bytes.fill(0)
                        invalid()
                    }
                    chunk.bytes.copyInto(bytes, at)
                    chunk.bytes.fill(0)
                    at += size
                }
                val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
                if (!MessageDigest.isEqual(digest, record.hash) || !shaped(record, bytes)) invalid()
                visitor.sticker(record, bytes)
                currentCoroutineContext().ensureActive()
            } finally {
                bytes.fill(0)
            }
        }

        /** The live chat's sticker check (ADR-070): a WebP of exactly the recorded canvas, frames and length. */
        private fun shaped(record: BuddyRecord.Sticker, bytes: ByteArray): Boolean {
            val info = (WebPContainer.inspect(bytes) as? Outcome.Success)?.value ?: return false
            return info.width == record.width && info.height == record.height && info.animated == record.animated &&
                info.frames == record.frames && info.durationMs == record.durationMs
        }

        /** The next record; null only at a clean end of stream when [allowEnd]. */
        private fun next(allowEnd: Boolean = false): BuddyRecord? {
            val type = guarded { input.read() }
            if (type < 0) return if (allowEnd) null else invalid()
            readFully(head)
            var length = 0L
            for (b in head) length = (length shl BYTE_BITS) or (b.toLong() and BYTE_MASK)
            if (length > BuddyLimits.MAX_RECORD_BYTES) invalid()
            val payload = ByteArray(length.toInt())
            readFully(payload)
            return when (val decoded = BuddyRecordCodec.decode(type, payload)) {
                is Outcome.Success -> decoded.value.also { if (it !is BuddyRecord.Chunk) payload.fill(0) }
                is Outcome.Failure -> throw BuddyStop(decoded.error.code)
            }
        }

        private fun readFully(target: ByteArray) {
            var filled = 0
            while (filled < target.size) {
                val n = guarded { input.read(target, filled, target.size - filled) }
                if (n < 0) invalid()
                filled += n
            }
        }

        private inline fun guarded(block: () -> Int): Int = try {
            block()
        } catch (stop: BuddyStop) {
            throw stop
        } catch (_: StreamingFileCipher.AuthenticationFailedException) {
            throw BuddyStop(ErrorCode.STORAGE_ARCHIVE_UNREADABLE)
        } catch (_: EOFException) {
            throw BuddyStop(ErrorCode.STORAGE_ARCHIVE_UNREADABLE)
        } catch (_: IOException) {
            throw BuddyStop(ErrorCode.STORAGE_IO)
        }

        private fun invalid(): Nothing = throw BuddyStop(ErrorCode.STORAGE_ARCHIVE_INVALID)
    }

    private const val BYTE_BITS = 8
    private const val BYTE_MASK = 0xFFL
}

/** Fills [target] from [input]; false when the stream ends first. */
internal fun readFully(input: InputStream, target: ByteArray): Boolean {
    var filled = 0
    while (filled < target.size) {
        val n = input.read(target, filled, target.size - filled)
        if (n < 0) return false
        filled += n
    }
    return true
}

/** Lowercase hex, the sort and set key of sticker hashes. O(n). */
internal object Hex {
    private const val DIGITS = "0123456789abcdef"
    private const val NIBBLE = 4
    private const val LOW = 0xF

    fun of(bytes: ByteArray): String = buildString(bytes.size * 2) {
        bytes.forEach {
            append(DIGITS[(it.toInt() ushr NIBBLE) and LOW])
            append(DIGITS[it.toInt() and LOW])
        }
    }

    fun parse(text: String): ByteArray? {
        if (text.length % 2 != 0) return null
        return ByteArray(text.length / 2) { i ->
            val high = DIGITS.indexOf(text[2 * i])
            val low = DIGITS.indexOf(text[2 * i + 1])
            if (high < 0 || low < 0) return null
            ((high shl NIBBLE) or low).toByte()
        }
    }
}
