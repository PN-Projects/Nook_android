package nook.core.crypto.buddy

import nook.core.common.error.ErrorCode
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.crypto.DomainLabel
import nook.core.crypto.SecretBytes
import nook.core.crypto.primitive.Argon2id
import nook.core.crypto.primitive.Hkdf
import nook.core.crypto.primitive.Sha256
import nook.core.crypto.primitive.StreamingFileCipher
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * What opens a buddy backup (ADR-104): only the generated recovery code. A chosen passphrase was removed before buddy
 * backup shipped (ADR-104 amendment, security re-review M4): the blob sits with the partner, the one person most likely
 * to guess a chosen phrase, offline and without limit. The header keeps the byte so a later kind needs no new layout;
 * any value but 1 is refused as invalid.
 */
enum class BuddySecretKind(val wire: Int) {
    RecoveryCode(1),
    ;

    companion object {
        fun of(wire: Int): BuddySecretKind? = entries.firstOrNull { it.wire == wire }
    }
}

/**
 * The plaintext header of a buddy backup blob (ADR-104 item 3), exactly [SIZE] bytes, big-endian:
 * magic `NOOKBUDY` (8) | version u8 (1) | content version u8 (1) | secret kind u8 (1 = recovery code, the only one) |
 * KDF u8 (1 = Argon2id v1.3) |
 * memory KiB u32 | passes u8 | lanes u8 | salt (32).
 *
 * It follows the archive header (ADR-082 item 1) with its own magic and labels, so an archive and a buddy blob can
 * never be taken for each other. Every byte is authenticated: the key derivation and the body's associated data are
 * both bound to [encoded], so a changed byte fails exactly as a wrong recovery code would. The owner keeps the same
 * header (and so the same derived key) across refreshes; each blob's body still gets its own random stream salt and
 * nonce prefix from Tink, so no segment nonce is ever reused under the key.
 */
class BuddyHeader private constructor(
    val kind: BuddySecretKind,
    val params: Argon2id.Params,
    private val saltBytes: ByteArray,
) {
    val salt: ByteArray get() = saltBytes.copyOf()

    val encoded: ByteArray = ByteArray(SIZE).also { out ->
        MAGIC.copyInto(out, 0)
        var at = MAGIC.size
        out[at++] = VERSION.toByte()
        out[at++] = CONTENT_VERSION.toByte()
        out[at++] = kind.wire.toByte()
        out[at++] = KDF_ARGON2ID.toByte()
        for (i in 0 until U32) out[at++] = (params.memoryKib ushr ((U32 - 1 - i) * BYTE_BITS)).toByte()
        out[at++] = params.iterations.toByte()
        out[at++] = params.parallelism.toByte()
        saltBytes.copyInto(out, at)
    }

    override fun equals(other: Any?): Boolean = other is BuddyHeader && other.encoded.contentEquals(encoded)
    override fun hashCode(): Int = encoded.contentHashCode()
    override fun toString(): String = "BuddyHeader($kind)"

    companion object {
        const val VERSION = 1
        const val CONTENT_VERSION = 1
        const val KDF_ARGON2ID = 1
        const val SALT_SIZE = 32
        val MAGIC: ByteArray = "NOOKBUDY".toByteArray(Charsets.US_ASCII)
        const val SIZE = 8 + 1 + 1 + 1 + 1 + 4 + 1 + 1 + SALT_SIZE

        private const val MAX_PASSES = 10
        private const val MAX_LANES = 16
        private const val U32 = 4
        private const val BYTE_BITS = 8
        private const val BYTE_MASK = 0xFF

        /** A new header: the archive's conservative Argon2id parameters (RFC 9106 section 4) and a fresh salt. */
        fun fresh(random: SecureRandomSource): BuddyHeader =
            BuddyHeader(BuddySecretKind.RecoveryCode, Argon2id.Params.Conservative, random.nextBytes(SALT_SIZE))

        /** Test vectors only: a header with a chosen salt and the conservative parameters. */
        internal fun withSalt(salt: ByteArray): BuddyHeader {
            require(salt.size == SALT_SIZE) { "Invariant: salt size" }
            return BuddyHeader(BuddySecretKind.RecoveryCode, Argon2id.Params.Conservative, salt.copyOf())
        }

        /**
         * Total: exactly [SIZE] bytes with the magic, version 1, content version 1, a known secret kind, Argon2id and
         * parameters no weaker than the conservative set and within Argon2id's bounds (the archive's rules). A newer
         * version or content version is STORAGE_ARCHIVE_UNSUPPORTED (the screen asks for an update); anything else
         * is STORAGE_ARCHIVE_INVALID. O(1).
         */
        fun parse(bytes: ByteArray): Outcome<BuddyHeader> {
            if (bytes.size != SIZE || !bytes.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) return invalid()
            var at = MAGIC.size
            val version = u8(bytes, at++)
            val content = u8(bytes, at++)
            val kind = BuddySecretKind.of(u8(bytes, at++))
            val kdf = u8(bytes, at++)
            var memory = 0L
            repeat(U32) { memory = (memory shl BYTE_BITS) or u8(bytes, at++).toLong() }
            val passes = u8(bytes, at++)
            val lanes = u8(bytes, at++)
            if (version != VERSION || content != CONTENT_VERSION) return failure(ErrorCode.STORAGE_ARCHIVE_UNSUPPORTED)
            if (kind == null || kdf != KDF_ARGON2ID) return invalid()
            if (memory > Argon2id.MAX_MEMORY_KIB || passes > MAX_PASSES || lanes !in 1..MAX_LANES) return invalid()
            val params = Argon2id.Params(memory.toInt(), passes, lanes)
            val weak = !params.isAtLeastConservative || lanes < Argon2id.Params.Conservative.parallelism
            if (!params.isWithinBounds || weak) return invalid()
            return Outcome.Success(BuddyHeader(kind, params, bytes.copyOfRange(at, SIZE)))
        }

        /** Reads exactly [SIZE] bytes from [input] and parses them; a shorter blob is STORAGE_ARCHIVE_INVALID. */
        fun read(input: InputStream): Outcome<BuddyHeader> {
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

        private fun u8(bytes: ByteArray, at: Int): Int = bytes[at].toInt() and BYTE_MASK

        private fun invalid(): Outcome<BuddyHeader> = failure(ErrorCode.STORAGE_ARCHIVE_INVALID)
    }
}

/**
 * Buddy backup keys and streams (ADR-104 item 3), built from the archive's pieces (ADR-082 item 2) and nothing new:
 * the key is Argon2id(secret, salt, parameters, 32 bytes, associated data = L("nook/v1/buddy/key") || header); the
 * body is one StreamingFileCipher (Tink AES-256-GCM-HKDF, 64 KiB segments) ciphertext under it with associated data
 * L("nook/v1/buddy/content") || header. The secret is a recovery code's canonical symbols ([RecoveryCode.secret]).
 * Memory: the Argon2id blocks (64 MiB) while deriving, then one segment.
 *
 * The return token (ADR-104 amendment, security re-review M5) proves knowledge of the code to the keeping phone
 * without giving it anything new: token = HKDF-SHA256(key, salt empty, info = L("nook/v1/buddy/return-token") ||
 * header, 32 bytes), and the keeper stores only [returnCheck] = SHA-256(token). Testing a guess against the check
 * costs the same Argon2id run as testing it against the ciphertext the keeper already holds, so the check is no new
 * guessing oracle; the token is one-way from the key, so it never reveals the content key.
 */
object BuddyCipher {
    const val KEY_SIZE = 32
    const val TOKEN_SIZE = 32

    /** The return token of [key] (derived for [header]); the caller closes it. O(1). */
    fun returnToken(key: SecretBytes, header: BuddyHeader): Outcome<SecretBytes> =
        Hkdf.sha256(key, ByteArray(0), DomainLabel.BuddyReturnToken.associatedData(header.encoded), TOKEN_SIZE)

    /** What the keeper stores and compares in constant time: SHA-256 of a return token. O(1). */
    fun returnCheck(token: SecretBytes): ByteArray = token.read { Sha256.digest(it) }

    /** The key for [header]. CPU and memory heavy (about a second on a phone): call off the main thread. */
    fun deriveKey(secret: SecretBytes, header: BuddyHeader): Outcome<SecretBytes> = Argon2id.derive(
        password = secret,
        salt = header.salt,
        params = header.params,
        outputLength = KEY_SIZE,
        associatedData = DomainLabel.BuddyKey.associatedData(header.encoded),
    )

    /** Writes [header] to [target] and returns the stream the records are written to; closing it ends the blob. */
    fun encrypting(key: SecretBytes, header: BuddyHeader, target: OutputStream): Outcome<OutputStream> {
        try {
            target.write(header.encoded)
        } catch (_: IOException) {
            return failure(ErrorCode.STORAGE_IO)
        }
        return StreamingFileCipher.encryptingStream(key, target, contentAd(header))
    }

    /**
     * The decrypted body of a blob whose [header] was already read from [source]. Reading fails with
     * StreamingFileCipher.AuthenticationFailedException on a wrong key, tampering or truncation; nothing read may be
     * kept until the stream ended without error.
     */
    fun decrypting(key: SecretBytes, header: BuddyHeader, source: InputStream): Outcome<InputStream> =
        StreamingFileCipher.decryptingStream(key, source, contentAd(header))

    private fun contentAd(header: BuddyHeader) = DomainLabel.BuddyContent.associatedData(header.encoded)
}
