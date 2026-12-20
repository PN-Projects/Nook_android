package nook.core.signaling

import io.kotest.property.Arb
import io.kotest.property.arbitrary.Codepoint
import io.kotest.property.arbitrary.bind
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.byte
import io.kotest.property.arbitrary.byteArray
import io.kotest.property.arbitrary.choice
import io.kotest.property.arbitrary.constant
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.map
import io.kotest.property.arbitrary.printableAscii
import io.kotest.property.arbitrary.string
import nook.core.protocol.WireBytes
import nook.core.protocol.signaling.ByeReason
import nook.core.protocol.signaling.FingerprintAlgorithm
import nook.core.protocol.signaling.HelloIntent
import nook.core.protocol.signaling.IceCandidate
import nook.core.protocol.signaling.SessionDescription
import nook.core.protocol.signaling.SignalingMessage

/** Message generators for envelope tests, sized up to the largest padding bucket. */
internal object SignalingArbs {
    private val text = Arb.string(1..60, Codepoint.printableAscii())

    private val description = Arb.bind(
        Arb.boolean(),
        Arb.byteArray(Arb.constant(32), Arb.byte()),
        text,
        Arb.int(1..160),
    ) { restart, fingerprint, line, repeats ->
        SessionDescription(restart, FingerprintAlgorithm.Sha256, WireBytes.of(fingerprint), line.repeat(repeats))
    }

    private val candidate = Arb.bind(
        Arb.int(0..4),
        text
    ) { index, line -> IceCandidate("$index", index, "candidate:$line") }

    val messages: Arb<SignalingMessage> = Arb.choice(
        Arb.enum<HelloIntent>().map { SignalingMessage.Hello(it) },
        description.map { SignalingMessage.Offer(it) },
        description.map { SignalingMessage.Answer(it) },
        Arb.list(candidate, 1..16).map { SignalingMessage.Candidates(it) },
        Arb.constant(SignalingMessage.CandidateEnd),
        Arb.enum<ByeReason>().map { SignalingMessage.Bye(it) },
        Arb.constant(SignalingMessage.Nudge),
    )
}
