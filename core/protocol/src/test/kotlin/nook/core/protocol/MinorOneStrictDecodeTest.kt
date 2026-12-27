package nook.core.protocol

import io.kotest.property.PropTestConfig
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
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
import nook.core.protocol.chat.RatchetBundle
import nook.core.protocol.chat.ReceiptKind
import nook.core.protocol.pairing.PairAbortReason
import nook.core.protocol.pairing.PairingEnvelope
import nook.core.protocol.pairing.PairingMessage
import nook.core.protocol.pairing.PairingType
import nook.core.protocol.session.CallMediaState
import nook.core.protocol.session.Capabilities
import nook.core.protocol.session.ControlCodec
import nook.core.protocol.session.ControlMessage
import nook.core.protocol.session.DecodedControl
import nook.core.protocol.shared.ProtocolFeatures
import nook.core.protocol.signaling.ByeReason
import nook.core.protocol.signaling.DecodedSignal
import nook.core.protocol.signaling.FingerprintAlgorithm
import nook.core.protocol.signaling.HelloIntent
import nook.core.protocol.signaling.IceCandidate
import nook.core.protocol.signaling.SessionDescription
import nook.core.protocol.signaling.SignalingBodies
import nook.core.protocol.signaling.SignalingEnvelope
import nook.core.protocol.signaling.SignalingMessage
import nook.core.protocol.signaling.SignalingType
import nook.core.protocol.transfer.AbortReason
import nook.core.protocol.transfer.DecodedTransfer
import nook.core.protocol.transfer.TransferCodec
import nook.core.protocol.transfer.TransferMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ADR-107 (Consequences): raising the minor to 2 makes every deployed minor-1 build treat this build as a newer
 * sender on every channel, which relaxes its strict decoding (unknown flag bits, unknown types and trailing bytes are
 * then ignored instead of ending the session). This suite proves that leniency is never actually used: every chat,
 * chat-frame, transfer, control, signaling and pairing type this build emits, with every flag it can set, passes the
 * strict decoder, that is, decoding as from a sender that is not newer (minor 1). The decoders are the same code a
 * minor-1 build runs (this change touches no encoder or decoder outside Caps), so strict acceptance here is strict
 * acceptance there. Control is decoded exactly as a minor-1 receiver does (ownMinor = 1), Caps included in the form
 * a minor-1 partner is sent.
 */
class MinorOneStrictDecodeTest {
    private val id = MessageId.of(1_767_225_600_000, ByteArray(10) { (it + 1).toByte() })
    private val other = MessageId.of(1_767_225_600_001, ByteArray(10) { (it + 11).toByte() })

    @Test
    fun `every chat message type with every flag passes the strict minor-1 decoder`() {
        val covered = HashSet<Int>()
        chatMessages().forEach { message ->
            covered += chatType(message)
            val decoded = ChatCodec.decode(ChatCodec.encode(message).value(), MINOR_ONE)
            assertEquals("chat type ${chatType(message)}", DecodedChat.Message(message), decoded.value())
        }
        assertEquals("every chat type is covered", (1..CHAT_TYPES).toSet(), covered)
    }

    @Test
    fun `random chat messages pass the strict minor-1 decoder`() = runTest {
        checkAll(PropTestConfig(iterations = 400), ChatGenerators.message) { message ->
            val decoded = ChatCodec.decode(ChatCodec.encode(message).value(), MINOR_ONE)
            assertEquals(DecodedChat.Message(message), decoded.value())
        }
    }

    @Test
    fun `chat frames with every flag pass the strict minor-1 decoder`() {
        val frames = listOf(
            ChatFrame.Bundle(bundle(needSession = true, oneTime = true)),
            ChatFrame.Bundle(bundle(needSession = false, oneTime = false)),
            ChatFrame.Fragment(first = true, last = true, data = byteArrayOf(1, 2, 3)),
            ChatFrame.Fragment(first = true, last = false, data = ByteArray(ChatFrames.MAX_FRAGMENT) { 7 }),
            ChatFrame.Fragment(first = false, last = true, data = byteArrayOf(4)),
        )
        frames.forEach { frame ->
            val decoded = (ChatFrames.decode(ChatFrames.encode(frame), MINOR_ONE).value() as DecodedChatFrame.Frame)
            when (frame) {
                is ChatFrame.Bundle -> assertEquals(frame, decoded.frame)
                is ChatFrame.Fragment -> {
                    val fragment = decoded.frame as ChatFrame.Fragment
                    assertEquals(frame.first to frame.last, fragment.first to fragment.last)
                    assertTrue(frame.data.contentEquals(fragment.data))
                }
            }
        }
    }

    @Test
    fun `every transfer message type with every flag passes the strict minor-1 decoder`() = runTest {
        val messages = listOf(
            TransferMessage.Request(id, TransferCodec.MAX_INDEX),
            TransferMessage.Chunk(id, TransferCodec.MAX_INDEX, true, ByteArray(TransferCodec.MAX_SEALED)),
            TransferMessage.Chunk(id, 0, last = false, sealed = ByteArray(TransferCodec.MIN_SEALED)),
            TransferMessage.Ack(id, 1),
            TransferMessage.Done(id),
        ) + AbortReason.entries.map { TransferMessage.Abort(id, it) }
        val covered = messages.map { transferType(it) }.toSet()
        assertEquals("every transfer type is covered", (1..TRANSFER_TYPES).toSet(), covered)
        messages.forEach { message ->
            val decoded = TransferCodec.decode(TransferCodec.encode(message).value(), MINOR_ONE)
            assertEquals(DecodedTransfer.Message(message), decoded.value())
        }
        checkAll(PropTestConfig(iterations = 200), TransferGenerators.message) { message ->
            val decoded = TransferCodec.decode(TransferCodec.encode(message).value(), MINOR_ONE)
            assertEquals(DecodedTransfer.Message(message), decoded.value())
        }
    }

    @Test
    fun `every control message type a minor-1 partner is sent passes its strict decoder`() {
        val messages = listOf(
            ControlMessage.Ready,
            // The one type that changed: to a minor-1 partner it is the 10-byte short form, bits 32 to 63 masked.
            ControlMessage.Caps(Capabilities(41, ProtocolVersion.MINOR, ProtocolFeatures.BUDDY or (1L shl 40))),
            ControlMessage.Media(CallMediaState(microphoneOn = true, cameraOn = true)),
            ControlMessage.Media(CallMediaState(microphoneOn = false, cameraOn = false)),
            ControlMessage.Ping(Long.MIN_VALUE),
            ControlMessage.Pong(Long.MAX_VALUE),
            ControlMessage.Hangup,
            ControlMessage.Watch(ByteArray(ControlCodec.MAX_WATCH_PAYLOAD) { 3 }),
        )
        val covered = messages.map { controlType(it) }.toSet()
        assertEquals("every control type is covered", (1..CONTROL_TYPES).toSet(), covered)
        messages.forEach { message ->
            // What this build writes for a minor-1 partner, read exactly as a minor-1 build reads a minor-1 sender.
            val bytes = ControlCodec.encode(message, peerMinor = MINOR_ONE)
            val decoded = ControlCodec.decode(bytes, senderMinor = MINOR_ONE, ownMinor = MINOR_ONE).value()
            val expected = if (message is ControlMessage.Caps) {
                assertEquals(ControlCodec.CAPS_SIZE, bytes.size)
                message.copy(message.capabilities.copy(features = message.capabilities.features and U32))
            } else {
                message
            }
            assertEquals(DecodedControl.Message(expected), decoded)
        }
    }

    @Test
    fun `every signaling type with every flag passes the strict minor-1 decoder`() {
        val description = SessionDescription(
            iceRestart = true,
            fingerprintAlgorithm = FingerprintAlgorithm.Sha256,
            fingerprint = WireBytes.of(ByteArray(FingerprintAlgorithm.Sha256.size) { 9 }),
            sdp = "v=0\r\no=- 1 2 IN IP4 0.0.0.0\r\n",
        )
        val candidates = List(SignalingBodies.MAX_CANDIDATES) {
            IceCandidate("0", it, "candidate:$it 1 udp 1 x 9 typ host")
        }
        val messages = HelloIntent.entries.map { SignalingMessage.Hello(it) } +
            listOf(
                SignalingMessage.Offer(description),
                SignalingMessage.Answer(description.copy(iceRestart = false)),
                SignalingMessage.Candidates(candidates),
                SignalingMessage.CandidateEnd,
                SignalingMessage.Nudge,
                SignalingMessage.RoomHello,
            ) + ByeReason.entries.map { SignalingMessage.Bye(it) }
        assertEquals("every signaling type is covered", SignalingType.entries.toSet(), messages.map { it.type }.toSet())
        val nonce = WireBytes.of(ByteArray(SignalingEnvelope.SESSION_NONCE_SIZE) { 5 })
        messages.forEach { message ->
            val body = SignalingBodies.encode(message).value()
            val expected = DecodedSignal.Message(message)
            assertEquals(expected, SignalingBodies.decode(message.type.id, body, MINOR_ONE).value())
            val content = SignalingBodies.encodePlaintext(nonce, 7, message).value()
            assertEquals(expected, SignalingBodies.decodePlaintext(content, MINOR_ONE).value().signal)
        }
    }

    /** Pairing bodies take no minor: their decoder is always strict, and pairing types are all from 1.0. */
    @Test
    fun `every pairing type passes the always-strict pairing decoder`() {
        fun blob(size: Int, fill: Int) = WireBytes.of(ByteArray(size) { fill.toByte() })
        val messages = listOf(
            PairingMessage.PairInit(blob(KEY, 1), blob(KEY, 2), blob(KEY, 3), blob(KEY, 4)),
            PairingMessage.PairResponse(blob(KEY, 5), blob(KEY, 6), blob(SIGNATURE, 7), blob(KEY, 8)),
            PairingMessage.PairConfirm(blob(KEY, 9), blob(SIGNATURE, 10), blob(KEY, 11)),
            PairingMessage.PairVerified(blob(KEY, 12)),
        ) + PairAbortReason.entries.flatMap {
            listOf(PairingMessage.PairAbort(it), PairingMessage.PairAbort(it, blob(KEY, 13)))
        }
        assertEquals("every pairing type is covered", PairingType.entries.toSet(), messages.map { it.type }.toSet())
        messages.forEach { message ->
            assertEquals(message, PairingEnvelope.decodeTyped(PairingEnvelope.encodeTyped(message).value()).value())
        }
    }

    private fun chatMessages(): List<ChatMessage> {
        val hash = ByteArray(ChatCodec.HASH_SIZE) { 1 }
        val key = ByteArray(ChatCodec.TRANSFER_KEY_SIZE) { 2 }
        val attachments = AttachmentKind.entries.map { kind ->
            ChatMessage.Attachment(
                id = id,
                sentAtMillis = Long.MAX_VALUE,
                captureProtected = true,
                viewOnce = true,
                replyTo = other,
                disappearAfterSeconds = ChatCodec.MAX_DISAPPEAR_SECONDS,
                kind = kind,
                size = ChatCodec.MAX_ATTACHMENT_BYTES,
                mediaType = "application/vnd.oasis.opendocument.text",
                contentHash = hash,
                transferKey = key,
                width = 0xFFFF,
                height = 0xFFFF,
                durationMillis = ChatCodec.MAX_DURATION_MILLIS,
                thumbnail = ByteArray(ChatCodec.MAX_THUMBNAIL_BYTES) { 3 },
                caption = "ÄÖ 日本 🎬",
                name = if (kind == AttachmentKind.File) "notes é.pdf" else "",
            )
        }
        val stickers = listOf(true, false).map { animated ->
            ChatMessage.Sticker(
                id = id,
                sentAtMillis = 1,
                captureProtected = true,
                sensitive = true,
                replyTo = other,
                disappearAfterSeconds = 1,
                animated = animated,
                size = if (animated) ChatCodec.MAX_STICKER_BYTES else ChatCodec.MAX_STATIC_STICKER_BYTES,
                contentHash = hash,
                transferKey = key,
                width = ChatCodec.MAX_STICKER_SIDE,
                height = ChatCodec.MAX_STICKER_SIDE,
                frames = if (animated) ChatCodec.MAX_STICKER_FRAMES else 1,
                durationMillis = if (animated) ChatCodec.MAX_STICKER_MILLIS else 0,
                tags = List(ChatCodec.MAX_STICKER_TAGS) { "kiss$it" },
            )
        }
        return listOf(
            ChatMessage.Text(id, Long.MIN_VALUE, true, other, ChatCodec.MAX_DISAPPEAR_SECONDS, "ÄÖ 日本 ❤️"),
            ChatMessage.Text(id, 0, false, null, 0, "x"),
            ChatMessage.Edit(other, 2, "edited"),
            ChatMessage.Delete(other, 3),
            ChatMessage.Reaction(other, 4, "👍🏽"),
            ChatMessage.Reaction(other, 4, ""),
            ChatMessage.Receipt(ReceiptKind.Delivered, List(ChatCodec.MAX_RECEIPT_IDS) { id }),
            ChatMessage.Receipt(ReceiptKind.Read, listOf(other)),
            ChatMessage.Typing(true),
            ChatMessage.Typing(false),
            ChatMessage.Shared(ByteArray(ChatCodec.MAX_SHARED_BYTES) { 4 }),
            ChatMessage.History(ByteArray(ChatCodec.MAX_SHARED_BYTES) { 5 }),
            ChatMessage.Restore(ByteArray(ChatCodec.MAX_RESTORE_BYTES) { 6 }),
            ChatMessage.Together(ByteArray(ChatCodec.MAX_TOGETHER_BYTES) { 7 }),
            ChatMessage.Buddy(ByteArray(ChatCodec.MAX_BUDDY_BYTES) { 8 }),
            ChatMessage.ViewOnceOpened(other, 5),
            ChatMessage.DisappearTimer(ChatCodec.MAX_DISAPPEAR_SECONDS, 6),
        ) + attachments + stickers + CaptureKind.entries.map { ChatMessage.CaptureNotice(id, 7, it) }
    }

    private fun bundle(needSession: Boolean, oneTime: Boolean): RatchetBundle {
        fun blob(size: Int, fill: Int) = WireBytes.of(ByteArray(size) { fill.toByte() })
        return RatchetBundle(
            needSession = needSession,
            registrationId = RatchetBundle.MAX_REGISTRATION_ID,
            identityKey = blob(RatchetBundle.EC_KEY_SIZE, 1),
            signedPreKeyId = RatchetBundle.MAX_PRE_KEY_ID,
            signedPreKey = blob(RatchetBundle.EC_KEY_SIZE, 2),
            signedPreKeySignature = blob(RatchetBundle.SIGNATURE_SIZE, 3),
            kyberPreKeyId = 0,
            kyberPreKey = blob(RatchetBundle.KYBER_KEY_SIZE, 4),
            kyberPreKeySignature = blob(RatchetBundle.SIGNATURE_SIZE, 5),
            oneTimePreKeyId = if (oneTime) 1 else null,
            oneTimePreKey = if (oneTime) blob(RatchetBundle.EC_KEY_SIZE, 6) else null,
        )
    }

    /** The wire type of each chat message; exhaustive, so a new type fails to compile until it is covered here. */
    private fun chatType(message: ChatMessage): Int = when (message) {
        is ChatMessage.Text -> 1
        is ChatMessage.Edit -> 2
        is ChatMessage.Delete -> 3
        is ChatMessage.Reaction -> 4
        is ChatMessage.Receipt -> 5
        is ChatMessage.Typing -> 6
        is ChatMessage.Shared -> 7
        is ChatMessage.Attachment -> 8
        is ChatMessage.ViewOnceOpened -> 9
        is ChatMessage.DisappearTimer -> 10
        is ChatMessage.Sticker -> 11
        is ChatMessage.History -> 12
        is ChatMessage.Restore -> 13
        is ChatMessage.Together -> 14
        is ChatMessage.CaptureNotice -> 15
        is ChatMessage.Buddy -> 16
    }

    private fun transferType(message: TransferMessage): Int = when (message) {
        is TransferMessage.Request -> 1
        is TransferMessage.Chunk -> 2
        is TransferMessage.Ack -> 3
        is TransferMessage.Done -> 4
        is TransferMessage.Abort -> 5
    }

    private fun controlType(message: ControlMessage): Int = when (message) {
        ControlMessage.Ready -> 1
        is ControlMessage.Caps -> 2
        is ControlMessage.Media -> 3
        is ControlMessage.Ping -> 4
        is ControlMessage.Pong -> 5
        ControlMessage.Hangup -> 6
        is ControlMessage.Watch -> 7
    }

    private fun <T> Outcome<T>.value(): T = (this as? Outcome.Success)?.value ?: throw AssertionError("$this")

    private companion object {
        /** A sender that is not newer than this build: the strict path, exactly what a minor-1 build applies. */
        const val MINOR_ONE = 1
        const val CHAT_TYPES = 16
        const val TRANSFER_TYPES = 5
        const val CONTROL_TYPES = 7
        const val KEY = 32
        const val SIGNATURE = 64
        const val U32 = 0xFFFF_FFFFL
    }
}
