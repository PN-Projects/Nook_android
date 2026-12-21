package nook.core.protocol

import io.kotest.property.Arb
import io.kotest.property.arbitrary.Codepoint
import io.kotest.property.arbitrary.ascii
import io.kotest.property.arbitrary.bind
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
import io.kotest.property.arbitrary.printableAscii
import io.kotest.property.arbitrary.string
import nook.core.protocol.pairing.PairAbortReason
import nook.core.protocol.pairing.PairingMessage
import nook.core.protocol.signaling.ByeReason
import nook.core.protocol.signaling.FingerprintAlgorithm
import nook.core.protocol.signaling.HelloIntent
import nook.core.protocol.signaling.IceCandidate
import nook.core.protocol.signaling.SessionDescription
import nook.core.protocol.signaling.SignalingBodies
import nook.core.protocol.signaling.SignalingMessage

/** Generators for every message type, including multi-byte text, so round trips cover the UTF-8 paths. */
object Generators {
    private val text = Arb.choice(
        Arb.string(1..40, Codepoint.printableAscii()),
        Arb.string(1..20, Codepoint.ascii()),
        Arb.constant("a=fingerprint:sha-256 ÄÖ 日本 🎬\r\n"),
    )

    fun bytes(size: Int): Arb<WireBytes> = Arb.byteArray(Arb.constant(size), Arb.byte()).map { WireBytes.of(it) }

    private val description = Arb.bind(Arb.boolean(), bytes(FingerprintAlgorithm.Sha256.size), text, Arb.int(1..200)) {
            restart, fingerprint, line, repeats ->
        val sdp = line.repeat(repeats).let { if (it.toByteArray().size > SignalingBodies.MAX_SDP_BYTES) line else it }
        SessionDescription(restart, FingerprintAlgorithm.Sha256, fingerprint, sdp)
    }

    private val candidate = Arb.bind(
        Arb.string(0..8, Codepoint.printableAscii()),
        Arb.int(0..255),
        text
    ) { mid, index, line ->
        IceCandidate(mid, index, "candidate:$line")
    }

    val signaling: Arb<SignalingMessage> = Arb.choice(
        Arb.enum<HelloIntent>().map { SignalingMessage.Hello(it) },
        description.map { SignalingMessage.Offer(it) },
        description.map { SignalingMessage.Answer(it) },
        Arb.list(candidate, 1..SignalingBodies.MAX_CANDIDATES).map { SignalingMessage.Candidates(it) },
        Arb.constant(SignalingMessage.CandidateEnd),
        Arb.enum<ByeReason>().map { SignalingMessage.Bye(it) },
        Arb.constant(SignalingMessage.Nudge),
    )

    val pairing: Arb<PairingMessage> = Arb.choice(
        Arb.bind(bytes(32), bytes(32), bytes(32), bytes(32)) { a, b, c, d -> PairingMessage.PairInit(a, b, c, d) },
        Arb.bind(bytes(32), bytes(32), bytes(64), bytes(32)) { a, b, c, d -> PairingMessage.PairResponse(a, b, c, d) },
        Arb.bind(bytes(32), bytes(64), bytes(32)) { a, b, c -> PairingMessage.PairConfirm(a, b, c) },
        bytes(32).map { PairingMessage.PairVerified(it) },
        Arb.enum<PairAbortReason>().map { PairingMessage.PairAbort(it) },
        Arb.bind(Arb.enum<PairAbortReason>(), bytes(32)) { r, p -> PairingMessage.PairAbort(r, p) },
    )

    val counter: Arb<Long> = Arb.long(1L..Long.MAX_VALUE)
    val timestamp: Arb<Long> = Arb.long(1L..(1L shl 53))
}
