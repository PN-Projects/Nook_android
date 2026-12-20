package nook.core.crypto.identity

import nook.core.common.error.ErrorCode
import nook.core.common.platform.NookClock
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.common.result.getOrNull
import nook.core.crypto.ConstantTime
import nook.core.crypto.DomainLabel
import nook.core.crypto.keystore.KeyWrapper
import nook.core.crypto.primitive.Ed25519
import nook.core.crypto.primitive.Sha256
import nook.core.crypto.primitive.X25519
import java.io.Closeable

/**
 * Public identity fingerprint (SECURITY_AND_THREAT_MODEL.md section 4.1): SHA-256 over a domain label and both public
 * keys. Both keys have fixed sizes, so the concatenation is unambiguous.
 */
class IdentityFingerprint private constructor(private val bytes: ByteArray) {
    val value: ByteArray get() = bytes.copyOf()

    /** Lowercase hex, used as the stable identity hash in storage and protocol. */
    fun toHex(): String = bytes.joinToString("") { HEX_FORMAT.format(it.toInt() and BYTE_MASK) }

    override fun equals(other: Any?): Boolean = other is IdentityFingerprint && ConstantTime.equals(bytes, other.bytes)

    override fun hashCode(): Int = bytes.contentHashCode()

    /** Fully redacted: even a prefix of a stable identity hash is a correlatable identifier. */
    override fun toString(): String = "IdentityFingerprint(redacted)"

    companion object {
        private const val HEX_FORMAT = "%02x"
        private const val BYTE_MASK = 0xFF

        fun of(signingPublicKey: ByteArray, agreementPublicKey: ByteArray): IdentityFingerprint {
            require(signingPublicKey.size == Ed25519.PUBLIC_KEY_SIZE && agreementPublicKey.size == X25519.KEY_SIZE) {
                "Invariant: identity public key sizes"
            }
            return IdentityFingerprint(
                Sha256.digest(DomainLabel.IdentityFingerprint.bytes, signingPublicKey, agreementPublicKey)
            )
        }
    }
}

/** What storage keeps for the local identity: public keys and Keystore-wrapped private keys only. */
class WrappedIdentity(
    signingPublicKey: ByteArray,
    agreementPublicKey: ByteArray,
    wrappedSigningSeed: ByteArray,
    wrappedAgreementPrivateKey: ByteArray,
    val createdAtEpochMillis: Long,
    val keyEpoch: Int,
) {
    private val signingPublic = signingPublicKey.copyOf()
    private val agreementPublic = agreementPublicKey.copyOf()
    private val wrappedSigning = wrappedSigningSeed.copyOf()
    private val wrappedAgreement = wrappedAgreementPrivateKey.copyOf()

    val signingPublicKey: ByteArray get() = signingPublic.copyOf()
    val agreementPublicKey: ByteArray get() = agreementPublic.copyOf()
    val wrappedSigningSeed: ByteArray get() = wrappedSigning.copyOf()
    val wrappedAgreementPrivateKey: ByteArray get() = wrappedAgreement.copyOf()

    val fingerprint: IdentityFingerprint get() = IdentityFingerprint.of(signingPublic, agreementPublic)

    override fun toString(): String = "WrappedIdentity(epoch=$keyEpoch)"
}

/** Unwrapped identity keys, held in memory only while the app is unlocked. Closing zeroes both private keys. */
class LocalIdentityKeys internal constructor(
    val signing: Ed25519.KeyPair,
    val agreement: X25519.KeyPair,
) : Closeable {
    val fingerprint: IdentityFingerprint = IdentityFingerprint.of(signing.publicKey, agreement.publicKey)

    override fun close() {
        signing.close()
        agreement.close()
    }

    override fun toString(): String = "LocalIdentityKeys(redacted)"
}

/** Creates and unlocks the long-term identity (secure-crypto-storage skill, procedure step 1). */
class IdentityKeyManager(
    private val wrapper: KeyWrapper,
    private val random: SecureRandomSource,
    private val clock: NookClock,
) {
    /** Generates both key pairs and wraps the private halves. The caller persists the [WrappedIdentity]. */
    fun create(): Outcome<Pair<WrappedIdentity, LocalIdentityKeys>> {
        val signing = Ed25519.generate(random).getOrReturn { return it }
        val agreement = X25519.generate(random).getOrReturn {
            signing.close()
            return it
        }
        val keys = LocalIdentityKeys(signing, agreement)
        val wrappedSigning = wrapper.wrap(signing.seed, DomainLabel.WrapIdentitySigning.associatedData())
            .getOrReturn {
                keys.close()
                return it
            }
        val wrappedAgreement = wrapper.wrap(agreement.privateKey, DomainLabel.WrapIdentityAgreement.associatedData())
            .getOrReturn {
                keys.close()
                return it
            }
        val wrapped = WrappedIdentity(
            signingPublicKey = signing.publicKey,
            agreementPublicKey = agreement.publicKey,
            wrappedSigningSeed = wrappedSigning,
            wrappedAgreementPrivateKey = wrappedAgreement,
            createdAtEpochMillis = clock.nowEpochMillis(),
            keyEpoch = INITIAL_EPOCH,
        )
        return Outcome.Success(wrapped to keys)
    }

    /**
     * Unwraps both private keys and checks that they still match the stored public keys, so a swapped or corrupted
     * blob fails closed instead of producing a different identity.
     */
    fun unlock(identity: WrappedIdentity): Outcome<LocalIdentityKeys> {
        val seed = wrapper.unwrap(identity.wrappedSigningSeed, DomainLabel.WrapIdentitySigning.associatedData())
            .getOrReturn { return it }
        val agreementPrivate = wrapper.unwrap(
            identity.wrappedAgreementPrivateKey,
            DomainLabel.WrapIdentityAgreement.associatedData(),
        ).getOrReturn {
            seed.close()
            return it
        }
        val signingPublic = Ed25519.publicKeyFromSeed(seed).getOrNull()
        val agreementPublic = X25519.publicKeyFromPrivate(agreementPrivate).getOrNull()
        val matches = signingPublic != null && agreementPublic != null &&
            ConstantTime.equals(signingPublic, identity.signingPublicKey) &&
            ConstantTime.equals(agreementPublic, identity.agreementPublicKey)
        if (!matches) {
            seed.close()
            agreementPrivate.close()
            return failure(ErrorCode.CRYPTO_INVALID_KEY_MATERIAL)
        }
        return Outcome.Success(
            LocalIdentityKeys(
                Ed25519.KeyPair(identity.signingPublicKey, seed),
                X25519.KeyPair(identity.agreementPublicKey, agreementPrivate),
            ),
        )
    }

    private companion object {
        const val INITIAL_EPOCH = 1
    }
}

private inline fun <T> Outcome<T>.getOrReturn(onFailure: (Outcome.Failure) -> Nothing): T = when (this) {
    is Outcome.Success -> value
    is Outcome.Failure -> onFailure(this)
}
