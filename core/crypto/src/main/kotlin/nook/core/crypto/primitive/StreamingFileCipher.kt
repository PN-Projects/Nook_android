package nook.core.crypto.primitive

import com.google.crypto.tink.subtle.AesGcmHkdfStreaming
import nook.core.common.error.ErrorCode
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.crypto.ConstantTime
import nook.core.crypto.SecretBytes
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.security.GeneralSecurityException

/**
 * Streaming AEAD for vault files (SECURITY_AND_THREAT_MODEL.md section 4.5, INTIMATE_MEDIA_PROTECTION.md leak
 * paths 8 and 16): Tink AES-256-GCM-HKDF streaming with a fresh random 256-bit key per file.
 *
 * - Memory is bounded by one segment ([SEGMENT_SIZE]) regardless of file size; no plaintext file is ever written.
 * - Each segment is authenticated and the final segment is marked, so tampering, reordering and truncation fail.
 *   Failures while reading surface as [AuthenticationFailedException] (an IOException subtype), never as an
 *   ordinary disk error, so callers cannot mistake tampering for a transient fault.
 * - [associatedData] binds the ciphertext to its owner (for example the attachment identifier).
 * - Streaming decryption hands out early segments before later ones are checked: callers must not keep derived
 *   results (thumbnails, imports) until the stream has been read to its end without error.
 * - Seekable channels are returned only after their final segment authenticated, and report that verified size.
 *
 * Tink keeps its own copy of the key inside the cipher object; instances are short-lived for that reason.
 */
object StreamingFileCipher {
    const val KEY_SIZE = 32

    /** 64 KiB ciphertext segments: small enough for bounded buffers, large enough for throughput (see docs/perf). */
    const val SEGMENT_SIZE = 64 * 1024

    private const val HKDF_ALGORITHM = "HmacSha256"
    private const val FIRST_SEGMENT_OFFSET = 0

    /** Raised while reading when a segment fails authentication or the stream was truncated. */
    class AuthenticationFailedException(cause: Throwable) : IOException("authentication failed", cause)

    fun newFileKey(random: SecureRandomSource): SecretBytes = SecretBytes.random(KEY_SIZE, random)

    fun encryptingStream(key: SecretBytes, target: OutputStream, associatedData: ByteArray): Outcome<OutputStream> =
        withCipher(key) { it.newEncryptingStream(target, associatedData) }

    fun decryptingStream(key: SecretBytes, source: InputStream, associatedData: ByteArray): Outcome<InputStream> =
        withCipher(key) { TypedFailures(it.newDecryptingStream(TaggedSource(source), associatedData)) }

    /**
     * Opens a random-access view after authenticating the final segment (truncation at a segment boundary fails
     * here). Cost: one segment decryption on open, then O(range / segment) per read. Tink's own verifiedSize() is
     * not reachable (its channel class is package-private), so the final segment is authenticated by reading it.
     */
    fun seekableDecrypting(
        key: SecretBytes,
        source: SeekableByteChannel,
        associatedData: ByteArray,
    ): Outcome<SeekableByteChannel> = withCipher(key) { cipher ->
        val channel = cipher.newSeekableDecryptingChannel(TaggedChannel(source), associatedData)
        VerifiedChannel(channel, verifySize(channel))
    }

    /** Exact ciphertext size for [plaintextSize] bytes, for quota checks before writing. O(1). */
    fun ciphertextSize(key: SecretBytes, plaintextSize: Long): Outcome<Long> =
        withCipher(key) { it.expectedCiphertextSize(plaintextSize) }

    private inline fun <T> withCipher(key: SecretBytes, block: (AesGcmHkdfStreaming) -> T): Outcome<T> {
        val cipher = key.readIfOpen { raw ->
            // Refuse closed, wrong-size or all-zero keys rather than encrypt under a known key.
            if (raw.size != KEY_SIZE || ConstantTime.isAllZero(raw)) {
                null
            } else {
                AesGcmHkdfStreaming(raw, HKDF_ALGORITHM, KEY_SIZE, SEGMENT_SIZE, FIRST_SEGMENT_OFFSET)
            }
        } ?: return failure(ErrorCode.CRYPTO_KEY_UNAVAILABLE)
        return try {
            Outcome.Success(block(cipher))
        } catch (security: GeneralSecurityException) {
            failure(ErrorCode.CRYPTO_AUTHENTICATION_FAILED, cause = security)
        } catch (auth: AuthenticationFailedException) {
            failure(ErrorCode.CRYPTO_AUTHENTICATION_FAILED, cause = auth)
        } catch (source: StreamingFileCipherErrors.SourceFailure) {
            failure(ErrorCode.STORAGE_IO, cause = source.cause)
        } catch (io: IOException) {
            // Any other I/O failure raised inside Tink's decrypting layer is an authentication failure.
            failure(ErrorCode.CRYPTO_AUTHENTICATION_FAILED, cause = io)
        }
    }

    /** Reads the last plaintext byte (or end of stream when empty), which authenticates the final segment. */
    private fun verifySize(channel: SeekableByteChannel): Long {
        val claimed = channel.size()
        val probe = ByteBuffer.allocate(1)
        channel.position(maxOf(0L, claimed - 1))
        val read = channel.read(probe)
        val ok = if (claimed == 0L) read == -1 else read == 1
        if (!ok) throw AuthenticationFailedException(IOException("final segment missing"))
        channel.position(0)
        return claimed
    }

    private class TaggedSource(source: InputStream) : FilterInputStream(source) {
        override fun read(): Int = tagged { super.read() }

        override fun read(b: ByteArray, off: Int, len: Int): Int = tagged { super.read(b, off, len) }
    }

    private class TaggedChannel(private val inner: SeekableByteChannel) : SeekableByteChannel by inner {
        override fun read(dst: ByteBuffer): Int = tagged { inner.read(dst) }

        override fun size(): Long = tagged { inner.size() }

        override fun position(newPosition: Long): SeekableByteChannel = apply { tagged { inner.position(newPosition) } }
    }

    /** Source failures pass through as plain I/O errors; every other I/O failure is an authentication failure. */
    private class TypedFailures(source: InputStream) : FilterInputStream(source) {
        override fun read(): Int = typed { super.read() }

        override fun read(b: ByteArray, off: Int, len: Int): Int = typed { super.read(b, off, len) }

        override fun skip(n: Long): Long = typed { super.skip(n) }
    }

    /** Delegating channel that reports the authenticated size and types authentication failures. */
    private class VerifiedChannel(
        private val inner: SeekableByteChannel,
        private val verifiedSize: Long,
    ) : SeekableByteChannel by inner {
        override fun size(): Long = verifiedSize

        override fun read(dst: ByteBuffer): Int = typed { inner.read(dst) }

        // Return this wrapper, never the inner channel: a chained position(p).read(...) must keep typed failures.
        override fun position(newPosition: Long): SeekableByteChannel = apply { inner.position(newPosition) }

        override fun truncate(size: Long): SeekableByteChannel = apply { inner.truncate(size) }
    }
}

private inline fun <T> tagged(block: () -> T): T = try {
    block()
} catch (io: IOException) {
    throw StreamingFileCipherErrors.source(io)
}

private inline fun <T> typed(block: () -> T): T = try {
    block()
} catch (io: IOException) {
    throw StreamingFileCipherErrors.typed(io)
}

/** Error classification shared by the stream wrappers. */
private object StreamingFileCipherErrors {
    fun source(io: IOException): IOException =
        if (io is StreamingFileCipher.AuthenticationFailedException) io else SourceFailure(io)

    fun typed(io: IOException): IOException = when (io) {
        is SourceFailure -> io.cause as IOException
        is StreamingFileCipher.AuthenticationFailedException -> io
        else -> StreamingFileCipher.AuthenticationFailedException(io)
    }

    class SourceFailure(cause: IOException) : IOException("source", cause)
}
