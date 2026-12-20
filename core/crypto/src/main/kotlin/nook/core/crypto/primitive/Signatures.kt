package nook.core.crypto.primitive

import com.google.crypto.tink.subtle.Ed25519Sign
import com.google.crypto.tink.subtle.Ed25519Verify
import nook.core.common.error.ErrorCode
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.common.result.catching
import nook.core.common.result.failure
import nook.core.common.result.map
import nook.core.crypto.ConstantTime
import nook.core.crypto.SecretBytes
import java.io.Closeable
import java.security.GeneralSecurityException
import java.security.InvalidKeyException
import com.google.crypto.tink.subtle.X25519 as TinkX25519

/** Ed25519 signatures (RFC 8032) through Tink. Private keys are 32-byte seeds held in [SecretBytes]. */
object Ed25519 {
    const val PUBLIC_KEY_SIZE = 32
    const val SEED_SIZE = 32
    const val SIGNATURE_SIZE = 64

    class KeyPair internal constructor(publicKey: ByteArray, val seed: SecretBytes) : Closeable {
        private val publicBytes = publicKey.copyOf()
        val publicKey: ByteArray get() = publicBytes.copyOf()

        override fun close() = seed.close()

        override fun toString(): String = "Ed25519.KeyPair(redacted)"
    }

    /** Seed comes from [random] so tests can be deterministic with a seeded source. O(1). */
    fun generate(random: SecureRandomSource): Outcome<KeyPair> {
        val seed = SecretBytes.random(SEED_SIZE, random)
        return publicKeyFromSeed(seed).map { KeyPair(it, seed) }.also { if (!it.isSuccess) seed.close() }
    }

    fun publicKeyFromSeed(seed: SecretBytes): Outcome<ByteArray> {
        if (seed.size != SEED_SIZE) return failure(ErrorCode.CRYPTO_INVALID_KEY_MATERIAL)
        return catching<GeneralSecurityException, ByteArray?>(ErrorCode.CRYPTO_INVALID_KEY_MATERIAL) {
            seed.readIfOpen { Ed25519Sign.KeyPair.newKeyPairFromSeed(it) }?.let { pair ->
                pair.privateKey.fill(0)
                pair.publicKey
            }
        }.orUnavailable()
    }

    fun sign(seed: SecretBytes, message: ByteArray): Outcome<ByteArray> {
        if (seed.size != SEED_SIZE) return failure(ErrorCode.CRYPTO_INVALID_KEY_MATERIAL)
        return catching<GeneralSecurityException, ByteArray?>(ErrorCode.CRYPTO_INVALID_KEY_MATERIAL) {
            seed.readIfOpen { Ed25519Sign(it) }?.sign(message)
        }.orUnavailable()
    }

    /** Fails closed: any malformed key or signature is an authentication failure, never an exception. */
    fun verify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Outcome<Unit> {
        if (publicKey.size != PUBLIC_KEY_SIZE || signature.size != SIGNATURE_SIZE) {
            return failure(ErrorCode.CRYPTO_AUTHENTICATION_FAILED)
        }
        return catching<GeneralSecurityException, Unit>(ErrorCode.CRYPTO_AUTHENTICATION_FAILED) {
            Ed25519Verify(publicKey).verify(signature, message)
        }
    }
}

/** X25519 key agreement (RFC 7748) through Tink. */
object X25519 {
    const val KEY_SIZE = 32

    class KeyPair internal constructor(publicKey: ByteArray, val privateKey: SecretBytes) : Closeable {
        private val publicBytes = publicKey.copyOf()
        val publicKey: ByteArray get() = publicBytes.copyOf()

        override fun close() = privateKey.close()

        override fun toString(): String = "X25519.KeyPair(redacted)"
    }

    fun generate(random: SecureRandomSource): Outcome<KeyPair> {
        val secret = SecretBytes.random(KEY_SIZE, random)
        return publicKeyFromPrivate(secret).map { KeyPair(it, secret) }.also { if (!it.isSuccess) secret.close() }
    }

    fun publicKeyFromPrivate(privateKey: SecretBytes): Outcome<ByteArray> {
        if (privateKey.size != KEY_SIZE) return failure(ErrorCode.CRYPTO_INVALID_KEY_MATERIAL)
        return catching<InvalidKeyException, ByteArray?>(ErrorCode.CRYPTO_INVALID_KEY_MATERIAL) {
            privateKey.readIfOpen { TinkX25519.publicFromPrivate(it) }
        }.orUnavailable()
    }

    /**
     * Shared secret with [peerPublicKey]. Rejects wrong sizes, low-order points and an all-zero result (RFC 7748
     * section 6.1 check), so a malicious peer cannot force a known secret.
     */
    fun agree(privateKey: SecretBytes, peerPublicKey: ByteArray): Outcome<SecretBytes> {
        if (privateKey.size != KEY_SIZE || peerPublicKey.size != KEY_SIZE) {
            return failure(ErrorCode.CRYPTO_INVALID_KEY_MATERIAL)
        }
        return catching<InvalidKeyException, ByteArray?>(ErrorCode.CRYPTO_INVALID_KEY_MATERIAL) {
            privateKey.readIfOpen { TinkX25519.computeSharedSecret(it, peerPublicKey) }
        }.orUnavailable().flatMapSecret()
    }

    private fun Outcome<ByteArray>.flatMapSecret(): Outcome<SecretBytes> = when (this) {
        is Outcome.Failure -> this
        is Outcome.Success -> if (ConstantTime.isAllZero(value)) {
            failure(ErrorCode.CRYPTO_INVALID_KEY_MATERIAL)
        } else {
            Outcome.Success(SecretBytes.adopt(value))
        }
    }
}

/** A closed key (for example after app lock) is a typed failure, never an exception. */
private fun <T : Any> Outcome<T?>.orUnavailable(): Outcome<T> = when (this) {
    is Outcome.Failure -> this
    is Outcome.Success -> value?.let { Outcome.Success(it) } ?: failure(ErrorCode.CRYPTO_KEY_UNAVAILABLE)
}
