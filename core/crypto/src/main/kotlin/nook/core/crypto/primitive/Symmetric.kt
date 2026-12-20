package nook.core.crypto.primitive

import com.google.crypto.tink.aead.internal.InsecureNonceXChaCha20Poly1305
import nook.core.common.error.ErrorCode
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.common.result.catching
import nook.core.common.result.failure
import nook.core.crypto.SecretBytes
import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters
import java.security.GeneralSecurityException
import java.security.MessageDigest
import com.google.crypto.tink.subtle.Hkdf as TinkHkdf

/** HKDF with HMAC-SHA256 (RFC 5869). O(length). */
object Hkdf {
    const val MAX_LENGTH = 255 * 32

    fun sha256(ikm: SecretBytes, salt: ByteArray, info: ByteArray, length: Int): SecretBytes {
        require(length in 1..MAX_LENGTH) { "Invariant: HKDF output length out of range" }
        // Tink treats an empty salt as HashLen zero bytes, as RFC 5869 section 2.2 specifies.
        val okm = ikm.read { TinkHkdf.computeHkdf("HMACSHA256", it, salt, info, length) }
        return SecretBytes.adopt(okm)
    }
}

/**
 * XChaCha20-Poly1305 AEAD (draft-irtf-cfrg-xchacha) with 256-bit keys.
 *
 * [seal] draws a fresh 192-bit nonce from the injected random source; with 192 bits, random nonces have no practical
 * collision risk, so at-rest blobs need no counter state. Output: nonce || ciphertext || tag. Counter-based nonces
 * for sessions use [sealWithNonce] and are managed by the session layer (M2).
 *
 * ADR-029: the explicit-nonce primitive comes from Tink's `aead.internal` package, which is not a stable public API;
 * the version is pinned and the known-answer test fails loudly if its behavior changes.
 */
object XChaCha20Poly1305 {
    const val KEY_SIZE = 32
    const val NONCE_SIZE = 24
    const val TAG_SIZE = 16
    const val OVERHEAD = NONCE_SIZE + TAG_SIZE

    fun seal(key: SecretBytes, plaintext: ByteArray, associatedData: ByteArray, random: SecureRandomSource): ByteArray {
        val nonce = random.nextBytes(NONCE_SIZE)
        val body = sealWithNonce(key, nonce, plaintext, associatedData)
        return nonce + body
    }

    fun open(key: SecretBytes, sealed: ByteArray, associatedData: ByteArray): Outcome<ByteArray> {
        if (sealed.size < OVERHEAD) return failure(ErrorCode.CRYPTO_AUTHENTICATION_FAILED)
        val nonce = sealed.copyOfRange(0, NONCE_SIZE)
        val body = sealed.copyOfRange(NONCE_SIZE, sealed.size)
        return openWithNonce(key, nonce, body, associatedData)
    }

    /** Ciphertext || tag. The caller guarantees [nonce] is never reused with [key]. */
    fun sealWithNonce(key: SecretBytes, nonce: ByteArray, plaintext: ByteArray, associatedData: ByteArray): ByteArray {
        require(key.size == KEY_SIZE && nonce.size == NONCE_SIZE) { "Invariant: XChaCha20-Poly1305 key or nonce size" }
        return key.read { InsecureNonceXChaCha20Poly1305(it) }.encrypt(nonce, plaintext, associatedData)
    }

    /** Fails closed with an authentication error on any tampering, wrong key, wrong nonce or wrong associated data. */
    fun openWithNonce(
        key: SecretBytes,
        nonce: ByteArray,
        body: ByteArray,
        associatedData: ByteArray
    ): Outcome<ByteArray> {
        if (key.size != KEY_SIZE || nonce.size != NONCE_SIZE || body.size < TAG_SIZE) {
            return failure(ErrorCode.CRYPTO_AUTHENTICATION_FAILED)
        }
        return catching<GeneralSecurityException, ByteArray>(ErrorCode.CRYPTO_AUTHENTICATION_FAILED) {
            key.read { InsecureNonceXChaCha20Poly1305(it) }.decrypt(nonce, body, associatedData)
        }
    }
}

/** SHA-256 from the platform provider. O(total input). */
object Sha256 {
    const val SIZE = 32

    fun digest(vararg parts: ByteArray): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        parts.forEach(digest::update)
        return digest.digest()
    }
}

/**
 * Argon2id passphrase derivation (RFC 9106) through BouncyCastle. Parameters come from a backup header in later
 * milestones, so they are bounded here: no input can make this allocate more than [MAX_MEMORY_KIB].
 */
object Argon2id {
    const val MIN_SALT_SIZE = 16
    const val MAX_MEMORY_KIB = 1 shl 20
    private const val MAX_ITERATIONS = 16
    private const val MAX_PARALLELISM = 16
    private const val MIN_OUTPUT = 16
    private const val MAX_OUTPUT = 64

    data class Params(val memoryKib: Int, val iterations: Int, val parallelism: Int) {
        val isWithinBounds: Boolean
            get() = memoryKib in (8 * parallelism)..MAX_MEMORY_KIB &&
                iterations in 1..MAX_ITERATIONS &&
                parallelism in 1..MAX_PARALLELISM

        companion object {
            /** RFC 9106 section 4, second recommended option: 64 MiB, 3 passes, 4 lanes. */
            val Conservative = Params(memoryKib = 64 * 1024, iterations = 3, parallelism = 4)
        }
    }

    fun derive(
        password: SecretBytes,
        salt: ByteArray,
        params: Params,
        outputLength: Int = 32,
        secret: ByteArray? = null,
        associatedData: ByteArray? = null,
    ): Outcome<SecretBytes> {
        if (!params.isWithinBounds || outputLength !in MIN_OUTPUT..MAX_OUTPUT) {
            return failure(ErrorCode.CRYPTO_INVALID_KEY_MATERIAL)
        }
        if (salt.size < MIN_SALT_SIZE) return failure(ErrorCode.CRYPTO_INVALID_KEY_MATERIAL)
        val builder = Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
            .withVersion(Argon2Parameters.ARGON2_VERSION_13)
            .withMemoryAsKB(params.memoryKib)
            .withIterations(params.iterations)
            .withParallelism(params.parallelism)
            .withSalt(salt)
        secret?.let(builder::withSecret)
        associatedData?.let(builder::withAdditional)
        val generator = Argon2BytesGenerator().apply { init(builder.build()) }
        val out = ByteArray(outputLength)
        password.read { generator.generateBytes(it, out) }
        return Outcome.Success(SecretBytes.adopt(out))
    }
}
