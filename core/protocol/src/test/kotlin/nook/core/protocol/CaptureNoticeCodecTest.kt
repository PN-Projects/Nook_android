package nook.core.protocol

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.protocol.chat.CaptureKind
import nook.core.protocol.chat.ChatCodec
import nook.core.protocol.chat.ChatMessage
import nook.core.protocol.chat.DecodedChat
import nook.core.protocol.chat.MessageId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Chat type 15, the capture notice (PROTOCOL.md section 6.2, ADR-101): a fixed 26-byte body, a closed set of kinds,
 * strict from the same minor and total on any input (every truncation and every single-byte change of a valid notice
 * decodes to a value or a typed error, never a crash).
 */
class CaptureNoticeCodecTest {
    private val id = MessageId.of(T, ByteArray(10) { 7 })

    @Test
    fun `both kinds round trip in the first bucket`() {
        CaptureKind.entries.forEach { kind ->
            val notice = ChatMessage.CaptureNotice(id, T, kind)
            val padded = (ChatCodec.encode(notice) as Outcome.Success).value
            assertEquals(FIRST_BUCKET, padded.size)
            assertEquals(DecodedChat.Message(notice), decode(padded))
        }
    }

    @Test
    fun `an unknown kind is refused from any minor`() {
        listOf(0, 3, 0xFF).forEach { kind ->
            listOf(ProtocolVersion.MINOR, ProtocolVersion.MINOR + 1).forEach { minor ->
                val result = ChatCodec.decode(pad(body(kind)), minor)
                assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, (result as Outcome.Failure).error.code)
            }
        }
    }

    @Test
    fun `a trailing byte is refused from the same minor and skipped from a newer one`() {
        val longer = body(CaptureKind.Screenshot.id) + byteArrayOf(9)
        assertTrue(ChatCodec.decode(pad(longer), ProtocolVersion.MINOR) is Outcome.Failure)
        val newer = ChatCodec.decode(pad(longer), ProtocolVersion.MINOR + 1)
        assertEquals(
            DecodedChat.Message(ChatMessage.CaptureNotice(id, T, CaptureKind.Screenshot)),
            (newer as Outcome.Success).value,
        )
    }

    @Test
    fun `every truncation and every single byte change decodes totally`() {
        val valid = body(CaptureKind.Recording.id)
        for (length in 0 until valid.size) {
            assertTrue(ChatCodec.decode(pad(valid.copyOf(length)), ProtocolVersion.MINOR) is Outcome.Failure)
        }
        for (index in valid.indices) {
            for (value in 0..0xFF) {
                val mutated = valid.copyOf().also { it[index] = value.toByte() }
                // A value or a typed error; a changed id or time is still a valid notice.
                when (val result = ChatCodec.decode(pad(mutated), ProtocolVersion.MINOR)) {
                    is Outcome.Success -> assertTrue(result.value is DecodedChat.Message)
                    is Outcome.Failure -> assertTrue(result.error.code.stableId > 0)
                }
            }
        }
    }

    private fun decode(padded: ByteArray): DecodedChat =
        (ChatCodec.decode(padded, ProtocolVersion.MINOR) as Outcome.Success).value

    private fun body(kind: Int): ByteArray {
        val encoded = (ChatCodec.encode(ChatMessage.CaptureNotice(id, T, CaptureKind.Screenshot)) as Outcome.Success)
            .value
        val length = ((encoded[0].toInt() and 0xFF) shl 8) or (encoded[1].toInt() and 0xFF)
        return encoded.copyOfRange(2, 2 + length).also { it[it.size - 1] = kind.toByte() }
    }

    /** PROTOCOL.md 6.2: u16 length, the message, zeros to the first bucket. */
    private fun pad(body: ByteArray): ByteArray = ByteArray(FIRST_BUCKET).also {
        it[0] = (body.size shr 8).toByte()
        it[1] = body.size.toByte()
        body.copyInto(it, 2)
    }

    private companion object {
        const val T = 1_767_268_800_000L
        const val FIRST_BUCKET = 256
    }
}
