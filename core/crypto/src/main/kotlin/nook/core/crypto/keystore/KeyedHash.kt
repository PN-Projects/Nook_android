package nook.core.crypto.keystore

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.crypto.DomainLabel
import nook.core.crypto.SecretBytes
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.Key
import java.security.KeyStore
import java.security.ProviderException
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/**
 * A keyed hash (HMAC-SHA256) under a key that never leaves this phone (ADR-105). It names local records without
 * storing what they are about: equal inputs give equal tags on this phone, and without the key nobody can tell which
 * input a tag came from or test a guess. Every tag is bound to its purpose: the message is
 * `label.associatedData(message)` (length-prefixed label, then the message), so a tag for one purpose never equals a
 * tag for another. O(message) per tag.
 */
interface KeyedHash {
    /** HMAC-SHA256 over [label] and [message]; 32 bytes. */
    fun tag(label: DomainLabel, message: ByteArray): Outcome<ByteArray>

    /** Deletes the key, so no earlier tag can be recomputed or linked to a later one (crypto-shredding). */
    fun destroy(): Outcome<Unit>

    companion object {
        const val TAG_SIZE = 32

        /** The bytes that are MACed: the label's associated data with [message] as its context. */
        fun framed(label: DomainLabel, message: ByteArray): ByteArray = label.associatedData(message)
    }
}

/**
 * [KeyedHash] with a key held in memory: for tests and the known-answer checks of the framing. Production code uses
 * [AndroidKeystoreKeyedHash], whose key cannot be read out.
 */
class SoftwareKeyedHash(private val key: SecretBytes) : KeyedHash {
    override fun tag(label: DomainLabel, message: ByteArray): Outcome<ByteArray> {
        val mac = key.readIfOpen { bytes ->
            Mac.getInstance(ALGORITHM).apply { init(SecretKeySpec(bytes, ALGORITHM)) }
        } ?: return failure(ErrorCode.CRYPTO_KEY_UNAVAILABLE)
        return Outcome.Success(mac.doFinal(KeyedHash.framed(label, message)))
    }

    override fun destroy(): Outcome<Unit> {
        key.close()
        return Outcome.Unit
    }

    private companion object {
        const val ALGORITHM = "HmacSHA256"
    }
}

/**
 * [KeyedHash] under a non-exportable HMAC-SHA256 key in the Android Keystore (trusted environment; StrongBox is not
 * asked for, because a tag is computed on the main path of opening a film and StrongBox HMAC is slow). The key needs
 * no user presence, since it only names records inside the encrypted database, which is itself open only after the
 * app lock; from API 28 it is unusable while the phone is locked. Created on first use; [destroy] deletes it, and the
 * next use creates a fresh one. Creation and deletion are serialized per alias with the wrapping keys' locks, and a
 * wipe's [NookKeystore.destroyAll] removes it too.
 *
 * The alias names the policy the key really has (ADR-036): `.unlocked` only where the Keystore enforces it
 * (API 28+), `.anylock` below. A key made under Android 8 keeps its weaker policy across an OS upgrade, so on API 28+
 * such a key is deleted the first time the stronger one is made, and never used again.
 */
class AndroidKeystoreKeyedHash(baseAlias: String) : KeyedHash {
    private val unlockedDeviceRequired = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
    private val alias = aliasFor(baseAlias, unlockedDeviceRequired)

    /** On API 28+, the alias of a key made before an upgrade from Android 8 (weaker policy); null below API 28. */
    private val weakerAlias = aliasFor(baseAlias, unlockedDeviceRequired = false).takeIf { unlockedDeviceRequired }

    override fun tag(label: DomainLabel, message: ByteArray): Outcome<ByteArray> = keystoreCall {
        val mac = Mac.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256)
        mac.init(getOrCreateKey())
        mac.doFinal(KeyedHash.framed(label, message))
    }

    override fun destroy(): Outcome<Unit> = keystoreCall {
        synchronized(KeystoreAliasLocks.lockFor(alias)) {
            val store = keyStore()
            store.deleteEntry(alias)
            retireWeaker(store)
        }
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    private fun existingKey(): Key? = (keyStore().getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.secretKey

    private fun getOrCreateKey(): Key = synchronized(KeystoreAliasLocks.lockFor(alias)) {
        existingKey() ?: run {
            // Names made under the weaker key can never be recomputed: they are simply never offered again.
            retireWeaker(keyStore())
            generate()
        }
    }

    /** Deletes the weaker-policy key an upgrade from Android 8 may have left; nothing below API 28. */
    private fun retireWeaker(store: KeyStore) {
        val weaker = weakerAlias ?: return
        synchronized(KeystoreAliasLocks.lockFor(weaker)) {
            if (store.containsAlias(weaker)) store.deleteEntry(weaker)
        }
    }

    private fun generate(): SecretKey {
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
            .setKeySize(KEY_BITS)
            .apply {
                // Only where the alias says so: below API 28 the Keystore cannot enforce it (ADR-036 alias pattern).
                if (unlockedDeviceRequired) setUnlockedDeviceRequired(true)
            }
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256, ANDROID_KEYSTORE).run {
            init(spec)
            generateKey()
        }
    }

    /** Typed mapping of the Keystore's documented failures, as in [AndroidKeystoreKeyWrapper]. */
    private inline fun <T> keystoreCall(block: () -> T): Outcome<T> = try {
        Outcome.Success(block())
    } catch (invalidated: KeyPermanentlyInvalidatedException) {
        failure(ErrorCode.CRYPTO_KEY_UNAVAILABLE, cause = invalidated)
    } catch (security: GeneralSecurityException) {
        failure(ErrorCode.CRYPTO_KEYSTORE_FAILURE, cause = security)
    } catch (io: IOException) {
        failure(ErrorCode.CRYPTO_KEYSTORE_FAILURE, cause = io)
    } catch (provider: ProviderException) {
        failure(ErrorCode.CRYPTO_KEYSTORE_FAILURE, cause = provider)
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_BITS = 256
        private const val FORMAT_VERSION = 1

        /**
         * ADR-036's alias pattern: purpose, version, then the policy the key is created with (no user presence;
         * `.unlocked` when unusable while the phone is locked, `.anylock` when the platform cannot enforce that).
         */
        internal fun aliasFor(baseAlias: String, unlockedDeviceRequired: Boolean): String =
            "${NookKeystore.ALIAS_PREFIX}$baseAlias.v$FORMAT_VERSION.hmac.noauth." +
                if (unlockedDeviceRequired) "unlocked" else "anylock"
    }
}
