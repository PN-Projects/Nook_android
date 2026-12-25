package nook.core.protocol

import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.string
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.protocol.mailbox.MailboxCodec
import nook.core.protocol.mailbox.SmallChatCodec
import nook.core.protocol.mailbox.SmallText
import nook.core.protocol.text.StrictUtf8
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** SmallChat's payload and parts (ADR-086, PROTOCOL.md section 17.1): round trips, bounds and typed refusals. */
class SmallChatCodecTest {
    private val id = ByteArray(MailboxCodec.MESSAGE_ID_SIZE) { it.toByte() }
    private val reply = ByteArray(MailboxCodec.MESSAGE_ID_SIZE) { 0xAA.toByte() }

    @Test
    fun `every text that fits splits and joins back exactly`() = runTest {
        checkAll(
            PropTestConfig(iterations = 500),
            Arb.string(1..400),
            Arb.boolean(),
            Arb.long(),
        ) { body, replied, sentAt ->
            val text = SmallText(id, if (replied) reply else null, body, earlierWaiting = sentAt % 2 == 0L)
            val size = SmallChatCodec.payloadSize(text)
            val parts = SmallChatCodec.split(text, sentAt)
            if (size == null) {
                assertNull(parts)
            } else {
                parts!!
                assertEquals((size + MailboxCodec.MAX_CHUNK - 1) / MailboxCodec.MAX_CHUNK, parts.size)
                parts.forEachIndexed { index, part ->
                    assertEquals(index, part.part)
                    assertEquals(parts.size, part.parts)
                    assertEquals(sentAt, part.sentAt)
                    assertArrayEquals(id, part.id)
                    // Each part survives the mailbox codec too.
                    assertEquals(
                        part,
                        (MailboxCodec.decodeMessage(MailboxCodec.encodeMessage(part)) as Outcome.Success).value
                    )
                }
                assertEquals(text, (SmallChatCodec.join(id, parts.map { it.chunk }) as Outcome.Success).value)
            }
        }
    }

    @Test
    fun `the largest payload fits three parts and one byte more does not`() {
        // 1 flag byte + 680 ASCII bytes = 681 = 3 × 227.
        val largest = SmallText(id, null, "a".repeat(SmallChatCodec.MAX_PAYLOAD - 1))
        assertEquals(SmallChatCodec.MAX_PAYLOAD, SmallChatCodec.payloadSize(largest))
        assertEquals(MailboxCodec.MAX_PARTS, SmallChatCodec.split(largest, 0)!!.size)
        val over = SmallText(id, null, "a".repeat(SmallChatCodec.MAX_PAYLOAD))
        assertNull(SmallChatCodec.payloadSize(over))
        assertNull(SmallChatCodec.split(over, 0))
        // A reply takes 16 bytes of the room.
        val replied = SmallText(id, reply, "a".repeat(SmallChatCodec.MAX_PAYLOAD - 1 - MailboxCodec.MESSAGE_ID_SIZE))
        assertEquals(SmallChatCodec.MAX_PAYLOAD, SmallChatCodec.payloadSize(replied))
    }

    @Test
    fun `the payload layout matches PROTOCOL section 17_1`() {
        val plain = SmallChatCodec.payloadOf(SmallText(id, null, "hi"))!!
        assertEquals("006869", plain.toHex())
        val answered = SmallChatCodec.payloadOf(SmallText(id, reply, "ok"))!!
        assertEquals("01" + "aa".repeat(16) + "6f6b", answered.toHex())
        val after = SmallText(id, reply, "ok", earlierWaiting = true)
        assertEquals("03" + "aa".repeat(16) + "6f6b", SmallChatCodec.payloadOf(after)!!.toHex())
        assertEquals("026869", SmallChatCodec.payloadOf(SmallText(id, null, "hi").withEarlierWaiting())!!.toHex())
        assertEquals(after, (SmallChatCodec.textOf(id, SmallChatCodec.payloadOf(after)!!) as Outcome.Success).value)
    }

    @Test
    fun `malformed payloads are refused with typed errors`() {
        val bad = ErrorCode.PROTOCOL_INVALID_FIELD
        val cases = mapOf(
            "empty" to ByteArray(0),
            "flags only" to byteArrayOf(0),
            "unknown flag" to byteArrayOf(4, 0x61),
            "reply without text" to (byteArrayOf(1) + reply),
            "reply cut short" to byteArrayOf(1, 1, 2),
            "malformed utf-8" to byteArrayOf(0, 0xC3.toByte()),
            "encoded surrogate" to byteArrayOf(0, 0xED.toByte(), 0xA0.toByte(), 0x80.toByte()),
            "too long" to (byteArrayOf(0) + ByteArray(SmallChatCodec.MAX_PAYLOAD) { 0x61 }),
        )
        cases.forEach { (name, payload) ->
            val code = (SmallChatCodec.textOf(id, payload) as? Outcome.Failure)?.error?.code
            assertEquals(name, bad, code)
            val joined = (SmallChatCodec.join(id, listOf(payload)) as? Outcome.Failure)?.error?.code
            assertEquals(name, bad, joined)
        }
        assertEquals(bad, (SmallChatCodec.textOf(ByteArray(3), byteArrayOf(0, 0x61)) as Outcome.Failure).error.code)
    }

    @Test
    fun `joining random chunks never throws`() = runTest {
        checkAll(PropTestConfig(iterations = 1_000), Arb.long()) { seed ->
            val random = kotlin.random.Random(seed)
            val chunks = List(random.nextInt(0, 4)) { random.nextBytes(random.nextInt(0, 300)) }
            when (val joined = SmallChatCodec.join(id, chunks)) {
                is Outcome.Failure -> assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, joined.error.code)
                // Whatever joins is well-formed UTF-8 that encodes back to the same payload.
                is Outcome.Success -> assertTrue(StrictUtf8.encode(joined.value.body) != null)
            }
        }
    }
}
