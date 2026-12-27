package nook.core.crypto

/**
 * Domain-separation labels (secure-crypto-storage skill, procedure step 2). Every derived key, hash and wrapped blob
 * names its purpose so material from one context can never be accepted in another. The strings are frozen: changing
 * one changes every derived value and breaks the frozen test vectors on purpose.
 */
enum class DomainLabel(val value: String) {
    IdentityFingerprint("nook/v1/identity-fingerprint"),
    WrapIdentitySigning("nook/v1/wrap/identity-signing"),
    WrapIdentityAgreement("nook/v1/wrap/identity-agreement"),
    WrapDatabaseKey("nook/v1/wrap/database-key"),
    WrapVaultKey("nook/v1/wrap/vault-key"),
    VaultFileKey("nook/v1/vault/file-key"),
    VaultFileContent("nook/v1/vault/file-content"),

    // A received item's transfer key while its sealed chunks sit in a partial file (ADR-069 point 9).
    VaultTransferKey("nook/v1/vault/transfer-key"),

    /** The source's restore secret at rest, bound to the partner it serves (ADR-073 item 2). */
    VaultRestoreSecret("nook/v1/vault/restore-media"),

    // Signaling and pairing (PROTOCOL.md sections 2.6 to 2.8, ADR-039 to ADR-042).
    SignalingSenderTag("nook/v1/signaling/sender-tag"),
    SignalingSeal("nook/v1/signaling/seal"),
    SignalingSignature("nook/v1/signaling/signature"),
    SignalingSignatureMask("nook/v1/signaling/signature-mask"),
    TopicRoom("nook/v1/topic/room"),
    TopicPair("nook/v1/topic/pair"),
    PairingSeal("nook/v1/pair/seal"),

    // Pairing handshake (PROTOCOL.md section 2.8.1, ADR-043).
    PairCommit("nook/v1/pair/commit"),
    PairTranscript("nook/v1/pair/transcript"),

    /** TH1 of a handshake started by a restore code (ADR-072 amendment item 14): a relabelled code fails. */
    PairRestoreTranscript("nook/v1/pair/restore-transcript"),
    PairTranscriptFinal("nook/v1/pair/transcript-final"),
    PairHandshake("nook/v1/pair/handshake"),
    PairSignInviter("nook/v1/pair/sign/inviter"),
    PairSignInvitee("nook/v1/pair/sign/invitee"),
    PairConfirmInviter("nook/v1/pair/confirm/inviter"),
    PairConfirmInvitee("nook/v1/pair/confirm/invitee"),
    PairVerifiedInviter("nook/v1/pair/verified/inviter"),
    PairVerifiedInvitee("nook/v1/pair/verified/invitee"),
    PairAbortInviter("nook/v1/pair/abort/inviter"),
    PairAbortInvitee("nook/v1/pair/abort/invitee"),
    PairRelationship("nook/v1/pair/relationship"),
    PairSas("nook/v1/pair/sas"),

    // Keystore-wrapped pairing material at rest (ADR-043 item 11, ADR-045).
    WrapPairingState("nook/v1/wrap/pairing-state"),
    WrapRelationshipSecret("nook/v1/wrap/relationship-secret"),

    // Application session handshake and channel sealing (PROTOCOL.md sections 3.1 and 4, ADR-060). The handshake
    // labels are v2 since the hybrid post-quantum handshake (ADR-062): nothing signed or derived by the v1 handshake
    // can be accepted by v2.
    SessionTranscript("nook/v2/session/transcript"),
    SessionTranscriptFinal("nook/v2/session/transcript-final"),
    SessionHandshake("nook/v2/session/handshake"),
    SessionSignInitiator("nook/v2/session/sign/initiator"),
    SessionSignResponder("nook/v2/session/sign/responder"),
    SessionKemDigest("nook/v2/session/kem"),
    SessionMediaKey("nook/v2/session/media-key"),
    SessionKeyInitiator("nook/v1/session/key/initiator"),
    SessionKeyResponder("nook/v1/session/key/responder"),
    SessionChannelKey("nook/v1/session/channel-key"),
    SessionFrame("nook/v1/session/frame"),

    // Mailbox ratchet and topics (ADR-067, SECURITY_AND_THREAT_MODEL.md section 12).
    MailboxSeed("nook/v1/mailbox/seed"),
    MailboxGeneration("nook/v1/mailbox/generation"),
    MailboxDirectionInitiator("nook/v1/mailbox/direction/initiator"),
    MailboxDirectionResponder("nook/v1/mailbox/direction/responder"),
    MailboxChain("nook/v1/mailbox/chain"),
    MailboxNextDay("nook/v1/mailbox/next-day"),
    MailboxMessageKey("nook/v1/mailbox/message-key"),
    MailboxNextChain("nook/v1/mailbox/next-chain"),
    MailboxFrame("nook/v1/mailbox/frame"),
    MailboxTopicKey("nook/v1/mailbox/topic-key"),
    MailboxTagKey("nook/v1/mailbox/tag-key"),
    MailboxTag("nook/v1/mailbox/tag"),
    MailboxSignKey("nook/v1/mailbox/sign-key"),
    MailboxSignature("nook/v1/mailbox/signature"),
    TopicMailbox("nook/v1/topic/mailbox"),
    WrapMailbox("nook/v1/wrap/mailbox"),

    /**
     * Short messages kept for the chat while Nook is closed (ADR-086): the box (public key and sealed entries, no
     * user authentication) and its private key (an unlocked device), each with its own wrapping key and record.
     */
    WrapEarlyInbox("nook/v1/wrap/early-inbox"),
    WrapEarlyKeys("nook/v1/wrap/early-keys"),

    /** One kept short message, sealed to the box's X25519 key (ADR-086). */
    EarlyInboxEntry("nook/v1/early-inbox/entry"),

    /** The keyed tag that names a kept message without its id, and the pairing a box belongs to (ADR-086). */
    EarlyInboxTag("nook/v1/early-inbox/tag"),
    EarlyInboxPairing("nook/v1/early-inbox/pairing"),

    /** The sealed-letter alarm mirror: opening instants wrapped under their own no-auth Keystore key (ADR-089). */
    WrapSealedAlarm("nook/v1/wrap/sealed-alarm"),

    /** The date reminder mirror: reminder instants wrapped under their own no-auth Keystore key (ADR-110). */
    WrapPlanAlarm("nook/v1/wrap/plan-alarm"),

    // Attachment transfer chunks (ADR-068, PROTOCOL.md section 7).
    TransferChunk("nook/v1/transfer/chunk"),

    /** One restored item's transfer key, derived from the restore secret (ADR-073 item 2). */
    RestoreTransferKey("nook/v1/restore/transfer-key"),

    // Games and activities (core:games, ADR-095): commit-reveal commitments, the per-pairing seed and seeded orders.
    GameCommit("nook/v1/game/commit"),
    GamePairSeed("nook/v1/game/pair-seed"),
    GameOrder("nook/v1/game/order"),

    /** A game's state hash after each move, carried by the next move to catch divergence (ADR-099). */
    GameState("nook/v1/game/state"),

    /** The archive key, Argon2id over the passphrase, bound to the archive header (ADR-082 item 2). */
    ArchiveKey("nook/v1/archive/key"),

    /** An archive's streaming ciphertext, bound to its header (ADR-082 item 2). */
    ArchiveContent("nook/v1/archive/content"),

    /** The keyed name of a film whose watch position this phone remembers (ADR-105). */
    WatchResume("nook/v1/watch/resume"),

    /** The buddy backup key, Argon2id over the recovery code, bound to the blob header (ADR-104). */
    BuddyKey("nook/v1/buddy/key"),

    /** A buddy backup blob's streaming ciphertext, bound to its header (ADR-104). */
    BuddyContent("nook/v1/buddy/content"),

    /** The two check symbols of a recovery code, so a mistyped code is caught before Argon2id runs (ADR-104). */
    BuddyCodeCheck("nook/v1/buddy/code-check"),

    /** The return token that proves the recovery code to the keeping phone, HKDF over the buddy key (ADR-104). */
    BuddyReturnToken("nook/v1/buddy/return-token"),

    /** The owner's buddy backup key at rest, sealed under the vault key for periodic refresh (ADR-104). */
    VaultBuddyKey("nook/v1/vault/buddy-key"),

    /** The location grid's offsets, HKDF over the pairing's grid seed (ADR-106 amendment). */
    LocationGridOffset("nook/v1/location/grid-offset"),

    /** The location grid's secret switching margin for one ordered pair of cells, HKDF over the seed (ADR-106). */
    LocationGridEdge("nook/v1/location/grid-edge"),

    /** Location's stop ledger, outside the database, wrapped under its own no-auth Keystore key (ADR-106 amendment). */
    WrapLocationLedger("nook/v1/wrap/location-ledger"),

    // Intimacy Mode, its own key tier (ADR-109, INTIMACY_MODE.md section 4).

    /** The Intimacy key at rest, wrapped by its own Keystore key that needs fresh user authentication (ADR-109). */
    WrapIntimacyKey("nook/v1/wrap/intimacy-key"),

    /** The Intimacy store's sealed record under the Intimacy key (ADR-109). */
    IntimacyStore("nook/v1/intimacy/store"),

    /** The pair key both phones derive only once both have turned Intimacy Mode on (ADR-109). */
    IntimacyPairKey("nook/v1/intimacy/pair-key"),

    /** One shared value sealed under the pair key, bound to its collection, item type and author (ADR-109). */
    IntimacyValue("nook/v1/intimacy/value"),

    /** The hash of a boundaries topic to an X25519 u-coordinate for the mutual-match exchange (ADR-109). */
    IntimacyMatch("nook/v1/intimacy/match"),
    ;

    val bytes: ByteArray get() = value.toByteArray(Charsets.UTF_8)

    /** Associated data binding [label] to an optional context, length-prefixed so concatenations are unambiguous. */
    fun associatedData(context: ByteArray = EMPTY): ByteArray {
        val label = bytes
        val out = ByteArray(Int.SIZE_BYTES + label.size + context.size)
        writeInt(out, 0, label.size)
        label.copyInto(out, Int.SIZE_BYTES)
        context.copyInto(out, Int.SIZE_BYTES + label.size)
        return out
    }

    private companion object {
        val EMPTY = ByteArray(0)
        const val BYTE_BITS = 8
        const val BYTE_MASK = 0xFF

        fun writeInt(target: ByteArray, offset: Int, value: Int) {
            for (i in 0 until Int.SIZE_BYTES) {
                target[offset + i] = ((value ushr ((Int.SIZE_BYTES - 1 - i) * BYTE_BITS)) and BYTE_MASK).toByte()
            }
        }
    }
}
