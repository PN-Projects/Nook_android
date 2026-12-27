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
        // ADR-086: id 00..0f, part 0 of 1, payload flags 0 and "hi".
        val small = MailboxCodec.encodeMessage(
            MailboxMessage.SmallChat(1, ByteArray(16) { it.toByte() }, 0, 1, byteArrayOf(0, 0x68, 0x69)),
        )
        assertEquals("0d00000000000000010015000102030405060708090a0b0c0d0e0f0001006869", small.copyOf(32).toHex())
        assertArrayEquals(ByteArray(MailboxCodec.PLAINTEXT_SIZE - 32), small.copyOfRange(32, small.size))
    }

    @Test
    fun `smallchat parts are bounded by their invariants`() {
        val id = ByteArray(MailboxCodec.MESSAGE_ID_SIZE)
        val full = ByteArray(MailboxCodec.MAX_CHUNK)
        assertEquals(227, MailboxCodec.MAX_CHUNK)
        listOf(
            { MailboxMessage.SmallChat(0, id, 0, 0, full) },
            { MailboxMessage.SmallChat(0, id, 0, MailboxCodec.MAX_PARTS + 1, full) },
            { MailboxMessage.SmallChat(0, id, 2, 2, full) },
            { MailboxMessage.SmallChat(0, id, 0, 2, ByteArray(5)) },
            { MailboxMessage.SmallChat(0, id, 0, 1, ByteArray(0)) },
            { MailboxMessage.SmallChat(0, ByteArray(15), 0, 1, ByteArray(1)) },
        ).forEach { build -> assertThrows(IllegalArgumentException::class.java) { build() } }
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
        val defined = listOf(
            MailboxCodec.HELLO,
            MailboxCodec.NUDGE,
            MailboxCodec.CANCEL,
            MailboxCodec.WAITING,
            MailboxCodec.SMALL_CHAT,
            MailboxCodec.LOCATION,
        )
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
            "smallchat without a chunk" to (smallChat(length = 18) to bad),
            "smallchat shorter than its header" to (smallChat(length = 17) to bad),
            "smallchat with no parts" to (smallChat(parts = 0) to bad),
            "smallchat with too many parts" to (smallChat(parts = 4) to bad),
            "smallchat part past its parts" to (smallChat(part = 1, parts = 1) to bad),
            "smallchat short part before the last" to (smallChat(part = 0, parts = 2, length = 21) to bad),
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

    /** A SmallChat message's bytes with its header fields set directly, for refusals the type cannot build. */
    private fun smallChat(part: Int = 0, parts: Int = 1, length: Int = 21): ByteArray {
        val bytes = MailboxCodec.encodeMessage(
            MailboxMessage.SmallChat(1, ByteArray(16), 0, 1, byteArrayOf(0, 0x68, 0x69)),
        )
        bytes[9] = (length shr 8).toByte()
        bytes[10] = length.toByte()
        bytes[27] = part.toByte()
        bytes[28] = parts.toByte()
        return bytes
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
        Arb.long().map { seed ->
            val random = kotlin.random.Random(seed)
            val parts = random.nextInt(1, MailboxCodec.MAX_PARTS + 1)
            val part = random.nextInt(parts)
            val size = if (part == parts - 1) random.nextInt(1, MailboxCodec.MAX_CHUNK + 1) else MailboxCodec.MAX_CHUNK
            MailboxMessage.SmallChat(seed, random.nextBytes(16), part, parts, random.nextBytes(size))
        },
        Arb.long().map { seed -> MailboxMessage.Location(seed, LocationPartTwoWireTest.mailboxPayload(seed)) },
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
        add(MailboxCodec.encodeMessage(MailboxMessage.SmallChat(5, ByteArray(16) { 6 }, 1, 2, ByteArray(9) { 7 })))
        add(MailboxCodec.encodeMessage(MailboxMessage.Location(6, LocationPartTwoWireTest.mailboxPayload(6))))
    }
}
