package nook.core.crypto.primitive

import com.google.crypto.tink.subtle.AesGcmHkdfStreaming
import nook.core.common.platform.SecureRandomSource
import nook.core.crypto.SecretBytes
import java.io.InputStream
import java.io.OutputStream
import java.nio.channels.SeekableByteChannel

/**
 * Streaming AEAD for vault files (SECURITY_AND_THREAT_MODEL.md section 4.5, INTIMATE_MEDIA_PROTECTION.md leak
 * paths 8 and 16): Tink AES-256-GCM-HKDF streaming with a fresh random 256-bit key per file.
 *
 * - Memory is bounded by one segment ([SEGMENT_SIZE]) regardless of file size; no plaintext file is ever written.
 * - Each segment is authenticated; truncation, reordering and tampering fail decryption (Tink raises an IOException
 *   whose cause is a GeneralSecurityException, which callers map to CRYPTO_AUTHENTICATION_FAILED).
 * - [associatedData] binds the ciphertext to its owner (for example the attachment identifier), so a file swapped
 *   between rows does not decrypt.
 * - Seekable decryption reads only the segments that cover the requested range: O(range / segment) per read,
 *   needed for video playback from the vault.
 *
 * Tink keeps its own copy of the key inside the cipher object; instances are short-lived for that reason.
 */
object StreamingFileCipher {
    const val KEY_SIZE = 32

    /** 64 KiB ciphertext segments: small enough for bounded buffers, large enough for throughput (see docs/perf). */
    const val SEGMENT_SIZE = 64 * 1024

    private const val HKDF_ALGORITHM = "HmacSha256"
    private const val FIRST_SEGMENT_OFFSET = 0

    fun newFileKey(random: SecureRandomSource): SecretBytes = SecretBytes.random(KEY_SIZE, random)

    fun encryptingStream(key: SecretBytes, target: OutputStream, associatedData: ByteArray): OutputStream =
        cipher(key).newEncryptingStream(target, associatedData)

    fun decryptingStream(key: SecretBytes, source: InputStream, associatedData: ByteArray): InputStream =
        cipher(key).newDecryptingStream(source, associatedData)

    fun seekableDecrypting(
        key: SecretBytes,
        source: SeekableByteChannel,
        associatedData: ByteArray,
    ): SeekableByteChannel = cipher(key).newSeekableDecryptingChannel(source, associatedData)

    /** Exact ciphertext size for [plaintextSize] bytes, for quota checks before writing. O(1). */
    fun ciphertextSize(key: SecretBytes, plaintextSize: Long): Long = cipher(key).expectedCiphertextSize(plaintextSize)

    private fun cipher(key: SecretBytes): AesGcmHkdfStreaming {
        require(key.size == KEY_SIZE) { "Invariant: file key size" }
        return key.read { AesGcmHkdfStreaming(it, HKDF_ALGORITHM, KEY_SIZE, SEGMENT_SIZE, FIRST_SEGMENT_OFFSET) }
    }
}
