package nook.core.protocol

import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.arbitrary
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.byte
import io.kotest.property.arbitrary.byteArray
import io.kotest.property.arbitrary.choice
import io.kotest.property.arbitrary.constant
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.orNull
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.error.ErrorFamily
import nook.core.common.result.Outcome
import nook.core.protocol.buddy.BuddyCodec
import nook.core.protocol.buddy.BuddyDeleteReason
import nook.core.protocol.buddy.BuddyMessage
import nook.core.protocol.buddy.BuddyPurpose
import nook.core.protocol.chat.ChatCodec
import nook.core.protocol.chat.ChatMessage
import nook.core.protocol.chat.DecodedChat
import nook.core.protocol.chat.MessageId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.random.Random

/**
 * Buddy backup messages (ADR-104, PROTOCOL.md section 16.5) and their chat type 16 wrapper: round trips, a frozen
 * golden corpus, every truncation and single-byte mutation, refusals and a mutation fuzzer. The parser is total.
 */
class BuddyCodecTest {
    private val id = MessageId.fromBytes(ByteArray(MessageId.SIZE) { (it + 1).toByte() })!!
    private val idHex = "0102030405060708090a0b0c0d0e0f10"
    private val hash = ByteArray(32) { 0x11 }
    private val key = ByteArray(32) { 0x22 }
    private val kept = ByteArray(32) { 0x33 }
    private val check = ByteArray(32) { 0x44 }
    private val header = ByteArray(BuddyCodec.HEADER_SIZE) { 0x55 }
    private val token = ByteArray(32) { 0x66 }
    private val held = BuddyMessage.Held(TWELVE_MIB, kept, T, header)
    private val heldHex = "0000000000c00000${"33".repeat(32)}0000019b796dd600${"55".repeat(BuddyCodec.HEADER_SIZE)}"

    private val golden: List<Pair<BuddyMessage, String>> = listOf(
        BuddyMessage.Offer(id, BuddyPurpose.Keep, TWELVE_MIB, hash, key, check) to
            "01${idHex}010000000000c00000${"11".repeat(32)}${"22".repeat(32)}${"44".repeat(32)}",
        BuddyMessage.Offer(id, BuddyPurpose.Return, BuddyCodec.MIN_BLOB_BYTES, hash, key) to
            "01${idHex}020000000000000033${"11".repeat(32)}${"22".repeat(32)}",
        BuddyMessage.Have(null, refused = false) to "0200",
        BuddyMessage.Have(null, refused = true) to "0202",
        BuddyMessage.Have(null, refused = false, denied = true) to "0204",
        BuddyMessage.Have(held, refused = false) to "0201$heldHex",
        BuddyMessage.Have(held, refused = true) to "0203$heldHex",
        BuddyMessage.Have(held, refused = false, denied = true) to "0205$heldHex",
        BuddyMessage.Delete(BuddyDeleteReason.OwnerTurnedOff) to "0301",
        BuddyMessage.Delete(BuddyDeleteReason.KeeperDeleted) to "0302",
        BuddyMessage.Fetch(token) to "04${"66".repeat(32)}",
    )

    @Test
    fun `messages round trip within the message bound`() = runTest {
        checkAll(PropTestConfig(iterations = 1_000), BuddyGenerators.message) { message ->
            val bytes = (BuddyCodec.encode(message) as Outcome.Success).value
            assertTrue(bytes.size <= BuddyCodec.MAX_MESSAGE)
            assertEquals(message, (BuddyCodec.decode(bytes) as Outcome.Success).value)
        }
    }

    @Test
    fun `messages match the frozen corpus in both directions`() {
        golden.forEach { (message, hex) ->
            assertEquals(message.toString(), hex, (BuddyCodec.encode(message) as Outcome.Success).value.toHex())
            assertEquals(message, (BuddyCodec.decode(hex.fromHex()) as Outcome.Success).value)
        }
    }

    @Test
    fun `every truncation of a valid message is a typed refusal`() {
        golden.forEach { (_, hex) ->
            val bytes = hex.fromHex()
            for (length in 0 until bytes.size) {
                val outcome = BuddyCodec.decode(bytes.copyOf(length))
                assertTrue("length $length of $hex", outcome is Outcome.Failure)
                assertEquals(ErrorFamily.Protocol, (outcome as Outcome.Failure).error.code.family)
            }
        }
    }

    @Test
    fun `every single byte mutation yields a value or a protocol error`() {
        golden.forEach { (_, hex) ->
            val bytes = hex.fromHex()
            for (index in bytes.indices) {
                for (value in 0..BYTE_VALUES) {
                    val mutated = bytes.copyOf().also { it[index] = value.toByte() }
                    when (val outcome = BuddyCodec.decode(mutated)) {
                        is Outcome.Success -> assertEquals(
                            mutated.toHex(),
                            (BuddyCodec.encode(outcome.value) as Outcome.Success).value.toHex(),
                        )
                        is Outcome.Failure -> assertEquals(ErrorFamily.Protocol, outcome.error.code.family)
                    }
                }
            }
        }
    }

    @Test
    fun `out of range fields, unknown types and trailing bytes are refused`() {
        assertEquals(ErrorCode.PROTOCOL_TRAILING_BYTES, refusal("04${"66".repeat(32)}00"))
        // A Fetch without its whole token, and a Keep offer without its return check.
        assertEquals(ErrorCode.PROTOCOL_TRUNCATED, refusal("04"))
        val uncheckedKeep = "01${idHex}010000000000c00000${"11".repeat(32)}${"22".repeat(32)}"
        assertEquals(ErrorCode.PROTOCOL_TRUNCATED, refusal(uncheckedKeep))
        assertEquals(ErrorCode.PROTOCOL_TRAILING_BYTES, refusal("0301" + "00"))
        assertEquals(ErrorCode.PROTOCOL_UNKNOWN_TYPE, refusal("05"))
        assertEquals(ErrorCode.PROTOCOL_UNKNOWN_TYPE, refusal("00"))
        assertEquals(ErrorCode.PROTOCOL_TRUNCATED, refusal(""))
        // Purpose 0 and 3; size 0, the header alone, negative and one byte past the cap.
        val tail = "${"11".repeat(32)}${"22".repeat(32)}"
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, refusal("01${idHex}000000000000000001$tail"))
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, refusal("01${idHex}030000000000000001$tail"))
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, refusal("01${idHex}010000000000000000$tail"))
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, refusal("01${idHex}010000000000000032$tail"))
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, refusal("01${idHex}01ffffffffffffffff$tail"))
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, refusal("01${idHex}010000000004000001$tail"))
        // An unknown Have flag, a held size past the cap, and a stored time past 48 bits.
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, refusal("0208"))
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, refusal("02010000000004000001${"33".repeat(32)}00"))
        assertEquals(
            ErrorCode.PROTOCOL_INVALID_FIELD,
            refusal("02010000000000c00000${"33".repeat(32)}0001000000000000"),
        )
        // Delete reasons 0 and 3.
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, refusal("0300"))
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, refusal("0303"))
        // Anything longer than the largest message is refused before it is read.
        assertEquals(ErrorCode.PROTOCOL_OVERSIZE, refusal("04".repeat(BuddyCodec.MAX_MESSAGE + 1)))
    }

    @Test
    fun `the encoder refuses what the decoder would`() {
        val over = BuddyMessage.Offer(id, BuddyPurpose.Keep, BuddyCodec.MAX_BLOB_BYTES + 1, hash, key)
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, (BuddyCodec.encode(over) as Outcome.Failure).error.code)
        val small = BuddyCodec.MIN_BLOB_BYTES
        val shortHash = BuddyMessage.Offer(id, BuddyPurpose.Keep, small, ByteArray(31), key, check)
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, (BuddyCodec.encode(shortHash) as Outcome.Failure).error.code)
        val late = BuddyMessage.Have(BuddyMessage.Held(small, kept, BuddyCodec.MAX_TIME + 1, header), refused = false)
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, (BuddyCodec.encode(late) as Outcome.Failure).error.code)
        // A Keep offer needs its return check and a Return offer never has one (security re-review M5).
        val unchecked = BuddyMessage.Offer(id, BuddyPurpose.Keep, small, hash, key)
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, (BuddyCodec.encode(unchecked) as Outcome.Failure).error.code)
        val checkedReturn = BuddyMessage.Offer(id, BuddyPurpose.Return, small, hash, key, check)
        assertEquals(
            ErrorCode.PROTOCOL_INVALID_FIELD,
            (BuddyCodec.encode(checkedReturn) as Outcome.Failure).error.code,
        )
        val shortHeader = BuddyMessage.Have(BuddyMessage.Held(small, kept, 0, ByteArray(49)), refused = false)
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, (BuddyCodec.encode(shortHeader) as Outcome.Failure).error.code)
        val shortToken = BuddyMessage.Fetch(ByteArray(31))
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, (BuddyCodec.encode(shortToken) as Outcome.Failure).error.code)
    }

    @Test
    fun `closing an offer or a fetch zeroes the secret it holds`() {
        val offer = BuddyMessage.Offer(id, BuddyPurpose.Keep, TWELVE_MIB, hash, key, check)
        offer.close()
        assertTrue(offer.transferKey.all { it == 0.toByte() })
        val fetch = BuddyMessage.Fetch(token)
        fetch.close()
        assertTrue(fetch.token.all { it == 0.toByte() })
        // The caller's arrays are copies, untouched.
        assertTrue(key.all { it == 0x22.toByte() } && token.all { it == 0x66.toByte() })
    }

    @Test
    fun `a refused offer or fetch leaves no copy of its secret behind`() {
        // Trailing bytes after a Return offer (a Keep offer with one more byte is over the bound) and after a Fetch.
        val returnOffer = "01${idHex}020000000000000033${"11".repeat(32)}${"22".repeat(32)}"
        assertEquals(ErrorCode.PROTOCOL_TRAILING_BYTES, refusal(returnOffer + "00"))
        assertEquals(ErrorCode.PROTOCOL_TRAILING_BYTES, refusal("04${"66".repeat(32)}00"))
        // What the codec does with them, read from its source (third review): the end is checked before an Offer or a
        // Fetch copies the key or token, and the encoder reads the key's length without copying the key.
        val source = File("src/main/kotlin/nook/core/protocol/buddy/BuddyWire.kt").readText().replace("\r", "")
        assertFalse(source.contains(".transferKey.size"))
        val readers = listOf("fun readOffer(" to "BuddyMessage.Offer(", "fun readFetch(" to "BuddyMessage.Fetch(")
        for ((reader, built) in readers) {
            val body = source.substringAfter(reader).substringBefore("\n    }\n")
            val end = body.indexOf("reader.expectEnd()")
            assertTrue(reader, end >= 0 && end < body.indexOf(built))
        }
        val offer = BuddyMessage.Offer(id, BuddyPurpose.Return, BuddyCodec.MIN_BLOB_BYTES, hash, key)
        assertEquals(BuddyCodec.KEY_SIZE, offer.transferKeySize)
    }

    @Test
    fun `chat type 16 carries one message and is bounded like its siblings`() {
        val payload = (BuddyCodec.encode(BuddyMessage.Delete(BuddyDeleteReason.KeeperDeleted)) as Outcome.Success).value
        val padded = (ChatCodec.encode(ChatMessage.Buddy(payload)) as Outcome.Success).value
        val decoded = (ChatCodec.decode(padded, senderMinor = 0) as Outcome.Success).value
        assertEquals(DecodedChat.Message(ChatMessage.Buddy(payload)), decoded)
        // Type 16, then the u16 length.
        assertEquals("1000020302", ChatCodec.BUCKETS.unpad(padded).let { (it as Outcome.Success).value.toHex() })
        // The largest message (a Keep offer) fits the wrapper.
        val largest = ByteArray(BuddyCodec.MAX_MESSAGE) { 1 }
        assertTrue(ChatCodec.encode(ChatMessage.Buddy(largest)) is Outcome.Success)
        assertEquals(
            ErrorCode.PROTOCOL_INVALID_FIELD,
            (ChatCodec.encode(ChatMessage.Buddy(ByteArray(0))) as Outcome.Failure).error.code,
        )
        assertEquals(
            ErrorCode.PROTOCOL_OVERSIZE,
            (ChatCodec.encode(ChatMessage.Buddy(ByteArray(BuddyCodec.MAX_MESSAGE + 1))) as Outcome.Failure).error.code,
        )
        // A wrapper claiming more than the bound is refused before anything is copied.
        val oversized = ChatCodec.BUCKETS.pad("1000ff".fromHex() + ByteArray(0xff)) as Outcome.Success
        assertTrue(ChatCodec.decode(oversized.value, senderMinor = 0) is Outcome.Failure)
    }

    /** Mutation fuzzer over the golden corpus (PROTOCOL.md section 11): values or Protocol errors, never a throw. */
    @Test
    fun `the parser survives random mutation`() {
        val random = Random(SEED)
        val corpus = golden.map { it.second.fromHex() }
        repeat(FUZZ_ROUNDS) {
            val seed = corpus[random.nextInt(corpus.size)]
            val input = when (random.nextInt(4)) {
                0 -> seed.copyOf(random.nextInt(seed.size + 1))
                1 -> seed + random.nextBytes(random.nextInt(1, 16))
                2 -> seed.copyOf().also { repeat(1 + random.nextInt(4)) { _ -> it.flip(random) } }
                else -> random.nextBytes(random.nextInt(0, BuddyCodec.MAX_MESSAGE + 8))
            }
            when (val outcome = BuddyCodec.decode(input)) {
                is Outcome.Success -> assertTrue(BuddyCodec.encode(outcome.value) is Outcome.Success)
                is Outcome.Failure -> assertEquals(ErrorFamily.Protocol, outcome.error.code.family)
            }
        }
    }

    private fun ByteArray.flip(random: Random) {
        if (isEmpty()) return
        val at = random.nextInt(size)
        this[at] = (this[at].toInt() xor (1 shl random.nextInt(8))).toByte()
    }

    private fun refusal(hex: String): ErrorCode = (BuddyCodec.decode(hex.fromHex()) as Outcome.Failure).error.code

    private companion object {
        const val T = 1_767_268_800_000L
        const val TWELVE_MIB = 12L * 1024 * 1024
        const val BYTE_VALUES = 0xFF
        const val SEED = 104L
        const val FUZZ_ROUNDS = 50_000
    }
}

object BuddyGenerators {
    private val id = Arb.byteArray(Arb.constant(MessageId.SIZE), Arb.byte()).let { bytes ->
        arbitrary { MessageId.fromBytes(bytes.bind())!! }
    }
    private val bytes32 = Arb.byteArray(Arb.constant(32), Arb.byte())
    private val header = Arb.byteArray(Arb.constant(BuddyCodec.HEADER_SIZE), Arb.byte())
    private val size = Arb.long(BuddyCodec.MIN_BLOB_BYTES..BuddyCodec.MAX_BLOB_BYTES)
    private val held = arbitrary {
        BuddyMessage.Held(size.bind(), bytes32.bind(), Arb.long(0L..BuddyCodec.MAX_TIME).bind(), header.bind())
    }

    val message: Arb<BuddyMessage> = Arb.choice(
        arbitrary {
            val purpose = Arb.enum<BuddyPurpose>().bind()
            val check = if (purpose == BuddyPurpose.Keep) bytes32.bind() else null
            BuddyMessage.Offer(id.bind(), purpose, size.bind(), bytes32.bind(), bytes32.bind(), check)
        },
        arbitrary { BuddyMessage.Have(held.orNull().bind(), Arb.boolean().bind(), Arb.boolean().bind()) },
        arbitrary { BuddyMessage.Delete(Arb.enum<BuddyDeleteReason>().bind()) },
        arbitrary { BuddyMessage.Fetch(bytes32.bind()) },
    )
}
