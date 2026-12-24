package nook.core.protocol

import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.byteArray
import io.kotest.property.arbitrary.choice
import io.kotest.property.arbitrary.constant
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.map
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.protocol.mailbox.MailboxCodec
import nook.core.protocol.mailbox.MailboxFrame
import nook.core.protocol.mailbox.MailboxHeader
import nook.core.protocol.mailbox.MailboxMessage
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/** Mailbox wire (PROTOCOL.md section 17, ADR-067): round trips, frozen bytes and typed refusals. */
class MailboxCodecTest {
    @Test
    fun `messages round trip in exactly one bucket`() = runTest {
        checkAll(PropTestConfig(iterations = 500), MailboxGenerators.message) { message ->
            val bytes = MailboxCodec.encodeMessage(message)
            assertEquals(MailboxCodec.PLAINTEXT_SIZE, bytes.size)
            assertEquals(message, MailboxCodec.decodeMessage(bytes).value())
        }
    }

    @Test
    fun `frames round trip at their fixed size`() = runTest {
        checkAll(PropTestConfig(iterations = 300), MailboxGenerators.frame) { frame ->
            val bytes = MailboxCodec.encodeFrame(frame)
            assertEquals(MailboxCodec.FRAME_SIZE, bytes.size)
            val back = MailboxCodec.decodeFrame(bytes).value()
            assertEquals(frame.header, back.header)
            assertArrayEquals(frame.sealed, back.sealed)
            assertArrayEquals(frame.signature, back.signature)
        }
    }

    /**
     * The hex strings were computed independently with Python's struct module from the PROTOCOL.md section 17 tables,
     * not by this code. Never edit an entry: a later format takes a new version.
     */
    @Test
    fun `header and messages match the frozen corpus`() {
        assertEquals(
            "01010203040506070800004fdd00000007",
            MailboxHeader(ByteArray(MailboxCodec.TAG_SIZE) { (it + 1).toByte() }, 20_445, 7).encode().toHex(),
        )
        val nudge = MailboxCodec.encodeMessage(MailboxMessage.Nudge(1_700_000_000_000))
        assertEquals("020000018bcfe5680000000000000000", nudge.copyOf(16).toHex())
        assertEquals(MailboxCodec.PLAINTEXT_SIZE, nudge.size)
        val hello = MailboxCodec.encodeMessage(MailboxMessage.Hello(1, ByteArray(16) { it.toByte() }))
        assertEquals("0100000000000000010010000102030405060708090a0b0c0d0e0f", hello.copyOf(27).toHex())
        assertArrayEquals(ByteArray(MailboxCodec.PLAINTEXT_SIZE - 27), hello.copyOfRange(27, hello.size))
        val cancel = MailboxCodec.encodeMessage(MailboxMessage.Cancel(1, ByteArray(16) { it.toByte() }))
        assertEquals("0b00000000000000010010000102030405060708090a0b0c0d0e0f", cancel.copyOf(27).toHex())
        val waiting = MailboxCodec.encodeMessage(MailboxMessage.Waiting(1_700_000_000_000))
        assertEquals("0c0000018bcfe5680000000000000000", waiting.copyOf(16).toHex())
        assertArrayEquals(ByteArray(MailboxCodec.PLAINTEXT_SIZE - 16), waiting.copyOfRange(16, waiting.size))
    }

    @Test
    fun `reserved kinds are authenticated but not acted on`() {
        val bytes = ByteArray(MailboxCodec.PLAINTEXT_SIZE)
        bytes[0] = 5
        bytes[10] = 3 // body length 3
        bytes[11] = 1
        bytes[12] = 2
        bytes[13] = 3
        assertEquals(MailboxMessage.Reserved(5, 0), MailboxCodec.decodeMessage(bytes).value())
        bytes[0] = 200.toByte() // a kind from a newer version decodes the same way
        assertEquals(MailboxMessage.Reserved(200, 0), MailboxCodec.decodeMessage(bytes).value())
        // Defined kinds have their own bodies: a Reserved of their kind would encode to bytes that never decode.
        val defined = listOf(MailboxCodec.HELLO, MailboxCodec.NUDGE, MailboxCodec.CANCEL, MailboxCodec.WAITING)
        (listOf(0, 256) + defined).forEach { kind ->
            assertThrows(IllegalArgumentException::class.java) { MailboxMessage.Reserved(kind, 0) }
        }
    }

    @Test
    fun `malformed messages are refused with typed errors`() {
        val valid = MailboxCodec.encodeMessage(MailboxMessage.Hello(1, ByteArray(16) { 9 }))
        val bad = ErrorCode.PROTOCOL_INVALID_FIELD
        val cases = mapOf(
            "short" to (valid.copyOf(255) to bad),
            "long" to (valid.copyOf(257) to bad),
            "kind zero" to (valid.copyOf().also { it[0] = 0 } to bad),
            "hello length" to (valid.copyOf().also { it[10] = 15 } to bad),
            "cancel length" to (
                valid.copyOf().also {
                    it[0] = MailboxCodec.CANCEL.toByte()
                    it[10] = 15
                } to bad
                ),
            "nudge with a body" to (valid.copyOf().also { it[0] = MailboxCodec.NUDGE.toByte() } to bad),
            "waiting with a body" to (valid.copyOf().also { it[0] = MailboxCodec.WAITING.toByte() } to bad),
            "waiting with a one-byte zero body" to (
                MailboxCodec.encodeMessage(MailboxMessage.Waiting(1)).also { it[10] = 1 } to bad
                ),
            "waiting with nonzero padding" to (
                MailboxCodec.encodeMessage(MailboxMessage.Waiting(1)).also { it[200] = 1 } to
                    ErrorCode.PROTOCOL_MALFORMED
                ),
            "body past the bucket" to (valid.copyOf().also { it[9] = 1 } to bad),
            "nonzero padding" to (valid.copyOf().also { it[255] = 1 } to ErrorCode.PROTOCOL_MALFORMED),
        )
        cases.forEach { (name, case) ->
            val (bytes, expected) = case
            val code = (MailboxCodec.decodeMessage(bytes) as? Outcome.Failure)?.error?.code
            assertEquals(name, expected, code)
        }
    }

    @Test
    fun `malformed frames are refused with typed errors`() {
        val header = MailboxHeader(ByteArray(MailboxCodec.TAG_SIZE), 2, 3)
        val valid = MailboxCodec.encodeFrame(
            MailboxFrame(header, ByteArray(MailboxCodec.SEALED_SIZE), ByteArray(MailboxCodec.SIGNATURE_SIZE)),
        )
        val farIndex = valid.copyOf().also { it[13] = 0x80.toByte() }
        val cases = mapOf(
            "empty" to (ByteArray(0) to ErrorCode.PROTOCOL_TRUNCATED),
            "short" to (valid.copyOf(valid.size - 1) to ErrorCode.PROTOCOL_TRUNCATED),
            "long" to (valid.copyOf(valid.size + 1) to ErrorCode.PROTOCOL_OVERSIZE),
            "version" to (valid.copyOf().also { it[0] = 2 } to ErrorCode.PROTOCOL_UNSUPPORTED_VERSION),
            "index past the bound" to (farIndex to ErrorCode.PROTOCOL_INVALID_FIELD),
        )
        cases.forEach { (name, case) ->
            val (bytes, expected) = case
            val code = (MailboxCodec.decodeFrame(bytes) as? Outcome.Failure)?.error?.code
            assertEquals(name, expected, code)
        }
    }

    private fun <T> Outcome<T>.value(): T = (this as Outcome.Success).value
}

/** Generators for mailbox messages and frames. */
internal object MailboxGenerators {
    private val sentAt = Arb.long()

    val message: Arb<MailboxMessage> = Arb.choice(
        Arb.byteArray(Arb.constant(MailboxCodec.NONCE_SIZE), Arb.int().map { it.toByte() })
            .map { MailboxMessage.Hello(0, it) },
        sentAt.map { MailboxMessage.Nudge(it) },
        sentAt.map { MailboxMessage.Waiting(it) },
        Arb.byteArray(Arb.constant(MailboxCodec.NONCE_SIZE), Arb.int().map { it.toByte() })
            .map { MailboxMessage.Cancel(1, it) },
        Arb.int(MailboxCodec.RESERVED).map { MailboxMessage.Reserved(it, 0) },
    )

    val frame: Arb<MailboxFrame> = Arb.long().map { seed ->
        val random = kotlin.random.Random(seed)
        val header = MailboxHeader(
            random.nextBytes(MailboxCodec.TAG_SIZE),
            random.nextLong(0, MailboxCodec.MAX_DAY + 1),
            random.nextLong(0, MailboxCodec.MAX_INDEX + 1),
        )
        MailboxFrame(header, random.nextBytes(MailboxCodec.SEALED_SIZE), random.nextBytes(MailboxCodec.SIGNATURE_SIZE))
    }

    fun seeds(): List<ByteArray> = buildList {
        val header = MailboxHeader(ByteArray(MailboxCodec.TAG_SIZE) { 1 }, 20_445, 0)
        add(
            MailboxCodec.encodeFrame(
                MailboxFrame(header, ByteArray(MailboxCodec.SEALED_SIZE), ByteArray(MailboxCodec.SIGNATURE_SIZE) { 2 }),
            ),
        )
        add(MailboxCodec.encodeMessage(MailboxMessage.Cancel(4, ByteArray(MailboxCodec.NONCE_SIZE) { 5 })))
        add(MailboxCodec.encodeMessage(MailboxMessage.Hello(1, ByteArray(16) { 3 })))
        add(MailboxCodec.encodeMessage(MailboxMessage.Nudge(2)))
        add(MailboxCodec.encodeMessage(MailboxMessage.Waiting(3)))
    }
}
