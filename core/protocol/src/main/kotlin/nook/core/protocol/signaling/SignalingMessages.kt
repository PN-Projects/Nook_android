package nook.core.protocol.signaling

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.common.result.map
import nook.core.protocol.ProtocolVersion
import nook.core.protocol.WireBytes
import nook.core.protocol.text.StrictUtf8
import nook.core.protocol.wire.WireException
import nook.core.protocol.wire.WireReader
import nook.core.protocol.wire.WireWriter
import nook.core.protocol.wire.parseWire

/** Signaling message types (PROTOCOL.md section 2.3); ids are frozen wire values. */
enum class SignalingType(val id: Int) {
    Hello(1),
    Offer(2),
    Answer(3),
    Candidate(4),
    CandidateEnd(5),
    Bye(6),
    Nudge(7),

    /** Minor 1 (ADR-065): a quiet Hello that opens a data-only session (chat) without ringing. */
    RoomHello(8),
    ;

    companion object {
        private val byId = entries.associateBy { it.id }

        fun fromId(id: Int): SignalingType? = byId[id]
    }
}

/**
 * Decoded signaling bodies. Descriptions and candidates contain network addresses, so their toString is redacted
 * (CLAUDE.md rule 2).
 */
sealed interface SignalingMessage {
    val type: SignalingType

    data class Hello(val intent: HelloIntent) : SignalingMessage {
        override val type get() = SignalingType.Hello
    }

    data class Offer(val description: SessionDescription) : SignalingMessage {
        override val type get() = SignalingType.Offer
    }

    data class Answer(val description: SessionDescription) : SignalingMessage {
        override val type get() = SignalingType.Answer
    }

    data class Candidates(val candidates: List<IceCandidate>) : SignalingMessage {
        override val type get() = SignalingType.Candidate

        override fun toString(): String = "Candidates(count=${candidates.size})"
    }

    data object CandidateEnd : SignalingMessage {
        override val type get() = SignalingType.CandidateEnd
    }

    data class Bye(val reason: ByeReason) : SignalingMessage {
        override val type get() = SignalingType.Bye
    }

    data object Nudge : SignalingMessage {
        override val type get() = SignalingType.Nudge
    }

    /**
     * Opens or joins a quiet, data-only session under its nonce (ADR-065): no ringing, no microphone or camera.
     * A phone on minor 0 ignores it as an unknown type from a newer minor (PROTOCOL.md section 1 rule 3).
     */
    data object RoomHello : SignalingMessage {
        override val type get() = SignalingType.RoomHello
    }
}

enum class HelloIntent(val id: Int) { Connect(1), Reconnect(2) }

/** Why a session ended. Incompatible (5, minor 1.1 of signaling, ADR-060): the protocol majors differ. */
enum class ByeReason(val id: Int) { Hangup(1), Busy(2), Declined(3), Failure(4), Incompatible(5) }

enum class FingerprintAlgorithm(val id: Int, val size: Int) { Sha256(1, SHA256_SIZE) }

/** An SDP plus the DTLS certificate fingerprint it must carry (SECURITY_AND_THREAT_MODEL.md section 4.3). */
data class SessionDescription(
    val iceRestart: Boolean,
    val fingerprintAlgorithm: FingerprintAlgorithm,
    val fingerprint: WireBytes,
    val sdp: String,
) {
    override fun toString(): String = "SessionDescription(iceRestart=$iceRestart, redacted)"
}

data class IceCandidate(val mid: String, val mLineIndex: Int, val line: String) {
    override fun toString(): String = "IceCandidate(redacted)"
}

/** Result of decoding a body: a message, or a type from a newer minor version that is ignored and counted. */
sealed interface DecodedSignal {
    data class Message(val message: SignalingMessage) : DecodedSignal

    data class IgnoredUnknown(val typeId: Int) : DecodedSignal
}

/**
 * A decrypted signaling plaintext: the session it belongs to, the sender's counter and the signal. The session nonce
 * and counter are only ever sealed (ADR-039, ADR-040), so they are redacted from toString.
 */
data class SignalingPlaintext(val sessionNonce: WireBytes, val counter: Long, val signal: DecodedSignal) {
    override fun toString(): String = "SignalingPlaintext(redacted)"
}

/**
 * Registry of body codecs (ENGINEERING_STANDARDS.md section 4: adding a type never edits unrelated code). Encoding
 * validates every field against PROTOCOL.md section 2.6 bounds; decoding is total.
 */
object SignalingBodies {
    const val MAX_SDP_BYTES = 10_240
    const val MAX_CANDIDATES = 16
    const val MAX_MID_BYTES = 32
    const val MAX_CANDIDATE_BYTES = 512
    private const val ICE_RESTART_FLAG = 1

    private const val COUNTER_OFFSET = SignalingEnvelope.SESSION_NONCE_SIZE

    /** Session nonce, counter and type id. */
    private const val PLAINTEXT_PREFIX = COUNTER_OFFSET + Long.SIZE_BYTES + 1

    private interface Codec {
        /** Encoded body, or a typed failure for a field outside the protocol bounds. */
        fun encode(message: SignalingMessage): Outcome<ByteArray>

        fun decode(reader: WireReader): SignalingMessage
    }

    private val codecs: Map<SignalingType, Codec> = mapOf(
        SignalingType.Hello to object : Codec {
            override fun encode(message: SignalingMessage) =
                Outcome.Success(WireWriter(1).u8((message as SignalingMessage.Hello).intent.id).toByteArray())

            override fun decode(reader: WireReader) =
                SignalingMessage.Hello(enumFor(reader.u8(), HelloIntent.entries) { it.id })
        },
        SignalingType.Offer to descriptionCodec { SignalingMessage.Offer(it) },
        SignalingType.Answer to descriptionCodec { SignalingMessage.Answer(it) },
        SignalingType.Candidate to object : Codec {
            override fun encode(
                message: SignalingMessage
            ) = encodeCandidates((message as SignalingMessage.Candidates).candidates)

            override fun decode(reader: WireReader): SignalingMessage {
                val count = reader.u8()
                if (count !in 1..MAX_CANDIDATES) throw WireException(ErrorCode.PROTOCOL_INVALID_FIELD)
                return SignalingMessage.Candidates(
                    List(count) {
                        val mid = reader.utf8(reader.u8(), 0, MAX_MID_BYTES)
                        val index = reader.u8()
                        IceCandidate(mid, index, reader.utf8(reader.u16(), 1, MAX_CANDIDATE_BYTES))
                    },
                )
            }
        },
        SignalingType.CandidateEnd to emptyCodec(SignalingMessage.CandidateEnd),
        SignalingType.Bye to object : Codec {
            override fun encode(message: SignalingMessage) =
                Outcome.Success(WireWriter(1).u8((message as SignalingMessage.Bye).reason.id).toByteArray())

            override fun decode(reader: WireReader) =
                SignalingMessage.Bye(enumFor(reader.u8(), ByeReason.entries) { it.id })
        },
        SignalingType.Nudge to emptyCodec(SignalingMessage.Nudge),
        SignalingType.RoomHello to emptyCodec(SignalingMessage.RoomHello),
    )

    init {
        check(codecs.keys == SignalingType.entries.toSet()) { "Invariant: every signaling type has a codec" }
    }

    fun encode(message: SignalingMessage): Outcome<ByteArray> = codecs.getValue(message.type).encode(message)

    /**
     * The sealed plaintext content (PROTOCOL.md section 2.6): the [sessionNonce], the [counter], the type id, then the
     * body, written into one buffer; the intermediate body is zeroed (it may hold addresses). O(body).
     */
    fun encodePlaintext(sessionNonce: WireBytes, counter: Long, message: SignalingMessage): Outcome<ByteArray> {
        require(sessionNonce.size == SignalingEnvelope.SESSION_NONCE_SIZE) { "Invariant: session nonce size" }
        require(counter >= 1) { "Invariant: counter must be positive" }
        val body = when (val encoded = encode(message)) {
            is Outcome.Failure -> return encoded
            is Outcome.Success -> encoded.value
        }
        return try {
            Outcome.Success(
                WireWriter(PLAINTEXT_PREFIX + body.size)
                    .bytes(sessionNonce.raw())
                    .i64(counter)
                    .u8(message.type.id)
                    .bytes(body)
                    .toByteArray(),
            )
        } finally {
            body.fill(0)
        }
    }

    /**
     * The counter of a plaintext [content], read before the body is decoded so that the receiver can consume it even
     * when the body turns out to be invalid. PROTOCOL_TRUNCATED for content shorter than the prefix,
     * PROTOCOL_INVALID_FIELD for a counter outside 1 to 2^63 - 1. O(1). Total.
     */
    fun plaintextCounter(content: ByteArray): Outcome<Long> {
        if (content.size < PLAINTEXT_PREFIX) return failure(ErrorCode.PROTOCOL_TRUNCATED)
        var counter = 0L
        for (i in 0 until Long.SIZE_BYTES) {
            counter = (counter shl Byte.SIZE_BITS) or (content[COUNTER_OFFSET + i].toLong() and BYTE_MASK.toLong())
        }
        return if (counter >= 1) Outcome.Success(counter) else failure(ErrorCode.PROTOCOL_INVALID_FIELD)
    }

    /** Inverse of [encodePlaintext]. Total: any input yields a plaintext or a typed error. O(content). */
    fun decodePlaintext(content: ByteArray, senderMinor: Int): Outcome<SignalingPlaintext> {
        val counter = when (val read = plaintextCounter(content)) {
            is Outcome.Failure -> return read
            is Outcome.Success -> read.value
        }
        val nonce = WireBytes.adopt(content.copyOfRange(0, SignalingEnvelope.SESSION_NONCE_SIZE))
        val typeId = content[PLAINTEXT_PREFIX - 1].toInt() and BYTE_MASK
        val body = content.copyOfRange(PLAINTEXT_PREFIX, content.size)
        val decoded = try {
            decode(typeId, body, senderMinor)
        } finally {
            body.fill(0)
        }
        return decoded.map { SignalingPlaintext(nonce, counter, it) }
    }

    /**
     * Decodes the body of [typeId] sent by a peer speaking minor version [senderMinor]. An unknown type is ignored
     * when the sender is newer (PROTOCOL.md section 1 rule 3) and PROTOCOL_UNKNOWN_TYPE otherwise.
     */
    fun decode(typeId: Int, body: ByteArray, senderMinor: Int): Outcome<DecodedSignal> {
        val type = SignalingType.fromId(typeId) ?: return if (senderMinor > ProtocolVersion.MINOR) {
            Outcome.Success(DecodedSignal.IgnoredUnknown(typeId))
        } else {
            failure(ErrorCode.PROTOCOL_UNKNOWN_TYPE)
        }
        return parseWire(body) { DecodedSignal.Message(codecs.getValue(type).decode(it)) }
    }

    private fun emptyCodec(message: SignalingMessage) = object : Codec {
        override fun encode(message: SignalingMessage) = Outcome.Success(ByteArray(0))

        override fun decode(reader: WireReader) = message
    }

    private fun descriptionCodec(wrap: (SessionDescription) -> SignalingMessage) = object : Codec {
        override fun encode(message: SignalingMessage): Outcome<ByteArray> {
            val description = when (message) {
                is SignalingMessage.Offer -> message.description
                is SignalingMessage.Answer -> message.description
                else -> error("Invariant: description codec used for ${message.type}")
            }
            val sdp = StrictUtf8.encode(description.sdp) ?: return failure(ErrorCode.PROTOCOL_INVALID_FIELD)
            try {
                if (sdp.isEmpty() || description.fingerprint.size != description.fingerprintAlgorithm.size) {
                    return failure(ErrorCode.PROTOCOL_INVALID_FIELD)
                }
                if (sdp.size > MAX_SDP_BYTES) return failure(ErrorCode.PROTOCOL_OVERSIZE)
                val writer = WireWriter(2 + description.fingerprint.size + 2 + sdp.size)
                    .u8(if (description.iceRestart) ICE_RESTART_FLAG else 0)
                    .u8(description.fingerprintAlgorithm.id)
                    .bytes(description.fingerprint.raw())
                    .u16(sdp.size)
                    .bytes(sdp)
                return Outcome.Success(writer.toByteArray())
            } finally {
                sdp.fill(0)
            }
        }

        override fun decode(reader: WireReader): SignalingMessage {
            val flags = reader.u8()
            if (flags and ICE_RESTART_FLAG.inv() != 0) throw WireException(ErrorCode.PROTOCOL_INVALID_FIELD)
            val algorithm = enumFor(reader.u8(), FingerprintAlgorithm.entries) { it.id }
            val fingerprint = WireBytes.adopt(reader.fixed(algorithm.size))
            val sdp = reader.utf8(reader.u16(), 1, MAX_SDP_BYTES)
            return wrap(SessionDescription(flags and ICE_RESTART_FLAG != 0, algorithm, fingerprint, sdp))
        }
    }

    /** Candidate lines hold addresses: every encoded copy is zeroed on success and on failure. */
    private fun encodeCandidates(candidates: List<IceCandidate>): Outcome<ByteArray> {
        if (candidates.size !in 1..MAX_CANDIDATES) return failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        val encoded = ArrayList<Triple<ByteArray, Int, ByteArray>>(candidates.size)
        try {
            candidates.forEach { candidate ->
                val mid = StrictUtf8.encode(candidate.mid) ?: return failure(ErrorCode.PROTOCOL_INVALID_FIELD)
                val line = StrictUtf8.encode(candidate.line) ?: return failure(ErrorCode.PROTOCOL_INVALID_FIELD)
                encoded += Triple(mid, candidate.mLineIndex, line)
                val valid = mid.size <= MAX_MID_BYTES && candidate.mLineIndex in 0..WireWriter.UBYTE_MAX &&
                    line.size in 1..MAX_CANDIDATE_BYTES
                if (!valid) return failure(ErrorCode.PROTOCOL_INVALID_FIELD)
            }
            val size = 1 + encoded.sumOf { 1 + it.first.size + 1 + 2 + it.third.size }
            val writer = WireWriter(size).u8(candidates.size)
            encoded.forEach { (mid, index, line) ->
                writer.u8(mid.size).bytes(mid).u8(index).u16(line.size).bytes(line)
            }
            return Outcome.Success(writer.toByteArray())
        } finally {
            encoded.forEach { it.third.fill(0) }
        }
    }

    private inline fun <E> enumFor(id: Int, entries: List<E>, idOf: (E) -> Int): E =
        entries.firstOrNull { idOf(it) == id } ?: throw WireException(ErrorCode.PROTOCOL_INVALID_FIELD)
}

private const val SHA256_SIZE = 32
private const val BYTE_MASK = 0xFF
