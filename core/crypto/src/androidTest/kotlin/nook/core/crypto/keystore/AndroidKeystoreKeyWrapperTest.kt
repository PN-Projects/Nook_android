package nook.core.crypto.keystore

import androidx.test.ext.junit.runners.AndroidJUnit4
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.crypto.DomainLabel
import nook.core.crypto.SecretBytes
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** The real Keystore contract that the JVM FakeKeyWrapper stands in for (TESTING_STRATEGY.md section 1). */
@RunWith(AndroidJUnit4::class)
class AndroidKeystoreKeyWrapperTest {
    private val alias = "test.${UUID.randomUUID()}"
    private val created = mutableListOf<AndroidKeystoreKeyWrapper>()

    private fun wrapper(policy: WrappingPolicy = WrappingPolicy()) =
        AndroidKeystoreKeyWrapper(alias, policy).also { created += it }

    @After
    fun cleanUp() {
        created.forEach { it.destroy() }
    }

    @Test
    fun wrapsAndUnwrapsUnderBoundAssociatedData() {
        val keys = wrapper()
        val secret = SecretBytes.copyOf(ByteArray(32) { (it * 3).toByte() })
        val ad = DomainLabel.WrapDatabaseKey.associatedData()
        val blob = keys.wrap(secret, ad).value()
        assertEquals(1, blob[0].toInt())
        assertArrayEquals(secret.read { it.copyOf() }, keys.unwrap(blob, ad).value().read { it.copyOf() })

        // Wrong purpose, flipped byte, wrong version and truncation all fail closed with the typed error.
        val failures = listOf(
            keys.unwrap(blob, DomainLabel.WrapVaultKey.associatedData()),
            keys.unwrap(blob.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }, ad),
            keys.unwrap(blob.copyOf().also { it[0] = 2 }, ad),
            keys.unwrap(blob.copyOf(10), ad),
        )
        failures.forEach { assertEquals(ErrorCode.CRYPTO_AUTHENTICATION_FAILED, it.code()) }
    }

    @Test
    fun eachWrapUsesAFreshKeystoreIv() {
        val keys = wrapper()
        val secret = SecretBytes.copyOf(ByteArray(32) { 7 })
        val ivs = (1..20).map { keys.wrap(secret, ByteArray(0)).value().copyOfRange(1, 13).toList() }
        assertEquals(20, ivs.toSet().size)
    }

    @Test
    fun destroyCryptoShredsEveryBlob() {
        val keys = wrapper()
        val blob = keys.wrap(SecretBytes.copyOf(ByteArray(32) { 1 }), ByteArray(0)).value()
        assertTrue(keys.destroy() is Outcome.Success)
        assertEquals(ErrorCode.CRYPTO_KEY_UNAVAILABLE, keys.unwrap(blob, ByteArray(0)).code())
        // A new wrapper on the same alias makes a new key; the old blob stays unreadable.
        val again = wrapper()
        again.wrap(SecretBytes.copyOf(ByteArray(32) { 2 }), ByteArray(0)).value()
        assertFalse(again.unwrap(blob, ByteArray(0)) is Outcome.Success)
    }

    @Test
    fun aDifferentPolicyNeverReusesTheExistingKey() {
        val plain = wrapper()
        val blob = plain.wrap(SecretBytes.copyOf(ByteArray(32) { 9 }), ByteArray(0)).value()
        val stricter = wrapper(WrappingPolicy(unlockedDeviceRequired = true))
        // The stricter policy lives under its own alias, so it cannot open blobs made under the weaker key.
        assertFalse(stricter.unwrap(blob, ByteArray(0)) is Outcome.Success)
    }

    @Test
    fun concurrentFirstUseCreatesOneKey() {
        val instances = List(8) { wrapper() }
        val secret = SecretBytes.copyOf(ByteArray(32) { 4 })
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(instances.size)
        val blobs = instances.map { keys ->
            pool.submit<ByteArray> {
                start.await()
                keys.wrap(secret, ByteArray(0)).value()
            }
        }
        start.countDown()
        val results = blobs.map { it.get(30, TimeUnit.SECONDS) }
        pool.shutdown()
        // If two instances had each generated a key, the later key would make earlier blobs unreadable.
        results.forEach { blob -> assertTrue(instances[0].unwrap(blob, ByteArray(0)) is Outcome.Success) }
    }

    @Test
    fun reportsWhereTheKeyLives() {
        val keys = wrapper()
        assertEquals(KeySecurityLevel.Unknown, keys.securityLevel().value())
        keys.wrap(SecretBytes.copyOf(ByteArray(32) { 5 }), ByteArray(0)).value()
        assertNotEquals(KeySecurityLevel.Unknown, keys.securityLevel().value())
    }

    private fun <T> Outcome<T>.value(): T = when (this) {
        is Outcome.Success -> value
        is Outcome.Failure -> throw AssertionError("expected success, got ${error.code}")
    }

    private fun Outcome<*>.code(): ErrorCode? = (this as? Outcome.Failure)?.error?.code
}
