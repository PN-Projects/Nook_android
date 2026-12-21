package nook.feature.pairing

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.crypto.SecretBytes
import nook.core.crypto.identity.LocalIdentityKeys
import nook.core.crypto.pairing.PairingKeySchedule
import nook.core.crypto.primitive.X25519
import nook.core.protocol.WireBytes
import nook.core.protocol.pairing.Invitation
import nook.core.protocol.pairing.InvitationCodec
import nook.core.protocol.pairing.PairingEnvelope
import nook.core.protocol.pairing.PairingMessage
import nook.core.protocol.pairing.PairingType
import nook.core.signaling.PairingRole
import nook.core.signaling.pairing.HandshakeResult
import nook.core.signaling.pairing.InviteeStart
import nook.core.signaling.pairing.InviterResponded
import java.io.Closeable
import java.nio.BufferUnderflowException
import java.nio.ByteBuffer

/**
 * The pairing in progress (ADR-043). Every state owns its secrets and zeroes them on [close]. The coordinator
 * persists each state (wrapped) before acting on it, so a lock or process death resumes exactly where it stopped.
 */
internal sealed interface PairingState : Closeable {
    val invitation: Invitation

    /** Inviter: the invitation is out; no acceptable PairInit yet. */
    class InviterWaiting(override val invitation: Invitation) : PairingState {
        override fun close() = invitation.close()
    }

    /** Inviter: answered the first acceptable PairInit; waits for PairConfirm. */
    class InviterAnswered(override val invitation: Invitation, val responded: InviterResponded) : PairingState {
        override fun close() {
            responded.close()
            invitation.close()
        }
    }

    /** Invitee: PairInit is out; waits for PairResponse. */
    class InviteeWaiting(override val invitation: Invitation, val start: InviteeStart) : PairingState {
        override fun close() {
            start.close()
            invitation.close()
        }
    }

    /**
     * Both: the handshake completed and the partner is pinned Unverified; the people compare the safety words.
     * [confirm] is the invitee's PairConfirm, repeated until the inviter's verified token arrives.
     */
    class Comparing(
        override val invitation: Invitation,
        val result: HandshakeResult,
        val confirm: PairingMessage.PairConfirm?,
        val ownConfirmed: Boolean,
        val partnerConfirmed: Boolean,
        val deadline: Long,
    ) : PairingState {
        fun with(
            ownConfirmed: Boolean = this.ownConfirmed,
            partnerConfirmed: Boolean = this.partnerConfirmed,
            deadline: Long = this.deadline,
        ) = Comparing(invitation, result, confirm, ownConfirmed, partnerConfirmed, deadline)

        override fun close() {
            result.close()
            invitation.close()
        }
    }
}

/**
 * Binary form of [PairingState] for the wrapped pairing row. Fixed-size fields only; version 1. Decoding is total:
 * a wrong version, kind, size or field is STORAGE_CORRUPT (the blob is authenticated by the Keystore wrap, so this
 * means a bug or a format change, never an attacker). Intermediate copies of secrets are zeroed.
 */
internal object PairingStateCodec {
    private const val VERSION = 2
    private const val KIND_INVITER_WAITING = 1
    private const val KIND_INVITER_ANSWERED = 2
    private const val KIND_INVITEE_WAITING = 3
    private const val KIND_COMPARING = 4
    private const val FIELD = PairingKeySchedule.FIELD_SIZE
    private const val INIT_SIZE = 4 * FIELD
    private const val RESPONSE_SIZE = 2 * FIELD + PairingEnvelope.SIGNATURE_SIZE + FIELD
    private const val CONFIRM_SIZE = FIELD + PairingEnvelope.SIGNATURE_SIZE + FIELD
    private const val MAX_SIZE = 2 + InvitationCodec.SIZE + INIT_SIZE + RESPONSE_SIZE + 3 * FIELD + CONFIRM_SIZE + 32

    fun encode(state: PairingState): Outcome<ByteArray> {
        val buffer = ByteBuffer.allocate(MAX_SIZE)
        val invitation = InvitationCodec.encode(state.invitation)
        try {
            buffer.put(VERSION.toByte())
            when (state) {
                is PairingState.InviterWaiting -> {
                    buffer.put(KIND_INVITER_WAITING.toByte())
                    buffer.put(invitation)
                }
                is PairingState.InviterAnswered -> {
                    buffer.put(KIND_INVITER_ANSWERED.toByte())
                    buffer.put(invitation)
                    putBody(buffer, state.responded.init).orReturn { return it }
                    putBody(buffer, state.responded.response).orReturn { return it }
                    buffer.put(state.responded.transcript1)
                    state.responded.handshakeSecret.read { buffer.put(it) }
                }
                is PairingState.InviteeWaiting -> {
                    buffer.put(KIND_INVITEE_WAITING.toByte())
                    buffer.put(invitation)
                    state.start.ephemeral.privateKey.read { buffer.put(it) }
                    state.start.nonce.read { buffer.put(it) }
                }
                is PairingState.Comparing -> {
                    buffer.put(KIND_COMPARING.toByte())
                    buffer.put(invitation)
                    buffer.put(state.result.role.id.toByte())
                    buffer.put(state.result.partnerSigningKey)
                    buffer.put(state.result.partnerAgreementKey)
                    buffer.put(state.result.transcript1)
                    buffer.put(state.result.transcript2)
                    state.result.handshakeSecret.read { buffer.put(it) }
                    buffer.put(flag(state.ownConfirmed))
                    buffer.put(flag(state.partnerConfirmed))
                    buffer.putLong(state.deadline)
                    buffer.put(flag(state.confirm != null))
                    state.confirm?.let { putBody(buffer, it).orReturn { failure -> return failure } }
                }
            }
            val out = ByteArray(buffer.position())
            buffer.flip()
            buffer.get(out)
            return Outcome.Success(out)
        } finally {
            invitation.fill(0)
            buffer.array().fill(0)
        }
    }

    /**
     * [identity] rebuilds the invitee's PairInit, whose keys are the identity's public keys. Every secret built along
     * the way is registered in `opened` and closed on any failure, including a truncated blob (re-review L4).
     */
    // One branch per state kind; each validates its own fields.
    @Suppress("CyclomaticComplexMethod", "LongMethod", "ReturnCount")
    fun decode(blob: ByteArray, identity: LocalIdentityKeys, knownBrokers: Int): Outcome<PairingState> {
        if (blob.size > MAX_SIZE) return corrupt()
        val buffer = ByteBuffer.wrap(blob)
        val scratch = mutableListOf<ByteArray>()
        val opened = mutableListOf<AutoCloseable>()
        fun take(size: Int): ByteArray = ByteArray(size).also {
            buffer.get(it)
            scratch += it
        }
        fun secret(size: Int): SecretBytes = SecretBytes.copyOf(take(size)).also { opened += it }
        var state: PairingState? = null
        try {
            if (buffer.get().toInt() != VERSION) return corrupt()
            val kind = buffer.get().toInt()
            val invitation = InvitationCodec.decode(take(InvitationCodec.SIZE), knownBrokers).orReturn {
                return corrupt()
            }
            opened += invitation
            state = when (kind) {
                KIND_INVITER_WAITING -> PairingState.InviterWaiting(invitation)
                KIND_INVITER_ANSWERED -> {
                    val init = body(PairingType.PairInit, take(INIT_SIZE)) as? PairingMessage.PairInit
                    val response = body(PairingType.PairResponse, take(RESPONSE_SIZE)) as? PairingMessage.PairResponse
                    val th1 = take(FIELD)
                    val hs = secret(FIELD)
                    if (init == null || response == null) {
                        null
                    } else {
                        PairingState.InviterAnswered(invitation, InviterResponded(init, response, th1, hs))
                    }
                }
                KIND_INVITEE_WAITING -> {
                    val ephemeralPrivate = secret(FIELD)
                    val nonce = secret(FIELD)
                    val ephemeral = (X25519.keyPairFromPrivate(ephemeralPrivate) as? Outcome.Success)?.value
                    ephemeral?.let { pair ->
                        opened += pair
                        val commitment = nonce.read { PairingKeySchedule.commitment(it) }
                        val init = PairingMessage.PairInit(
                            WireBytes.of(identity.signing.publicKey),
                            WireBytes.of(identity.agreement.publicKey),
                            WireBytes.of(pair.publicKey),
                            WireBytes.of(commitment),
                        )
                        PairingState.InviteeWaiting(invitation, InviteeStart(pair, nonce, init))
                    }
                }
                KIND_COMPARING -> {
                    // Read once: a read inside the lambda would consume a byte per role tried (M3 review fix).
                    val roleId = buffer.get().toInt()
                    val role = PairingRole.entries.firstOrNull { it.id == roleId }
                    val signing = take(FIELD)
                    val agreement = take(FIELD)
                    val th1 = take(FIELD)
                    val th2 = take(FIELD)
                    val hs = secret(FIELD)
                    val own = buffer.get().toInt()
                    val partner = buffer.get().toInt()
                    val deadline = buffer.long
                    val hasConfirm = buffer.get().toInt()
                    val confirm = if (hasConfirm == 1) {
                        body(PairingType.PairConfirm, take(CONFIRM_SIZE)) as? PairingMessage.PairConfirm
                    } else {
                        null
                    }
                    val valid = own in 0..1 && partner in 0..1 && hasConfirm in 0..1 &&
                        (hasConfirm == 0 || confirm != null) && deadline > 0
                    if (role == null || !valid) {
                        null
                    } else {
                        PairingState.Comparing(
                            invitation,
                            HandshakeResult(role, signing, agreement, th1, th2, hs),
                            confirm,
                            own == 1,
                            partner == 1,
                            deadline,
                        )
                    }
                }
                else -> null
            }
            if (state == null || buffer.hasRemaining()) return corrupt()
            return Outcome.Success(state).also { opened.clear() }
        } catch (_: BufferUnderflowException) {
            return corrupt()
        } finally {
            // Empty on success; on any failure every secret built so far is zeroed.
            opened.forEach { it.close() }
            scratch.forEach { it.fill(0) }
        }
    }

    private fun flag(value: Boolean): Byte = if (value) 1 else 0

    private fun putBody(buffer: ByteBuffer, message: PairingMessage): Outcome<Unit> =
        when (val body = PairingEnvelope.encodeBody(message)) {
            is Outcome.Failure -> body
            is Outcome.Success -> {
                buffer.put(body.value)
                body.value.fill(0)
                Outcome.Unit
            }
        }

    private fun body(type: PairingType, bytes: ByteArray): PairingMessage? =
        (PairingEnvelope.decodeBody(type.id, bytes) as? Outcome.Success)?.value

    private fun corrupt(): Outcome<Nothing> = failure(ErrorCode.STORAGE_CORRUPT)

    private inline fun <T> Outcome<T>.orReturn(onFailure: (Outcome.Failure) -> Nothing): T = when (this) {
        is Outcome.Success -> value
        is Outcome.Failure -> onFailure(this)
    }
}
