package nook.core.crypto

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.crypto.keystore.AndroidKeystoreKeyedHash
import nook.core.crypto.keystore.KeyedHash
import nook.core.crypto.keystore.SoftwareKeyedHash
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** The keyed hash of ADR-105: HMAC-SHA256 over the label-framed message, checked against known answers. */
class KeyedHashTest {

    @Test
    fun `the primitive is HMAC-SHA256 (RFC 4231 test case 2)`() {
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec("Jefe".toByteArray(), "HmacSHA256")) }
        assertEquals(
            "5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843",
            mac.doFinal("what do ya want for nothing?".toByteArray()).hex(),
        )
    }

    @Test
    fun `a tag is HMAC over the length-prefixed label and the message (frozen vector)`() {
        val hash = SoftwareKeyedHash(SecretBytes.adopt("Jefe".toByteArray()))
        val tag = (hash.tag(DomainLabel.WatchResume, "what do ya want for nothing?".toByteArray()) as Outcome.Success)
        assertEquals("cadada88b1640c3a2dd071d3634f3d1588ee710bd6b3832078a8746f585c0d43", tag.value.hex())
        assertEquals(KeyedHash.TAG_SIZE, tag.value.size)
    }

    @Test
    fun `tags for different purposes or keys never coincide`() {
        val message = ByteArray(40) { it.toByte() }
        val one = SoftwareKeyedHash(SecretBytes.adopt(ByteArray(32) { 1 }))
        val two = SoftwareKeyedHash(SecretBytes.adopt(ByteArray(32) { 2 }))
        val a = (one.tag(DomainLabel.WatchResume, message) as Outcome.Success).value
        val b = (one.tag(DomainLabel.ArchiveContent, message) as Outcome.Success).value
        val c = (two.tag(DomainLabel.WatchResume, message) as Outcome.Success).value
        val again = (one.tag(DomainLabel.WatchResume, message) as Outcome.Success).value
        assertTrue(a.contentEquals(again))
        assertFalse(a.contentEquals(b))
        assertFalse(a.contentEquals(c))
    }

    @Test
    fun `a destroyed key gives a typed failure, never a tag`() {
        val hash = SoftwareKeyedHash(SecretBytes.adopt(ByteArray(32) { 7 }))
        hash.destroy()
        val outcome = hash.tag(DomainLabel.WatchResume, ByteArray(1))
        assertEquals(ErrorCode.CRYPTO_KEY_UNAVAILABLE, (outcome as Outcome.Failure).error.code)
    }

    @Test
    fun `the alias names the lock policy the key really has (ADR-036)`() {
        assertEquals(
            "nook.watch-resume.v1.hmac.noauth.unlocked",
            AndroidKeystoreKeyedHash.aliasFor("watch-resume", unlockedDeviceRequired = true),
        )
        // Below API 28 the Keystore cannot refuse the key while locked, and the alias must not claim it does.
        assertEquals(
            "nook.watch-resume.v1.hmac.noauth.anylock",
            AndroidKeystoreKeyedHash.aliasFor("watch-resume", unlockedDeviceRequired = false),
        )
    }

    private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it.toInt() and 0xFF) }
}
