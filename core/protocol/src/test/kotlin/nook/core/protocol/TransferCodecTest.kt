package nook.core.protocol

import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.RandomSource
import io.kotest.property.arbitrary.arbitrary
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.byte
import io.kotest.property.arbitrary.byteArray
import io.kotest.property.arbitrary.choice
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.protocol.chat.MessageId
import nook.core.protocol.transfer.AbortReason
import nook.core.protocol.transfer.DecodedTransfer
import nook.core.protocol.transfer.TransferCodec
import nook.core.protocol.transfer.TransferMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The transfer channel codec (PROTOCOL.md section 7, ADR-068). */
class TransferCodecTest {
    private val id = MessageId.fromBytes(ByteArray(16) { (it + 1).toByte() })!!

    @Test
    fun `transfer messages round trip and fit a frame`() = runTest {
        checkAll(PropTestConfig(iterations = 400), TransferGenerators.message) { message ->
            val bytes = TransferCodec.encode(message).value()
            assertTrue(bytes.size <= TransferCodec.MAX_PAYLOAD)
            assertEquals(DecodedTransfer.Message(message), TransferCodec.decode(bytes, ProtocolVersion.MINOR).value())
        }
    }

    /** Hex computed independently with Python's struct module from the PROTOCOL.md section 7 table. Never edit. */
    @Test
    fun `transfer messages match the frozen corpus in both directions`() {
        val corpus = listOf(
            TransferMessage.Request(id, 7) to "010102030405060708090a0b0c0d0e0f1000000007",
            TransferMessage.Chunk(id, 3, last = true, sealed = ByteArray(17) { it.toByte() }) to
                "020102030405060708090a0b0c0d0e0f1000000003010011000102030405060708090a0b0c0d0e0f10",
            TransferMessage.Ack(id, 64) to "030102030405060708090a0b0c0d0e0f1000000040",
            TransferMessage.Done(id) to "040102030405060708090a0b0c0d0e0f10",
            TransferMessage.Abort(id, AbortReason.Corrupt) to "050102030405060708090a0b0c0d0e0f1003",
        )
        corpus.forEach { (message, hex) ->
            assertEquals(hex, TransferCodec.encode(message).value().toHex())
            assertEquals(DecodedTransfer.Message(message), TransferCodec.decode(hex.fromHex(), 1).value())
        }
    }

    @Test
    fun `chunk arithmetic covers the whole file exactly`() = runTest {
        assertEquals(1L, TransferCodec.chunkCount(1))
        assertEquals(1L, TransferCodec.chunkCount(TransferCodec.CHUNK_SIZE.toLong()))
        assertEquals(2L, TransferCodec.chunkCount(TransferCodec.CHUNK_SIZE + 1L))
        assertEquals(134_218L, TransferCodec.chunkCount(1L shl 31))
        checkAll(PropTestConfig(iterations = 300), Arb.long(1L..(1L shl 31))) { size ->
            val count = TransferCodec.chunkCount(size)
            val last = TransferCodec.chunkLength(size, count - 1)
            assertTrue(last in 1..TransferCodec.CHUNK_SIZE)
            assertEquals(size, (count - 1) * TransferCodec.CHUNK_SIZE + last)
        }
    }

    @Test
    fun `bounds are enforced on encode and decode`() {
        assertEquals(ErrorCode.PROTOCOL_OVERSIZE, TransferCodec.encode(chunk(TransferCodec.MAX_SEALED + 1)).code())
        assertEquals(ErrorCode.PROTOCOL_OVERSIZE, TransferCodec.encode(chunk(TransferCodec.MIN_SEALED - 1)).code())
        assertEquals(
            ErrorCode.PROTOCOL_INVALID_FIELD,
            TransferCodec.encode(TransferMessage.Request(id, TransferCodec.MAX_INDEX + 1)).code(),
        )
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, TransferCodec.encode(TransferMessage.Ack(id, -1)).code())
        val largest = TransferCodec.encode(chunk(TransferCodec.MAX_SEALED)).value()
        assertTrue(largest.size <= TransferCodec.MAX_PAYLOAD)
        assertEquals(
            ErrorCode.PROTOCOL_OVERSIZE,
            TransferCodec.decode(ByteArray(TransferCodec.MAX_PAYLOAD + 1), ProtocolVersion.MINOR).code(),
        )
        // A sealed length beyond the bytes present is truncation, never an allocation.
        val lying = "020102030405060708090a0b0c0d0e0f1000000003013e9000".fromHex()
        assertTrue(TransferCodec.decode(lying, ProtocolVersion.MINOR) is Outcome.Failure)
        assertEquals(
            ErrorCode.PROTOCOL_TRAILING_BYTES,
            TransferCodec.decode("040102030405060708090a0b0c0d0e0f1000".fromHex(), ProtocolVersion.MINOR).code(),
        )
    }

    @Test
    fun `unknown types reasons and bits are refused from the same minor and tolerated from a newer one`() {
        val unknown = byteArrayOf(99, 1, 2)
        assertEquals(ErrorCode.PROTOCOL_UNKNOWN_TYPE, TransferCodec.decode(unknown, ProtocolVersion.MINOR).code())
        assertEquals(
            DecodedTransfer.IgnoredUnknown(99),
            TransferCodec.decode(unknown, ProtocolVersion.MINOR + 1).value(),
        )
        val reason = "050102030405060708090a0b0c0d0e0f1009".fromHex()
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, TransferCodec.decode(reason, ProtocolVersion.MINOR).code())
        assertEquals(
            DecodedTransfer.Message(TransferMessage.Abort(id, AbortReason.Cancelled)),
            TransferCodec.decode(reason, ProtocolVersion.MINOR + 1).value(),
        )
        val flagged = TransferCodec.encode(chunk(17)).value()
        flagged[1 + MessageId.SIZE + Int.SIZE_BYTES] = 3
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, TransferCodec.decode(flagged, ProtocolVersion.MINOR).code())
        assertTrue(TransferCodec.decode(flagged, ProtocolVersion.MINOR + 1) is Outcome.Success)
    }

    @Test
    fun `chunk bytes never appear in toString`() {
        assertEquals("Chunk(index=0, last=false, size=17)", chunk(TransferCodec.MIN_SEALED).toString())
    }

    private fun chunk(size: Int) = TransferMessage.Chunk(id, 0, last = false, sealed = ByteArray(size))

    private fun <T> Outcome<T>.value(): T = (this as Outcome.Success).value

    private fun Outcome<*>.code(): ErrorCode = (this as Outcome.Failure).error.code
}

object TransferGenerators {
    private val id: Arb<MessageId> = ChatGenerators.id
    private val index = Arb.long(0..TransferCodec.MAX_INDEX)

    val message: Arb<TransferMessage> = Arb.choice(
        arbitrary { TransferMessage.Request(id.bind(), index.bind()) },
        arbitrary { TransferMessage.Ack(id.bind(), index.bind()) },
        arbitrary { TransferMessage.Done(id.bind()) },
        arbitrary { TransferMessage.Abort(id.bind(), Arb.enum<AbortReason>().bind()) },
        arbitrary {
            val sealed = Arb.byteArray(Arb.int(TransferCodec.MIN_SEALED..TransferCodec.MAX_SEALED), Arb.byte()).bind()
            TransferMessage.Chunk(id.bind(), index.bind(), Arb.boolean().bind(), sealed)
        },
    )

    fun seeds(seed: Long, count: Int): List<ByteArray> = (0 until count).map { index ->
        val message = message.sample(RandomSource.seeded(seed + index)).value
        (TransferCodec.encode(message) as Outcome.Success).value
    }
}
