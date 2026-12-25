package nook.core.protocol

import nook.core.common.result.Outcome
import nook.core.protocol.chat.AttachmentKind
import nook.core.protocol.chat.CaptureKind
import nook.core.protocol.chat.ChatCodec
import nook.core.protocol.chat.ChatFrame
import nook.core.protocol.chat.ChatFrames
import nook.core.protocol.chat.ChatMessage
import nook.core.protocol.chat.DecodedChat
import nook.core.protocol.chat.DecodedChatFrame
import nook.core.protocol.chat.MessageId
import nook.core.protocol.chat.ReceiptKind
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Golden chat corpus for version 1.1 (PROTOCOL.md sections 6.1, 6.2 and 10; protocol review M5 test 12). The hex
 * strings were computed independently with Python's struct module from the PROTOCOL.md tables, not by this code.
 * Every future build must encode the values to these bytes and decode the bytes back to the same values. Never edit
 * an entry: add new ones for new minor versions. Bundles are covered by the round-trip property test (1,815 bytes of
 * key material make a poor frozen string).
 */
class ChatGoldenCorpusTest {
    private val id = MessageId.fromBytes(ByteArray(16) { (it + 1).toByte() })!!
    private val reply = MessageId.fromBytes(ByteArray(16) { 0x11 })!!

    private val messages: List<Pair<ChatMessage, String>> = listOf(
        ChatMessage.Text(id, T, captureProtected = true, replyTo = reply, disappearAfterSeconds = 0, body = "hi \u00e9")
            to "010102030405060708090a0b0c0d0e0f100000019b796dd60001011111111111111111111111" +
            "1111111111000000000005686920c3a9",
        ChatMessage.Edit(id, T + 1, "x") to "020102030405060708090a0b0c0d0e0f100000019b796dd601000178",
        ChatMessage.Delete(id, T + 2) to "030102030405060708090a0b0c0d0e0f100000019b796dd602",
        ChatMessage.Reaction(id, T + 3, "\uD83D\uDC4D") to
            "040102030405060708090a0b0c0d0e0f100000019b796dd60304f09f918d",
        ChatMessage.Receipt(ReceiptKind.Delivered, listOf(id, reply)) to
            "0501020102030405060708090a0b0c0d0e0f1011111111111111111111111111111111",
        ChatMessage.Receipt(ReceiptKind.Read, listOf(id)) to "0502010102030405060708090a0b0c0d0e0f10",
        ChatMessage.Typing(true) to "0601",
        // Added with ADR-066 (shared sync, gated by a Caps feature bit rather than a minor version).
        ChatMessage.Shared(byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte())) to "070003aabbcc",
        // Added with ADR-068 (attachments, gated by Caps feature bit 17).
        ChatMessage.Attachment(
            id, T, captureProtected = true, viewOnce = false, replyTo = null, disappearAfterSeconds = 0,
            kind = AttachmentKind.Photo, size = 1234, mediaType = "image/jpeg", contentHash = ByteArray(32) { 0x22 },
            transferKey = ByteArray(32) { 0x33 }, width = 640, height = 480, durationMillis = 0,
            thumbnail = byteArrayOf(0xAA.toByte(), 0xBB.toByte()), caption = "hi", name = "",
        ) to "080102030405060708090a0b0c0d0e0f100000019b796dd6000100000000000100000000000004d20a696d6167652f6a7065" +
            "6722222222222222222222222222222222222222222222222222222222222222223333333333333333333333333333333333" +
            "333333333333333333333333333333028001e0000000000002aabb0002686900",
        ChatMessage.ViewOnceOpened(id, T + 4) to "090102030405060708090a0b0c0d0e0f100000019b796dd604",
        ChatMessage.DisappearTimer(3600, T + 5) to "0a00000e100000019b796dd605",
        // Added with ADR-070 (stickers, gated by Caps feature bit 18).
        ChatMessage.Sticker(
            id, T, captureProtected = true, sensitive = false, replyTo = null, disappearAfterSeconds = 0,
            animated = true, size = 2000, contentHash = ByteArray(32) { 0x44 }, transferKey = ByteArray(32) { 0x55 },
            width = 512, height = 400, frames = 24, durationMillis = 2400, tags = listOf("\u2764\uFE0F", "kiss"),
        ) to "0b0102030405060708090a0b0c0d0e0f100000019b796dd60001000000000002000007d04444444444444444444444444444" +
            "4444444444444444444444444444444444445555555555555555555555555555555555555555555555555555555555555555" +
            "020001900018000009600206e29da4efb88f046b697373",
        // Added with ADR-071 (history mirror checks, gated by Caps feature bit 19).
        ChatMessage.History(byteArrayOf(0x01, 0x02)) to "0c00020102",
        ChatMessage.Restore(byteArrayOf(0x05)) to "0d000105",
        // Added with ADR-087 (together signals, gated by Caps feature bit 26).
        ChatMessage.Together(byteArrayOf(0x02, 0x03)) to "0e00020203",
        // Added with ADR-101 (capture notices, gated by Caps feature bit 28).
        ChatMessage.CaptureNotice(id, T + 6, CaptureKind.Recording) to
            "0f0102030405060708090a0b0c0d0e0f100000019b796dd60602",
        // Added with ADR-104 (buddy backup, gated by Caps feature bit 30).
        ChatMessage.Buddy(byteArrayOf(0x04)) to "10000104",
    )

    @Test
    fun `chat messages match the frozen corpus in both directions`() {
        messages.forEach { (message, hex) ->
            val padded = padded(hex.fromHex())
            assertArrayEquals(message.toString(), padded, (ChatCodec.encode(message) as Outcome.Success).value)
            val decoded = (ChatCodec.decode(padded, ProtocolVersion.MINOR) as Outcome.Success).value
            val back = (decoded as DecodedChat.Message).message
            assertArrayEquals(padded, (ChatCodec.encode(back) as Outcome.Success).value)
        }
    }

    @Test
    fun `fragments match the frozen corpus in both directions`() {
        val whole = ChatFrame.Fragment(first = true, last = true, data = byteArrayOf(0xaa.toByte(), 0xbb.toByte()))
        val middle = ChatFrame.Fragment(first = false, last = false, data = byteArrayOf(0xcc.toByte()))
        listOf(whole to "02030002aabb", middle to "02000001cc").forEach { (fragment, hex) ->
            assertEquals(hex, ChatFrames.encode(fragment).toHex())
            val decoded = (ChatFrames.decode(hex.fromHex(), ProtocolVersion.MINOR) as Outcome.Success).value
            val back = (decoded as DecodedChatFrame.Frame).frame as ChatFrame.Fragment
            assertTrue(back.first == fragment.first && back.last == fragment.last)
            assertArrayEquals(fragment.data, back.data)
        }
    }

    /** PROTOCOL.md 6.2: u16 length, the message, zeros to the smallest bucket that fits (256 here). */
    private fun padded(body: ByteArray): ByteArray = ByteArray(FIRST_BUCKET).also {
        it[0] = (body.size shr 8).toByte()
        it[1] = body.size.toByte()
        body.copyInto(it, 2)
    }

    private fun ByteArray.toHex() = joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private fun String.fromHex() = chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private companion object {
        const val T = 1_767_268_800_000L
        const val FIRST_BUCKET = 256
    }
}
