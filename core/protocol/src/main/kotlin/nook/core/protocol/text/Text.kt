package nook.core.protocol.text

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction

/**
 * UTF-8 that refuses malformed input in both directions. The JDK's convenience conversions replace bad sequences
 * with U+FFFD or '?', which would let two different byte strings decode to the same text (and the reverse), so
 * every wire string goes through here.
 */
object StrictUtf8 {
    /**
     * Null for malformed UTF-8 (including overlong forms and encoded surrogates). The single intermediate buffer is
     * sized once (UTF-8 never yields more chars than bytes) and zeroed on every path; the returned String itself is
     * immutable, so zeroing of wire text is best-effort (ADR-039 item 12). O(length).
     */
    fun decode(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size): String? {
        val out = CharBuffer.allocate(length)
        return try {
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            val input = ByteBuffer.wrap(bytes, offset, length)
            val ok = !decoder.decode(input, out, true).isError && !decoder.flush(out).isError && !input.hasRemaining()
            if (ok) out.flip().toString() else null
        } finally {
            out.array().fill(Char(0))
        }
    }

    /**
     * Null for text that has no UTF-8 form (unpaired surrogates). The single intermediate buffer is sized once (at
     * most 3 bytes per UTF-16 unit) and zeroed on every path. O(length).
     */
    fun encode(text: String): ByteArray? {
        val out = ByteBuffer.allocate(text.length * MAX_BYTES_PER_UNIT)
        return try {
            val encoder = Charsets.UTF_8.newEncoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            val input = CharBuffer.wrap(text)
            val ok = !encoder.encode(input, out, true).isError && !encoder.flush(out).isError && !input.hasRemaining()
            if (ok) ByteArray(out.position()).also { out.flip().get(it) } else null
        } finally {
            out.array().fill(0)
        }
    }

    private const val MAX_BYTES_PER_UNIT = 3
}

/** RFC 4648 base32, lowercase, no padding: the alphabet a-z and 2-7 never contains MQTT separators or wildcards. */
object Base32 {
    private const val ALPHABET = "abcdefghijklmnopqrstuvwxyz234567"
    private const val BITS_PER_CHAR = 5
    private const val CHAR_MASK = 0x1F
    private const val BYTE_BITS = 8
    private const val BYTE_MASK = 0xFF

    /** O(n). */
    fun encode(bytes: ByteArray): String {
        val out = StringBuilder((bytes.size * BYTE_BITS + BITS_PER_CHAR - 1) / BITS_PER_CHAR)
        var buffer = 0
        var bits = 0
        for (byte in bytes) {
            buffer = (buffer shl BYTE_BITS) or (byte.toInt() and BYTE_MASK)
            bits += BYTE_BITS
            while (bits >= BITS_PER_CHAR) {
                out.append(ALPHABET[(buffer ushr (bits - BITS_PER_CHAR)) and CHAR_MASK])
                bits -= BITS_PER_CHAR
            }
        }
        if (bits > 0) out.append(ALPHABET[(buffer shl (BITS_PER_CHAR - bits)) and CHAR_MASK])
        return out.toString()
    }

    fun isEncoded(text: String): Boolean = text.all { it in ALPHABET }

    /** The alphabet value of [char], case-insensitive, or -1 outside the alphabet. */
    fun valueOf(char: Char): Int = when (char) {
        in 'a'..'z' -> char - 'a'
        in 'A'..'Z' -> char - 'A'
        in '2'..'7' -> char - '2' + LETTERS
        else -> -1
    }

    /**
     * Strict, case-insensitive inverse of [encode]: null for a character outside the alphabet, a length [encode] never
     * produces, or non-zero trailing bits, so every byte string has exactly one accepted text form. O(n).
     */
    fun decode(text: CharSequence): ByteArray? {
        val totalBits = text.length.toLong() * BITS_PER_CHAR
        if (totalBits % BYTE_BITS >= BITS_PER_CHAR) return null
        val out = ByteArray((totalBits / BYTE_BITS).toInt())
        var buffer = 0
        var bits = 0
        var index = 0
        for (char in text) {
            val value = valueOf(char)
            if (value < 0) return null
            buffer = (buffer shl BITS_PER_CHAR) or value
            bits += BITS_PER_CHAR
            if (bits >= BYTE_BITS) {
                out[index++] = ((buffer ushr (bits - BYTE_BITS)) and BYTE_MASK).toByte()
                bits -= BYTE_BITS
            }
            buffer = buffer and ((1 shl bits) - 1)
        }
        return if (buffer == 0) out else null
    }

    private const val LETTERS = 26
}
