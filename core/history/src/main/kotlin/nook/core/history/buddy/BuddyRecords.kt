package nook.core.history.buddy

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.buddy.BuddyCodec
import java.io.IOException
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/** Bounds of a buddy backup's contents (ADR-104 item 5). Every count is checked as the blob is read. */
object BuddyLimits {
    /** The one size cap, shared with the wire (BuddyCodec.MAX_BLOB_BYTES). */
    const val MAX_BLOB_BYTES = BuddyCodec.MAX_BLOB_BYTES

    const val CONTENT_VERSION = 1

    /** A record's payload; chunks are the largest. Checked before any allocation. */
    const val MAX_RECORD_BYTES = 128 * 1024
    const val CHUNK_BYTES = 64 * 1024

    const val MAX_SETTINGS = 64
    const val MAX_PACKS = 512
    const val MAX_STICKERS = 4096
    const val MAX_MEMBERSHIPS = 16_384

    const val MAX_KEY_BYTES = 64
    const val MAX_VALUE_BYTES = 1024
    const val MAX_PACK_ID_BYTES = 64
    const val MAX_PACK_NAME_BYTES = 256
    const val MAX_POSITION_BYTES = 64
    const val MAX_TAGS = 3
    const val MAX_TAG_BYTES = 32

    /** The sticker hard cap (STICKERS.md section 2, ChatCodec.MAX_STICKER_BYTES). */
    const val MAX_STICKER_BYTES = 1536 * 1024
    const val MAX_STICKER_SIDE = 512
    const val MAX_STICKER_FRAMES = 120
    const val MAX_STICKER_MILLIS = 6_000

    /** What a backup carries (the person's switches). */
    const val PART_SETTINGS = 1
    const val PART_STICKERS = 2
    const val ALL_PARTS = PART_SETTINGS or PART_STICKERS
}

/** The plaintext records of a buddy backup (ADR-104 item 5), each type (u8), length (u32) and a fixed-order payload. */
sealed interface BuddyRecord {
    /** First: the content version, when the blob was built (owner's clock, display only) and the parts it carries. */
    data class Manifest(val contentVersion: Int, val builtAtMillis: Long, val parts: Int) : BuddyRecord

    /** One allow-listed, non-secret setting ([BuddySettings]). */
    data class Setting(val key: String, val value: String) : BuddyRecord {
        override fun toString(): String = "Setting($key, redacted)"
    }

    /** One library sticker; its bytes follow in [Chunk] records. Its identity is the SHA-256 of those bytes. */
    @Suppress("LongParameterList") // One field per column of the library row it restores.
    class Sticker(
        hash: ByteArray,
        val animated: Boolean,
        val width: Int,
        val height: Int,
        val frames: Int,
        val durationMs: Int,
        val byteSize: Int,
        val sensitive: Boolean,
        val favorite: Boolean,
        val createdAtMillis: Long,
        val tags: List<String>,
    ) : BuddyRecord {
        private val hashBytes = hash.copyOf()
        val hash: ByteArray get() = hashBytes.copyOf()

        override fun equals(other: Any?): Boolean = other is Sticker && other.hashBytes.contentEquals(hashBytes) &&
            other.animated == animated && other.width == width && other.height == height && other.frames == frames &&
            other.durationMs == durationMs && other.byteSize == byteSize && other.sensitive == sensitive &&
            other.favorite == favorite && other.createdAtMillis == createdAtMillis && other.tags == tags

        override fun hashCode(): Int = hashBytes.contentHashCode()
        override fun toString(): String = "Sticker(animated=$animated, sensitive=$sensitive)"
    }

    /** At most [BuddyLimits.CHUNK_BYTES] of a sticker's bytes. */
    class Chunk(bytes: ByteArray) : BuddyRecord {
        val bytes: ByteArray = bytes

        override fun equals(other: Any?): Boolean = other is Chunk && other.bytes.contentEquals(bytes)
        override fun hashCode(): Int = bytes.contentHashCode()
        override fun toString(): String = "Chunk(size=${bytes.size})"
    }

    /** A private pack (the person's own or one received from the partner); its stickers follow as [Membership]s. */
    data class Pack(
        val id: String,
        val name: String,
        val fromPartner: Boolean,
        val locked: Boolean,
        val coverHash: String?,
        val createdAtMillis: Long,
    ) : BuddyRecord {
        override fun toString(): String = "Pack(locked=$locked)"
    }

    /** A sticker in a pack, in the pack's own order key. */
    class Membership(val packId: String, hash: ByteArray, val position: String, val addedAtMillis: Long) : BuddyRecord {
        private val hashBytes = hash.copyOf()
        val hash: ByteArray get() = hashBytes.copyOf()

        override fun equals(other: Any?): Boolean = other is Membership && other.packId == packId &&
            other.hashBytes.contentEquals(hashBytes) && other.position == position &&
            other.addedAtMillis == addedAtMillis

        override fun hashCode(): Int = packId.hashCode() * HASH_PRIME + hashBytes.contentHashCode()
        override fun toString(): String = "Membership"

        private companion object {
            const val HASH_PRIME = 31
        }
    }

    /** Last: the count of every record kind and the sticker bytes, checked against what was read. */
    data class End(
        val settings: Int,
        val stickers: Int,
        val packs: Int,
        val memberships: Int,
        val stickerBytes: Long,
    ) : BuddyRecord
}

/**
 * The record codec. Fixed field order, big-endian, every length checked against its bound before anything is
 * allocated; text is strict UTF-8. Total: [decode] yields a record or STORAGE_ARCHIVE_INVALID. O(payload).
 */
internal object BuddyRecordCodec {
    const val MANIFEST = 1
    const val SETTING = 2
    const val STICKER = 3
    const val CHUNK = 4
    const val PACK = 5
    const val MEMBERSHIP = 6
    const val END = 7
    const val HASH_SIZE = 32

    private const val FLAG_ANIMATED = 1
    private const val FLAG_SENSITIVE = 2
    private const val FLAG_FAVORITE = 4
    private const val FLAG_PARTNER = 1
    private const val FLAG_LOCKED = 2
    private const val FLAG_COVER = 4

    /** 48 bits of milliseconds: every time a record carries. */
    const val MAX_TIME = (1L shl 48) - 1

    private val KEY = Regex("[a-z][a-zA-Z.]{0,63}")
    private val PACK_ID = Regex("[0-9A-Za-z_-]{1,64}")

    fun type(record: BuddyRecord): Int = when (record) {
        is BuddyRecord.Manifest -> MANIFEST
        is BuddyRecord.Setting -> SETTING
        is BuddyRecord.Sticker -> STICKER
        is BuddyRecord.Chunk -> CHUNK
        is BuddyRecord.Pack -> PACK
        is BuddyRecord.Membership -> MEMBERSHIP
        is BuddyRecord.End -> END
    }

    fun encode(record: BuddyRecord): ByteArray = Out().apply {
        when (record) {
            is BuddyRecord.Manifest -> u16(record.contentVersion).i64(record.builtAtMillis).u8(record.parts)
            is BuddyRecord.Setting -> text8(record.key).text16(record.value)
            is BuddyRecord.Sticker -> sticker(record)
            is BuddyRecord.Chunk -> raw(record.bytes)
            is BuddyRecord.Pack -> {
                val flags = (if (record.fromPartner) FLAG_PARTNER else 0) or (if (record.locked) FLAG_LOCKED else 0) or
                    (if (record.coverHash != null) FLAG_COVER else 0)
                text8(record.id).text16(record.name).u8(flags).i64(record.createdAtMillis)
                record.coverHash?.let { text8(it) }
            }
            is BuddyRecord.Membership ->
                text8(record.packId).raw(record.hash).text8(record.position).i64(record.addedAtMillis)
            is BuddyRecord.End -> u32(record.settings.toLong()).u32(record.stickers.toLong())
                .u32(record.packs.toLong()).u32(record.memberships.toLong()).i64(record.stickerBytes)
        }
    }.bytes()

    private fun Out.sticker(record: BuddyRecord.Sticker) {
        val flags = (if (record.animated) FLAG_ANIMATED else 0) or (if (record.sensitive) FLAG_SENSITIVE else 0) or
            (if (record.favorite) FLAG_FAVORITE else 0)
        raw(record.hash).u8(flags).u16(record.width).u16(record.height).u16(record.frames)
            .u32(record.durationMs.toLong()).u32(record.byteSize.toLong()).i64(record.createdAtMillis)
            .u8(record.tags.size)
        record.tags.forEach { text8(it) }
    }

    fun decode(type: Int, payload: ByteArray): Outcome<BuddyRecord> = try {
        val input = In(payload)
        val record = when (type) {
            MANIFEST -> BuddyRecord.Manifest(input.u16(), input.time(), input.u8())
            SETTING -> setting(input)
            STICKER -> sticker(input)
            CHUNK -> {
                if (payload.isEmpty() || payload.size > BuddyLimits.CHUNK_BYTES) throw Invalid()
                input.skipAll()
                BuddyRecord.Chunk(payload)
            }
            PACK -> pack(input)
            MEMBERSHIP -> membership(input)
            END -> BuddyRecord.End(input.count(), input.count(), input.count(), input.count(), input.size())
            else -> throw Invalid()
        }
        input.end()
        Outcome.Success(record)
    } catch (_: Invalid) {
        failure(ErrorCode.STORAGE_ARCHIVE_INVALID)
    }

    private fun setting(input: In): BuddyRecord.Setting {
        val key = input.text8(BuddyLimits.MAX_KEY_BYTES)
        ensure(KEY.matches(key))
        return BuddyRecord.Setting(key, input.text16(BuddyLimits.MAX_VALUE_BYTES))
    }

    private fun sticker(input: In): BuddyRecord.Sticker {
        val hash = input.raw(HASH_SIZE)
        val flags = input.u8()
        ensure(flags and (FLAG_ANIMATED or FLAG_SENSITIVE or FLAG_FAVORITE).inv() == 0)
        val animated = flags and FLAG_ANIMATED != 0
        val width = input.u16()
        val height = input.u16()
        val frames = input.u16()
        val duration = input.u32()
        val size = input.u32()
        val created = input.time()
        val tagCount = input.u8()
        ensure(tagCount <= BuddyLimits.MAX_TAGS)
        val tags = List(tagCount) { input.text8(BuddyLimits.MAX_TAG_BYTES).also { ensure(isTag(it)) } }
        val shape = width in 1..BuddyLimits.MAX_STICKER_SIDE && height in 1..BuddyLimits.MAX_STICKER_SIDE &&
            size in 1..BuddyLimits.MAX_STICKER_BYTES.toLong()
        val timing = if (animated) {
            frames in 1..BuddyLimits.MAX_STICKER_FRAMES && duration in 1..BuddyLimits.MAX_STICKER_MILLIS.toLong()
        } else {
            frames == 1 && duration == 0L
        }
        ensure(shape && timing)
        return BuddyRecord.Sticker(
            hash, animated, width, height, frames, duration.toInt(), size.toInt(),
            sensitive = flags and FLAG_SENSITIVE != 0,
            favorite = flags and FLAG_FAVORITE != 0,
            createdAtMillis = created,
            tags = tags,
        )
    }

    private fun pack(input: In): BuddyRecord.Pack {
        val id = input.text8(BuddyLimits.MAX_PACK_ID_BYTES)
        ensure(PACK_ID.matches(id))
        val name = input.text16(BuddyLimits.MAX_PACK_NAME_BYTES)
        ensure(name.none { it.isISOControl() })
        val flags = input.u8()
        ensure(flags and (FLAG_PARTNER or FLAG_LOCKED or FLAG_COVER).inv() == 0)
        val created = input.time()
        val cover = if (flags and FLAG_COVER != 0) input.text8(HASH_SIZE * 2) else null
        ensure(cover == null || isHex(cover))
        return BuddyRecord.Pack(id, name, flags and FLAG_PARTNER != 0, flags and FLAG_LOCKED != 0, cover, created)
    }

    private fun membership(input: In): BuddyRecord.Membership {
        val pack = input.text8(BuddyLimits.MAX_PACK_ID_BYTES)
        ensure(PACK_ID.matches(pack))
        val hash = input.raw(HASH_SIZE)
        val position = input.text8(BuddyLimits.MAX_POSITION_BYTES)
        ensure(position.isNotEmpty() && position.all { it.code in PRINTABLE })
        return BuddyRecord.Membership(pack, hash, position, input.time())
    }

    /** Refuses the record unless [valid]. */
    private fun ensure(valid: Boolean) {
        if (!valid) throw Invalid()
    }

    fun isTag(tag: String): Boolean = tag.isNotEmpty() && tag.none { it.isISOControl() }

    private fun isHex(text: String) = text.length == HASH_SIZE * 2 && text.all { it in '0'..'9' || it in 'a'..'f' }

    private val PRINTABLE = 0x21..0x7E

    /** A stackless refusal inside the codec; turned into STORAGE_ARCHIVE_INVALID at its boundary. */
    private class Invalid : IOException(null, null) {
        override fun fillInStackTrace(): Throwable = this
    }

    private class In(private val bytes: ByteArray) {
        private var at = 0

        fun u8(): Int = take(1).let { bytes[it].toInt() and BYTE_MASK }

        fun u16(): Int = take(2).let { ((bytes[it].toInt() and BYTE_MASK) shl BYTE_BITS) or u8At(it + 1) }

        fun u32(): Long {
            val start = take(Int.SIZE_BYTES)
            var value = 0L
            for (i in 0 until Int.SIZE_BYTES) value = (value shl BYTE_BITS) or u8At(start + i).toLong()
            return value
        }

        fun i64(): Long {
            val start = take(Long.SIZE_BYTES)
            var value = 0L
            for (i in 0 until Long.SIZE_BYTES) value = (value shl BYTE_BITS) or u8At(start + i).toLong()
            return value
        }

        fun time(): Long = i64().also { if (it !in 0..MAX_TIME) throw Invalid() }

        fun count(): Int = u32().also { if (it > Int.MAX_VALUE) throw Invalid() }.toInt()

        fun size(): Long = i64().also { if (it !in 0..BuddyLimits.MAX_BLOB_BYTES) throw Invalid() }

        fun raw(count: Int): ByteArray = take(count).let { bytes.copyOfRange(it, it + count) }

        fun text8(max: Int): String = text(u8(), max)

        fun text16(max: Int): String = text(u16(), max)

        private fun text(length: Int, max: Int): String {
            if (length > max) throw Invalid()
            val start = take(length)
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            return try {
                decoder.decode(java.nio.ByteBuffer.wrap(bytes, start, length)).toString()
            } catch (_: CharacterCodingException) {
                throw Invalid()
            }
        }

        fun skipAll() {
            at = bytes.size
        }

        fun end() {
            if (at != bytes.size) throw Invalid()
        }

        private fun u8At(index: Int) = bytes[index].toInt() and BYTE_MASK

        private fun take(count: Int): Int {
            if (count > bytes.size - at) throw Invalid()
            return at.also { at += count }
        }
    }

    private class Out {
        private val buffer = java.io.ByteArrayOutputStream()

        fun u8(value: Int) = apply {
            require(value in 0..BYTE_MASK) { "Invariant: u8" }
            buffer.write(value)
        }

        fun u16(value: Int) = apply {
            require(value in 0..U16_MAX) { "Invariant: u16" }
            buffer.write(value ushr BYTE_BITS)
            buffer.write(value)
        }

        fun u32(value: Long) = apply {
            require(value in 0..U32_MAX) { "Invariant: u32" }
            for (shift in Int.SIZE_BYTES - 1 downTo 0) buffer.write((value ushr (shift * BYTE_BITS)).toInt())
        }

        fun i64(value: Long) = apply {
            for (shift in Long.SIZE_BYTES - 1 downTo 0) buffer.write((value ushr (shift * BYTE_BITS)).toInt())
        }

        fun raw(value: ByteArray) = apply { buffer.write(value) }

        fun text8(value: String) = apply {
            val raw = value.toByteArray(Charsets.UTF_8)
            u8(raw.size)
            buffer.write(raw)
        }

        fun text16(value: String) = apply {
            val raw = value.toByteArray(Charsets.UTF_8)
            u16(raw.size)
            buffer.write(raw)
        }

        fun bytes(): ByteArray = buffer.toByteArray()
    }

    private const val BYTE_MASK = 0xFF
    private const val BYTE_BITS = 8
    private const val U16_MAX = 0xFFFF
    private const val U32_MAX = 0xFFFF_FFFFL
}
