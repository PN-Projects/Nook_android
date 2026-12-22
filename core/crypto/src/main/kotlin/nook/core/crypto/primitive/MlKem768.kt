package nook.core.crypto.primitive

import nook.core.common.error.ErrorCode
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.common.result.catching
import nook.core.common.result.failure
import nook.core.crypto.ConstantTime
import nook.core.crypto.SecretBytes
import org.bouncycastle.crypto.kems.MLKEMExtractor
import org.bouncycastle.crypto.kems.MLKEMGenerator
import org.bouncycastle.crypto.params.MLKEMParameters
import org.bouncycastle.crypto.params.MLKEMPrivateKeyParameters
import org.bouncycastle.crypto.params.MLKEMPublicKeyParameters
import java.io.Closeable

/**
 * ML-KEM-768 (NIST FIPS 203, security category 3) through BouncyCastle's lightweight API (ADR-062). It is the
 * post-quantum half of the hybrid session handshake: an attacker who records a call today and later has a
 * cryptographically relevant quantum computer must also break this to recover the call's keys.
 *
 * - A decapsulation key exists only as its 64-byte seed d ‖ z (FIPS 203 section 6.1) in [SecretBytes]. The expanded
 *   key is rebuilt for each use and destroyed straight after, so closing the [KeyPair] zeroes the only lasting copy.
 * - A peer's encapsulation key passes the FIPS 203 section 7.2 input check (length, and every coefficient below q)
 *   before use, so a malformed key is a typed failure rather than whatever the library would make of it.
 * - Decapsulation never fails on a wrong ciphertext of the right length: FIPS 203 implicit rejection returns a
 *   pseudorandom key, and the handshake's key confirmation then fails closed.
 *
 * The encapsulation message comes from [SecureRandomSource], like every other key in Nook, so tests are deterministic
 * and the NIST ACVP vectors can be checked. Every operation is O(1) (fixed sizes; on the order of 0.1 ms on a phone).
 */
object MlKem768 {
    const val SEED_SIZE = 64
    const val ENCAPSULATION_KEY_SIZE = 1184
    const val CIPHERTEXT_SIZE = 1088
    const val SHARED_SECRET_SIZE = 32
    const val MESSAGE_SIZE = 32

    private val PARAMETERS: MLKEMParameters = MLKEMParameters.ml_kem_768

    /** q in FIPS 203: every 12-bit coefficient of an encapsulation key must be below it. */
    private const val Q = 3329

    /** The k = 3 polynomials of t, 384 bytes each; the 32-byte seed rho follows them. */
    private const val T_BYTES = 3 * 384
    private const val TRIPLET = 3
    private const val BYTE = 0xFF
    private const val LOW_NIBBLE = 0x0F
    private const val NIBBLE = 4
    private const val BYTE_BITS = 8

    /** An ephemeral key pair. [encapsulationKey] is public; closing zeroes the seed. */
    class KeyPair internal constructor(encapsulationKey: ByteArray, private val seed: SecretBytes) : Closeable {
        private val encapsulation = encapsulationKey.copyOf()
        val encapsulationKey: ByteArray get() = encapsulation.copyOf()

        /**
         * The shared secret for [ciphertext]. A wrong length or a closed key is a typed failure; a wrong ciphertext
         * of the right length yields an unrelated secret (implicit rejection), which key confirmation then catches.
         */
        fun decapsulate(ciphertext: ByteArray): Outcome<SecretBytes> {
            if (ciphertext.size != CIPHERTEXT_SIZE) return failure(ErrorCode.CRYPTO_INVALID_KEY_MATERIAL)
            val secret = seed.readIfOpen { bytes ->
                withPrivateKey(bytes) { MLKEMExtractor(it).extractSecret(ciphertext) }
            } ?: return failure(ErrorCode.CRYPTO_KEY_UNAVAILABLE)
            return secret.toSecret()
        }

        override fun close() = seed.close()

        override fun toString(): String = "MlKem768.KeyPair(redacted)"
    }

    /** The responder's half: the ciphertext to send and the shared secret to keep. */
    class Encapsulation internal constructor(ciphertext: ByteArray, val sharedSecret: SecretBytes) : Closeable {
        private val bytes = ciphertext.copyOf()
        val ciphertext: ByteArray get() = bytes.copyOf()

        override fun close() = sharedSecret.close()

        override fun toString(): String = "MlKem768.Encapsulation(redacted)"
    }

    fun generate(random: SecureRandomSource): Outcome<KeyPair> {
        val seed = SecretBytes.random(SEED_SIZE, random)
        return keyPairFromSeed(seed).also { if (!it.isSuccess) seed.close() }
    }

    /**
     * ML-KEM.KeyGen_internal(d, z) with [seed] = d ‖ z. On success the pair owns [seed]; on failure the caller does.
     */
    fun keyPairFromSeed(seed: SecretBytes): Outcome<KeyPair> {
        if (seed.size != SEED_SIZE) return failure(ErrorCode.CRYPTO_INVALID_KEY_MATERIAL)
        val encapsulationKey = seed.readIfOpen { bytes ->
            withPrivateKey(bytes) { it.publicKeyParameters.encoded }
        } ?: return failure(ErrorCode.CRYPTO_KEY_UNAVAILABLE)
        return when (encapsulationKey) {
            is Outcome.Failure -> encapsulationKey
            is Outcome.Success -> Outcome.Success(KeyPair(encapsulationKey.value, seed))
        }
    }

    /** ML-KEM.Encaps against the partner's [encapsulationKey], after the FIPS 203 input check. */
    fun encapsulate(encapsulationKey: ByteArray, random: SecureRandomSource): Outcome<Encapsulation> {
        val message = random.nextBytes(MESSAGE_SIZE)
        try {
            return encapsulateWith(encapsulationKey, message)
        } finally {
            message.fill(0)
        }
    }

    /** ML-KEM.Encaps_internal(ek, m): deterministic, for the known-answer tests; [message] must be fresh random. */
    internal fun encapsulateWith(encapsulationKey: ByteArray, message: ByteArray): Outcome<Encapsulation> {
        if (!isValidEncapsulationKey(encapsulationKey) || message.size != MESSAGE_SIZE) {
            return failure(ErrorCode.CRYPTO_INVALID_KEY_MATERIAL)
        }
        val result = catching<IllegalArgumentException, Pair<ByteArray, ByteArray>>(
            ErrorCode.CRYPTO_INVALID_KEY_MATERIAL,
        ) {
            val publicKey = MLKEMPublicKeyParameters(PARAMETERS, encapsulationKey)
            val encapsulated = MLKEMGenerator.internalGenerateEncapsulated(publicKey, message)
            try {
                encapsulated.encapsulation to encapsulated.secret
            } finally {
                encapsulated.destroy()
            }
        }
        return when (result) {
            is Outcome.Failure -> result
            is Outcome.Success -> {
                val (ciphertext, secret) = result.value
                if (ciphertext.size != CIPHERTEXT_SIZE || secret.size != SHARED_SECRET_SIZE) {
                    secret.fill(0)
                    failure(ErrorCode.CRYPTO_INVALID_KEY_MATERIAL)
                } else {
                    Outcome.Success(Encapsulation(ciphertext, SecretBytes.adopt(secret)))
                }
            }
        }
    }

    /**
     * FIPS 203 section 7.2 encapsulation key check: the right length, and ByteEncode12(ByteDecode12(t)) = t, which
     * holds exactly when every 12-bit coefficient of t is below q. Public data, so it need not be constant time. O(n).
     */
    fun isValidEncapsulationKey(encapsulationKey: ByteArray): Boolean {
        if (encapsulationKey.size != ENCAPSULATION_KEY_SIZE) return false
        var i = 0
        while (i < T_BYTES) {
            val b0 = encapsulationKey[i].toInt() and BYTE
            val b1 = encapsulationKey[i + 1].toInt() and BYTE
            val b2 = encapsulationKey[i + 2].toInt() and BYTE
            val first = b0 or ((b1 and LOW_NIBBLE) shl BYTE_BITS)
            val second = (b1 ushr NIBBLE) or (b2 shl NIBBLE)
            if (first >= Q || second >= Q) return false
            i += TRIPLET
        }
        return true
    }

    /** The expanded decapsulation key for [seed] (FIPS 203 dk), for the known-answer tests only. */
    internal fun expandedDecapsulationKey(seed: ByteArray): Outcome<ByteArray> = withPrivateKey(seed) {
        it.withPreferredFormat(MLKEMPrivateKeyParameters.EXPANDED_KEY).encoded
    }

    /** ML-KEM.Decaps_internal with an expanded [decapsulationKey], for the known-answer tests only. */
    internal fun decapsulateExpanded(decapsulationKey: ByteArray, ciphertext: ByteArray): Outcome<ByteArray> =
        withPrivateKey(decapsulationKey) { MLKEMExtractor(it).extractSecret(ciphertext) }

    /** Expands [seed] into a private key for [block] only, then destroys it (BouncyCastle zeroes its arrays). */
    private inline fun <T> withPrivateKey(seed: ByteArray, block: (MLKEMPrivateKeyParameters) -> T): Outcome<T> =
        catching<IllegalArgumentException, T>(ErrorCode.CRYPTO_INVALID_KEY_MATERIAL) {
            val privateKey = MLKEMPrivateKeyParameters(PARAMETERS, seed)
            try {
                block(privateKey)
            } finally {
                privateKey.destroy()
            }
        }

    private fun Outcome<ByteArray>.toSecret(): Outcome<SecretBytes> = when (this) {
        is Outcome.Failure -> this
        is Outcome.Success -> if (value.size != SHARED_SECRET_SIZE || ConstantTime.isAllZero(value)) {
            value.fill(0)
            failure(ErrorCode.CRYPTO_INVALID_KEY_MATERIAL)
        } else {
            Outcome.Success(SecretBytes.adopt(value))
        }
    }
}
