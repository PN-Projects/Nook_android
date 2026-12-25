package nook.feature.sealed

import nook.core.protocol.chat.MessageId
import nook.core.protocol.sealed.SealedCodec
import nook.core.testing.FakeKeyWrapper
import nook.core.testing.SeededRandomSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import kotlin.random.Random

/** The text forms kept in settings and in the alarm mirror (ADR-089): round trips, bounds, total parsers. */
class LocalStateCodecTest {
    private fun id(n: Int): MessageId = MessageId.of(START + n, ByteArray(MessageId.SIZE - 6) { (n % 256).toByte() })

    @Test
    fun `records round-trip`() {
        val records = mapOf(
            id(1) to LetterRecord(LetterPhase.Sealed, START),
            id(2) to LetterRecord(LetterPhase.Ready, START + 1),
            id(3) to LetterRecord(LetterPhase.Opened, -5),
        )
        assertEquals(records, LocalStateCodec.decodeRecords(LocalStateCodec.encodeRecords(records)))
        val none = LocalStateCodec.encodeRecords(emptyMap())
        assertEquals(emptyMap<MessageId, LetterRecord>(), LocalStateCodec.decodeRecords(none))
    }

    @Test
    fun `records are bounded, oldest letters first to go`() {
        val many = (0 until LocalStateCodec.MAX_RECORDS + 10).associate {
            id(it) to LetterRecord(LetterPhase.Opened, 0)
        }
        val kept = LocalStateCodec.decodeRecords(LocalStateCodec.encodeRecords(many))
        assertEquals(LocalStateCodec.MAX_RECORDS, kept.size)
        assertTrue(id(0) !in kept && id(LocalStateCodec.MAX_RECORDS + 9) in kept)
    }

    @Test
    fun `malformed records are skipped, never thrown`() {
        val good = "${id(1).text}:R:5"
        val bad = listOf("x:R:5", "${id(2).text}:Q:5", "${id(3).text}:S", "${id(4).text}:S:zz", "")
        val text = (listOf("1", good) + bad).joinToString(",")
        assertEquals(mapOf(id(1) to LetterRecord(LetterPhase.Ready, 5)), LocalStateCodec.decodeRecords(text))
        assertTrue(LocalStateCodec.decodeRecords("2,$good").isEmpty())
        assertTrue(LocalStateCodec.decodeRecords(null).isEmpty())
        assertTrue(LocalStateCodec.decodeRecords("1," + "a".repeat(70_000)).isEmpty())
        val random = Random(SEED)
        repeat(ITERATIONS) {
            val noise = String(CharArray(random.nextInt(0, 200)) { "01:,SRO-;tu9A".random(random) })
            LocalStateCodec.decodeRecords(noise)
            LocalStateCodec.decodeClock(noise)
        }
    }

    @Test
    fun `a malformed clock reads as none`() {
        listOf(
            null,
            "",
            "1;1;2;3;4;5",
            "2;1;2;3;4;5;t",
            "1;x;2;3;4;5;t",
            "1;1;2;3;4;5;maybe",
            "1;1;2;3;four;5;t",
        ).forEach { assertNull(it, LocalStateCodec.decodeClock(it)) }
        assertEquals(ClockState(1, 2, 3, null, null, true), LocalStateCodec.decodeClock("1;1;2;3;-;-;t"))
    }

    @Test
    fun `alarm instants are cleaned, sorted and bounded`() {
        val dues = listOf(START + 3, START + 1, START + 2, START + 1, 5L, Long.MAX_VALUE)
        assertEquals(listOf(START + 1, START + 2, START + 3), RevealDues.decode(RevealDues.encode(dues)))
        val many = (0 until 40).map { START + it }
        assertEquals(SealedLedger.MAX_UPCOMING, RevealDues.decode(RevealDues.encode(many)).size)
        assertTrue(RevealDues.decode("a,b,,${SealedCodec.MAX_EPOCH_MILLIS * 2}").isEmpty())
        assertTrue(RevealDues.decode(null).isEmpty())
        assertTrue(RevealDues.decode("1".repeat(600)).isEmpty())
    }

    @Test
    fun `the alarm mirror is sealed, never readable in the clear, and fails closed`() {
        // Security review M3: the stored text reveals no instant without the Keystore key.
        val wrapper = FakeKeyWrapper()
        val dues = listOf(START + 1_000, START + 2_000)
        val stored = SealedDues.seal(dues, wrapper)!!
        val raw = String(Base64.getDecoder().decode(stored), Charsets.ISO_8859_1)
        assertFalse(raw.contains(START.toString().take(6)))
        assertEquals(dues, SealedDues.open(stored, wrapper))
        // Nothing to keep is nothing stored.
        assertNull(SealedDues.seal(emptyList(), wrapper))
        // Tampered, malformed, oversized, plain (an older build's form) or from another key: no instants.
        val flipped = stored.toCharArray().also { it[it.size / 2] = if (it[it.size / 2] == 'A') 'B' else 'A' }
        assertTrue(SealedDues.open(String(flipped), wrapper).isEmpty())
        assertTrue(SealedDues.open("not base64 !", wrapper).isEmpty())
        assertTrue(SealedDues.open("A".repeat(2_000), wrapper).isEmpty())
        assertTrue(SealedDues.open(RevealDues.encode(dues), wrapper).isEmpty())
        assertTrue(SealedDues.open(stored, FakeKeyWrapper(SeededRandomSource(7))).isEmpty())
        // A key that cannot be used stores nothing rather than the clear text; a destroyed key opens nothing.
        wrapper.unavailable = true
        assertNull(SealedDues.seal(dues, wrapper))
        wrapper.unavailable = false
        wrapper.destroy()
        assertTrue(SealedDues.open(stored, wrapper).isEmpty())
    }

    private companion object {
        const val START = 1_767_225_600_000L
        const val SEED = 89L
        const val ITERATIONS = 5_000
    }
}
