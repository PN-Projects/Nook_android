package nook.core.protocol

import io.kotest.property.RandomSource
import nook.core.common.error.ErrorFamily
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.chat.ChatCodec
import nook.core.protocol.chat.ChatEnvelope
import nook.core.protocol.chat.ChatFrame
import nook.core.protocol.chat.ChatFrames
import nook.core.protocol.history.HistoryCodec
import nook.core.protocol.history.RestoreCodec
import nook.core.protocol.location.LocationCodec
import nook.core.protocol.mailbox.MailboxCodec
import nook.core.protocol.overlay.CallExtrasCodec
import nook.core.protocol.overlay.CallExtrasMessage
import nook.core.protocol.overlay.OverlayCodec
import nook.core.protocol.overlay.OverlayMessage
import nook.core.protocol.overlay.OverlayText
import nook.core.protocol.overlay.ReactionKind
import nook.core.protocol.overlay.SnapshotReply
import nook.core.protocol.pairing.Invitation
import nook.core.protocol.pairing.InvitationCodec
import nook.core.protocol.pairing.PairingEnvelope
import nook.core.protocol.pairing.PairingHeader
import nook.core.protocol.session.CallMediaState
import nook.core.protocol.session.Capabilities
import nook.core.protocol.session.ChannelFrames
import nook.core.protocol.session.ControlCodec
import nook.core.protocol.session.ControlMessage
import nook.core.protocol.session.FrameKind
import nook.core.protocol.session.HandshakeCodec
import nook.core.protocol.session.HandshakeMessage
import nook.core.protocol.session.SessionChannel
import nook.core.protocol.shared.SharedCodec
import nook.core.protocol.signaling.ManualCode
import nook.core.protocol.signaling.ManualCodeAssembler
import nook.core.protocol.signaling.SignalingBodies
import nook.core.protocol.signaling.SignalingEnvelope
import nook.core.protocol.signaling.SignalingHeader
import nook.core.protocol.together.TogetherCodec
import nook.core.protocol.transfer.TransferCodec
import nook.core.protocol.watch.StreamCodec
import nook.core.protocol.watch.WatchCodec
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * Mutation fuzzer for every parser (PROTOCOL.md section 11; TESTING_STRATEGY.md section 1 item 3). Seeds are valid
 * frames and bodies; mutations flip bits, overwrite bytes with boundary values, truncate, extend, splice and
 * duplicate ranges. Every result must be a value or a Protocol-family error: an exception or another error family
 * fails the test, and the per-input time bound catches unbounded loops.
 *
 * Budget: `-Pnook.fuzzSeconds=N` (default 3 seconds per target, so the normal gate stays fast; the M2 gate ran one
 * hour). The seed is printed so any failure reproduces.
 */
class ProtocolFuzzTest {
    private val seconds = System.getProperty("nook.fuzzSeconds")?.toLongOrNull() ?: DEFAULT_SECONDS
    private val seed = System.getProperty("nook.fuzzSeed")?.toLongOrNull() ?: System.nanoTime()

    @Test
    fun `signaling envelope parser survives mutation`() = fuzz(
        "envelope",
        envelopeSeeds()
    ) { SignalingEnvelope.parse(it) }

    @Test
    fun `signaling body decoders survive mutation`() {
        val corpus = (0 until 64).map { index ->
            val message = Generators.signaling.sample(RandomSource.seeded(seed + index)).value
            val nonce = WireBytes.of(ByteArray(SignalingEnvelope.SESSION_NONCE_SIZE) { index.toByte() })
            (SignalingBodies.encodePlaintext(nonce, index + 1L, message) as Outcome.Success).value
        }
        fuzz("plaintexts", corpus) { input -> SignalingBodies.decodePlaintext(input, minorFor(input)) }
    }

    @Test
    fun `manual code parsers survive mutation`() {
        // ADR-116: the text form, the code bytes, the QR parts and the stateful assembler. Text is mutated as bytes
        // read as Latin-1 characters, so separators, case and stray symbols all occur.
        val envelopes = envelopeSeeds()
        val latin1 = Charsets.ISO_8859_1
        val texts = envelopes.map { ManualCode.toText(it).toByteArray(latin1) }
        fuzz("manual-code-text", texts) { input -> ManualCode.parseText(String(input, latin1)) }
        fuzz("manual-code-bytes", envelopes.map(ManualCode::encode)) { ManualCode.fromCodeBytes(it) }
        val parts = envelopes.flatMap(ManualCode::qrTexts).filter(ManualCode::isPart).map { it.toByteArray(latin1) }
        fuzz("manual-code-part", parts) { input -> ManualCode.parsePart(String(input, latin1)) }
        // One assembler fed mutated parts and whole codes in turn, as a camera would: never a throw, never unbounded.
        val assembler = ManualCodeAssembler()
        fuzz("manual-code-assembler", parts + texts) { input ->
            when (val result = assembler.offer(String(input, latin1))) {
                is ManualCodeAssembler.Result.Ignored -> failure(result.code)
                else -> Outcome.Success(Unit)
            }
        }
    }

    @Test
    fun `pairing parsers survive mutation`() {
        val header = PairingEnvelope.encodeHeader(PairingHeader(1, 1))
        val frames = listOf(PairingEnvelope.assemble(header, ByteArray(PairingEnvelope.SEALED_SIZE)))
        fuzz("pairing-envelope", frames) { PairingEnvelope.parse(it) }
        val bodies = (0 until 16).map { index ->
            val message = Generators.pairing.sample(RandomSource.seeded(seed + index)).value
            (PairingEnvelope.encodeTyped(message) as Outcome.Success).value
        }
        fuzz("pairing-bodies", bodies) { input -> PairingEnvelope.decodeTyped(input) }
    }

    @Test
    fun `invitation parsers survive mutation`() {
        val invitations = (0 until 8).map { index ->
            val random = Random(seed + index)
            val invitation = (
                Invitation.create(
                    expiryMillis = 1_767_225_600_000L + index,
                    inviterSigningKey = random.nextBytes(32),
                    inviterAgreementKey = random.nextBytes(32),
                    pairingSecret = random.nextBytes(32),
                    brokerHints = 7,
                ) as Outcome.Success
                ).value
            InvitationCodec.encode(invitation)
        }
        val invitationFamilies = setOf(ErrorFamily.Protocol, ErrorFamily.Signaling)
        fuzz("invitation-bytes", invitations, invitationFamilies) { InvitationCodec.decode(it, 3) }
        // Text: mutated bytes read as Latin-1 characters, so separators, case and stray symbols all occur.
        val texts = invitations.map { InvitationCodec.toText(it).toByteArray(Charsets.ISO_8859_1) }
        fuzz("invitation-text", texts, invitationFamilies) { input ->
            InvitationCodec.parseText(String(input, Charsets.ISO_8859_1), 3)
        }
    }

    @Test
    fun `session parsers survive mutation`() {
        val random = Random(seed)
        SessionChannel.entries.forEach { channel ->
            val frames = listOf(0, 17, channel.maxFrame - ChannelFrames.HEADER_SIZE).map { size ->
                val encoded = ChannelFrames.encode(channel, FrameKind.Sealed, size.toLong(), random.nextBytes(size))
                (encoded as Outcome.Success).value
            }
            fuzz("frame-${channel.label}", frames) { ChannelFrames.decode(channel, it) }
        }
        val handshakes = listOf(
            HandshakeMessage.Init(
                HandshakeCodec.MAJOR,
                0,
                WireBytes.of(random.nextBytes(32)),
                WireBytes.of(random.nextBytes(32)),
                WireBytes.of(random.nextBytes(HandshakeCodec.KEM_KEY_SIZE)),
            ),
            HandshakeMessage.Response(
                HandshakeCodec.MAJOR,
                0,
                WireBytes.of(random.nextBytes(32)),
                WireBytes.of(random.nextBytes(32)),
                WireBytes.of(random.nextBytes(HandshakeCodec.KEM_CIPHERTEXT_SIZE)),
                WireBytes.of(random.nextBytes(64)),
            ),
            HandshakeMessage.Finish(WireBytes.of(random.nextBytes(64))),
        ).map(HandshakeCodec::encode) + listOf(
            // v1 (pre-post-quantum) layouts as v0.1.2 sent them: mutations must stay total too.
            byteArrayOf(HandshakeMessage.TYPE_INIT.toByte(), 1, 0) + random.nextBytes(64),
            byteArrayOf(HandshakeMessage.TYPE_RESPONSE.toByte(), 1, 0) + random.nextBytes(128),
        )
        fuzz("handshake", handshakes) { HandshakeCodec.decode(it) }
        val controls = listOf(
            ControlMessage.Ready,
            ControlMessage.Caps(Capabilities(1, 0, 3)),
            ControlMessage.Media(CallMediaState(microphoneOn = true, cameraOn = true)),
            ControlMessage.Ping(5),
        ).map { ControlCodec.encode(it, ProtocolVersion.MINOR) }
        fuzz("control", controls) { input -> ControlCodec.decode(input, minorFor(input)) }
        // ADR-107: both Caps forms, read by a minor-1 receiver as well as this build, from every sender minor.
        val caps = ControlMessage.Caps(Capabilities(7, ProtocolVersion.MINOR, -1L))
        val capsForms = listOf(ControlCodec.encode(caps, 1), ControlCodec.encode(caps, ProtocolVersion.MINOR))
        fuzz("control-caps", capsForms) { input ->
            ControlCodec.decode(input, minorFor(input), ownMinor = 1 + input.size % 2)
        }
    }

    @Test
    fun `chat parsers survive mutation`() {
        val messages = (0 until 32).map { index ->
            val message = ChatGenerators.message.sample(RandomSource.seeded(seed + index)).value
            (ChatCodec.encode(message) as Outcome.Success).value
        }
        fuzz("chat-messages", messages) { input -> ChatCodec.decode(input, minorFor(input)) }
        val frames = (0 until 8).map { index ->
            ChatFrames.encode(ChatFrame.Bundle(ChatGenerators.bundle.sample(RandomSource.seeded(seed + index)).value))
        } + ChatFrames.fragments(ByteArray(9000) { it.toByte() }).map(ChatFrames::encode)
        fuzz("chat-frames", frames) { input -> ChatFrames.decode(input, minorFor(input)) }
        fuzz("chat-envelopes", frames) { input -> ChatEnvelope.decode(input) }
    }

    @Test
    fun `transfer parser survives mutation`() {
        fuzz("transfer", TransferGenerators.seeds(seed, 32)) { input -> TransferCodec.decode(input, minorFor(input)) }
    }

    @Test
    fun `shared sync parser survives mutation`() {
        fuzz("shared", SharedGenerators.seeds(seed, 32)) { input -> SharedCodec.decode(input) }
    }

    @Test
    fun `history parser survives mutation`() {
        fuzz("history", HistoryGenerators.seeds(seed, 32)) { input -> HistoryCodec.decode(input) }
    }

    @Test
    fun `restore parser survives mutation`() {
        fuzz("restore", RestoreGenerators.seeds(seed, 32)) { input -> RestoreCodec.decode(input) }
    }

    @Test
    fun `together parser survives mutation`() {
        fuzz("together", TogetherGenerators.seeds(seed, 32)) { input -> TogetherCodec.decode(input) }
    }

    @Test
    fun `watch parser survives mutation`() {
        fuzz("watch", WatchGenerators.seeds(seed, 32)) { input -> WatchCodec.decode(input) }
        val padded = WatchGenerators.seeds(seed, 16).map { (WatchCodec.padding.pad(it) as Outcome.Success).value }
        fuzz("watch-padded", padded) { input -> WatchCodec.decodePadded(input) }
    }

    @Test
    fun `overlay parser survives mutation`() {
        val seeds = ReactionKind.entries.flatMap { kind ->
            listOf(0, 1, 50, OverlayCodec.MAX_POSITION).map { position ->
                (OverlayCodec.encode(OverlayMessage.Reaction(kind, position)) as Outcome.Success).value
            }
        } + listOf("Hi", "ok \uD83D\uDC4D", "a".repeat(OverlayText.MAX_BYTES), "\u00E9t\u00E9").map { text ->
            // On-screen text (ADR-113): short, emoji, the longest, and two-byte characters.
            (OverlayCodec.encode(OverlayMessage.Text(text)) as Outcome.Success).value
        }
        fuzz("overlay", seeds) { input -> OverlayCodec.decode(input) }
    }

    /** ADR-119: overlay types 3 and 4, the call extras. */
    @Test
    fun `call extras parser survives mutation`() {
        val seeds = listOf(
            CallExtrasMessage.SnapshotAsk(1L),
            CallExtrasMessage.SnapshotAnswer(Long.MIN_VALUE, SnapshotReply.Accept),
            CallExtrasMessage.SnapshotAnswer(2L, SnapshotReply.Unavailable),
            CallExtrasMessage.SnapshotCancel(-3L),
            CallExtrasMessage.Hold(true),
            CallExtrasMessage.Sticker(ByteArray(CallExtrasCodec.HASH_SIZE) { it.toByte() }),
        ).map(CallExtrasCodec::encode)
        fuzz("call-extras", seeds) { input -> CallExtrasCodec.decode(input) }
    }

    @Test
    fun `stream parser survives mutation`() {
        fuzz("stream", StreamGenerators.seeds(seed, 32)) { input -> StreamCodec.decode(input) }
    }

    @Test
    fun `mailbox parsers survive mutation`() {
        val seeds = MailboxGenerators.seeds()
        fuzz("mailbox-frames", seeds) { input -> MailboxCodec.decodeFrame(input) }
        fuzz("mailbox-messages", seeds) { input -> MailboxCodec.decodeMessage(input) }
    }

    /** ADR-106 and ADR-117: every location type, the Find messages and mode included. */
    @Test
    fun `location parser survives mutation`() {
        fuzz("location", LocationPartTwoWireTest.seeds()) { input -> LocationCodec.decode(input) }
    }

    @Test
    fun `unpadding survives mutation`() {
        val seeds = listOf(ByteArray(0), ByteArray(300), ByteArray(4000)).map {
            (SignalingEnvelope.padding.pad(it) as Outcome.Success).value
        }
        fuzz("padding", seeds) { SignalingEnvelope.padding.unpad(it) }
    }

    private fun envelopeSeeds(): List<ByteArray> = listOf(256, 1024, 4096, 12_288).map { bucket ->
        val sealed = bucket + SignalingEnvelope.SEAL_OVERHEAD
        val header = SignalingHeader(WireBytes.of(ByteArray(16)), 1_000, WireBytes.of(ByteArray(16)), sealed)
        SignalingEnvelope.assemble(SignalingEnvelope.encodeHeader(header), ByteArray(sealed), ByteArray(64))
    }

    /**
     * Older, current and newer sender minors in turn (protocol review L1): the newer-minor paths, which ignore unknown
     * types, are fuzzed as well as the strict ones. Derived from the input, so a failure replays from its seed.
     */
    private fun minorFor(input: ByteArray): Int = (input.size % 3 - 1 + ProtocolVersion.MINOR).coerceAtLeast(0)

    private fun fuzz(
        name: String,
        corpus: List<ByteArray>,
        families: Set<ErrorFamily> = setOf(ErrorFamily.Protocol),
        target: (ByteArray) -> Outcome<*>,
    ) {
        val random = Random(seed xor name.hashCode().toLong())
        val deadline = System.nanoTime() + seconds * NANOS_PER_SECOND
        var executions = 0L
        do {
            val input = mutate(corpus[random.nextInt(corpus.size)], random)
            val started = System.nanoTime()
            val outcome = try {
                target(input)
            } catch (thrown: Throwable) {
                throw AssertionError("$name threw on ${input.size} bytes (seed $seed): $thrown", thrown)
            }
            val elapsedMillis = (System.nanoTime() - started) / NANOS_PER_MILLI
            assertTrue("$name took ${elapsedMillis}ms on one input (seed $seed)", elapsedMillis < MAX_MILLIS_PER_INPUT)
            if (outcome is Outcome.Failure) {
                assertTrue(
                    "$name returned a non-protocol error ${outcome.error} (seed $seed)",
                    outcome.error.code.family in families
                )
            }
            executions++
        } while (System.nanoTime() < deadline)
        println("fuzz[$name] seed=$seed executions=$executions")
    }

    private fun mutate(seedInput: ByteArray, random: Random): ByteArray {
        var data = seedInput.copyOf()
        repeat(random.nextInt(1, 6)) {
            data = when (random.nextInt(7)) {
                0 -> data.also {
                    if (it.isNotEmpty()) {
                        val i = random.nextInt(it.size)
                        it[i] = (it[i].toInt() xor (1 shl random.nextInt(8))).toByte()
                    }
                }
                1 -> data.also {
                    if (it.isNotEmpty()) it[random.nextInt(it.size)] = BOUNDARY[random.nextInt(BOUNDARY.size)]
                }
                2 -> data.copyOf(random.nextInt(data.size + 1))
                3 -> data + ByteArray(random.nextInt(1, 64)).also(random::nextBytes)
                4 -> if (data.size < 2) {
                    data
                } else {
                    val start = random.nextInt(data.size - 1)
                    val end = random.nextInt(start + 1, data.size)
                    data + data.copyOfRange(start, end)
                }
                5 -> ByteArray(random.nextInt(0, 512)).also(random::nextBytes)
                else -> data.also {
                    if (it.size >= 2) {
                        val at = random.nextInt(it.size - 1)
                        it[at] = 0xFF.toByte()
                        it[at + 1] = 0xFF.toByte()
                    }
                }
            }
            if (data.size > MAX_INPUT) data = data.copyOf(MAX_INPUT)
        }
        return data
    }

    private companion object {
        const val DEFAULT_SECONDS = 3L
        const val NANOS_PER_SECOND = 1_000_000_000L
        const val NANOS_PER_MILLI = 1_000_000L
        const val MAX_MILLIS_PER_INPUT = 250L
        const val MAX_INPUT = 16 * 1024
        val BOUNDARY = byteArrayOf(0, 1, 0x7F, 0x80.toByte(), 0xFF.toByte(), 0xFE.toByte(), 0x10, 0x28)
    }
}
