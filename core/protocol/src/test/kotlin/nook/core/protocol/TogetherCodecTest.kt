package nook.core.protocol

import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.RandomSource
import io.kotest.property.arbitrary.arbitrary
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.byte
import io.kotest.property.arbitrary.byteArray
import io.kotest.property.arbitrary.choice
import io.kotest.property.arbitrary.constant
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.map
import io.kotest.property.arbitrary.string
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.error.ErrorFamily
import nook.core.common.result.Outcome
import nook.core.protocol.chat.MessageId
import nook.core.protocol.together.CheckInKind
import nook.core.protocol.together.PulsePattern
import nook.core.protocol.together.TalkAnswer
import nook.core.protocol.together.TogetherCodec
import nook.core.protocol.together.TogetherMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Together signals (ADR-087, PROTOCOL.md section 14.1): round trips, a frozen golden corpus, every truncation and
 * every single-byte mutation of the golden frames yields a value or a Protocol error (the parser is total).
 */
class TogetherCodecTest {
    private val id = MessageId.fromBytes(ByteArray(MessageId.SIZE) { (it + 1).toByte() })!!
    private val question = MessageId.fromBytes(ByteArray(MessageId.SIZE) { 0xAA.toByte() })!!
    private val idHex = "0102030405060708090a0b0c0d0e0f10"

    private val golden: List<Pair<TogetherMessage, String>> = listOf(
        TogetherMessage.Pulse(id, T, PulsePattern.Heartbeat, 3) to "01${idHex}0000019b796dd6000203",
        TogetherMessage.TalkAsk(id, T) to "02${idHex}0000019b796dd600",
        TogetherMessage.TalkReply(id, question, T, TalkAnswer.Now, freeToTalk = true) to
            "03$idHex${"aa".repeat(16)}0000019b796dd6000101",
        TogetherMessage.TalkReply(id, question, T, TalkAnswer.CantToday, freeToTalk = false) to
            "03$idHex${"aa".repeat(16)}0000019b796dd6000400",
        TogetherMessage.Ack(listOf(id, question)) to "0402$idHex${"aa".repeat(16)}",
        // ADR-093: "Home" with the note "ok ♥" (6f 6b 20 e2 99 a5), one with no note, CallMe, CallMeDone, Features.
        TogetherMessage.CheckIn(id, T, CheckInKind.Home, "ok \u2665") to "05${idHex}0000019b796dd60002066f6b20e299a5",
        TogetherMessage.CheckIn(id, T, CheckInKind.LeavingNow, "") to "05${idHex}0000019b796dd6000500",
        TogetherMessage.CallMe(id, T) to "06${idHex}0000019b796dd600",
        TogetherMessage.CallMeDone(id, question, T) to "07$idHex${"aa".repeat(16)}0000019b796dd600",
        TogetherMessage.Features(TogetherCodec.FEATURE_CHECK_INS) to "0401${FEATURES_PREFIX}00000001",
    )

    @Test
    fun `signals round trip within the message bound`() = runTest {
        checkAll(PropTestConfig(iterations = 1_000), TogetherGenerators.message) { message ->
            val bytes = (TogetherCodec.encode(message) as Outcome.Success).value
            assertTrue(bytes.size <= TogetherCodec.MAX_MESSAGE)
            assertEquals(message, (TogetherCodec.decode(bytes) as Outcome.Success).value)
        }
    }

    @Test
    fun `signals match the frozen corpus in both directions`() {
        golden.forEach { (message, hex) ->
            assertEquals(message.toString(), hex, (TogetherCodec.encode(message) as Outcome.Success).value.toHex())
            assertEquals(message, (TogetherCodec.decode(hex.fromHex()) as Outcome.Success).value)
        }
    }

    @Test
    fun `every truncation of a valid signal is a typed refusal`() {
        golden.forEach { (_, hex) ->
            val bytes = hex.fromHex()
            for (length in 0 until bytes.size) {
                val outcome = TogetherCodec.decode(bytes.copyOf(length))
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
                    when (val outcome = TogetherCodec.decode(mutated)) {
                        is Outcome.Success -> assertEquals(
                            mutated.toHex(),
                            (TogetherCodec.encode(outcome.value) as Outcome.Success).value.toHex(),
                        )
                        is Outcome.Failure -> assertEquals(ErrorFamily.Protocol, outcome.error.code.family)
                    }
                }
            }
        }
    }

    @Test
    fun `trailing bytes, unknown types and out of range fields are refused`() {
        val pulse = golden.first().second
        assertEquals(ErrorCode.PROTOCOL_TRAILING_BYTES, refusal(pulse + "00"))
        assertEquals(ErrorCode.PROTOCOL_UNKNOWN_TYPE, refusal("08$idHex"))
        assertEquals(ErrorCode.PROTOCOL_UNKNOWN_TYPE, refusal("00"))
        // Pattern 0 and 6, count 0 and 51.
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, refusal("01${idHex}0000019b796dd6000003"))
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, refusal("01${idHex}0000019b796dd6000603"))
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, refusal("01${idHex}0000019b796dd6000200"))
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, refusal("01${idHex}0000019b796dd6000233"))
        // A negative time and one past 48 bits.
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, refusal("02${idHex}ffffffffffffffff"))
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, refusal("02${idHex}0001000000000000"))
        // "Free to talk" with Later tonight, and an unknown flag bit.
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, refusal("03$idHex${"aa".repeat(16)}0000019b796dd6000301"))
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, refusal("03$idHex${"aa".repeat(16)}0000019b796dd6000102"))
        // An empty Ack and one over the id bound (refused before the ids are read).
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, refusal("0400"))
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, refusal("0411"))
        assertEquals(ErrorCode.PROTOCOL_OVERSIZE, refusal("04".repeat(TogetherCodec.MAX_MESSAGE + 1)))
    }

    @Test
    fun `the encoder refuses what the decoder would`() {
        val tooMany = TogetherMessage.Pulse(id, T, PulsePattern.Tap, TogetherCodec.MAX_COUNT + 1)
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, (TogetherCodec.encode(tooMany) as Outcome.Failure).error.code)
        val past = TogetherMessage.TalkAsk(id, TogetherCodec.MAX_TIME + 1)
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, (TogetherCodec.encode(past) as Outcome.Failure).error.code)
        val ack = TogetherMessage.Ack(List(TogetherCodec.MAX_ACK_IDS + 1) { id })
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, (TogetherCodec.encode(ack) as Outcome.Failure).error.code)
    }

    @Test
    fun `check-in notes are one calm line within their bounds`() {
        val stamp = "05${idHex}0000019b796dd60002"
        // A line feed, a right-to-left override, a line separator and a lone surrogate's bytes are refused.
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, refusal("${stamp}03610a62"))
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, refusal("${stamp}03e280ae"))
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, refusal("${stamp}03e280a8"))
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, refusal("${stamp}03eda080"))
        // Kind 0 and 6; a length past 200 is refused before anything is read.
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, refusal("05${idHex}0000019b796dd6000000"))
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, refusal("05${idHex}0000019b796dd6000600"))
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, refusal("${stamp}c9" + "61".repeat(201)))
        // 81 characters is one too many even in few bytes; 80 four-byte characters are too many bytes.
        val long = TogetherMessage.CheckIn(id, T, CheckInKind.Home, "a".repeat(TogetherCodec.MAX_NOTE_CHARS + 1))
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, (TogetherCodec.encode(long) as Outcome.Failure).error.code)
        val wide = TogetherMessage.CheckIn(id, T, CheckInKind.Home, "\uD83D\uDE00".repeat(TogetherCodec.MAX_NOTE_CHARS))
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, (TogetherCodec.encode(wide) as Outcome.Failure).error.code)
        assertFalse(TogetherCodec.isNote("a\uD800"))
        assertTrue(TogetherCodec.isNote("Landed \uD83D\uDC4B\u200D"))
        // The largest check-in stays well inside a Together payload.
        val largest = TogetherMessage.CheckIn(id, T, CheckInKind.Home, "a".repeat(TogetherCodec.MAX_NOTE_CHARS))
        assertTrue((TogetherCodec.encode(largest) as Outcome.Success).value.size <= TogetherCodec.MAX_MESSAGE)
    }

    @Test
    fun `whatever is typed fits into a note the codec accepts`() = runTest {
        checkAll(PropTestConfig(iterations = 1_000), anyText) { typed ->
            val note = TogetherCodec.fitNote(typed)
            assertTrue(TogetherCodec.isNote(note))
            val message = TogetherMessage.CheckIn(id, T, CheckInKind.Awake, note)
            val bytes = (TogetherCodec.encode(message) as Outcome.Success).value
            assertEquals(message, (TogetherCodec.decode(bytes) as Outcome.Success).value)
        }
        assertEquals("Landed", TogetherCodec.fitNote("  Lan\nded\u202E "))
        assertEquals(TogetherCodec.MAX_NOTE_CHARS, TogetherCodec.fitNote("a".repeat(500)).length)
        assertEquals(TogetherCodec.MAX_NOTE_BYTES / 4, TogetherCodec.fitNote("\uD83D\uDE00".repeat(80)).length / 2)
    }

    @Test
    fun `features read as an ack of nothing under the rules of a build that predates them`() {
        val bytes = (TogetherCodec.encode(TogetherMessage.Features(0xFFFF_FFFFL)) as Outcome.Success).value
        // ADR-087's decoder: type 4, count 1, one 16-byte identifier and nothing more. Every check it makes passes.
        assertEquals(4, bytes[0].toInt())
        assertEquals(1, bytes[1].toInt())
        assertEquals(2 + MessageId.SIZE, bytes.size)
        // That identifier has a zero clock, so it never names a signal any phone made (MessageId.of uses its clock).
        assertEquals(0L, MessageId.fromBytes(bytes.copyOfRange(2, bytes.size))!!.timeMillis)
        // Any other single identifier, or the reserved one beside another, is a plain Ack.
        val plain = "0401$idHex".fromHex()
        assertEquals(TogetherMessage.Ack(listOf(id)), (TogetherCodec.decode(plain) as Outcome.Success).value)
        val two = "0402${FEATURES_PREFIX}00000001$idHex".fromHex()
        assertTrue((TogetherCodec.decode(two) as Outcome.Success).value is TogetherMessage.Ack)
    }

    /** Any code points at all, lone surrogates and controls included. */
    private val anyText = Arb.list(Arb.int(0..Character.MAX_CODE_POINT), 0..400).map { points ->
        buildString { points.forEach { appendCodePoint(it) } }
    }

    private fun refusal(hex: String): ErrorCode = (TogetherCodec.decode(hex.fromHex()) as Outcome.Failure).error.code

    private companion object {
        const val T = 1_767_268_800_000L
        const val BYTE_VALUES = 0xFF
        const val FEATURES_PREFIX = "0000000000006e6f6f6b5446"
    }
}

object TogetherGenerators {
    private val id = Arb.byteArray(Arb.constant(MessageId.SIZE), Arb.byte()).let { bytes ->
        arbitrary { MessageId.fromBytes(bytes.bind())!! }
    }
    private val time = Arb.long(0L..TogetherCodec.MAX_TIME)

    val message: Arb<TogetherMessage> = Arb.choice(
        arbitrary {
            TogetherMessage.Pulse(
                id.bind(),
                time.bind(),
                Arb.enum<PulsePattern>().bind(),
                Arb.int(1..TogetherCodec.MAX_COUNT).bind(),
            )
        },
        arbitrary { TogetherMessage.TalkAsk(id.bind(), time.bind()) },
        arbitrary {
            val answer = Arb.enum<TalkAnswer>().bind()
            TogetherMessage.TalkReply(
                id.bind(),
                id.bind(),
                time.bind(),
                answer,
                answer.mayBeFree && Arb.boolean().bind(),
            )
        },
        arbitrary { TogetherMessage.Ack(Arb.list(id, 1..TogetherCodec.MAX_ACK_IDS).bind()) },
        arbitrary {
            val note = Arb.string(0..TogetherCodec.MAX_NOTE_CHARS).bind().filter { !it.isISOControl() }
            TogetherMessage.CheckIn(id.bind(), time.bind(), Arb.enum<CheckInKind>().bind(), note)
        },
        arbitrary { TogetherMessage.CallMe(id.bind(), time.bind()) },
        arbitrary { TogetherMessage.CallMeDone(id.bind(), id.bind(), time.bind()) },
        arbitrary { TogetherMessage.Features(Arb.long(0L..TogetherCodec.MAX_FEATURE_BITS).bind()) },
    )

    fun seeds(seed: Long, count: Int): List<ByteArray> {
        val random = RandomSource.seeded(seed)
        return List(count) { (TogetherCodec.encode(message.sample(random).value) as Outcome.Success).value }
    }
}
