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
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.error.ErrorFamily
import nook.core.common.result.Outcome
import nook.core.protocol.chat.MessageId
import nook.core.protocol.together.PulsePattern
import nook.core.protocol.together.TalkAnswer
import nook.core.protocol.together.TogetherCodec
import nook.core.protocol.together.TogetherMessage
import org.junit.Assert.assertEquals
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
        assertEquals(ErrorCode.PROTOCOL_UNKNOWN_TYPE, refusal("05$idHex"))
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

    private fun refusal(hex: String): ErrorCode = (TogetherCodec.decode(hex.fromHex()) as Outcome.Failure).error.code

    private companion object {
        const val T = 1_767_268_800_000L
        const val BYTE_VALUES = 0xFF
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
    )

    fun seeds(seed: Long, count: Int): List<ByteArray> {
        val random = RandomSource.seeded(seed)
        return List(count) { (TogetherCodec.encode(message.sample(random).value) as Outcome.Success).value }
    }
}
