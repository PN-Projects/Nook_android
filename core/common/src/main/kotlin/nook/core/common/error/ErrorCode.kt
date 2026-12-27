package nook.core.common.error

/** The closed set of top-level error families (ARCHITECTURE.md section 8). */
enum class ErrorFamily(val idRange: IntRange) {
    Network(1000..1999),
    Signaling(2000..2999),
    Crypto(3000..3999),
    Storage(4000..4999),
    Protocol(5000..5999),
    Peer(6000..6999),
    Media(7000..7999),
    Permission(8000..8999),
    Platform(9000..9999),
}

/**
 * Every error the app can produce. Codes are stable forever: never renumber or reuse a [stableId]; add new codes at
 * the end of their family. [retryable] marks errors where an automatic retry by policy is safe and useful.
 *
 * The Error Presenter maps each code to user-facing copy and a recommended action; view models never build strings.
 */
enum class ErrorCode(val family: ErrorFamily, val stableId: Int, val retryable: Boolean) {
    // Network
    NETWORK_UNAVAILABLE(ErrorFamily.Network, 1000, retryable = true),
    NETWORK_TIMEOUT(ErrorFamily.Network, 1001, retryable = true),
    NETWORK_EGRESS_DENIED(ErrorFamily.Network, 1002, retryable = false),
    NETWORK_TLS_FAILURE(ErrorFamily.Network, 1003, retryable = false),
    NETWORK_RATE_LIMITED(ErrorFamily.Network, 1004, retryable = true),

    // Signaling (rendezvous brokers and the signed envelope)
    SIGNALING_BROKER_UNREACHABLE(ErrorFamily.Signaling, 2000, retryable = true),
    SIGNALING_ALL_BROKERS_DOWN(ErrorFamily.Signaling, 2001, retryable = true),
    SIGNALING_WAIT_TIMEOUT(ErrorFamily.Signaling, 2002, retryable = true),
    SIGNALING_SIGNATURE_INVALID(ErrorFamily.Signaling, 2003, retryable = false),
    SIGNALING_REPLAY_REJECTED(ErrorFamily.Signaling, 2004, retryable = false),
    SIGNALING_TIMESTAMP_OUT_OF_WINDOW(ErrorFamily.Signaling, 2005, retryable = false),
    SIGNALING_RATE_LIMITED(ErrorFamily.Signaling, 2006, retryable = true),
    SIGNALING_UNKNOWN_SENDER(ErrorFamily.Signaling, 2007, retryable = false),

    /** A frame carried the partner's valid signature but did not decrypt or decode: a security event (ADR-039). */
    SIGNALING_AUTHENTICATED_FRAME_INVALID(ErrorFamily.Signaling, 2008, retryable = false),

    /** A frame's timestamp is too far from local time to ever be fresh; dropped before any keyed work (ADR-039). */
    SIGNALING_TIMESTAMP_IMPLAUSIBLE(ErrorFamily.Signaling, 2009, retryable = false),

    // Invitations and pairing (PROTOCOL.md sections 2.5 and 2.8, ADR-043, ADR-044)
    /** The text or image holds no well-formed invitation: prefix, length, alphabet, checksum or a field is wrong. */
    SIGNALING_INVITATION_INVALID(ErrorFamily.Signaling, 2010, retryable = false),
    SIGNALING_INVITATION_EXPIRED(ErrorFamily.Signaling, 2011, retryable = false),

    /** This phone already used this invitation (single use, ADR-044). */
    SIGNALING_INVITATION_USED(ErrorFamily.Signaling, 2012, retryable = false),

    /** The invitation was created by this phone's own identity. */
    SIGNALING_INVITATION_SELF(ErrorFamily.Signaling, 2013, retryable = false),

    /** The partner's phone abandoned pairing (PairAbort); the reason is shown separately. */
    SIGNALING_PAIRING_ABORTED(ErrorFamily.Signaling, 2014, retryable = false),

    // Crypto
    CRYPTO_AUTHENTICATION_FAILED(ErrorFamily.Crypto, 3000, retryable = false),
    CRYPTO_KEY_UNAVAILABLE(ErrorFamily.Crypto, 3001, retryable = false),
    CRYPTO_KEYSTORE_FAILURE(ErrorFamily.Crypto, 3002, retryable = false),
    CRYPTO_FINGERPRINT_MISMATCH(ErrorFamily.Crypto, 3003, retryable = false),
    CRYPTO_NONCE_EXHAUSTED(ErrorFamily.Crypto, 3004, retryable = false),
    CRYPTO_IDENTITY_CHANGED(ErrorFamily.Crypto, 3005, retryable = false),
    CRYPTO_HANDSHAKE_TIMEOUT(ErrorFamily.Crypto, 3006, retryable = true),
    CRYPTO_HANDSHAKE_FAILED(ErrorFamily.Crypto, 3007, retryable = false),
    CRYPTO_USER_AUTHENTICATION_REQUIRED(ErrorFamily.Crypto, 3008, retryable = false),
    CRYPTO_INVALID_KEY_MATERIAL(ErrorFamily.Crypto, 3009, retryable = false),

    /** A person said the safety words differ: the pairing is treated as attacked (ADR-043). */
    CRYPTO_SAS_MISMATCH(ErrorFamily.Crypto, 3010, retryable = false),

    /** Call audio or video could not be end-to-end encrypted, or kept failing authentication (ADR-062). */
    CRYPTO_MEDIA_PROTECTION_FAILED(ErrorFamily.Crypto, 3011, retryable = false),

    /** A chat ratchet message that was already decrypted (a re-send): applied once, never twice (ADR-064). */
    CRYPTO_RATCHET_DUPLICATE(ErrorFamily.Crypto, 3012, retryable = false),

    /** No chat ratchet session with the partner yet, or it was lost: a new one is set up (ADR-064). */
    CRYPTO_RATCHET_NO_SESSION(ErrorFamily.Crypto, 3013, retryable = true),

    // Storage
    STORAGE_IO(ErrorFamily.Storage, 4000, retryable = true),
    STORAGE_FULL(ErrorFamily.Storage, 4001, retryable = false),
    STORAGE_CORRUPT(ErrorFamily.Storage, 4002, retryable = false),
    STORAGE_NOT_FOUND(ErrorFamily.Storage, 4003, retryable = false),
    STORAGE_LOCKED(ErrorFamily.Storage, 4004, retryable = false),
    STORAGE_MIGRATION_FAILED(ErrorFamily.Storage, 4005, retryable = false),
    STORAGE_CONSTRAINT_VIOLATION(ErrorFamily.Storage, 4006, retryable = false),

    /** Storage was wiped in this process; nothing may reopen or recreate it until the process restarts. */
    STORAGE_WIPED(ErrorFamily.Storage, 4007, retryable = false),

    /** Not a Nook archive, or a version or cost parameters this app does not accept (ADR-082 item 1). */
    STORAGE_ARCHIVE_INVALID(ErrorFamily.Storage, 4008, retryable = false),

    /** The passphrase is wrong or the archive is damaged; the format cannot tell which (ADR-082 item 2). */
    STORAGE_ARCHIVE_UNREADABLE(ErrorFamily.Storage, 4009, retryable = false),

    /** The archive was exported by the current partner's phone (ADR-082 item 8). */
    STORAGE_ARCHIVE_FOREIGN(ErrorFamily.Storage, 4010, retryable = false),

    /** A Nook archive of a newer format version than this app reads: update Nook (protocol review M8). */
    STORAGE_ARCHIVE_UNSUPPORTED(ErrorFamily.Storage, 4011, retryable = false),

    /**
     * A short, latency-critical write (an Intimacy Mode consent stance, ADR-109 item 5) did not finish within its own
     * deadline, so its lock was released rather than held behind a stuck read.
     */
    STORAGE_TIMEOUT(ErrorFamily.Storage, 4012, retryable = true),

    // Protocol (wire format)
    PROTOCOL_MALFORMED(ErrorFamily.Protocol, 5000, retryable = false),
    PROTOCOL_TRUNCATED(ErrorFamily.Protocol, 5001, retryable = false),
    PROTOCOL_OVERSIZE(ErrorFamily.Protocol, 5002, retryable = false),
    PROTOCOL_UNSUPPORTED_VERSION(ErrorFamily.Protocol, 5003, retryable = false),
    PROTOCOL_UNKNOWN_TYPE(ErrorFamily.Protocol, 5004, retryable = false),
    PROTOCOL_POISON_THRESHOLD(ErrorFamily.Protocol, 5005, retryable = false),
    PROTOCOL_INVALID_FIELD(ErrorFamily.Protocol, 5006, retryable = false),
    PROTOCOL_TRAILING_BYTES(ErrorFamily.Protocol, 5007, retryable = false),

    // Peer session
    PEER_UNVERIFIED(ErrorFamily.Peer, 6000, retryable = false),
    PEER_REVOKED(ErrorFamily.Peer, 6001, retryable = false),
    PEER_ICE_TIMEOUT(ErrorFamily.Peer, 6002, retryable = true),
    PEER_CONNECTION_FAILED(ErrorFamily.Peer, 6003, retryable = true),
    PEER_ILLEGAL_TRANSITION(ErrorFamily.Peer, 6004, retryable = false),
    PEER_UNREACHABLE(ErrorFamily.Peer, 6005, retryable = true),
    PEER_CLOSED(ErrorFamily.Peer, 6006, retryable = false),
    PEER_INCOMPATIBLE_VERSION(ErrorFamily.Peer, 6007, retryable = false),
    PEER_NO_PARTNER(ErrorFamily.Peer, 6008, retryable = false),

    /** A partner is already paired; re-pairing needs an explicit revoke first (FR-PAIR-6, ADR-045). */
    PEER_ALREADY_PAIRED(ErrorFamily.Peer, 6009, retryable = false),

    /**
     * The partner's shared-collections log disagrees with this phone's (ADR-066): operations claimed but never written,
     * one identity with two contents, or a phone that lost data. That collection stops syncing for the session.
     */
    PEER_STATE_DIVERGED(ErrorFamily.Peer, 6010, retryable = false),

    // Media and watch
    MEDIA_FILE_UNAVAILABLE(ErrorFamily.Media, 7000, retryable = false),
    MEDIA_UNSUPPORTED_FORMAT(ErrorFamily.Media, 7001, retryable = false),
    MEDIA_LINK_TOO_SLOW(ErrorFamily.Media, 7002, retryable = false),
    MEDIA_FINGERPRINT_MISMATCH(ErrorFamily.Media, 7003, retryable = false),
    MEDIA_DECODER_FAILURE(ErrorFamily.Media, 7004, retryable = true),
    MEDIA_SIZE_LIMIT_EXCEEDED(ErrorFamily.Media, 7005, retryable = false),

    // Permissions and device policy
    PERMISSION_DENIED(ErrorFamily.Permission, 8000, retryable = false),
    PERMISSION_PERMANENTLY_DENIED(ErrorFamily.Permission, 8001, retryable = false),
    PERMISSION_SECURE_LOCK_REQUIRED(ErrorFamily.Permission, 8002, retryable = false),
    PERMISSION_BIOMETRIC_UNAVAILABLE(ErrorFamily.Permission, 8003, retryable = false),

    // Platform
    PLATFORM_UNSUPPORTED(ErrorFamily.Platform, 9000, retryable = false),
    PLATFORM_SERVICE_START_FAILED(ErrorFamily.Platform, 9001, retryable = true),
    PLATFORM_INTERNAL(ErrorFamily.Platform, 9002, retryable = false),
    PLATFORM_RESOURCE_EXHAUSTED(ErrorFamily.Platform, 9003, retryable = true),

    // In-app updates (ADR-057)
    /** GitHub answered, but not with a usable update manifest (HTTP error, malformed, unexpected redirect). */
    PLATFORM_UPDATE_CHECK_FAILED(ErrorFamily.Platform, 9004, retryable = true),

    /** The release ships no APK this phone can run. */
    PLATFORM_UPDATE_NO_APK(ErrorFamily.Platform, 9005, retryable = false),

    /** The download does not match the published size or SHA-256, or is not the expected package and version. */
    PLATFORM_UPDATE_VERIFICATION_FAILED(ErrorFamily.Platform, 9006, retryable = true),

    /** The update is signed with a different key than the installed app: this copy is not an official build. */
    PLATFORM_UPDATE_SIGNER_MISMATCH(ErrorFamily.Platform, 9007, retryable = false),

    /** Android's package installer refused or failed the install. */
    PLATFORM_UPDATE_INSTALL_FAILED(ErrorFamily.Platform, 9008, retryable = true),
    ;

    /** Short, stable, content-free identifier suitable for diagnostics and crash records, for example "E3003". */
    val displayCode: String get() = "E$stableId"
}
