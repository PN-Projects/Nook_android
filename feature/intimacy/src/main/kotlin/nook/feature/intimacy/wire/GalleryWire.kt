package nook.feature.intimacy.wire

/**
 * One piece of a photo on its way into the partner's Just us gallery (ADR-121 item 2). [photo] names the photo (16
 * random bytes), [index] is this piece's place among [count], [total] the photo's size and [digest] its SHA-256, so
 * the receiving phone stores it only when every piece arrived and the whole matches.
 */
internal class Chunk(
    photo: ByteArray,
    val index: Int,
    val count: Int,
    val total: Int,
    digest: ByteArray,
    data: ByteArray,
) {
    val photo: ByteArray = photo.copyOf()
    val digest: ByteArray = digest.copyOf()
    private val bytes: ByteArray = data.copyOf()

    /** The piece's bytes (a copy); the caller zeroes it after use. */
    val data: ByteArray get() = bytes.copyOf()

    val size: Int get() = bytes.size

    /** Zeroes the piece's own copy. */
    fun wipe() = bytes.fill(0)

    override fun toString(): String = "Chunk(redacted)"
}

/**
 * The receiving phone's answer about one photo (ADR-121 item 2): [stored] when the person accepted it and it is stored
 * under this phone's own key, false when they declined it or it arrived broken. The sender shows "Sent" only on a
 * stored receipt, never because its pieces are gone.
 */
internal class Receipt(photo: ByteArray, val stored: Boolean) {
    val photo: ByteArray = photo.copyOf()

    override fun toString(): String = "Receipt(redacted)"
}

/**
 * The plaintext of a 0x0607 value before it is sealed under the pair key. A piece (version 1):
 * `version (1) || photo (16) || index (u16) || count (u16) || total (u32) || digest (32) || length (u16) || data`,
 * zero-padded to [PLAIN_SIZE] (1,959 bytes; 2,000 sealed, inside the engine's 2,048-byte value bound). Every piece but
 * the last carries exactly [DATA_SIZE] bytes and the last the rest, so [count], [total] and each length agree. A
 * receipt (version [RECEIPT_VERSION], the same item type: the set is frozen) is `version (1) || photo (16) ||
 * stored (u8: 0 or 1)`, zero-padded to the same size, so a receipt and a piece look alike in the shared tables.
 *
 * Bounds: a photo is at most [MAX_PHOTO_BYTES] (384 KiB, re-encoded on this phone), so at most [MAX_CHUNKS] pieces.
 * Total: [decode] gives a piece or null, never an exception. O(size).
 */
internal object GalleryWire {
    const val VERSION = 1
    const val RECEIPT_VERSION = 2
    const val ID_SIZE = 16
    const val DIGEST_SIZE = 32
    const val DATA_SIZE = 1_900
    const val MAX_PHOTO_BYTES = 384 * 1024
    const val MAX_CHUNKS = (MAX_PHOTO_BYTES + DATA_SIZE - 1) / DATA_SIZE
    private const val HEADER = 1 + ID_SIZE + 2 + 2 + 4 + DIGEST_SIZE + 2
    const val PLAIN_SIZE = HEADER + DATA_SIZE

    /** Pieces a photo of [total] bytes takes. */
    fun chunksFor(total: Int): Int = (total + DATA_SIZE - 1) / DATA_SIZE

    fun encode(chunk: Chunk): ByteArray {
        require(valid(chunk.index, chunk.count, chunk.total, chunk.size)) { "Invariant: chunk shape" }
        require(chunk.photo.size == ID_SIZE && chunk.digest.size == DIGEST_SIZE) { "Invariant: chunk sizes" }
        val data = chunk.data
        val plain = ByteWriter().apply {
            u8(VERSION)
            bytes(chunk.photo)
            u16(chunk.index)
            u16(chunk.count)
            u32(chunk.total)
            bytes(chunk.digest)
            u16(data.size)
            bytes(data)
        }.toByteArray()
        data.fill(0)
        return plain.copyOf(PLAIN_SIZE).also { plain.fill(0) }
    }

    fun encodeReceipt(receipt: Receipt): ByteArray {
        require(receipt.photo.size == ID_SIZE) { "Invariant: receipt size" }
        val plain = ByteWriter().apply {
            u8(RECEIPT_VERSION)
            bytes(receipt.photo)
            u8(if (receipt.stored) 1 else 0)
        }.toByteArray()
        return plain.copyOf(PLAIN_SIZE)
    }

    /** A receipt, or null for anything else (a piece included). Total, O(size). */
    @Suppress("ReturnCount") // A total parser: each bound is its own refusal.
    fun decodeReceipt(bytes: ByteArray): Receipt? {
        if (bytes.size != PLAIN_SIZE) return null
        val reader = ByteReader(bytes)
        if (reader.u8() != RECEIPT_VERSION) return null
        val photo = reader.bytes(ID_SIZE) ?: return null
        val stored = when (reader.u8()) {
            0 -> false
            1 -> true
            else -> return null
        }
        if (!reader.restIsZero()) return null
        return Receipt(photo, stored)
    }

    @Suppress("ReturnCount") // A total parser: each bound is its own refusal.
    fun decode(bytes: ByteArray): Chunk? {
        if (bytes.size != PLAIN_SIZE) return null
        val reader = ByteReader(bytes)
        if (reader.u8() != VERSION) return null
        val photo = reader.bytes(ID_SIZE) ?: return null
        val index = reader.u16() ?: return null
        val count = reader.u16() ?: return null
        val total = reader.u32() ?: return null
        val digest = reader.bytes(DIGEST_SIZE) ?: return null
        val length = reader.u16() ?: return null
        if (total > MAX_PHOTO_BYTES || !valid(index, count, total.toInt(), length)) return null
        val data = reader.bytes(length) ?: return null
        if (!reader.restIsZero()) return null
        return Chunk(photo, index, count, total.toInt(), digest, data).also { data.fill(0) }
    }

    /** A piece's shape: [count] fits [total], [index] is below it, and [length] is what that place carries. */
    private fun valid(index: Int, count: Int, total: Int, length: Int): Boolean {
        if (total !in 1..MAX_PHOTO_BYTES || count != chunksFor(total) || index !in 0 until count) return false
        val expected = if (index < count - 1) DATA_SIZE else total - DATA_SIZE * (count - 1)
        return length == expected
    }
}
