package nook.core.testing

import nook.core.common.error.ErrorCode
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.crypto.SecretBytes
import nook.core.crypto.keystore.KeyWrapper
import nook.core.crypto.primitive.XChaCha20Poly1305

/**
 * JVM stand-in for AndroidKeystoreKeyWrapper with the same contract: associated data is bound, tampering fails
 * closed, and destroy() makes every blob it produced unreadable. [unavailable] simulates a locked or invalidated key.
 */
class FakeKeyWrapper(private val random: SecureRandomSource = SeededRandomSource()) : KeyWrapper {
    private var key: SecretBytes? = SecretBytes.random(XChaCha20Poly1305.KEY_SIZE, random)

    @Volatile
    var unavailable: Boolean = false

    var wrapCount: Int = 0
        private set

    @Synchronized
    override fun wrap(secret: SecretBytes, associatedData: ByteArray): Outcome<ByteArray> {
        val current = key?.takeUnless { unavailable } ?: return failure(ErrorCode.CRYPTO_KEY_UNAVAILABLE)
        wrapCount++
        return secret.read { XChaCha20Poly1305.seal(current, it, associatedData, random) }
    }

    @Synchronized
    override fun unwrap(blob: ByteArray, associatedData: ByteArray): Outcome<SecretBytes> {
        val current = key?.takeUnless { unavailable } ?: return failure(ErrorCode.CRYPTO_KEY_UNAVAILABLE)
        return when (val opened = XChaCha20Poly1305.open(current, blob, associatedData)) {
            is Outcome.Success -> Outcome.Success(SecretBytes.adopt(opened.value))
            is Outcome.Failure -> opened
        }
    }

    @Synchronized
    override fun destroy(): Outcome<Unit> {
        key?.close()
        key = null
        return Outcome.Unit
    }
}
