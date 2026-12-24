package nook.core.crypto.archive

import nook.core.common.error.ErrorCode
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.crypto.DomainLabel
import nook.core.crypto.SecretBytes
import nook.core.crypto.primitive.Argon2id
import nook.core.crypto.primitive.StreamingFileCipher
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.text.Normalizer

/**
 * The plaintext header of an encrypted archive (ADR-082 item 1), exactly [SIZE] bytes:
 * magic `NOOKARCH` (8) | version u16 | KDF u8 (1 = Argon2id v1.3) | memory KiB u32 | passes u8 | lanes u8 | salt (32).
 * Big-endian. Every byte is authenticated: the key derivation and the body's associated data are both bound to
 * [encoded], so a changed parameter or salt fails as a wrong passphrase would.
 */
class ArchiveHeader private constructor(val params: Argon2id.Params, private val saltBytes: ByteArray) {
    val salt: ByteArray get() = saltBytes.copyOf()

    /** The exact header bytes, written first and bound into the key and the body. */
    val encoded: ByteArray = ByteArray(SIZE).also { out ->
        MAGIC.copyInto(out, 0)
        var at = MAGIC.size
        at = put(out, at, VERSION.toLong(), U16)
        at = put(out, at, KDF_ARGON2ID.toLong(), U8)
        at = put(out, at, params.memoryKib.toLong(), U32)
        at = put(out, at, params.iterations.toLong(), U8)
        at = put(out, at, params.parallelism.toLong(), U8)
        saltBytes.copyInto(out, at)
    }

    override fun equals(other: Any?): Boolean = other is ArchiveHeader && other.encoded.contentEquals(encoded)
    override fun hashCode(): Int = encoded.contentHashCode()
    override fun toString(): String = "ArchiveHeader(version=$VERSION)"

    companion object {
        const val VERSION = 1
        const val KDF_ARGON2ID = 1
        const val SALT_SIZE = 32
        val MAGIC: ByteArray = "NOOKARCH".toByteArray(Charsets.US_ASCII)
        const val SIZE = 8 + 2 + 1 + 4 + 1 + 1 + SALT_SIZE

        /** Parameters above these are refused before any memory is reserved (Argon2id's own bounds). */
        private const val MAX_PASSES = 10
        private const val MAX_LANES = 16

        private const val U8 = 1
        private const val U16 = 2
        private const val U32 = 4
        private const val BYTE_BITS = 8
        private const val BYTE_MASK = 0xFFL

        /** A new header: the conservative parameters (RFC 9106 section 4, second option) and a fresh random salt. */
        fun fresh(random: SecureRandomSource): ArchiveHeader =
            ArchiveHeader(Argon2id.Params.Conservative, random.nextBytes(SALT_SIZE))

        /** Test vectors only: a header with a chosen salt and the conservative parameters. */
        internal fun withSalt(salt: ByteArray): ArchiveHeader {
            require(salt.size == SALT_SIZE) { "Invariant: salt size" }
            return ArchiveHeader(Argon2id.Params.Conservative, salt.copyOf())
        }

        /**
         * Total: exactly [SIZE] bytes, the magic, version 1, Argon2id, and parameters no weaker than the conservative
         * set (memory, passes and lanes) and within Argon2id's bounds. Another version is
         * STORAGE_ARCHIVE_UNSUPPORTED; anything else is STORAGE_ARCHIVE_INVALID.
         */
        fun parse(bytes: ByteArray): Outcome<ArchiveHeader> {
            if (bytes.size != SIZE || !bytes.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) return invalid()
            var at = MAGIC.size
            val version = get(bytes, at, U16).also { at += U16 }
            val kdf = get(bytes, at, U8).also { at += U8 }
            val memory = get(bytes, at, U32).also { at += U32 }
            val passes = get(bytes, at, U8).also { at += U8 }
            val lanes = get(bytes, at, U8).also { at += U8 }
            // A newer version is told apart from garbage, so the screen can say "update Nook"; the header is plain.
            if (version != VERSION.toLong()) return failure(ErrorCode.STORAGE_ARCHIVE_UNSUPPORTED)
            if (kdf != KDF_ARGON2ID.toLong()) return invalid()
            if (memory > Argon2id.MAX_MEMORY_KIB || passes > MAX_PASSES || lanes !in 1..MAX_LANES) return invalid()
            val params = Argon2id.Params(memory.toInt(), passes.toInt(), lanes.toInt())
            val conservative = Argon2id.Params.Conservative
            val weak = !params.isAtLeastConservative || params.parallelism < conservative.parallelism
            if (!params.isWithinBounds || weak) {
                return invalid()
            }
            return Outcome.Success(ArchiveHeader(params, bytes.copyOfRange(at, SIZE)))
        }

        /** Reads exactly [SIZE] bytes from [input] and parses them; a shorter file is STORAGE_ARCHIVE_INVALID. */
        fun read(input: InputStream): Outcome<ArchiveHeader> {
            val bytes = ByteArray(SIZE)
            var filled = 0
            try {
                while (filled < SIZE) {
                    val n = input.read(bytes, filled, SIZE - filled)
                    if (n < 0) return invalid()
                    filled += n
                }
            } catch (_: IOException) {
                return failure(ErrorCode.STORAGE_IO)
            }
            return parse(bytes)
        }

        private fun invalid(): Outcome<ArchiveHeader> = failure(ErrorCode.STORAGE_ARCHIVE_INVALID)

        private fun put(out: ByteArray, at: Int, value: Long, width: Int): Int {
            for (i in 0 until width) {
                out[at + i] = ((value ushr ((width - 1 - i) * BYTE_BITS)) and BYTE_MASK).toByte()
            }
            return at + width
        }

        private fun get(bytes: ByteArray, at: Int, width: Int): Long {
            var value = 0L
            for (i in 0 until width) value = (value shl BYTE_BITS) or (bytes[at + i].toLong() and BYTE_MASK)
            return value
        }
    }
}

/**
 * Archive keys and streams (ADR-082 item 2). The key is Argon2id(passphrase, salt, parameters, 32 bytes, associated
 * data = L("nook/v1/archive/key") || header); the body is one StreamingFileCipher (Tink AES-256-GCM-HKDF, 64 KiB
 * segments) ciphertext under it with associated data L("nook/v1/archive/content") || header. Memory: the Argon2id
 * blocks (64 MiB) while deriving, then one segment.
 */
object ArchiveCipher {
    const val KEY_SIZE = 32

    /** ADR-082 item 2: at least 12 characters (code points after normalization). */
    const val MIN_PASSPHRASE_CHARS = 12

    /** Far above any typed passphrase; refuses a pasted blob before it is normalized or derived. */
    const val MAX_PASSPHRASE_CHARS = 1024

    /**
     * The passphrase as Argon2id input: Unicode NFC, then UTF-8, so the same words typed on another keyboard give the
     * same key. CRYPTO_INVALID_KEY_MATERIAL when shorter than [MIN_PASSPHRASE_CHARS] or longer than
     * [MAX_PASSPHRASE_CHARS]. The normalized string is immutable and cannot be zeroed; the caller's text field already
     * held one, and the returned bytes are zeroed on close.
     */
    fun passphrase(text: CharSequence): Outcome<SecretBytes> {
        if (text.length > MAX_PASSPHRASE_CHARS) return failure(ErrorCode.CRYPTO_INVALID_KEY_MATERIAL)
        val normalized = Normalizer.normalize(text, Normalizer.Form.NFC)
        if (normalized.codePointCount(0, normalized.length) < MIN_PASSPHRASE_CHARS) {
            return failure(ErrorCode.CRYPTO_INVALID_KEY_MATERIAL)
        }
        return Outcome.Success(SecretBytes.adopt(normalized.toByteArray(Charsets.UTF_8)))
    }

    /** The archive key for [header]. CPU and memory heavy (about a second on a phone): call off the main thread. */
    fun deriveKey(passphrase: SecretBytes, header: ArchiveHeader): Outcome<SecretBytes> = Argon2id.derive(
        password = passphrase,
        salt = header.salt,
        params = header.params,
        outputLength = KEY_SIZE,
        associatedData = DomainLabel.ArchiveKey.associatedData(header.encoded),
    )

    /**
     * Writes [header] to [target], then returns the stream the records are written to. Closing it finishes the file.
     */
    fun encrypting(key: SecretBytes, header: ArchiveHeader, target: OutputStream): Outcome<OutputStream> {
        try {
            target.write(header.encoded)
        } catch (_: IOException) {
            return failure(ErrorCode.STORAGE_IO)
        }
        return StreamingFileCipher.encryptingStream(key, target, contentAd(header))
    }

    /**
     * The decrypted body of an archive whose [header] was already read from [source]. Reading fails with
     * StreamingFileCipher.AuthenticationFailedException on a wrong key, tampering or truncation; nothing read may be
     * kept until the stream ended without error.
     */
    fun decrypting(key: SecretBytes, header: ArchiveHeader, source: InputStream): Outcome<InputStream> =
        StreamingFileCipher.decryptingStream(key, source, contentAd(header))

    private fun contentAd(header: ArchiveHeader) = DomainLabel.ArchiveContent.associatedData(header.encoded)
}
