package nook.core.protocol.watch

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.PaddingBuckets
import nook.core.protocol.wire.WireException
import nook.core.protocol.wire.WireReader
import nook.core.protocol.wire.WireWriter
import nook.core.protocol.wire.parseWire

/** One watch session's identifier: 8 random bytes chosen by the proposer (PROTOCOL.md section 5.1, ADR-075). */
class WatchId(bytes: ByteArray) {
    val bytes: ByteArray = bytes.copyOf()

    init {
        require(bytes.size == SIZE) { "Invariant: a watch id is $SIZE bytes" }
    }

    override fun equals(other: Any?): Boolean = other is WatchId && other.bytes.contentEquals(bytes)

    override fun hashCode(): Int = bytes.contentHashCode()

    override fun toString(): String = "WatchId(redacted)"

    companion object {
        const val SIZE = 8
    }
}

/** What a transport command asks both players to do at its instant (ARCHITECTURE.md section 6.3). */
enum class WatchAction(val id: Int) {
    Play(1),
    Pause(2),
    Seek(3),
    Speed(4),
    ;

    companion object {
        fun fromId(id: Int): WatchAction? = entries.firstOrNull { it.id == id }
    }
}

/** Why a proposal was turned down. */
enum class DeclineReason(val id: Int) {
    NotNow(1),
    DifferentFile(2),
    Busy(3),
    ;

    companion object {
        fun fromId(id: Int): DeclineReason? = entries.firstOrNull { it.id == id }
    }
}

/** Why a watch session ended. */
enum class EndReason(val id: Int) {
    Left(1),
    Finished(2),
    FileLost(3),
    ;

    companion object {
        fun fromId(id: Int): EndReason? = entries.firstOrNull { it.id == id }
    }
}

/**
 * Watch Together messages, carried inside control message Watch (PROTOCOL.md section 5.1, ADR-075). Instants are the
 * sender's monotonic clock in nanoseconds; positions are media milliseconds; speeds are per mille (1000 = normal).
 */
sealed interface WatchMessage {
    /**
     * Sync mode: each phone plays its own copy; [fingerprint] (section 8.1) proves both copies are the same file.
     * [stream] (Stream mode, M8, ADR-076): only the proposer has the file, and the partner reads it over the stream
     * channel (section 8); then [fingerprint] names the file and [size] bounds every range. [listen] (ADR-118, Caps
     * bit 34): the file is one track of a shared playlist, sent as watch type 12.
     */
    class Propose(
        val id: WatchId,
        val size: Long,
        fingerprint: ByteArray,
        val durationMillis: Long,
        val name: String,
        val stream: Boolean = false,
        val listen: ListenTrack? = null,
    ) : WatchMessage {
        val fingerprint: ByteArray = fingerprint.copyOf()

        override fun equals(other: Any?): Boolean = other is Propose && other.id == id && other.size == size &&
            other.fingerprint.contentEquals(fingerprint) && other.durationMillis == durationMillis &&
            other.name == name && other.stream == stream && other.listen == listen

        override fun hashCode(): Int = id.hashCode()

        override fun toString(): String = "Propose(size=$size, stream=$stream, listen=${listen != null}, name=redacted)"
    }

    data class Accept(val id: WatchId) : WatchMessage

    data class Decline(val id: WatchId, val reason: DeclineReason) : WatchMessage

    /** The player is prepared and buffered at [positionMillis]. */
    data class Ready(val id: WatchId, val positionMillis: Long) : WatchMessage

    /**
     * Do [action] at the sender's instant [atNanos], from [positionMillis] at [speedPermille]. [seq] orders commands:
     * the higher (seq, issuer order) wins a race (ARCHITECTURE.md section 6.3).
     */
    data class Command(
        val id: WatchId,
        val seq: Long,
        val action: WatchAction,
        val positionMillis: Long,
        val atNanos: Long,
        val speedPermille: Int,
    ) : WatchMessage

    /** Heartbeat every 2 seconds: where the sender's player was at its instant [atNanos]. */
    data class State(
        val id: WatchId,
        val seq: Long,
        val playing: Boolean,
        val positionMillis: Long,
        val atNanos: Long,
        val speedPermille: Int,
    ) : WatchMessage

    /** The sender's player stalled at [positionMillis]; both wait. */
    data class Buffering(val id: WatchId, val positionMillis: Long) : WatchMessage

    data class End(val id: WatchId, val reason: EndReason) : WatchMessage

    /** Clock alignment (section 6.3): [t0] is the sender's instant. */
    data class ClockPing(val token: Long, val t0: Long) : WatchMessage

    /** The answer: [t1] when the ping arrived and [t2] when this left, both the answerer's instants. */
    data class ClockPong(val token: Long, val t0: Long, val t1: Long, val t2: Long) : WatchMessage
}

/** The watch codec: total, bounded, no allocation from an unchecked length (PROTOCOL.md section 1). */
object WatchCodec {
    const val FINGERPRINT_SIZE = 32

    /** A display name, in UTF-8 bytes. */
    const val MAX_NAME_BYTES = 200

    /** The largest file Sync mode accepts: 1 TiB. */
    const val MAX_SIZE = 1L shl 40

    /** Twenty-four hours of media. */
    const val MAX_POSITION_MILLIS = 24L * 60 * 60 * 1000
    const val MIN_SPEED = 250
    const val MAX_SPEED = 2_000
    const val MAX_SEQ = 0xFFFF_FFFFL

    private const val PROPOSE = 1
    private const val ACCEPT = 2
    private const val DECLINE = 3
    private const val READY = 4
    private const val COMMAND = 5
    private const val STATE = 6
    private const val BUFFERING = 7
    private const val END = 8
    private const val CLOCK_PING = 9
    private const val CLOCK_PONG = 10

    /** A Propose for Stream mode (M8, ADR-076): the same body under its own type, so a Sync-only phone refuses it. */
    private const val PROPOSE_STREAM = 11
    private const val BYTE_MASK = 0xFF
    private const val PLAYING = 1
    private const val ID = WatchId.SIZE
    private const val LONG = Long.SIZE_BYTES
    private const val PONG_LONGS = 4

    /**
     * Every watch payload leaves at one size (security review L5): the length of a control frame must not tell a
     * network observer whether a phone proposed a film, paused or answered a clock ping. The largest body, a Propose
     * with a 200-byte name, is 258 bytes; with a listen track (type 12, ADR-118) 269, and a full ViewPhotos 268.
     */
    val padding = PaddingBuckets(PADDED_SIZE)
    const val PADDED_SIZE = 320

    /** [message] as it goes on the wire: encoded, then padded to [PADDED_SIZE]. */
    fun encodePadded(message: WatchMessage): Outcome<ByteArray> = when (val body = encode(message)) {
        is Outcome.Success -> padding.pad(body.value)
        is Outcome.Failure -> body
    }

    /**
     * Total: anything not exactly [PADDED_SIZE] bytes of a valid padded message is a typed failure. [together]: the
     * partner announced Caps bit 34 (ADR-118), so watch types 12 to 17 are known; otherwise they are unknown types.
     */
    fun decodePadded(bytes: ByteArray, together: Boolean = false): Outcome<WatchMessage> =
        when (val body = padding.unpad(bytes)) {
            is Outcome.Success -> decode(body.value, together)
            is Outcome.Failure -> body
        }

    /**
     * The type byte of a padded watch payload, or null when it does not unpad to a non-empty body. Only routes a
     * message that failed to decode (security review L); it never makes one valid. Total, O(n).
     */
    fun peekPaddedType(bytes: ByteArray): Int? {
        val body = (padding.unpad(bytes) as? Outcome.Success)?.value ?: return null
        return if (body.isEmpty()) null else body[0].toInt() and BYTE_MASK
    }

    fun encode(message: WatchMessage): Outcome<ByteArray> = try {
        Outcome.Success(encodeBody(message))
    } catch (invalid: WireException) {
        failure(invalid.code)
    }

    @Suppress("CyclomaticComplexMethod")
    private fun encodeBody(message: WatchMessage): ByteArray = when (message) {
        is WatchMessage.Propose -> {
            val name = message.name.encodeToByteArray()
            check(message.size in 1..MAX_SIZE && message.fingerprint.size == FINGERPRINT_SIZE)
            check(name.size in 1..MAX_NAME_BYTES && message.durationMillis in 0..MAX_POSITION_MILLIS)
            val track = message.listen
            val type = when {
                track != null -> TogetherWire.LISTEN_PROPOSE
                message.stream -> PROPOSE_STREAM
                else -> PROPOSE
            }
            val tail = if (track != null) TogetherWire.LISTEN_TAIL else 0
            val writer = WireWriter(1 + ID + LONG + FINGERPRINT_SIZE + LONG + 1 + name.size + tail)
                .u8(type).bytes(message.id.bytes).i64(message.size).bytes(message.fingerprint)
                .i64(message.durationMillis).u8(name.size).bytes(name)
            if (track != null) TogetherWire.writeListenTail(writer, message.stream, track)
            writer.toByteArray()
        }
        is TogetherMessage -> TogetherWire.encode(message)
        is WatchMessage.Accept -> WireWriter(1 + ID).u8(ACCEPT).bytes(message.id.bytes).toByteArray()
        is WatchMessage.Decline -> WireWriter(1 + ID + 1).u8(DECLINE).bytes(message.id.bytes)
            .u8(message.reason.id).toByteArray()
        is WatchMessage.Ready -> positioned(READY, message.id, message.positionMillis)
        is WatchMessage.Buffering -> positioned(BUFFERING, message.id, message.positionMillis)
        is WatchMessage.End -> WireWriter(1 + ID + 1).u8(END).bytes(message.id.bytes).u8(message.reason.id)
            .toByteArray()
        is WatchMessage.Command -> {
            check(message.seq in 0..MAX_SEQ && message.speedPermille in MIN_SPEED..MAX_SPEED)
            check(message.positionMillis in 0..MAX_POSITION_MILLIS)
            WireWriter(1 + ID + Int.SIZE_BYTES + 1 + LONG + LONG + 2)
                .u8(COMMAND).bytes(message.id.bytes).u32(message.seq).u8(message.action.id)
                .i64(message.positionMillis).i64(message.atNanos).u16(message.speedPermille).toByteArray()
        }
        is WatchMessage.State -> {
            check(message.seq in 0..MAX_SEQ && message.speedPermille in MIN_SPEED..MAX_SPEED)
            check(message.positionMillis in 0..MAX_POSITION_MILLIS)
            WireWriter(1 + ID + Int.SIZE_BYTES + 1 + LONG + LONG + 2)
                .u8(STATE).bytes(message.id.bytes).u32(message.seq).u8(if (message.playing) PLAYING else 0)
                .i64(message.positionMillis).i64(message.atNanos).u16(message.speedPermille).toByteArray()
        }
        is WatchMessage.ClockPing -> WireWriter(1 + 2 * LONG).u8(CLOCK_PING).i64(message.token).i64(message.t0)
            .toByteArray()
        is WatchMessage.ClockPong -> WireWriter(1 + PONG_LONGS * LONG).u8(CLOCK_PONG).i64(message.token).i64(message.t0)
            .i64(message.t1).i64(message.t2).toByteArray()
    }

    private fun check(valid: Boolean) {
        if (!valid) throw WireException(ErrorCode.PROTOCOL_INVALID_FIELD)
    }

    private fun positioned(type: Int, id: WatchId, position: Long): ByteArray {
        check(position in 0..MAX_POSITION_MILLIS)
        return WireWriter(1 + ID + LONG).u8(type).bytes(id.bytes).i64(position).toByteArray()
    }

    /**
     * Total: any input yields a message or a typed error; trailing bytes are refused. O(n) in the input. Types 12 to
     * 17 (ADR-118) are known only with [together] (the partner announced Caps bit 34); otherwise they are
     * PROTOCOL_UNKNOWN_TYPE, as every other unknown type.
     */
    @Suppress("CyclomaticComplexMethod")
    fun decode(bytes: ByteArray, together: Boolean = false): Outcome<WatchMessage> = parseWire(bytes) { reader ->
        when (val type = reader.u8()) {
            PROPOSE -> decodePropose(reader, stream = false)
            PROPOSE_STREAM -> decodePropose(reader, stream = true)
            TogetherWire.LISTEN_PROPOSE -> if (together) decodeListen(reader) else unknown()
            ACCEPT -> WatchMessage.Accept(id(reader))
            DECLINE -> WatchMessage.Decline(id(reader), DeclineReason.fromId(reader.u8()) ?: invalid())
            READY -> WatchMessage.Ready(id(reader), position(reader))
            COMMAND -> {
                val id = id(reader)
                val seq = reader.u32()
                val action = WatchAction.fromId(reader.u8()) ?: invalid()
                WatchMessage.Command(id, seq, action, position(reader), reader.i64(), speed(reader))
            }
            STATE -> {
                val id = id(reader)
                val seq = reader.u32()
                val playing = when (reader.u8()) {
                    0 -> false
                    PLAYING -> true
                    else -> invalid()
                }
                WatchMessage.State(id, seq, playing, position(reader), reader.i64(), speed(reader))
            }
            BUFFERING -> WatchMessage.Buffering(id(reader), position(reader))
            END -> WatchMessage.End(id(reader), EndReason.fromId(reader.u8()) ?: invalid())
            CLOCK_PING -> WatchMessage.ClockPing(reader.i64(), reader.i64())
            CLOCK_PONG -> WatchMessage.ClockPong(reader.i64(), reader.i64(), reader.i64(), reader.i64())
            else -> (if (together) TogetherWire.decode(type, reader) else null) ?: unknown()
        }
    }

    private fun unknown(): Nothing = throw WireException(ErrorCode.PROTOCOL_UNKNOWN_TYPE)

    /** Type 12: a Propose body, then the listen tail (ADR-118). */
    private fun decodeListen(reader: WireReader): WatchMessage.Propose {
        val base = decodePropose(reader, stream = false)
        val (stream, track) = TogetherWire.readListenTail(reader)
        return WatchMessage.Propose(base.id, base.size, base.fingerprint, base.durationMillis, base.name, stream, track)
    }

    private fun decodePropose(reader: WireReader, stream: Boolean): WatchMessage.Propose {
        val id = id(reader)
        val size = reader.i64()
        if (size !in 1..MAX_SIZE) invalid()
        val fingerprint = reader.fixed(FINGERPRINT_SIZE)
        val duration = reader.i64()
        if (duration !in 0..MAX_POSITION_MILLIS) invalid()
        val name = reader.utf8(reader.u8(), 1, MAX_NAME_BYTES)
        return WatchMessage.Propose(id, size, fingerprint, duration, name, stream)
    }

    private fun id(reader: WireReader) = WatchId(reader.fixed(WatchId.SIZE))

    private fun position(reader: WireReader): Long = reader.i64().also { if (it !in 0..MAX_POSITION_MILLIS) invalid() }

    private fun speed(reader: WireReader): Int = reader.u16().also { if (it !in MIN_SPEED..MAX_SPEED) invalid() }

    private fun invalid(): Nothing = throw WireException(ErrorCode.PROTOCOL_INVALID_FIELD)
}
