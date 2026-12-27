package nook.core.protocol.location

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.PaddingBuckets
import nook.core.protocol.wire.WireException
import nook.core.protocol.wire.WireReader
import nook.core.protocol.wire.WireWriter
import nook.core.protocol.wire.parseWire

/**
 * How a share runs (LOCATION_SHARING.md section 2): continuous updates, one snapshot ("Here I am"), or Find each other
 * (ADR-117: both phones share Exact at a high rate for at most [LocationCodec.MAX_FIND_MILLIS], after both agreed).
 */
enum class ShareMode(val id: Int) {
    Live(1),
    Once(2),
    Find(3),
    ;

    companion object {
        fun fromId(id: Int): ShareMode? = entries.firstOrNull { it.id == id }
    }
}

/**
 * The precision the sharer chose (LOCATION_SHARING.md section 2.2). The coordinates in an update are already at this
 * precision: the sender transforms them before sealing, so an exact value never leaves the phone for the coarser
 * choices (acceptance test 3).
 */
enum class SharePrecision(val id: Int) {
    Exact(1),
    Approximate(2),
    City(3),
    ;

    companion object {
        fun fromId(id: Int): SharePrecision? = entries.firstOrNull { it.id == id }
    }
}

/** Why a share ended (PROTOCOL.md section 15). Every end is final: a stopped share never resumes. */
enum class StopReason(val id: Int) {
    /** The sharer pressed Stop, or the viewer asked the sharer to stop. */
    Stopped(1),

    /** The share reached its end time. */
    Expired(2),

    /** Location became unavailable: permission withdrawn, location features paused, or the pairing ended. */
    Unavailable(3),
    ;

    companion object {
        fun fromId(id: Int): StopReason? = entries.firstOrNull { it.id == id }
    }
}

/** A request's answer. A refusal by setting ("Never accept location requests") looks the same as a person's. */
enum class RequestAnswer(val id: Int) {
    Accepted(1),
    Declined(2),
    ;

    companion object {
        fun fromId(id: Int): RequestAnswer? = entries.firstOrNull { it.id == id }
    }
}

/**
 * An 8-byte random identifier (a share or a request). Content equality; redacted string form, because an identifier
 * links updates together.
 */
class LocationId private constructor(private val value: ByteArray) {
    fun toByteArray(): ByteArray = value.copyOf()

    /** Lowercase hex, for this phone's own storage only. */
    fun hex(): String = value.joinToString("") { HEX_FORMAT.format(it.toInt() and BYTE_MASK) }

    val isZero: Boolean get() = value.all { it.toInt() == 0 }

    override fun equals(other: Any?): Boolean = other is LocationId && value.contentEquals(other.value)

    override fun hashCode(): Int = value.contentHashCode()

    override fun toString(): String = "LocationId(redacted)"

    companion object {
        const val SIZE = 8
        private const val HEX_FORMAT = "%02x"
        private const val BYTE_MASK = 0xFF
        private const val HEX_RADIX = 16
        private const val NIBBLE_BITS = 4

        /** Exactly [SIZE] bytes, or null. */
        fun of(bytes: ByteArray): LocationId? = if (bytes.size == SIZE) LocationId(bytes.copyOf()) else null

        /** Total: exactly 16 lowercase or uppercase hex digits, or null. O(1). */
        fun parseHex(text: String): LocationId? {
            if (text.length != SIZE * 2) return null
            val bytes = ByteArray(SIZE)
            for (i in 0 until SIZE) {
                val high = Character.digit(text[2 * i], HEX_RADIX)
                val low = Character.digit(text[2 * i + 1], HEX_RADIX)
                if (high < 0 || low < 0) return null
                bytes[i] = ((high shl NIBBLE_BITS) or low).toByte()
            }
            return LocationId(bytes)
        }

        val ZERO: LocationId = LocationId(ByteArray(SIZE))
    }
}

/** Messages of the location channel (PROTOCOL.md section 15.1, ADR-106). */
sealed interface LocationMessage {
    /**
     * One point of a share. Times are relative, never wall clock (the phones' clocks differ): [remainingMillis] is the
     * time from sending to the share's end, [ageMillis] how old the fix was when sent, [windowSeconds] the longest the
     * sender will wait before its next update (the receiver says "Location turned off" after one missed window).
     * Coordinates are in units of 10^-7 degree, already at [precision]; [accuracyMeters] is never better than the
     * platform reported, and for coarser precisions never better than the cell.
     */
    data class Update(
        val share: LocationId,
        val sequence: Long,
        val mode: ShareMode,
        val precision: SharePrecision,
        val remainingMillis: Long,
        val ageMillis: Long,
        val windowSeconds: Int,
        val latitudeE7: Int,
        val longitudeE7: Int,
        val accuracyMeters: Int,
        val lowBattery: Boolean,
    ) : LocationMessage {
        override fun toString(): String = "Update(seq=$sequence, $mode, $precision, redacted)"
    }

    /** Asks the partner to share; they choose duration and precision when they accept. */
    data class Request(val request: LocationId, val durationMillis: Long, val precision: SharePrecision) :
        LocationMessage

    /** The partner's answer; [share] names the share an acceptance started, [LocationId.ZERO] for a refusal. */
    data class Answer(val request: LocationId, val answer: RequestAnswer, val share: LocationId) : LocationMessage

    /** Ends [share] for good: sent by its sharer, or by the viewer asking the sharer to stop. */
    data class Stop(val share: LocationId, val reason: StopReason) : LocationMessage

    /**
     * Asks the partner to find each other (ADR-117): both phones would share Exact for [durationMillis] (at most
     * [LocationCodec.MAX_FIND_MILLIS]). The asker's own consent; nothing is shared until the partner agrees too.
     */
    data class FindInvite(val find: LocationId, val durationMillis: Long) : LocationMessage

    /**
     * The partner's answer to [find]: [share] names the Find share the agreement started on the answering phone,
     * [LocationId.ZERO] exactly when declined.
     */
    data class FindAnswer(val find: LocationId, val answer: RequestAnswer, val share: LocationId) : LocationMessage
}

/**
 * Location channel codec (PROTOCOL.md sections 15.1 and 15.2, ADR-106, ADR-117). The type byte, then exactly the
 * body; the message is then padded to exactly [PADDED_SIZE] bytes (u16 length, the message, zeros that must be zero),
 * so a frame's size never tells an observer which message it carries. Total: every input yields a message or a typed
 * error. Nothing is allocated from a length on the wire. O(1) per message.
 */
object LocationCodec {
    const val UPDATE = 1
    const val REQUEST = 2
    const val ANSWER = 3
    const val STOP = 4
    const val FIND_INVITE = 5
    const val FIND_ANSWER = 6

    const val UPDATE_SIZE = 38
    const val REQUEST_SIZE = 14
    const val ANSWER_SIZE = 18
    const val STOP_SIZE = 10
    const val FIND_INVITE_SIZE = 13
    const val FIND_ANSWER_SIZE = 18

    /** The longest Find each other (ADR-117, FR-LOC-8): a short window for meeting up. */
    const val MAX_FIND_MILLIS = 15L * 60 * 1_000

    /** Every location payload is exactly this long once padded. */
    const val PADDED_SIZE = 64

    /** The longest share the wire can describe (LOCATION_SHARING.md section 2.1: seven days). */
    const val MAX_SHARE_MILLIS = 7L * 24 * 60 * 60 * 1_000

    /** A fix older than this is not sent. */
    const val MAX_FIX_AGE_MILLIS = 10L * 60 * 1_000

    const val MAX_WINDOW_SECONDS = 3_600
    const val MAX_ACCURACY_METERS = 50_000
    const val MAX_LATITUDE_E7 = 900_000_000
    const val MAX_LONGITUDE_E7 = 1_800_000_000
    const val MAX_SEQUENCE = 0xFFFF_FFFFL

    private const val LOW_BATTERY = 0x01
    private const val U32_MASK = 0xFFFF_FFFFL
    private val padding = PaddingBuckets(PADDED_SIZE)

    /** Padded bytes, or PROTOCOL_INVALID_FIELD for a value outside its range. */
    fun encode(message: LocationMessage): Outcome<ByteArray> {
        if (!valid(message)) return failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        val body = when (message) {
            is LocationMessage.Update -> WireWriter(UPDATE_SIZE).u8(UPDATE)
                .bytes(message.share.toByteArray())
                .u32(message.sequence)
                .u8(message.mode.id)
                .u8(message.precision.id)
                .u32(message.remainingMillis)
                .u32(message.ageMillis)
                .u16(message.windowSeconds)
                .u32(message.latitudeE7.toLong() and U32_MASK)
                .u32(message.longitudeE7.toLong() and U32_MASK)
                .u32(message.accuracyMeters.toLong())
                .u8(if (message.lowBattery) LOW_BATTERY else 0)
            is LocationMessage.Request -> WireWriter(REQUEST_SIZE).u8(REQUEST)
                .bytes(message.request.toByteArray())
                .u32(message.durationMillis)
                .u8(message.precision.id)
            is LocationMessage.Answer -> WireWriter(ANSWER_SIZE).u8(ANSWER)
                .bytes(message.request.toByteArray())
                .u8(message.answer.id)
                .bytes(message.share.toByteArray())
            is LocationMessage.Stop -> WireWriter(STOP_SIZE).u8(STOP)
                .bytes(message.share.toByteArray())
                .u8(message.reason.id)
            is LocationMessage.FindInvite -> WireWriter(FIND_INVITE_SIZE).u8(FIND_INVITE)
                .bytes(message.find.toByteArray())
                .u32(message.durationMillis)
            is LocationMessage.FindAnswer -> WireWriter(FIND_ANSWER_SIZE).u8(FIND_ANSWER)
                .bytes(message.find.toByteArray())
                .u8(message.answer.id)
                .bytes(message.share.toByteArray())
        }.toByteArray()
        return try {
            padding.pad(body)
        } finally {
            body.fill(0)
        }
    }

    /**
     * Total: a payload that is not exactly [PADDED_SIZE] bytes, or whose padding is not zero, is PROTOCOL_MALFORMED; a
     * length past the payload PROTOCOL_INVALID_FIELD; then the message as [decodeBody] reads it. The unpadded copy is
     * zeroed after reading.
     */
    fun decode(payload: ByteArray): Outcome<LocationMessage> {
        if (payload.size != PADDED_SIZE) return failure(ErrorCode.PROTOCOL_MALFORMED)
        val body = when (val unpadded = padding.unpad(payload)) {
            is Outcome.Failure -> return unpadded
            is Outcome.Success -> unpadded.value
        }
        return try {
            decodeBody(body)
        } finally {
            body.fill(0)
        }
    }

    /**
     * The message without padding. Total: short input PROTOCOL_TRUNCATED, an unknown type PROTOCOL_UNKNOWN_TYPE, a
     * value outside its range PROTOCOL_INVALID_FIELD, bytes after the body PROTOCOL_TRAILING_BYTES.
     */
    fun decodeBody(bytes: ByteArray): Outcome<LocationMessage> = parseWire(bytes) { reader ->
        val message = when (reader.u8()) {
            UPDATE -> readUpdate(reader)
            REQUEST -> LocationMessage.Request(
                request = id(reader),
                durationMillis = reader.u32(),
                precision = SharePrecision.fromId(reader.u8()) ?: invalid(),
            )
            ANSWER -> LocationMessage.Answer(
                request = id(reader),
                answer = RequestAnswer.fromId(reader.u8()) ?: invalid(),
                share = id(reader),
            )
            STOP -> LocationMessage.Stop(share = id(reader), reason = StopReason.fromId(reader.u8()) ?: invalid())
            FIND_INVITE -> LocationMessage.FindInvite(find = id(reader), durationMillis = reader.u32())
            FIND_ANSWER -> LocationMessage.FindAnswer(
                find = id(reader),
                answer = RequestAnswer.fromId(reader.u8()) ?: invalid(),
                share = id(reader),
            )
            else -> throw WireException(ErrorCode.PROTOCOL_UNKNOWN_TYPE)
        }
        if (!valid(message)) invalid()
        message
    }

    private fun readUpdate(reader: WireReader): LocationMessage.Update {
        val share = id(reader)
        val sequence = reader.u32()
        val mode = ShareMode.fromId(reader.u8()) ?: invalid()
        val precision = SharePrecision.fromId(reader.u8()) ?: invalid()
        val remaining = reader.u32()
        val age = reader.u32()
        val window = reader.u16()
        val latitude = reader.u32().toInt()
        val longitude = reader.u32().toInt()
        val accuracy = reader.u32()
        val flags = reader.u8()
        if (accuracy > MAX_ACCURACY_METERS || flags and LOW_BATTERY.inv() != 0) invalid()
        return LocationMessage.Update(
            share = share,
            sequence = sequence,
            mode = mode,
            precision = precision,
            remainingMillis = remaining,
            ageMillis = age,
            windowSeconds = window,
            latitudeE7 = latitude,
            longitudeE7 = longitude,
            accuracyMeters = accuracy.toInt(),
            lowBattery = flags and LOW_BATTERY != 0,
        )
    }

    /** Every range of PROTOCOL.md section 15.1, checked the same way by the encoder and the decoder. O(1). */
    @Suppress("CyclomaticComplexMethod", "ComplexCondition") // One flat list of independent range checks.
    fun valid(message: LocationMessage): Boolean = when (message) {
        is LocationMessage.Update ->
            !message.share.isZero &&
                message.sequence in 1..MAX_SEQUENCE &&
                message.remainingMillis in 1..MAX_SHARE_MILLIS &&
                message.ageMillis in 0..MAX_FIX_AGE_MILLIS &&
                message.windowSeconds in 1..MAX_WINDOW_SECONDS &&
                message.latitudeE7 in -MAX_LATITUDE_E7..MAX_LATITUDE_E7 &&
                message.longitudeE7 in -MAX_LONGITUDE_E7..MAX_LONGITUDE_E7 &&
                message.accuracyMeters in 1..MAX_ACCURACY_METERS &&
                validFind(message)
        is LocationMessage.Request ->
            !message.request.isZero && message.durationMillis in 1..MAX_SHARE_MILLIS
        is LocationMessage.Answer ->
            !message.request.isZero &&
                (message.answer == RequestAnswer.Accepted) == !message.share.isZero
        is LocationMessage.Stop -> !message.share.isZero
        is LocationMessage.FindInvite -> !message.find.isZero && message.durationMillis in 1..MAX_FIND_MILLIS
        is LocationMessage.FindAnswer ->
            !message.find.isZero &&
                (message.answer == RequestAnswer.Accepted) == !message.share.isZero
    }

    /** A Find update (ADR-117) is always Exact and never runs past [MAX_FIND_MILLIS]; other modes are unaffected. */
    private fun validFind(update: LocationMessage.Update): Boolean =
        update.mode != ShareMode.Find ||
            (update.precision == SharePrecision.Exact && update.remainingMillis <= MAX_FIND_MILLIS)

    private fun id(reader: WireReader): LocationId = checkNotNull(LocationId.of(reader.fixed(LocationId.SIZE)))

    private fun invalid(): Nothing = throw WireException(ErrorCode.PROTOCOL_INVALID_FIELD)
}
