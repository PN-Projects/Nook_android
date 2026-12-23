package nook.core.signaling

import nook.core.crypto.SecretBytes
import nook.core.protocol.WireBytes
import nook.core.protocol.pairing.PairAbortReason
import nook.core.protocol.pairing.PairingMessage
import nook.core.protocol.signaling.HelloIntent
import nook.core.protocol.signaling.SignalingEnvelope
import nook.core.protocol.signaling.SignalingMessage
import nook.core.testing.SeededRandomSource
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Known-answer vectors for the signaling and pairing key schedule (SECURITY_AND_THREAT_MODEL.md section 14.3). Every
 * expected value was computed by tools/vectors/signaling_m2.py, an independent Python implementation of PROTOCOL.md
 * sections 2.6 to 2.8, from the raw keys of the seeded fixtures. That script also decrypts the frozen frame and
 * verifies its unmasked signature, and it built [PAIR_FRAME], which the Kotlin side must open.
 */
class KnownAnswerTest {
    private val couple = Couple(seed = 2026)
    private val alice = couple.aliceKeyring()

    private fun frozenFrame(): ByteArray {
        val seeded = SeededRandomSource(2026)
        return SignalingSealer(couple.aliceKeyring(), seeded)
            .seal(SignalingMessage.Hello(HelloIntent.Connect), SessionNonce.random(seeded), clockAt().nowEpochMillis())
            .value()
    }

    @Test
    fun `sender tag, seal key and signature mask match the independent implementation`() {
        assertEquals(DAY, UtcDays.dayOf(clockAt().nowEpochMillis()))
        assertEquals(TAG, alice.senderTag(fromLocal = true, DAY).value().toByteArray().hex())
        val parsed = SignalingEnvelope.parse(frozenFrame()).value()
        val salt = parsed.header.frameSalt.toByteArray()
        assertEquals(SEAL_KEY, alice.sealKey(fromLocal = true, salt).value().use { key -> key.read { it.hex() } })
        assertEquals(MASK, alice.signatureMask(fromLocal = true, salt, parsed.signedBytes()).value().hex())
        // The receiving side derives the same values for the partner's direction.
        val bob = couple.bobKeyring()
        assertEquals(TAG, bob.senderTag(fromLocal = false, DAY).value().toByteArray().hex())
        assertEquals(MASK, bob.signatureMask(fromLocal = false, salt, parsed.signedBytes()).value().hex())
    }

    @Test
    fun `room and pair topics match the independent implementation`() {
        val alice = RoomTopics(couple.relationship, couple.alice.fingerprint, couple.bob.fingerprint)
        assertEquals(ROOM_ALICE_TO_BOB, alice.outbound(DAY).value().value)
        assertEquals(ROOM_BOB_TO_ALICE, alice.inbound(DAY).value().value)
        val pairSecret = SecretBytes.copyOf(ByteArray(32) { it.toByte() })
        assertEquals(PAIR_TOPIC, PairTopic.derive(pairSecret).value().value)
    }

    @Test
    fun `a pairing frame built by the independent implementation opens for the invitee only`() {
        val secret = SecretBytes.copyOf(ByteArray(32) { it.toByte() })
        val random = SeededRandomSource(1)
        val frame = PAIR_FRAME.fromHex()
        val invitee = PairingCipher.create(secret, PairingRole.Invitee, clockAt(), random).value()
        val opened = invitee.open(frame).value()
        assertEquals(PairingMessage.PairAbort(PairAbortReason.SasMismatch), opened.message)
        assertEquals(clockAt().nowEpochMillis() * 1024, opened.counter)
        val inviter = PairingCipher.create(secret, PairingRole.Inviter, clockAt(), random).value()
        assertEquals(nook.core.common.error.ErrorCode.CRYPTO_AUTHENTICATION_FAILED, inviter.open(frame).code())
    }

    @Test
    fun `the frozen frame is the one the independent implementation verified`() {
        assertEquals(FRAME_SHA256, nook.core.crypto.primitive.Sha256.digest(frozenFrame()).hex())
        assertEquals(WireBytes.of(TAG.fromHex()), SignalingEnvelope.parse(frozenFrame()).value().header.senderTag)
    }

    private fun ByteArray.hex() = joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private fun String.fromHex() = chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private companion object {
        const val DAY = 20_454L
        const val TAG = "0a40039f25af84531f928362a6b25095"
        const val SEAL_KEY = "efeb9858bbe3470319a5ff54f9abe6db5506e1dc2bf21aab1e3672adfcb05440"
        const val MASK = "cda1c13d9b07c49e84333562931c361d0fa8dfa58a873d70f342e46e0f5ed3da" +
            "14f3dca91ee98e434acb1f6b8988db4b5df3edc8f35701e35c5088cee04913d9"
        const val ROOM_ALICE_TO_BOB = "4646vmx4gad6jbeaccs5gioq57zt77tu"
        const val ROOM_BOB_TO_ALICE = "dhv26fomco2qd33gczwwbspkpzi2iz62"
        const val PAIR_TOPIC = "equf4stwhhmc5xcxctz24ntp2viwkft6"
        const val FRAME_SHA256 = "0fbe97651cc7ab8aa4085999e5b0ca846e38f4e23f6427221ecd1544a680b002"
        const val PAIR_FRAME = "01001000066de5b75800000000019b796dd6000128" +
            "424242424242424242424242424242424242424242424242" +
            "ce9756f97382ac4311708d4d804ffc5ce6601e929cd83fcea54b80236ea8738a1a66750a92a3d2ac492f564f1b5fb269fff0" +
            "d99c46c4ad2e844319a8bd47744fb081793a582d17266fd5b0366cc0c3579b8c3884bf37af30b10fddddda41d4b67eb5bdf5" +
            "04c7039375730ab6a65ee8587b424656a9b7698647b816cc041d2ef6e303c30ccdc14e1d4969961218f25221b56c87b33301" +
            "f0a8177240821ce4a87b1ad1bd362486089c95a78873e6984eb3060d07b087abf878a3394645c8bd84bf56c4685cf772ee65" +
            "dfa7dc8e836b1200e97b6322c4cacf6f7d028ab998373b18dddf34b5962566e199b1ddd786846801341802200ed4bbd3e59d" +
            "2f7254a1bc622c841020c39acdf896a361ce10054283"
    }
}
