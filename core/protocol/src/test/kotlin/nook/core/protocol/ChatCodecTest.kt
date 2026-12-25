package nook.core.protocol

import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.Codepoint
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
import io.kotest.property.arbitrary.orNull
import io.kotest.property.arbitrary.printableAscii
import io.kotest.property.arbitrary.string
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.protocol.chat.AttachmentKind
import nook.core.protocol.chat.CaptureKind
import nook.core.protocol.chat.ChatCodec
import nook.core.protocol.chat.ChatEnvelope
import nook.core.protocol.chat.ChatFrame
import nook.core.protocol.chat.ChatFrames
import nook.core.protocol.chat.ChatMessage
import nook.core.protocol.chat.ChatReassembler
import nook.core.protocol.chat.DecodedChat
import nook.core.protocol.chat.DecodedChatFrame
import nook.core.protocol.chat.EnvelopeKind
import nook.core.protocol.chat.MessageId
import nook.core.protocol.chat.RatchetBundle
import nook.core.protocol.chat.ReceiptKind
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Chat wire (PROTOCOL.md section 6): round trips, strict bounds, identifiers, fragmentation and padding. */
class ChatCodecTest {
    @Test
    fun `chat messages round trip and pad to a bucket`() = runTest {
        checkAll(PropTestConfig(iterations = 400), ChatGenerators.message) { message ->
            val padded = ChatCodec.encode(message).value()
            assertTrue(ChatCodec.BUCKETS.isBucket(padded.size))
            val decoded = ChatCodec.decode(padded, ProtocolVersion.MINOR).value()
            assertEquals(DecodedChat.Message(message), decoded)
        }
    }

    @Test
    fun `bundles and fragments round trip`() = runTest {
        checkAll(PropTestConfig(iterations = 100), ChatGenerators.bundle) { bundle ->
            val bytes = ChatFrames.encode(ChatFrame.Bundle(bundle))
            assertTrue(bytes.size <= ChatFrames.MAX_PLAINTEXT)
            assertEquals(DecodedChatFrame.Frame(ChatFrame.Bundle(bundle)), ChatFrames.decode(bytes, 0).value())
        }
        checkAll(PropTestConfig(iterations = 100), Arb.int(1..ChatEnvelope.MAX_SIZE)) { size ->
            val envelope = ByteArray(size) { (it * 31).toByte() }
            val reassembler = ChatReassembler()
            var joined: ByteArray? = null
            ChatFrames.fragments(envelope).forEach { fragment ->
                val encoded = ChatFrames.encode(fragment)
                assertTrue(encoded.size <= ChatFrames.MAX_PLAINTEXT)
                val decoded = (ChatFrames.decode(encoded, 0).value() as DecodedChatFrame.Frame).frame
                joined = reassembler.accept(decoded as ChatFrame.Fragment).value()
            }
            assertArrayEquals(envelope, joined)
        }
    }

    @Test
    fun `an envelope over the bound is refused before it is kept`() {
        val reassembler = ChatReassembler()
        var result: Outcome<ByteArray?> = Outcome.Success(null)
        repeat(ChatEnvelope.MAX_SIZE / ChatFrames.MAX_FRAGMENT + 1) { index ->
            result = reassembler.accept(ChatFrame.Fragment(index == 0, false, ByteArray(ChatFrames.MAX_FRAGMENT)))
        }
        assertEquals(ErrorCode.PROTOCOL_OVERSIZE, result.code())
        // The reassembler starts clean afterwards.
        assertArrayEquals(byteArrayOf(7), reassembler.accept(ChatFrame.Fragment(true, true, byteArrayOf(7))).value())
    }

    @Test
    fun `fragments of two envelopes are never spliced together`() {
        val reassembler = ChatReassembler()
        // A continuation with no envelope open is refused.
        assertEquals(
            ErrorCode.PROTOCOL_INVALID_FIELD,
            reassembler.accept(ChatFrame.Fragment(false, true, byteArrayOf(1))).code(),
        )
        // A new start while one is open is refused, and the partial envelope is dropped.
        assertEquals(null, reassembler.accept(ChatFrame.Fragment(true, false, byteArrayOf(1))).value())
        assertEquals(
            ErrorCode.PROTOCOL_INVALID_FIELD,
            reassembler.accept(ChatFrame.Fragment(true, true, byteArrayOf(2))).code(),
        )
        assertArrayEquals(byteArrayOf(3), reassembler.accept(ChatFrame.Fragment(true, true, byteArrayOf(3))).value())
        // Flags round-trip; an undefined bit from the same minor is refused.
        val both = ChatFrames.encode(ChatFrame.Fragment(true, true, byteArrayOf(9)))
        val decoded = (ChatFrames.decode(both, 0).value() as DecodedChatFrame.Frame).frame as ChatFrame.Fragment
        assertTrue(decoded.first && decoded.last)
        both[1] = 4
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, ChatFrames.decode(both, ProtocolVersion.MINOR).code())
    }

    @Test
    fun `identifiers sort by time then bytes and have one text form`() {
        val zero = MessageId.of(0, ByteArray(10))
        assertEquals("00000000000000000000000000", zero.text)
        val max = MessageId.fromBytes(ByteArray(16) { -1 })!!
        assertEquals("7ZZZZZZZZZZZZZZZZZZZZZZZZZ", max.text)
        assertNull(MessageId.parse("80000000000000000000000000")) // 130 bits: the first character carries 3.
        assertNull(MessageId.parse("0000000000000000000000000o")) // Lowercase is not the canonical form.
        assertNull(MessageId.parse("0000000000000000000000000I")) // Not in the alphabet.
        assertNull(MessageId.parse("000"))
        val random = kotlin.random.Random(7)
        val ids = List(500) { MessageId.of(random.nextLong(0, 1L shl 48), random.nextBytes(10)) }
        ids.forEach { assertEquals(it, MessageId.parse(it.text)) }
        assertEquals(ids.sorted().map { it.text }, ids.map { it.text }.sorted())
        val early = MessageId.of(1_000, ByteArray(10) { -1 })
        val late = MessageId.of(1_001, ByteArray(10))
        assertTrue(early < late)
        assertEquals(1_001L, late.timeMillis)
    }

    @Test
    fun `successor is strictly greater and overflows to null`() {
        val id = MessageId.of(5, ByteArray(10) { if (it == 9) -1 else 0 })
        val next = MessageId.successor(id)!!
        assertTrue(next > id)
        assertEquals(5L, next.timeMillis)
        assertNull(MessageId.successor(MessageId.of(5, ByteArray(10) { -1 })))
    }

    @Test
    fun `bounds are enforced on encode and decode`() {
        val id = MessageId.of(1, ByteArray(10))
        val long = "a".repeat(ChatCodec.MAX_TEXT_BYTES + 1)
        assertEquals(
            ErrorCode.PROTOCOL_OVERSIZE,
            ChatCodec.encode(ChatMessage.Text(id, 0, false, null, 0, long)).code(),
        )
        assertEquals(
            ErrorCode.PROTOCOL_INVALID_FIELD,
            ChatCodec.encode(ChatMessage.Text(id, 0, false, null, 0, "")).code(),
        )
        assertEquals(
            ErrorCode.PROTOCOL_INVALID_FIELD,
            ChatCodec.encode(ChatMessage.Text(id, 0, false, null, -1, "x")).code(),
        )
        assertEquals(
            ErrorCode.PROTOCOL_INVALID_FIELD,
            ChatCodec.encode(ChatMessage.Receipt(ReceiptKind.Read, listOf(id, id))).code(),
        )
        assertEquals(
            ErrorCode.PROTOCOL_INVALID_FIELD,
            ChatCodec.encode(ChatMessage.Receipt(ReceiptKind.Delivered, List(65) { id })).code(),
        )
        assertEquals(
            ErrorCode.PROTOCOL_OVERSIZE,
            ChatCodec.encode(ChatMessage.Reaction(id, 0, "x".repeat(ChatCodec.MAX_EMOJI_BYTES + 1))).code(),
        )
        // A body with the largest text still fits the largest bucket.
        val largest = ChatMessage.Text(id, 0, true, id, ChatCodec.MAX_DISAPPEAR_SECONDS, "é".repeat(4096))
        assertEquals(DecodedChat.Message(largest), ChatCodec.decode(ChatCodec.encode(largest).value(), 1).value())
    }

    @Test
    fun `attachment bounds are enforced on encode and decode`() {
        val id = MessageId.of(1, ByteArray(10))
        val good = photo(id)
        assertEquals(DecodedChat.Message(good), ChatCodec.decode(ChatCodec.encode(good).value(), 1).value())
        val invalid = listOf(
            photo(id, viewOnce = true, captureProtected = false),
            photo(id, mediaType = "image"),
            photo(id, mediaType = "Image/JPEG"),
            photo(id, mediaType = "image/jpeg/x"),
            photo(id, mediaType = "image/jp eg"),
            photo(id, name = "a.jpg"), // Only files carry a name.
            photo(id, kind = AttachmentKind.File, name = "../etc/passwd"),
            photo(id, kind = AttachmentKind.File, name = "a\u0000b"),
            photo(id, hash = ByteArray(31)),
            photo(id, key = ByteArray(33)),
            photo(id, width = 0x10000),
            photo(id, duration = ChatCodec.MAX_DURATION_MILLIS + 1),
        )
        invalid.forEach { assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, ChatCodec.encode(it).code()) }
        val oversize = listOf(
            photo(id, size = 0),
            photo(id, size = ChatCodec.MAX_ATTACHMENT_BYTES + 1),
            photo(id, thumbnail = ByteArray(ChatCodec.MAX_THUMBNAIL_BYTES + 1)),
            photo(id, caption = "c".repeat(ChatCodec.MAX_CAPTION_BYTES + 1)),
            photo(id, kind = AttachmentKind.File, name = "n".repeat(ChatCodec.MAX_NAME_BYTES + 1)),
        )
        oversize.forEach { assertEquals(ErrorCode.PROTOCOL_OVERSIZE, ChatCodec.encode(it).code()) }
        // The largest attachment message still fits the largest bucket.
        val largest = photo(
            id,
            kind = AttachmentKind.File,
            thumbnail = ByteArray(ChatCodec.MAX_THUMBNAIL_BYTES),
            caption = "é".repeat(ChatCodec.MAX_CAPTION_BYTES / 2),
            name = "é".repeat(ChatCodec.MAX_NAME_BYTES / 2),
        )
        assertEquals(DecodedChat.Message(largest), ChatCodec.decode(ChatCodec.encode(largest).value(), 1).value())
        // Decoding re-checks what encoding checks: a view-once flag without capture protection is refused.
        val bytes = ChatCodec.encode(good).value()
        bytes[2 + 1 + MessageId.SIZE + Long.SIZE_BYTES] = 2 // After the u16 padding length and the type.
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, ChatCodec.decode(bytes, ProtocolVersion.MINOR).code())
        val timer = ChatMessage.DisappearTimer(ChatCodec.MAX_DISAPPEAR_SECONDS + 1, 0)
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, ChatCodec.encode(timer).code())
    }

    @Test
    fun `sticker bounds are enforced on encode and decode`() {
        val id = MessageId.of(1, ByteArray(10))
        val good = sticker(id, animated = true, frames = 120, duration = 6_000, tags = listOf("❤️", "kiss", "x"))
        assertEquals(DecodedChat.Message(good), ChatCodec.decode(ChatCodec.encode(good).value(), 1).value())
        val invalid = listOf(
            sticker(id, sensitive = true, captureProtected = false),
            sticker(id, width = 0),
            sticker(id, width = ChatCodec.MAX_STICKER_SIDE + 1),
            sticker(id, frames = 2), // A static sticker is one frame.
            sticker(id, duration = 100),
            sticker(id, animated = true, frames = 0, duration = 100),
            sticker(id, animated = true, frames = ChatCodec.MAX_STICKER_FRAMES + 1, duration = 100),
            sticker(id, animated = true, frames = 2, duration = ChatCodec.MAX_STICKER_MILLIS + 1),
            sticker(id, tags = listOf("a", "b", "c", "d")),
            sticker(id, tags = listOf("")),
            sticker(id, tags = listOf("a\u0000")),
            sticker(id, hash = ByteArray(31)),
        )
        invalid.forEach { assertEquals(it.toString(), ErrorCode.PROTOCOL_INVALID_FIELD, ChatCodec.encode(it).code()) }
        val oversize = listOf(
            sticker(id, size = ChatCodec.MAX_STATIC_STICKER_BYTES + 1),
            sticker(id, animated = true, frames = 2, duration = 100, size = ChatCodec.MAX_STICKER_BYTES + 1),
            sticker(id, size = 0),
            sticker(id, tags = listOf("x".repeat(ChatCodec.MAX_STICKER_TAG_BYTES + 1))),
        )
        oversize.forEach { assertEquals(it.toString(), ErrorCode.PROTOCOL_OVERSIZE, ChatCodec.encode(it).code()) }
        // The decoder checks the same: a sensitive flag without capture protection is refused.
        val bytes = ChatCodec.encode(sticker(id)).value()
        bytes[2 + 1 + MessageId.SIZE + Long.SIZE_BYTES] = 2
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, ChatCodec.decode(bytes, ProtocolVersion.MINOR).code())
        assertTrue("kiss" !in sticker(id, tags = listOf("kiss")).toString())
    }

    @Suppress("LongParameterList")
    private fun sticker(
        id: MessageId,
        animated: Boolean = false,
        sensitive: Boolean = false,
        captureProtected: Boolean = true,
        size: Int = 1000,
        hash: ByteArray = ByteArray(ChatCodec.HASH_SIZE),
        width: Int = 512,
        frames: Int = 1,
        duration: Int = 0,
        tags: List<String> = emptyList(),
    ) = ChatMessage.Sticker(
        id, 0, captureProtected, sensitive, null, 0, animated, size, hash, ByteArray(ChatCodec.TRANSFER_KEY_SIZE),
        width, 400, frames, duration, tags,
    )

    @Suppress("LongParameterList")
    private fun photo(
        id: MessageId,
        kind: AttachmentKind = AttachmentKind.Photo,
        viewOnce: Boolean = false,
        captureProtected: Boolean = true,
        size: Long = 10,
        mediaType: String = "image/jpeg",
        hash: ByteArray = ByteArray(ChatCodec.HASH_SIZE),
        key: ByteArray = ByteArray(ChatCodec.TRANSFER_KEY_SIZE),
        width: Int = 1,
        duration: Long = 0,
        thumbnail: ByteArray = ByteArray(0),
        caption: String = "",
        name: String = "",
    ) = ChatMessage.Attachment(
        id, 0, captureProtected, viewOnce, null, 0, kind, size, mediaType, hash, key, width, 1, duration, thumbnail,
        caption, name,
    )

    @Test
    fun `unknown types and bits are refused from the same minor and ignored from a newer one`() {
        val unknown = ChatCodec.BUCKETS.pad(byteArrayOf(99, 1, 2)).value()
        assertEquals(ErrorCode.PROTOCOL_UNKNOWN_TYPE, ChatCodec.decode(unknown, ProtocolVersion.MINOR).code())
        assertEquals(DecodedChat.IgnoredUnknown(99), ChatCodec.decode(unknown, ProtocolVersion.MINOR + 1).value())
        val typing = ChatCodec.BUCKETS.pad(byteArrayOf(6, 1, 0)).value() // A trailing byte.
        assertEquals(ErrorCode.PROTOCOL_TRAILING_BYTES, ChatCodec.decode(typing, ProtocolVersion.MINOR).code())
        assertEquals(
            DecodedChat.Message(ChatMessage.Typing(true)),
            ChatCodec.decode(typing, ProtocolVersion.MINOR + 1).value(),
        )
        val fragment = byteArrayOf(2, 7, 0, 1, 9) // Flag bit 2 is not defined.
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, ChatFrames.decode(fragment, ProtocolVersion.MINOR).code())
        assertEquals(ErrorCode.PROTOCOL_UNKNOWN_TYPE, ChatFrames.decode(byteArrayOf(9), ProtocolVersion.MINOR).code())
        assertEquals(
            ErrorCode.PROTOCOL_OVERSIZE,
            ChatFrames.decode(ByteArray(ChatFrames.MAX_PLAINTEXT + 1), ProtocolVersion.MINOR).code(),
        )
    }

    @Test
    fun `padding must be zero and a bucket size`() {
        val padded = ChatCodec.encode(ChatMessage.Typing(false)).value()
        padded[padded.size - 1] = 1
        assertTrue(ChatCodec.decode(padded, ProtocolVersion.MINOR) is Outcome.Failure)
        assertTrue(ChatCodec.decode(ByteArray(300), ProtocolVersion.MINOR) is Outcome.Failure)
    }

    @Test
    fun `envelopes keep their kind and refuse bad sizes`() {
        val envelope = ChatEnvelope(EnvelopeKind.PreKey, byteArrayOf(1, 2, 3))
        val decoded = ChatEnvelope.decode(envelope.encode()).value()
        assertEquals(EnvelopeKind.PreKey, decoded.kind)
        assertArrayEquals(byteArrayOf(1, 2, 3), decoded.ciphertext)
        assertEquals(ErrorCode.PROTOCOL_TRUNCATED, ChatEnvelope.decode(byteArrayOf(1)).code())
        assertEquals(ErrorCode.PROTOCOL_UNKNOWN_TYPE, ChatEnvelope.decode(byteArrayOf(3, 0)).code())
        assertEquals(ErrorCode.PROTOCOL_OVERSIZE, ChatEnvelope.decode(ByteArray(ChatEnvelope.MAX_SIZE + 1)).code())
    }

    private fun <T> Outcome<T>.value(): T = (this as Outcome.Success).value

    private fun Outcome<*>.code(): ErrorCode = (this as Outcome.Failure).error.code

    @Test
    fun `content never appears in toString`() {
        val id = MessageId.of(1, ByteArray(10))
        val secret = "meet me at nine"
        listOf(
            ChatMessage.Text(id, 0, false, null, 0, secret),
            ChatMessage.Edit(id, 0, secret),
            ChatMessage.Reaction(id, 0, secret),
            photo(id, kind = AttachmentKind.File, caption = secret, name = secret),
        ).forEach { assertTrue(secret !in it.toString()) }
    }
}

/** Generators for chat values, including multi-byte text. */
object ChatGenerators {
    private val text = Arb.choice(
        Arb.string(1..200, Codepoint.printableAscii()),
        Arb.constant("ÄÖ 日本 🎬 ❤️"),
        Arb.constant("x".repeat(ChatCodec.MAX_TEXT_BYTES)),
    )
    private val emoji = Arb.choice(Arb.constant(""), Arb.constant("❤️"), Arb.constant("😂"), Arb.constant("👍🏽"))

    val id: Arb<MessageId> = arbitrary { rs ->
        MessageId.of(rs.random.nextLong(0, 1L shl 48), rs.random.nextBytes(10))
    }

    val message: Arb<ChatMessage> = Arb.choice(
        arbitrary {
            ChatMessage.Text(
                id.bind(),
                Arb.long().bind(),
                Arb.boolean().bind(),
                id.orNull().bind(),
                Arb.int(0..ChatCodec.MAX_DISAPPEAR_SECONDS).bind(),
                text.bind(),
            )
        },
        arbitrary { ChatMessage.Edit(id.bind(), Arb.long().bind(), text.bind()) },
        arbitrary { ChatMessage.Delete(id.bind(), Arb.long().bind()) },
        arbitrary { ChatMessage.Reaction(id.bind(), Arb.long().bind(), emoji.bind()) },
        arbitrary { ChatMessage.Receipt(ReceiptKind.Delivered, Arb.list(id, 1..ChatCodec.MAX_RECEIPT_IDS).bind()) },
        id.map { ChatMessage.Receipt(ReceiptKind.Read, listOf(it)) },
        Arb.boolean().map { ChatMessage.Typing(it) },
        Arb.byteArray(Arb.int(1..ChatCodec.MAX_SHARED_BYTES), Arb.byte()).map { ChatMessage.Shared(it) },
        Arb.byteArray(Arb.int(1..ChatCodec.MAX_SHARED_BYTES), Arb.byte()).map { ChatMessage.History(it) },
        Arb.byteArray(Arb.int(1..ChatCodec.MAX_RESTORE_BYTES), Arb.byte()).map { ChatMessage.Restore(it) },
        Arb.byteArray(Arb.int(1..ChatCodec.MAX_TOGETHER_BYTES), Arb.byte()).map { ChatMessage.Together(it) },
        Arb.byteArray(Arb.int(1..ChatCodec.MAX_BUDDY_BYTES), Arb.byte()).map { ChatMessage.Buddy(it) },
        arbitrary { attachment.bind() },
        arbitrary { sticker.bind() },
        arbitrary { ChatMessage.ViewOnceOpened(id.bind(), Arb.long().bind()) },
        arbitrary { ChatMessage.DisappearTimer(Arb.int(0..ChatCodec.MAX_DISAPPEAR_SECONDS).bind(), Arb.long().bind()) },
        arbitrary { ChatMessage.CaptureNotice(id.bind(), Arb.long().bind(), Arb.enum<CaptureKind>().bind()) },
    )

    private val fileNames = Arb.choice(Arb.constant(""), Arb.constant("notes é.pdf"))

    private val mediaType = Arb.choice(
        Arb.constant("image/jpeg"),
        Arb.constant("video/mp4"),
        Arb.constant("audio/mp4"),
        Arb.constant("application/vnd.oasis.opendocument.text"),
    )

    val attachment: Arb<ChatMessage.Attachment> = arbitrary {
        val kind = Arb.enum<AttachmentKind>().bind()
        val viewOnce = Arb.boolean().bind()
        ChatMessage.Attachment(
            id = id.bind(),
            sentAtMillis = Arb.long().bind(),
            captureProtected = viewOnce || Arb.boolean().bind(),
            viewOnce = viewOnce,
            replyTo = id.orNull().bind(),
            disappearAfterSeconds = Arb.int(0..ChatCodec.MAX_DISAPPEAR_SECONDS).bind(),
            kind = kind,
            size = Arb.long(1..ChatCodec.MAX_ATTACHMENT_BYTES).bind(),
            mediaType = mediaType.bind(),
            contentHash = Arb.byteArray(Arb.constant(ChatCodec.HASH_SIZE), Arb.byte()).bind(),
            transferKey = Arb.byteArray(Arb.constant(ChatCodec.TRANSFER_KEY_SIZE), Arb.byte()).bind(),
            width = Arb.int(0..0xFFFF).bind(),
            height = Arb.int(0..0xFFFF).bind(),
            durationMillis = Arb.long(0..ChatCodec.MAX_DURATION_MILLIS).bind(),
            thumbnail = Arb.byteArray(Arb.int(0..ChatCodec.MAX_THUMBNAIL_BYTES), Arb.byte()).bind(),
            caption = Arb.choice(Arb.constant(""), text.map { it.take(200) }).bind(),
            name = if (kind == AttachmentKind.File) fileNames.bind() else "",
        )
    }

    private val tag = Arb.choice(Arb.constant("❤️"), Arb.constant("kiss"), Arb.constant("é".repeat(16)))
    private val tags = Arb.list(tag, 0..3)

    val sticker: Arb<ChatMessage.Sticker> = arbitrary {
        val animated = Arb.boolean().bind()
        val sensitive = Arb.boolean().bind()
        ChatMessage.Sticker(
            id = id.bind(),
            sentAtMillis = Arb.long().bind(),
            captureProtected = sensitive || Arb.boolean().bind(),
            sensitive = sensitive,
            replyTo = id.orNull().bind(),
            disappearAfterSeconds = Arb.int(0..ChatCodec.MAX_DISAPPEAR_SECONDS).bind(),
            animated = animated,
            size = Arb.int(1..if (animated) ChatCodec.MAX_STICKER_BYTES else ChatCodec.MAX_STATIC_STICKER_BYTES).bind(),
            contentHash = Arb.byteArray(Arb.constant(ChatCodec.HASH_SIZE), Arb.byte()).bind(),
            transferKey = Arb.byteArray(Arb.constant(ChatCodec.TRANSFER_KEY_SIZE), Arb.byte()).bind(),
            width = Arb.int(1..ChatCodec.MAX_STICKER_SIDE).bind(),
            height = Arb.int(1..ChatCodec.MAX_STICKER_SIDE).bind(),
            frames = if (animated) Arb.int(1..ChatCodec.MAX_STICKER_FRAMES).bind() else 1,
            durationMillis = if (animated) Arb.int(1..ChatCodec.MAX_STICKER_MILLIS).bind() else 0,
            tags = tags.bind(),
        )
    }

    private fun blob(size: Int) = Arb.byteArray(Arb.constant(size), Arb.byte()).map { WireBytes.of(it) }

    val bundle: Arb<RatchetBundle> = arbitrary {
        val oneTime = Arb.boolean().bind()
        RatchetBundle(
            needSession = Arb.boolean().bind(),
            registrationId = Arb.int(1..RatchetBundle.MAX_REGISTRATION_ID).bind(),
            identityKey = blob(RatchetBundle.EC_KEY_SIZE).bind(),
            signedPreKeyId = Arb.int(0..RatchetBundle.MAX_PRE_KEY_ID).bind(),
            signedPreKey = blob(RatchetBundle.EC_KEY_SIZE).bind(),
            signedPreKeySignature = blob(RatchetBundle.SIGNATURE_SIZE).bind(),
            kyberPreKeyId = Arb.int(0..RatchetBundle.MAX_PRE_KEY_ID).bind(),
            kyberPreKey = blob(RatchetBundle.KYBER_KEY_SIZE).bind(),
            kyberPreKeySignature = blob(RatchetBundle.SIGNATURE_SIZE).bind(),
            oneTimePreKeyId = if (oneTime) Arb.int(0..RatchetBundle.MAX_PRE_KEY_ID).bind() else null,
            oneTimePreKey = if (oneTime) blob(RatchetBundle.EC_KEY_SIZE).bind() else null,
        )
    }

    @Suppress("unused")
    private val kinds = Arb.enum<ReceiptKind>()
}
