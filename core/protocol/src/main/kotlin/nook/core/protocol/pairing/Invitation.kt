package nook.core.protocol.pairing

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.ProtocolVersion
import nook.core.protocol.WireBytes
import nook.core.protocol.text.Base32
import nook.core.protocol.wire.WireWriter
import nook.core.protocol.wire.parseWire
import java.security.MessageDigest

/**
 * A pairing invitation (PROTOCOL.md section 2.5, ADR-044). It carries the one-time pairing secret, so [close] zeroes
 * the secret and string conversion is redacted. Construct only through [InvitationCodec] or [Invitation.create].
 * [restore]: a restore invitation (ADR-072 item 1), made by a paired phone to let its partner's new phone restore;
 * the same body under its own prefix and checksum label, so neither kind ever parses as the other.
 */
class Invitation private constructor(
    val major: Int,
    val minor: Int,
    val expiryMillis: Long,
    val inviterSigningKey: WireBytes,
    val inviterAgreementKey: WireBytes,
    private val secret: ByteArray,
    /** Bit i set: built-in broker i + 1 is a rendezvous hint. */
    val brokerHints: Int,
    val restore: Boolean,
) : AutoCloseable {

    /** A copy of the pairing secret; the caller zeroes it. */
    fun pairingSecret(): ByteArray = secret.copyOf()

    override fun close() = secret.fill(0)

    override fun toString(): String = "Invitation(redacted)"

    companion object {
        /** A new invitation; [pairingSecret] is copied. Validates the same bounds the parser does. */
        fun create(
            expiryMillis: Long,
            inviterSigningKey: ByteArray,
            inviterAgreementKey: ByteArray,
            pairingSecret: ByteArray,
            brokerHints: Int,
            restore: Boolean = false,
        ): Outcome<Invitation> {
            val valid = expiryMillis in 1..InvitationCodec.MAX_EXPIRY &&
                inviterSigningKey.size == InvitationCodec.KEY_SIZE &&
                inviterAgreementKey.size == InvitationCodec.KEY_SIZE &&
                pairingSecret.size == InvitationCodec.SECRET_SIZE &&
                brokerHints in 1..InvitationCodec.MAX_HINTS
            if (!valid) return failure(ErrorCode.PROTOCOL_INVALID_FIELD)
            return Outcome.Success(
                Invitation(
                    ProtocolVersion.MAJOR,
                    ProtocolVersion.MINOR,
                    expiryMillis,
                    WireBytes.of(inviterSigningKey),
                    WireBytes.of(inviterAgreementKey),
                    pairingSecret.copyOf(),
                    brokerHints,
                    restore,
                ),
            )
        }

        @Suppress("LongParameterList") // One parameter per wire field (PROTOCOL.md section 2.5).
        internal fun adopt(
            major: Int,
            minor: Int,
            expiryMillis: Long,
            signing: WireBytes,
            agreement: WireBytes,
            secret: ByteArray,
            hints: Int,
            restore: Boolean,
        ) = Invitation(major, minor, expiryMillis, signing, agreement, secret, hints, restore)
    }
}

/**
 * Binary and text codec for [Invitation] (PROTOCOL.md section 2.5). Total: any input yields an invitation or a typed
 * error, never partial state. Errors: SIGNALING_INVITATION_INVALID for anything malformed (prefix, length, alphabet,
 * checksum, field), PROTOCOL_UNSUPPORTED_VERSION for a well-formed invitation of another major version. Time checks
 * (expired, too far ahead) need a clock and live in core:signaling. Every operation is O(input) with input capped at
 * [MAX_INPUT_LENGTH] characters.
 */
object InvitationCodec {
    const val SIZE = 112
    const val PREFIX = "NOOK1:"

    /** A restore invitation's prefix (ADR-072 item 1). */
    const val RESTORE_PREFIX = "NOOKR1:"
    const val TEXT_LENGTH = 180
    const val MAX_INPUT_LENGTH = 2_048
    const val KEY_SIZE = 32
    const val SECRET_SIZE = 32
    const val CHECKSUM_SIZE = 4
    const val MAX_EXPIRY = 1L shl 53
    const val MAX_HINTS = 0xFFFF

    /**
     * The checksum's domain label (PROTOCOL.md section 2.5). It lives here rather than in core:crypto's DomainLabel
     * because this pure-JVM module has no crypto dependency; it guards against typing errors, not attackers.
     */
    private const val CHECKSUM_LABEL = "nook/v1/pair/invitation"
    private const val RESTORE_CHECKSUM_LABEL = "nook/v1/pair/restore-invitation"
    private const val BODY_SIZE = SIZE - CHECKSUM_SIZE

    fun encode(invitation: Invitation): ByteArray {
        val secret = invitation.pairingSecret()
        try {
            val body = WireWriter(BODY_SIZE)
                .u8(invitation.major)
                .u8(invitation.minor)
                .i64(invitation.expiryMillis)
                .bytes(invitation.inviterSigningKey.toByteArray())
                .bytes(invitation.inviterAgreementKey.toByteArray())
                .bytes(secret)
                .u16(invitation.brokerHints)
                .toByteArray()
            val checksum = checksum(body, invitation.restore)
            val out = body + checksum
            body.fill(0)
            return out
        } finally {
            secret.fill(0)
        }
    }

    /**
     * `NOOK1:` (`NOOKR1:` for a restore invitation) and upper-case base32 (ADR-044 item 2). The returned String cannot
     * be zeroed; keep it short-lived.
     */
    fun toText(encoded: ByteArray, restore: Boolean = false): String {
        require(encoded.size == SIZE) { "Invariant: invitation size" }
        return (if (restore) RESTORE_PREFIX else PREFIX) + Base32.encode(encoded).uppercase()
    }

    /** The prefix decides the kind: a restore code must carry the restore checksum and the reverse (ADR-072). */
    fun parseText(text: CharSequence, knownBrokers: Int): Outcome<Invitation> {
        val restore = isRestoreText(text)
        val bytes = when (val extracted = extract(text)) {
            is Outcome.Failure -> return extracted
            is Outcome.Success -> extracted.value
        }
        return try {
            decode(bytes, knownBrokers, restore)
        } finally {
            bytes.fill(0)
        }
    }

    /** Whether the first code in [text] is a restore code. O(input), input capped like [extract]. */
    fun isRestoreText(text: CharSequence): Boolean = prefixAt(text)?.second == true

    /**
     * Finds the code in [text] (ADR-044 item 2): the first prefix of either kind anywhere, case-insensitive; then
     * spaces, line breaks and hyphens are skipped and exactly [TEXT_LENGTH] base32 characters are taken. What follows
     * them is ignored.
     */
    fun extract(text: CharSequence): Outcome<ByteArray> {
        if (text.length > MAX_INPUT_LENGTH) return invalid()
        val (start, restore) = prefixAt(text) ?: return invalid()
        val code = CharArray(TEXT_LENGTH)
        try {
            var taken = 0
            var index = start + (if (restore) RESTORE_PREFIX else PREFIX).length
            while (taken < TEXT_LENGTH && index < text.length) {
                val char = text[index++]
                when {
                    char in SKIPPED -> Unit
                    Base32.valueOf(char) >= 0 -> code[taken++] = char
                    else -> return invalid()
                }
            }
            if (taken < TEXT_LENGTH) return invalid()
            val bytes = Base32.decode(java.nio.CharBuffer.wrap(code)) ?: return invalid()
            if (bytes.size != SIZE) {
                bytes.fill(0)
                return invalid()
            }
            return Outcome.Success(bytes)
        } finally {
            code.fill(' ')
        }
    }

    /**
     * Checksum first, then version, then every field. [knownBrokers] is the size of the built-in broker list.
     * [restore]: the kind the caller requires; null accepts either (a stored pairing state), told apart by the
     * checksum label.
     */
    fun decode(bytes: ByteArray, knownBrokers: Int, restore: Boolean? = null): Outcome<Invitation> {
        require(knownBrokers in 1..Short.SIZE_BITS) { "Invariant: broker list size" }
        if (bytes.size != SIZE) return invalid()
        val body = bytes.copyOfRange(0, BODY_SIZE)
        try {
            val given = bytes.copyOfRange(BODY_SIZE, SIZE)
            val kind = when {
                restore != true && MessageDigest.isEqual(checksum(body, restore = false), given) -> false
                restore != false && MessageDigest.isEqual(checksum(body, restore = true), given) -> true
                else -> return invalid()
            }
            if (bytes[0].toInt() != ProtocolVersion.MAJOR) return failure(ErrorCode.PROTOCOL_UNSUPPORTED_VERSION)
            val knownMask = (1 shl knownBrokers) - 1
            val parsed = parseWire(body) { reader ->
                val major = reader.u8()
                val minor = reader.u8()
                val expiry = reader.i64()
                val signing = reader.fixed(KEY_SIZE)
                val agreement = reader.fixed(KEY_SIZE)
                val secret = reader.fixed(SECRET_SIZE)
                val hints = reader.u16()
                val fieldsValid = expiry in 1..MAX_EXPIRY && hints and knownMask != 0 &&
                    !allZero(signing) && !allZero(agreement) && !allZero(secret)
                if (!fieldsValid) {
                    secret.fill(0)
                    null
                } else {
                    Invitation.adopt(
                        major,
                        minor,
                        expiry,
                        WireBytes.of(signing),
                        WireBytes.of(agreement),
                        secret,
                        hints,
                        kind,
                    )
                }
            }
            return when (parsed) {
                is Outcome.Failure -> invalid()
                is Outcome.Success -> parsed.value?.let { Outcome.Success(it) } ?: invalid()
            }
        } finally {
            body.fill(0)
        }
    }

    private val SKIPPED = charArrayOf(' ', '\n', '\r', '\t', '-')

    /** The earliest prefix of either kind, and whether it is the restore one; null when there is none. */
    private fun prefixAt(text: CharSequence): Pair<Int, Boolean>? {
        if (text.length > MAX_INPUT_LENGTH) return null
        val plain = text.indexOf(PREFIX, ignoreCase = true)
        val restore = text.indexOf(RESTORE_PREFIX, ignoreCase = true)
        return when {
            restore >= 0 && (plain < 0 || restore < plain) -> restore to true
            plain >= 0 -> plain to false
            else -> null
        }
    }

    private fun checksum(body: ByteArray, restore: Boolean): ByteArray {
        val label = (if (restore) RESTORE_CHECKSUM_LABEL else CHECKSUM_LABEL).toByteArray(Charsets.UTF_8)
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(
            byteArrayOf(
                (label.size ushr BYTE3).toByte(),
                (label.size ushr BYTE2).toByte(),
                (label.size ushr Byte.SIZE_BITS).toByte(),
                label.size.toByte(),
            ),
        )
        digest.update(label)
        digest.update(body)
        return digest.digest().copyOf(CHECKSUM_SIZE)
    }

    private const val BYTE3 = 24
    private const val BYTE2 = 16

    private fun allZero(bytes: ByteArray): Boolean = bytes.all { it.toInt() == 0 }

    private fun invalid(): Outcome<Nothing> = failure(ErrorCode.SIGNALING_INVITATION_INVALID)
}
