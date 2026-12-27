package nook.core.protocol.signaling

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.text.Base32
import java.security.MessageDigest

/**
 * Manual signaling codes (PROTOCOL.md section 2.9, ADR-116): one signed, sealed signaling envelope (section 2.6),
 * byte for byte unchanged, as text a person can copy into any messenger or show as QR codes. The code adds nothing
 * that the envelope does not already carry: no names, no keys, no kind. It only frames and checks for typing errors;
 * every security property comes from the envelope's own verification on the receiving phone.
 *
 * - **Code bytes:** the envelope, then a 4-byte checksum: bytes 0 to 3 of SHA-256(L(`nook/v1/signaling/manual-code`),
 *   envelope), where L is the 4-byte big-endian length followed by the label (as for invitations, section 2.5). The
 *   checksum guards against copy and typing errors, never against an attacker.
 * - **Text:** `NOOKS1:` and the code bytes as upper-case RFC 4648 base32 without padding. The length follows from the
 *   envelope's own sealed length field (header bytes 43 and 44), so the code is self-delimiting: the first 72
 *   characters decode to the 45-byte header, and exactly as many characters as the whole code needs are taken.
 * - **QR:** a code whose text is at most [SINGLE_QR_MAX_CHARS] characters is one QR code holding the text. A longer
 *   one is split into parts of [PART_CHUNK] code bytes ([MAX_PARTS] at most; the largest envelope needs 25): each part
 *   is `NOOKP1:` and base32 of index u8, count u8, the code's 4-byte checksum as its id, and the chunk. Every part is
 *   QR alphanumeric mode, so it stays small enough to read from a phone screen.
 *
 * Parsers are total: any input yields the envelope or a typed error (PROTOCOL_MALFORMED, PROTOCOL_OVERSIZE).
 * Everything is bounded: input length, part count and part size. O(n) in the input.
 */
object ManualCode {
    const val PREFIX = "NOOKS1:"
    const val PART_PREFIX = "NOOKP1:"
    const val CHECKSUM_SIZE = 4

    /** Index, count and the 4-byte id. */
    const val PART_HEADER_SIZE = 2 + CHECKSUM_SIZE
    const val PART_CHUNK = 512

    /** The largest code (12,441 bytes) needs 25 parts; 32 leaves room and bounds an assembler at 16 KiB. */
    const val MAX_PARTS = 32

    /**
     * The largest code is 19,906 base32 characters plus the prefix. Messengers may add line breaks and spaces, which
     * are skipped; anything longer than this is refused before it is read.
     */
    const val MAX_INPUT_LENGTH = 32_768

    /** A part is at most 837 characters; QR content longer than this is not a part. */
    const val MAX_PART_INPUT_LENGTH = 2_048

    /** Text up to this length fits one QR code a phone camera reads from a screen (about version 20, medium ECC). */
    const val SINGLE_QR_MAX_CHARS = 1_000

    private const val CHECKSUM_LABEL = "nook/v1/signaling/manual-code"
    private const val BITS_PER_CHAR = 5
    private const val BITS_PER_BYTE = 8
    private const val BYTE_MASK = 0xFF
    private const val LENGTH_OFFSET = 43
    private const val HEADER_CHARS = SignalingEnvelope.HEADER_SIZE * BITS_PER_BYTE / BITS_PER_CHAR
    private const val INT_BYTES = 4
    private val SKIPPED = charArrayOf(' ', '\n', '\r', '\t', '-')

    /** Code bytes: the envelope and its checksum. [envelope] must be a frame of a valid envelope size. */
    fun encode(envelope: ByteArray): ByteArray {
        require(isFrameSize(envelope.size)) { "Invariant: envelope size" }
        return envelope + checksum(envelope)
    }

    /** The text form of [envelope]. */
    fun toText(envelope: ByteArray): String = PREFIX + Base32.encode(encode(envelope)).uppercase()

    /**
     * What to show as QR codes for [envelope]: the text itself when it is short enough, else its parts in order.
     * O(n).
     */
    fun qrTexts(envelope: ByteArray): List<String> {
        val text = toText(envelope)
        if (text.length <= SINGLE_QR_MAX_CHARS) return listOf(text)
        val code = encode(envelope)
        val id = code.copyOfRange(code.size - CHECKSUM_SIZE, code.size)
        val count = (code.size + PART_CHUNK - 1) / PART_CHUNK
        check(count <= MAX_PARTS) { "Invariant: part count" }
        return List(count) { index ->
            val chunk = code.copyOfRange(index * PART_CHUNK, minOf(code.size, (index + 1) * PART_CHUNK))
            PART_PREFIX + Base32.encode(byteArrayOf(index.toByte(), count.toByte()) + id + chunk).uppercase()
        }
    }

    /**
     * The envelope in [text]: the first `NOOKS1:` anywhere, case-insensitive; then spaces, line breaks, tabs and
     * hyphens are skipped and exactly the characters the code needs are taken (what follows is ignored). The checksum
     * is verified; the envelope itself is checked only by the signaling opener.
     */
    // Each structural check fails closed with the same typed error; one early return per check keeps the order visible.
    @Suppress("ReturnCount")
    fun parseText(text: CharSequence): Outcome<ByteArray> {
        if (text.length > MAX_INPUT_LENGTH) return failure(ErrorCode.PROTOCOL_OVERSIZE)
        val start = text.indexOf(PREFIX, ignoreCase = true)
        if (start < 0) return malformed()
        val chars = StringBuilder()
        var index = start + PREFIX.length
        var needed = HEADER_CHARS
        while (chars.length < needed && index < text.length) {
            val char = text[index++]
            when {
                char in SKIPPED -> Unit
                Base32.valueOf(char) >= 0 -> chars.append(char)
                else -> return malformed()
            }
            if (chars.length == HEADER_CHARS && needed == HEADER_CHARS) {
                needed = charsFor(chars) ?: return malformed()
            }
        }
        if (chars.length < needed) return malformed()
        return fromCodeBytes(Base32.decode(chars) ?: return malformed())
    }

    /** True when [text] looks like one QR part (its prefix, case-insensitive), so a scanner can route it. */
    fun isPart(text: CharSequence): Boolean = text.startsWith(PART_PREFIX, ignoreCase = true)

    /** One parsed QR part. */
    class Part internal constructor(val index: Int, val count: Int, val id: Int, internal val chunk: ByteArray)

    /** Parses one QR part strictly: prefix, base32 to the end, header fields in range, chunk size per position. */
    @Suppress("ReturnCount") // One typed refusal per structural rule.
    fun parsePart(text: CharSequence): Outcome<Part> {
        if (text.length > MAX_PART_INPUT_LENGTH) return failure(ErrorCode.PROTOCOL_OVERSIZE)
        if (!isPart(text)) return malformed()
        val bytes = Base32.decode(text.subSequence(PART_PREFIX.length, text.length)) ?: return malformed()
        if (bytes.size <= PART_HEADER_SIZE) return malformed()
        val index = bytes[0].toInt() and BYTE_MASK
        val count = bytes[1].toInt() and BYTE_MASK
        val chunk = bytes.copyOfRange(PART_HEADER_SIZE, bytes.size)
        val last = index == count - 1
        val sizeOk = if (last) chunk.size <= PART_CHUNK else chunk.size == PART_CHUNK
        if (count !in 2..MAX_PARTS || index >= count || !sizeOk) return malformed()
        return Outcome.Success(Part(index, count, readInt(bytes, 2), chunk))
    }

    /** Code bytes (envelope and checksum) to the envelope, after the size and checksum checks. */
    internal fun fromCodeBytes(code: ByteArray): Outcome<ByteArray> {
        val envelopeSize = code.size - CHECKSUM_SIZE
        if (!isFrameSize(envelopeSize)) return malformed()
        val envelope = code.copyOfRange(0, envelopeSize)
        val given = code.copyOfRange(envelopeSize, code.size)
        if (!MessageDigest.isEqual(checksum(envelope), given)) return malformed()
        return Outcome.Success(envelope)
    }

    /** Whether [size] is the size of some envelope: 109 plus a sealed length of a padding bucket. */
    fun isFrameSize(size: Int): Boolean {
        val sealed = size - SignalingEnvelope.HEADER_SIZE - SignalingEnvelope.SIGNATURE_SIZE
        return size in SignalingEnvelope.MIN_FRAME_SIZE..SignalingEnvelope.MAX_FRAME_SIZE &&
            SignalingEnvelope.isValidSealedLength(sealed)
    }

    /** The checksum, which is also the id of the code's QR parts. */
    internal fun checksum(envelope: ByteArray): ByteArray {
        val label = CHECKSUM_LABEL.toByteArray(Charsets.UTF_8)
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(intBytes(label.size))
        digest.update(label)
        digest.update(envelope)
        return digest.digest().copyOf(CHECKSUM_SIZE)
    }

    /** How many characters the whole code takes, from the 72 header characters; null for an impossible length. */
    private fun charsFor(header: CharSequence): Int? {
        val bytes = Base32.decode(header) ?: return null
        val sealed = ((bytes[LENGTH_OFFSET].toInt() and BYTE_MASK) shl BITS_PER_BYTE) or
            (bytes[LENGTH_OFFSET + 1].toInt() and BYTE_MASK)
        val frame = SignalingEnvelope.HEADER_SIZE + sealed + SignalingEnvelope.SIGNATURE_SIZE
        if (!isFrameSize(frame)) return null
        val codeBits = (frame + CHECKSUM_SIZE) * BITS_PER_BYTE
        return (codeBits + BITS_PER_CHAR - 1) / BITS_PER_CHAR
    }

    internal fun readInt(bytes: ByteArray, offset: Int): Int {
        var value = 0
        for (i in 0 until INT_BYTES) value = (value shl BITS_PER_BYTE) or (bytes[offset + i].toInt() and BYTE_MASK)
        return value
    }

    private fun intBytes(value: Int): ByteArray =
        ByteArray(INT_BYTES) { i -> (value ushr (BITS_PER_BYTE * (INT_BYTES - 1 - i))).toByte() }

    private fun malformed(): Outcome<Nothing> = failure(ErrorCode.PROTOCOL_MALFORMED)
}

/**
 * Collects the QR parts of one manual code as a scanner reads them, in any order and with repeats (ADR-116). A part
 * of another code (another id or count) starts over with that code, so a stale code on screen never mixes with the
 * fresh one. Bounded: at most [ManualCode.MAX_PARTS] chunks of [ManualCode.PART_CHUNK] bytes. O(1) per part, O(n)
 * once to join. Not thread-safe: one scanner feeds it.
 */
class ManualCodeAssembler {
    sealed interface Result {
        /** [have] of [total] parts read so far. */
        data class Progress(val have: Int, val total: Int) : Result

        /** The whole code was read and its checksum verified. */
        class Complete(val envelope: ByteArray) : Result

        /** Not a code or a part of one (a QR code of something else, or a damaged read): nothing changed. */
        data class Ignored(val code: ErrorCode) : Result
    }

    private var id: Int? = null
    private var chunks: Array<ByteArray?> = emptyArray()
    private var have = 0

    /** Feeds one scanned QR text: a whole code completes at once, a part adds to the current code. */
    fun offer(text: CharSequence): Result {
        if (!ManualCode.isPart(text)) {
            return when (val whole = ManualCode.parseText(text)) {
                is Outcome.Failure -> Result.Ignored(whole.error.code)
                is Outcome.Success -> {
                    reset()
                    Result.Complete(whole.value)
                }
            }
        }
        val part = when (val parsed = ManualCode.parsePart(text)) {
            is Outcome.Failure -> return Result.Ignored(parsed.error.code)
            is Outcome.Success -> parsed.value
        }
        if (part.id != id || part.count != chunks.size) {
            id = part.id
            chunks = arrayOfNulls(part.count)
            have = 0
        }
        if (chunks[part.index] == null) {
            chunks[part.index] = part.chunk
            have++
        }
        if (have < chunks.size) return Result.Progress(have, chunks.size)
        val parts = chunks.map { requireNotNull(it) }
        val code = ByteArray(parts.sumOf { it.size })
        var offset = 0
        parts.forEach { chunk ->
            chunk.copyInto(code, offset)
            offset += chunk.size
        }
        reset()
        return when (val envelope = ManualCode.fromCodeBytes(code)) {
            // A wrong part with a matching header (a damaged read the QR error correction missed): start over.
            is Outcome.Failure -> Result.Ignored(envelope.error.code)
            is Outcome.Success -> Result.Complete(envelope.value)
        }
    }

    /** Forgets every part read so far. */
    fun reset() {
        id = null
        chunks = emptyArray()
        have = 0
    }
}
