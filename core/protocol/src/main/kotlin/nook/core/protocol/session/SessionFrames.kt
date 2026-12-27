package nook.core.protocol.session

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.ProtocolVersion
import nook.core.protocol.WireBytes
import nook.core.protocol.wire.WireException
import nook.core.protocol.wire.WireReader
import nook.core.protocol.wire.WireWriter
import nook.core.protocol.wire.parseWire

/** Maximum whole-frame sizes (PROTOCOL.md section 4): portable SCTP message sizes, no fragmentation. */
private const val SMALL_FRAME = 4 * 1024
private const val BULK_FRAME = 16 * 1024

/**
 * The peer session's data channels (ARCHITECTURE.md section 5.1, PROTOCOL.md section 4). The id is part of every
 * frame's authenticated data and of the channel key, so a frame can never be moved to another channel. [maxFrame]
 * bounds a whole frame (header included): 4 KiB for control, chat, overlay and location, 16 KiB for bulk channels.
 */
enum class SessionChannel(
    val id: Int,
    val label: String,
    val maxFrame: Int,
    val ordered: Boolean,
    val reliable: Boolean,
) {
    Control(0, "control", SMALL_FRAME, ordered = true, reliable = true),
    Chat(1, "chat", SMALL_FRAME, ordered = true, reliable = true),
    Transfer(2, "transfer", BULK_FRAME, ordered = true, reliable = true),

    // Ordered since M8 (ADR-076): a reordering deeper than the 64-frame replay window would fail a valid stream.
    Stream(3, "stream", BULK_FRAME, ordered = true, reliable = true),
    Overlay(4, "overlay", SMALL_FRAME, ordered = false, reliable = false),
    Location(5, "location", SMALL_FRAME, ordered = true, reliable = false),
    History(6, "history", BULK_FRAME, ordered = true, reliable = true),
    ;

    companion object {
        private val byLabel = entries.associateBy { it.label }
        private val byId = entries.associateBy { it.id }

        fun fromLabel(label: String): SessionChannel? = byLabel[label]

        fun fromId(id: Int): SessionChannel? = byId[id]
    }
}

/**
 * Frame kind in the low nibble of the first byte: handshake frames are authenticated by their content, the rest
 * sealed.
 */
enum class FrameKind(val id: Int) { Handshake(0), Sealed(1) }

/**
 * One data-channel frame (PROTOCOL.md section 4): version and kind (one byte: version in the high nibble), flags
 * (one byte, zero in version 1), a 64-bit counter, a u16 body length and the body. The 12-byte header is the sealed
 * body's associated data together with the channel id.
 */
class ChannelFrame(val kind: FrameKind, val counter: Long, val body: WireBytes) {
    override fun toString(): String = "ChannelFrame($kind, counter=$counter, ${body.size} bytes)"
}

object ChannelFrames {
    const val VERSION = 1
    const val HEADER_SIZE = 12
    private const val NIBBLE = 4
    private const val LOW_NIBBLE = 0x0F

    /** The header bytes for [kind] and [counter] with a body of [bodySize]: the AEAD's associated data. */
    fun header(kind: FrameKind, counter: Long, bodySize: Int): ByteArray =
        WireWriter(HEADER_SIZE)
            .u8((VERSION shl NIBBLE) or kind.id)
            .u8(0)
            .i64(counter)
            .u16(bodySize)
            .toByteArray()

    fun encode(channel: SessionChannel, kind: FrameKind, counter: Long, body: ByteArray): Outcome<ByteArray> {
        if (counter < 0) return failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        if (HEADER_SIZE + body.size > channel.maxFrame) return failure(ErrorCode.PROTOCOL_OVERSIZE)
        return Outcome.Success(header(kind, counter, body.size) + body)
    }

    /** Total: any input gives a frame or a Protocol-family error. O(n) in the frame size, which is bounded first. */
    fun decode(channel: SessionChannel, bytes: ByteArray): Outcome<ChannelFrame> {
        if (bytes.size > channel.maxFrame) return failure(ErrorCode.PROTOCOL_OVERSIZE)
        return parseWire(bytes) { reader ->
            val first = reader.u8()
            if (first ushr NIBBLE != VERSION) throw versionError()
            val kind = FrameKind.entries.firstOrNull { it.id == first and LOW_NIBBLE } ?: throw typeError()
            val flags = reader.u8()
            val counter = reader.i64()
            if (flags != 0 || counter < 0) throw fieldError()
            val length = reader.u16()
            ChannelFrame(kind, counter, WireBytes.adopt(reader.bytes(length, 0, channel.maxFrame - HEADER_SIZE)))
        }
    }
}

/** Application handshake messages (PROTOCOL.md section 3.1), carried in Handshake frames on the control channel. */
sealed interface HandshakeMessage {
    val type: Int

    /**
     * Initiator → responder: its handshake version, X25519 ephemeral key, nonce and ML-KEM-768 encapsulation key
     * (ADR-062).
     */
    class Init(
        val major: Int,
        val minor: Int,
        val ephemeralKey: WireBytes,
        val nonce: WireBytes,
        val kemKey: WireBytes,
    ) : HandshakeMessage {
        override val type = TYPE_INIT

        init {
            // Fixed sizes are an invariant of the type (protocol review L3): a wrong one is a programming error here,
            // never a wire encoding; decode reads exactly these sizes.
            require(ephemeralKey.size == HandshakeCodec.KEY_SIZE) { "Invariant: ephemeral key size" }
            require(nonce.size == HandshakeCodec.NONCE_SIZE) { "Invariant: nonce size" }
            require(kemKey.size == HandshakeCodec.KEM_KEY_SIZE) { "Invariant: ML-KEM encapsulation key size" }
        }

        override fun toString() = "Init(v$major.$minor, redacted)"
    }

    /**
     * Responder → initiator: its handshake version, X25519 ephemeral key and nonce, the ML-KEM-768 ciphertext for the
     * initiator's key, and its signature over TH.
     */
    class Response(
        val major: Int,
        val minor: Int,
        val ephemeralKey: WireBytes,
        val nonce: WireBytes,
        val kemCiphertext: WireBytes,
        val signature: WireBytes,
    ) : HandshakeMessage {
        override val type = TYPE_RESPONSE

        init {
            require(ephemeralKey.size == HandshakeCodec.KEY_SIZE) { "Invariant: ephemeral key size" }
            require(nonce.size == HandshakeCodec.NONCE_SIZE) { "Invariant: nonce size" }
            require(kemCiphertext.size == HandshakeCodec.KEM_CIPHERTEXT_SIZE) { "Invariant: ML-KEM ciphertext size" }
            require(signature.size == HandshakeCodec.SIGNATURE_SIZE) { "Invariant: signature size" }
        }

        override fun toString() = "Response(v$major.$minor, redacted)"
    }

    /** Initiator → responder: its signature over TH2. */
    class Finish(val signature: WireBytes) : HandshakeMessage {
        override val type = TYPE_FINISH
        override fun toString() = "Finish(redacted)"
    }

    companion object {
        const val TYPE_INIT = 1
        const val TYPE_RESPONSE = 2
        const val TYPE_FINISH = 3
    }
}

object HandshakeCodec {
    /**
     * The handshake's own major version, separate from [ProtocolVersion.MAJOR] so pairing and signaling stay
     * compatible: 2 is the hybrid post-quantum handshake (ADR-062). A phone that speaks 1 is told to update, and no
     * phone ever falls back to 1, so the post-quantum half cannot be stripped by a downgrade.
     */
    const val MAJOR = 2
    const val KEY_SIZE = 32
    const val NONCE_SIZE = 32
    const val SIGNATURE_SIZE = 64

    /** ML-KEM-768 sizes (FIPS 203 table 3): encapsulation key and ciphertext. */
    const val KEM_KEY_SIZE = 1184
    const val KEM_CIPHERTEXT_SIZE = 1088

    /** Type, major and minor: one byte each. */
    private const val PREFIX_SIZE = 3

    fun encode(message: HandshakeMessage): ByteArray = when (message) {
        is HandshakeMessage.Init -> WireWriter(PREFIX_SIZE + KEY_SIZE + NONCE_SIZE + KEM_KEY_SIZE)
            .u8(message.type).u8(message.major).u8(message.minor)
            .bytes(message.ephemeralKey.raw()).bytes(message.nonce.raw())
            .bytes(message.kemKey.raw()).toByteArray()
        is HandshakeMessage.Response -> WireWriter(
            PREFIX_SIZE + KEY_SIZE + NONCE_SIZE + KEM_CIPHERTEXT_SIZE + SIGNATURE_SIZE,
        )
            .u8(message.type).u8(message.major).u8(message.minor)
            .bytes(message.ephemeralKey.raw()).bytes(message.nonce.raw())
            .bytes(message.kemCiphertext.raw()).bytes(message.signature.raw()).toByteArray()
        is HandshakeMessage.Finish -> WireWriter(1 + SIGNATURE_SIZE)
            .u8(message.type).bytes(message.signature.raw()).toByteArray()
    }

    /**
     * Total; fixed sizes only, so nothing is allocated from a length on the wire. Init and Response from another
     * major version fail with PROTOCOL_UNSUPPORTED_VERSION before their size is checked, so a future layout is
     * reported as a version mismatch (update both phones), never as a security failure.
     */
    fun decode(bytes: ByteArray): Outcome<HandshakeMessage> = parseWire(bytes) { reader ->
        when (reader.u8()) {
            HandshakeMessage.TYPE_INIT -> HandshakeMessage.Init(
                reader.major(),
                reader.u8(),
                WireBytes.adopt(reader.fixed(KEY_SIZE)),
                WireBytes.adopt(reader.fixed(NONCE_SIZE)),
                WireBytes.adopt(reader.fixed(KEM_KEY_SIZE)),
            )
            HandshakeMessage.TYPE_RESPONSE -> HandshakeMessage.Response(
                reader.major(),
                reader.u8(),
                WireBytes.adopt(reader.fixed(KEY_SIZE)),
                WireBytes.adopt(reader.fixed(NONCE_SIZE)),
                WireBytes.adopt(reader.fixed(KEM_CIPHERTEXT_SIZE)),
                WireBytes.adopt(reader.fixed(SIGNATURE_SIZE)),
            )
            HandshakeMessage.TYPE_FINISH -> HandshakeMessage.Finish(WireBytes.adopt(reader.fixed(SIGNATURE_SIZE)))
            else -> throw typeError()
        }
    }
}

/**
 * What the partner's app can do (PROTOCOL.md section 5); later minors may add fields at the end. [features] holds all
 * 64 feature bits (ProtocolFeatures): bits 0 to 31 travel in every Caps, bits 32 to 63 only in the minor-2 extension
 * (ADR-107), so a partner on minor 1 or older never announces or learns them.
 */
data class Capabilities(val appVersionCode: Long, val protocolMinor: Int, val features: Long)

/** Media state the partner shows in the call UI (camera off, muted). */
data class CallMediaState(val microphoneOn: Boolean, val cameraOn: Boolean)

/** Sealed control-channel messages after the handshake (PROTOCOL.md section 5). */
sealed interface ControlMessage {
    /** Each side's first sealed frame: key confirmation; nothing else is sent or accepted before it. */
    data object Ready : ControlMessage

    data class Caps(val capabilities: Capabilities) : ControlMessage

    data class Media(val state: CallMediaState) : ControlMessage

    /** Liveness probe; answered with [Pong] carrying the same value. */
    data class Ping(val token: Long) : ControlMessage

    data class Pong(val token: Long) : ControlMessage

    /** The partner ends the session (hang up). */
    data object Hangup : ControlMessage

    /**
     * A Watch Together message (PROTOCOL.md section 5.1, ADR-075), opaque here: core:protocol's WatchCodec reads it.
     * Sent only to a partner that announced ProtocolFeatures.WATCH in this session, so an older build on the same
     * minor never sees the type.
     */
    class Watch(payload: ByteArray) : ControlMessage {
        val payload: ByteArray = payload.copyOf()

        override fun equals(other: Any?): Boolean = other is Watch && other.payload.contentEquals(payload)

        override fun hashCode(): Int = payload.contentHashCode()

        override fun toString(): String = "Watch(size=${payload.size})"
    }
}

/** Decoded control plaintext: a message, or a type from a newer minor that is ignored and counted. */
sealed interface DecodedControl {
    data class Message(val message: ControlMessage) : DecodedControl

    data class IgnoredUnknown(val typeId: Int) : DecodedControl
}

object ControlCodec {
    private const val READY = 1
    private const val CAPS = 2
    private const val MEDIA = 3
    private const val PING = 4
    private const val PONG = 5
    private const val HANGUP = 6
    private const val WATCH = 7

    /** A control frame's plaintext limit less the type byte (a 4 KiB frame less header, nonce and tag). */
    const val MAX_WATCH_PAYLOAD = 4096 - 12 - 24 - 16 - 1
    private const val MICROPHONE = 1
    private const val CAMERA = 2
    private const val U32_MAX = 0xFFFF_FFFFL

    /**
     * The protocol minor from which Caps may carry the trailing u32 of feature bits 32 to 63 (ADR-107, PROTOCOL.md
     * sections 5 and 10).
     */
    const val CAPS_EXTENSION_MINOR = 2

    /** Caps without the extension: type, app version code (u32), minor (u8), feature bits 0 to 31 (u32). */
    const val CAPS_SIZE = 1 + Int.SIZE_BYTES + 1 + Int.SIZE_BYTES

    /** Caps with the extension: [CAPS_SIZE] then feature bits 32 to 63 (u32). */
    const val CAPS_EXTENDED_SIZE = CAPS_SIZE + Int.SIZE_BYTES

    /**
     * Encodes [message] for a partner whose authenticated handshake minor is [peerMinor]; the session passes the
     * lower of the partner's minor and its own, so a phone never writes a form it does not speak itself. Only Caps
     * depends on it (ADR-107): from [CAPS_EXTENSION_MINOR] on it always carries the extension (feature bits 32 to 63,
     * zero or not, so its size never depends on which features are on); to an older partner it is the short form,
     * and bits 32 to 63 are dropped (masked, never clamped), so a partner that cannot know them is never told them.
     * O(size).
     */
    fun encode(message: ControlMessage, peerMinor: Int): ByteArray = when (message) {
        ControlMessage.Ready -> byteArrayOf(READY.toByte())
        ControlMessage.Hangup -> byteArrayOf(HANGUP.toByte())
        is ControlMessage.Caps -> encodeCaps(message.capabilities, extended = peerMinor >= CAPS_EXTENSION_MINOR)
        is ControlMessage.Media -> byteArrayOf(
            MEDIA.toByte(),
            ((if (message.state.microphoneOn) MICROPHONE else 0) or (if (message.state.cameraOn) CAMERA else 0))
                .toByte(),
        )
        is ControlMessage.Ping -> WireWriter(1 + Long.SIZE_BYTES).u8(PING).i64(message.token).toByteArray()
        is ControlMessage.Pong -> WireWriter(1 + Long.SIZE_BYTES).u8(PONG).i64(message.token).toByteArray()
        is ControlMessage.Watch -> {
            require(message.payload.size in 1..MAX_WATCH_PAYLOAD) { "Invariant: a watch payload fits one frame" }
            WireWriter(1 + message.payload.size).u8(WATCH).bytes(message.payload).toByteArray()
        }
    }

    private fun encodeCaps(capabilities: Capabilities, extended: Boolean): ByteArray {
        val writer = WireWriter(if (extended) CAPS_EXTENDED_SIZE else CAPS_SIZE)
            .u8(CAPS)
            .u32(capabilities.appVersionCode.coerceIn(0, U32_MAX))
            .u8(capabilities.protocolMinor.coerceIn(0, BYTE_MAX))
            .u32(capabilities.features and U32_MAX)
        if (extended) writer.u32(capabilities.features ushr Int.SIZE_BITS)
        return writer.toByteArray()
    }

    /**
     * Total. From a sender on this minor or older, known types must have exactly their size and defined bits
     * (anything else is rejected). From a newer minor (PROTOCOL.md section 10), known types may carry extra
     * trailing fields and Media extra flag bits, which are ignored, and unknown types are reported, not failed, so
     * old phones keep working. The ignored bytes are skipped, never copied.
     *
     * Caps (ADR-107): when both [senderMinor] and [ownMinor] are at least [CAPS_EXTENSION_MINOR] and the sender is
     * not newer, Caps is exactly [CAPS_EXTENDED_SIZE] bytes: such a sender always writes the extension, so the short
     * form from it is PROTOCOL_TRUNCATED (one encoding per value; a dropped extension never reads as "bits 32 to 63
     * off") and anything beyond is PROTOCOL_TRAILING_BYTES. From a newer sender the extension is read when its four
     * bytes are there and later fields are skipped. From an older sender only the short form is valid. [ownMinor] is
     * this build's minor; only a test that models an older build passes another value. O(size).
     */
    fun decode(bytes: ByteArray, senderMinor: Int, ownMinor: Int = ProtocolVersion.MINOR): Outcome<DecodedControl> {
        val newer = senderMinor > ownMinor
        val extension = senderMinor >= CAPS_EXTENSION_MINOR && ownMinor >= CAPS_EXTENSION_MINOR
        return parseWire(bytes) { reader ->
            val decoded = when (val type = reader.u8()) {
                READY -> DecodedControl.Message(ControlMessage.Ready)
                HANGUP -> DecodedControl.Message(ControlMessage.Hangup)
                CAPS -> DecodedControl.Message(ControlMessage.Caps(readCaps(reader, extension, required = !newer)))
                MEDIA -> {
                    val bits = reader.u8()
                    if (!newer && bits and (MICROPHONE or CAMERA).inv() != 0) throw fieldError()
                    DecodedControl.Message(
                        ControlMessage.Media(CallMediaState(bits and MICROPHONE != 0, bits and CAMERA != 0)),
                    )
                }
                PING -> DecodedControl.Message(ControlMessage.Ping(reader.i64()))
                PONG -> DecodedControl.Message(ControlMessage.Pong(reader.i64()))
                WATCH -> DecodedControl.Message(
                    ControlMessage.Watch(reader.bytes(reader.remaining, 1, MAX_WATCH_PAYLOAD)),
                )
                else -> if (newer) DecodedControl.IgnoredUnknown(type) else throw typeError()
            }
            if (newer) reader.skip(reader.remaining)
            decoded
        }
    }

    /**
     * The short form, then the extension when the minors allow it: always from a sender that is not newer
     * ([required]; missing bytes are PROTOCOL_TRUNCATED), and from a newer sender only when its four bytes remain.
     * Anything left after that is the caller's: trailing bytes from a sender that is not newer are refused by
     * [parseWire].
     */
    private fun readCaps(reader: WireReader, extension: Boolean, required: Boolean): Capabilities {
        val appVersionCode = reader.u32()
        val minor = reader.u8()
        val low = reader.u32()
        val present = extension && (required || reader.remaining >= Int.SIZE_BYTES)
        val high = if (present) reader.u32() else 0L
        return Capabilities(appVersionCode, minor, (high shl Int.SIZE_BITS) or low)
    }

    private const val BYTE_MAX = 0xFF
}

private fun versionError() = WireException(ErrorCode.PROTOCOL_UNSUPPORTED_VERSION)

/** A handshake major version byte; anything but this build's ends decoding as a version mismatch. */
private fun WireReader.major(): Int = u8().also { if (it != HandshakeCodec.MAJOR) throw versionError() }

private fun typeError() = WireException(ErrorCode.PROTOCOL_UNKNOWN_TYPE)

private fun fieldError() = WireException(ErrorCode.PROTOCOL_INVALID_FIELD)
