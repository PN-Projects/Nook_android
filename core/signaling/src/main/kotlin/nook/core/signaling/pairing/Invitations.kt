package nook.core.signaling.pairing

import nook.core.common.error.ErrorCode
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.crypto.ConstantTime
import nook.core.crypto.SecretBytes
import nook.core.crypto.identity.IdentityFingerprint
import nook.core.crypto.identity.LocalIdentityKeys
import nook.core.protocol.pairing.Invitation
import nook.core.protocol.pairing.InvitationCodec
import nook.core.signaling.Brokers
import nook.core.signaling.PairTopic
import nook.core.signaling.Topic
import kotlin.time.Duration.Companion.minutes

/**
 * Invitation rules that need a clock or an identity (ADR-044): creation with a fresh 256-bit pairing secret, the
 * validity window, and the self check. The byte and text formats are in core:protocol's [InvitationCodec].
 */
object Invitations {
    /** FR-PAIR-3: invitations expire after 30 minutes by default. */
    val LIFETIME_MILLIS = 30.minutes.inWholeMilliseconds

    /** Allowance for the inviter's clock running ahead of the invitee's (ADR-044 item 3). */
    val SKEW_ALLOWANCE_MILLIS = 2.minutes.inWholeMilliseconds

    /** Hints for every built-in broker: bit i is Brokers.defaults[i]. */
    val ALL_BROKER_HINTS: Int = (1 shl Brokers.defaults.size) - 1

    /** [restore]: a restore invitation for the partner's new phone (ADR-072 item 1). */
    fun create(
        identity: LocalIdentityKeys,
        nowMillis: Long,
        random: SecureRandomSource,
        restore: Boolean = false,
    ): Outcome<Invitation> {
        val secret = random.nextBytes(InvitationCodec.SECRET_SIZE)
        return try {
            Invitation.create(
                expiryMillis = nowMillis + LIFETIME_MILLIS,
                inviterSigningKey = identity.signing.publicKey,
                inviterAgreementKey = identity.agreement.publicKey,
                pairingSecret = secret,
                brokerHints = ALL_BROKER_HINTS,
                restore = restore,
            )
        } finally {
            secret.fill(0)
        }
    }

    /**
     * Text to a usable invitation for this phone: well formed (core:protocol), not expired, not minted for longer
     * than the lifetime plus skew, and not this phone's own. Revocation is the caller's check (it needs storage).
     */
    fun parse(text: CharSequence, identity: LocalIdentityKeys, nowMillis: Long): Outcome<Invitation> {
        val invitation = when (val parsed = InvitationCodec.parseText(text, Brokers.defaults.size)) {
            is Outcome.Failure -> return parsed
            is Outcome.Success -> parsed.value
        }
        val problem = when {
            nowMillis >= invitation.expiryMillis -> ErrorCode.SIGNALING_INVITATION_EXPIRED
            invitation.expiryMillis > nowMillis + LIFETIME_MILLIS + SKEW_ALLOWANCE_MILLIS ->
                ErrorCode.SIGNALING_INVITATION_INVALID
            ConstantTime.equals(invitation.inviterSigningKey.toByteArray(), identity.signing.publicKey) ||
                ConstantTime.equals(invitation.inviterAgreementKey.toByteArray(), identity.agreement.publicKey) ->
                ErrorCode.SIGNALING_INVITATION_SELF
            else -> null
        }
        if (problem != null) {
            invitation.close()
            return failure(problem)
        }
        return Outcome.Success(invitation)
    }

    fun isExpired(invitation: Invitation, nowMillis: Long): Boolean = nowMillis >= invitation.expiryMillis

    fun inviterFingerprint(invitation: Invitation): IdentityFingerprint = IdentityFingerprint.of(
        invitation.inviterSigningKey.toByteArray(),
        invitation.inviterAgreementKey.toByteArray(),
    )

    /** The first-meeting topic (PROTOCOL.md section 2.7); also the single-use key for an invitation (ADR-044). */
    fun topic(invitation: Invitation): Outcome<Topic> =
        SecretBytes.adopt(invitation.pairingSecret()).use { PairTopic.derive(it) }
}
