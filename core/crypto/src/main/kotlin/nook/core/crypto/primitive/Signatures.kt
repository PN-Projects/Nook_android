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
import java.math.BigInteger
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

    /**
     * True when [publicKey] decodes to a curve point (RFC 8032 section 5.1.3): y below p, and x^2 = (y^2 - 1) /
     * (d y^2 + 1) has a square root, with x = 0 only for sign bit 0, and the point is not one of the 8 of small order.
     * Lets a receiver refuse an unusable key before it commits to it (PROTOCOL.md 2.8.1). Public input, so variable
     * time is fine. O(log p) modular exponentiations.
     */
    fun isValidPublicKey(publicKey: ByteArray): Boolean {
        if (publicKey.size != PUBLIC_KEY_SIZE) return false
        val littleEndian = publicKey.copyOf()
        val sign = (littleEndian[PUBLIC_KEY_SIZE - 1].toInt() shr SIGN_SHIFT) and 1
        littleEndian[PUBLIC_KEY_SIZE - 1] = (littleEndian[PUBLIC_KEY_SIZE - 1].toInt() and Y_TOP_MASK).toByte()
        val y = BigInteger(1, littleEndian.reversedArray())
        if (y >= FIELD_P) return false
        // The 8 points of small order (y = 1, -1, 0, and the two order-8 values) give signatures anyone can forge for
        // any message, so they are no usable identity key (re-review L7; libsodium refuses the same encodings).
        if (y in SMALL_ORDER_Y) return false
        val y2 = y.multiply(y).mod(FIELD_P)
        val u = y2.subtract(BigInteger.ONE).mod(FIELD_P)
        val v = CURVE_D.multiply(y2).add(BigInteger.ONE).mod(FIELD_P)
        val x2 = u.multiply(v.modInverse(FIELD_P)).mod(FIELD_P)
        if (x2.signum() == 0) return sign == 0
        // Euler's criterion: x2 is a square modulo p exactly when x2^((p-1)/2) = 1.
        return x2.modPow(FIELD_P.subtract(BigInteger.ONE).shiftRight(1), FIELD_P) == BigInteger.ONE
    }

    private const val SIGN_SHIFT = 7
    private const val Y_TOP_MASK = 0x7F
    private val FIELD_P: BigInteger = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
    private val CURVE_D: BigInteger = BigInteger.valueOf(-121_665)
        .multiply(BigInteger.valueOf(121_666).modInverse(FIELD_P)).mod(FIELD_P)

    /** y coordinates of the torsion points: the identity, order 2, order 4 and the two order-8 pairs. */
    private val SMALL_ORDER_Y: Set<BigInteger> = setOf(
        BigInteger.ONE,
        FIELD_P.subtract(BigInteger.ONE),
        BigInteger.ZERO,
        BigInteger("5fc536d880238b13933c6d305acdfd5f098eff289f4c345b027b2c28f95e826", 16),
        BigInteger("7a03ac9277fdc74ec6cc392cfa53202a0f67100d760b3cba4fd84d3d706a17c7", 16),
    )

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

    /**
     * Rebuilds a key pair from a stored private key (pending pairing state after unlock). On success the pair owns
     * [privateKey]; on failure the caller still does.
     */
    fun keyPairFromPrivate(privateKey: SecretBytes): Outcome<KeyPair> =
        publicKeyFromPrivate(privateKey).map { KeyPair(it, privateKey) }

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
