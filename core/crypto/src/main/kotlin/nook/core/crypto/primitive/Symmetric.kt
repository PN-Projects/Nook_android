package nook.core.crypto.primitive

import com.google.crypto.tink.aead.internal.InsecureNonceXChaCha20Poly1305
import nook.core.common.error.ErrorCode
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.common.result.catching
import nook.core.common.result.failure
import nook.core.crypto.ConstantTime
import nook.core.crypto.SecretBytes
import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters
import java.security.GeneralSecurityException
import java.security.MessageDigest
import com.google.crypto.tink.subtle.Hkdf as TinkHkdf

/** HKDF with HMAC-SHA256 (RFC 5869). O(length). */
object Hkdf {
    const val MAX_LENGTH = 255 * 32

    fun sha256(ikm: SecretBytes, salt: ByteArray, info: ByteArray, length: Int): Outcome<SecretBytes> {
        if (length !in 1..MAX_LENGTH) return failure(ErrorCode.CRYPTO_INVALID_KEY_MATERIAL)
        // Tink treats an empty salt as HashLen zero bytes, as RFC 5869 section 2.2 specifies.
        val okm = catching<GeneralSecurityException, ByteArray?>(ErrorCode.CRYPTO_INVALID_KEY_MATERIAL) {
            ikm.readIfOpen { TinkHkdf.computeHkdf("HMACSHA256", it, salt, info, length) }
        }
        return when (okm) {
            is Outcome.Failure -> okm
            is Outcome.Success -> okm.value?.let {
                Outcome.Success(SecretBytes.adopt(it))
            } ?: failure(ErrorCode.CRYPTO_KEY_UNAVAILABLE)
        }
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

    /** Fails with CRYPTO_KEY_UNAVAILABLE for a closed (for example locked), wrong-size or all-zero key. */
    fun seal(
        key: SecretBytes,
        plaintext: ByteArray,
        associatedData: ByteArray,
        random: SecureRandomSource
    ): Outcome<ByteArray> {
        val nonce = random.nextBytes(NONCE_SIZE)
        return when (val body = sealWithNonce(key, nonce, plaintext, associatedData)) {
            is Outcome.Success -> Outcome.Success(nonce + body.value)
            is Outcome.Failure -> body
        }
    }

    fun open(key: SecretBytes, sealed: ByteArray, associatedData: ByteArray): Outcome<ByteArray> {
        if (sealed.size < OVERHEAD) return failure(ErrorCode.CRYPTO_AUTHENTICATION_FAILED)
        val nonce = sealed.copyOfRange(0, NONCE_SIZE)
        val body = sealed.copyOfRange(NONCE_SIZE, sealed.size)
        return openWithNonce(key, nonce, body, associatedData)
    }

    /**
     * Ciphertext || tag. The caller guarantees [nonce] is never reused with [key]. Internal: other modules get
     * explicit nonces only through a typed counter (session layer, M2), never as raw bytes.
     */
    internal fun sealWithNonce(
        key: SecretBytes,
        nonce: ByteArray,
        plaintext: ByteArray,
        associatedData: ByteArray,
    ): Outcome<ByteArray> {
        require(nonce.size == NONCE_SIZE) { "Invariant: XChaCha20-Poly1305 nonce size" }
        // Refuse closed, wrong-size and all-zero keys: encrypting under a known key must be impossible.
        val cipher = key.readIfOpen { raw ->
            if (raw.size == KEY_SIZE && !ConstantTime.isAllZero(raw)) InsecureNonceXChaCha20Poly1305(raw) else null
        } ?: return failure(ErrorCode.CRYPTO_KEY_UNAVAILABLE)
        return catching<GeneralSecurityException, ByteArray>(ErrorCode.CRYPTO_KEY_UNAVAILABLE) {
            cipher.encrypt(nonce, plaintext, associatedData)
        }
    }

    /** Fails closed with an authentication error on any tampering, wrong key, wrong nonce or wrong associated data. */
    internal fun openWithNonce(
        key: SecretBytes,
        nonce: ByteArray,
        body: ByteArray,
        associatedData: ByteArray
    ): Outcome<ByteArray> {
        if (key.size != KEY_SIZE || nonce.size != NONCE_SIZE || body.size < TAG_SIZE) {
            return failure(ErrorCode.CRYPTO_AUTHENTICATION_FAILED)
        }
        val cipher = key.readIfOpen { InsecureNonceXChaCha20Poly1305(it) }
            ?: return failure(ErrorCode.CRYPTO_KEY_UNAVAILABLE)
        return catching<GeneralSecurityException, ByteArray>(ErrorCode.CRYPTO_AUTHENTICATION_FAILED) {
            cipher.decrypt(nonce, body, associatedData)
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
 * milestones, so they are bounded twice: never more than [MAX_MEMORY_KIB] (128 MiB, twice what export writes), and
 * never more than the heap can give right now (BouncyCastle allocates every block on the Java heap, and app heaps
 * are 192 to 512 MiB). A header asking for more is a typed failure, never an OutOfMemoryError. At most
 * [MAX_ITERATIONS] passes. CPU-bound and not interruptible: call it on a background dispatcher.
 */
object Argon2id {
    const val MIN_SALT_SIZE = 16
    const val MAX_MEMORY_KIB = 128 * 1024

    /** Heap kept free beyond the Argon2 blocks, for the rest of the app while derivation runs. */
    private const val HEAP_HEADROOM_BYTES = 48L * 1024 * 1024
    private const val KIB = 1024L
    private const val MAX_ITERATIONS = 10
    private const val MAX_PARALLELISM = 16
    private const val MIN_OUTPUT = 16
    private const val MAX_OUTPUT = 64

    data class Params(val memoryKib: Int, val iterations: Int, val parallelism: Int) {
        val isWithinBounds: Boolean
            get() = memoryKib in (8 * parallelism)..MAX_MEMORY_KIB &&
                iterations in 1..MAX_ITERATIONS &&
                parallelism in 1..MAX_PARALLELISM

        /** True when at least as costly as [Conservative]; exports must use such parameters. */
        val isAtLeastConservative: Boolean
            get() = memoryKib >= Conservative.memoryKib && iterations >= Conservative.iterations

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
        if (!heapCanHold(params.memoryKib)) return failure(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED)
        val builder = Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
            .withVersion(Argon2Parameters.ARGON2_VERSION_13)
            .withMemoryAsKB(params.memoryKib)
            .withIterations(params.iterations)
            .withParallelism(params.parallelism)
            .withSalt(salt)
        secret?.let(builder::withSecret)
        associatedData?.let(builder::withAdditional)
        val parameters = builder.build()
        val out = ByteArray(outputLength)
        try {
            val generator = Argon2BytesGenerator().apply { init(parameters) }
            val derived = password.readIfOpen { generator.generateBytes(it, out) }
            if (derived == null) {
                out.fill(0)
                return failure(ErrorCode.CRYPTO_KEY_UNAVAILABLE)
            }
        } finally {
            // The builder and the built parameters each keep their own copies of salt, secret and associated data.
            parameters.clear()
            builder.clear()
        }
        return Outcome.Success(SecretBytes.adopt(out))
    }

    private fun heapCanHold(memoryKib: Int): Boolean {
        val runtime = Runtime.getRuntime()
        val available = runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory())
        return memoryKib * KIB + HEAP_HEADROOM_BYTES <= available
    }
}
