package nook.core.crypto.buddy

import nook.core.common.error.ErrorCode
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.crypto.ConstantTime
import nook.core.crypto.DomainLabel
import nook.core.crypto.SecretBytes
import nook.core.crypto.primitive.Sha256
import java.io.Closeable

/**
 * A buddy backup recovery code (ADR-104 item 2): [DATA_SYMBOLS] random Crockford base32 symbols (5 bits each, 130
 * bits of entropy from the secure random source) followed by [CHECK_SYMBOLS] check symbols (10 bits of
 * SHA-256(L("nook/v1/buddy/code-check") || data symbols)), shown once in groups of four:
 * `ABCD-EFGH-JKMN-PQRS-TVWX-YZ01-2345`.
 *
 * - The check symbols only catch typing mistakes before Argon2id runs; they add no secrecy and cost none.
 * - Reading is forgiving like Crockford's: case, spaces and hyphens do not matter, O reads as 0 and I or L as 1.
 * - Only the data symbols (ASCII) are the key derivation's input ([secret]). The code is never stored or logged; its
 *   bytes live in a closable buffer zeroed on [close], and toString is redacted. The grouped text shown on screen is a
 *   String the JVM cannot zero; it lives only while the screen shows it.
 */
class RecoveryCode private constructor(private val symbols: SecretBytes) : Closeable {
    /** The 26 data symbols as ASCII, the key derivation's input. A copy the caller closes. */
    fun secret(): SecretBytes = symbols.read { SecretBytes.copyOf(it.copyOfRange(0, DATA_SYMBOLS)) }

    /** The whole code in groups of [GROUP] separated by hyphens, for showing once. */
    fun grouped(): String = symbols.read { bytes ->
        buildString(TOTAL_SYMBOLS + TOTAL_SYMBOLS / GROUP) {
            bytes.forEachIndexed { i, b ->
                if (i > 0 && i % GROUP == 0) append('-')
                append(b.toInt().toChar())
            }
        }
    }

    /** Constant time over the symbols. */
    fun matches(other: RecoveryCode): Boolean = symbols.contentEquals(other.symbols)

    override fun close() = symbols.close()

    override fun toString(): String = "RecoveryCode(redacted)"

    companion object {
        const val DATA_SYMBOLS = 26
        const val CHECK_SYMBOLS = 2
        const val TOTAL_SYMBOLS = DATA_SYMBOLS + CHECK_SYMBOLS
        const val GROUP = 4

        /** Bits of entropy in a generated code. */
        const val ENTROPY_BITS = DATA_SYMBOLS * 5

        /** Far above any typed code (with separators and spaces); a pasted blob is refused before it is read. */
        const val MAX_TYPED_CHARS = 128

        private const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
        private const val SYMBOL_BITS = 5
        private const val SYMBOL_MASK = 0x1F
        private const val BYTE_BITS = 8
        private const val BYTE_MASK = 0xFF
        private const val RANDOM_BYTES = (DATA_SYMBOLS * SYMBOL_BITS + BYTE_BITS - 1) / BYTE_BITS

        /** A new code from [random]. O(1). */
        fun generate(random: SecureRandomSource): RecoveryCode {
            val raw = random.nextBytes(RANDOM_BYTES)
            val out = ByteArray(TOTAL_SYMBOLS)
            try {
                var acc = 0L
                var bits = 0
                var at = 0
                var next = 0
                while (at < DATA_SYMBOLS) {
                    if (bits < SYMBOL_BITS) {
                        acc = (acc shl BYTE_BITS) or (raw[next++].toLong() and BYTE_MASK.toLong())
                        bits += BYTE_BITS
                    }
                    bits -= SYMBOL_BITS
                    out[at++] = ALPHABET[((acc ushr bits) and SYMBOL_MASK.toLong()).toInt()].code.toByte()
                }
                writeCheck(out)
                return RecoveryCode(SecretBytes.adopt(out))
            } finally {
                raw.fill(0)
            }
        }

        /**
         * Reads a typed code. CRYPTO_INVALID_KEY_MATERIAL when it is not [TOTAL_SYMBOLS] Crockford symbols after the
         * forgiving rules, or when its check symbols do not match (a typing mistake). Total; O(length).
         */
        fun parse(typed: CharSequence): Outcome<RecoveryCode> {
            if (typed.length > MAX_TYPED_CHARS) return failure(ErrorCode.CRYPTO_INVALID_KEY_MATERIAL)
            val out = ByteArray(TOTAL_SYMBOLS)
            var count = 0
            for (c in typed) {
                if (c == '-' || c == ' ') continue
                val symbol = canonical(c)
                if (symbol == null || count == TOTAL_SYMBOLS) {
                    out.fill(0)
                    return failure(ErrorCode.CRYPTO_INVALID_KEY_MATERIAL)
                }
                out[count++] = symbol.code.toByte()
            }
            val expected = out.copyOfRange(DATA_SYMBOLS, TOTAL_SYMBOLS)
            writeCheck(out)
            val computed = out.copyOfRange(DATA_SYMBOLS, TOTAL_SYMBOLS)
            // The check symbols are not secret (10 bits of a hash), but the comparison stays constant time anyway.
            val checked = count == TOTAL_SYMBOLS && ConstantTime.equals(expected, computed)
            if (!checked) {
                out.fill(0)
                return failure(ErrorCode.CRYPTO_INVALID_KEY_MATERIAL)
            }
            return Outcome.Success(RecoveryCode(SecretBytes.adopt(out)))
        }

        private fun canonical(c: Char): Char? = when (val upper = c.uppercaseChar()) {
            'O' -> '0'
            'I', 'L' -> '1'
            else -> upper.takeIf { it in ALPHABET }
        }

        /** Writes the check symbols of [out]'s data symbols into its last [CHECK_SYMBOLS] places. */
        private fun writeCheck(out: ByteArray) {
            val data = DomainLabel.BuddyCodeCheck.associatedData(out.copyOfRange(0, DATA_SYMBOLS))
            val digest = try {
                Sha256.digest(data)
            } finally {
                data.fill(0)
            }
            val bits = ((digest[0].toInt() and BYTE_MASK) shl BYTE_BITS) or (digest[1].toInt() and BYTE_MASK)
            // The top ten bits of the digest, five per symbol.
            out[DATA_SYMBOLS] = ALPHABET[(bits ushr (BYTE_BITS * 2 - SYMBOL_BITS)) and SYMBOL_MASK].code.toByte()
            out[DATA_SYMBOLS + 1] =
                ALPHABET[(bits ushr (BYTE_BITS * 2 - 2 * SYMBOL_BITS)) and SYMBOL_MASK].code.toByte()
        }
    }
}
