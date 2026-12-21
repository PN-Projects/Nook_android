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
                ),
            )
        }

        internal fun adopt(
            major: Int,
            minor: Int,
            expiryMillis: Long,
            signing: WireBytes,
            agreement: WireBytes,
            secret: ByteArray,
            hints: Int,
        ) = Invitation(major, minor, expiryMillis, signing, agreement, secret, hints)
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
            val checksum = checksum(body)
            val out = body + checksum
            body.fill(0)
            return out
        } finally {
            secret.fill(0)
        }
    }

    /** `NOOK1:` and upper-case base32 (ADR-044 item 2). The returned String cannot be zeroed; keep it short-lived. */
    fun toText(encoded: ByteArray): String {
        require(encoded.size == SIZE) { "Invariant: invitation size" }
        return PREFIX + Base32.encode(encoded).uppercase()
    }

    fun parseText(text: CharSequence, knownBrokers: Int): Outcome<Invitation> {
        val bytes = when (val extracted = extract(text)) {
            is Outcome.Failure -> return extracted
            is Outcome.Success -> extracted.value
        }
        return try {
            decode(bytes, knownBrokers)
        } finally {
            bytes.fill(0)
        }
    }

    /**
     * Finds the code in [text] (ADR-044 item 2): the prefix anywhere, case-insensitive; then spaces, line breaks and
     * hyphens are skipped and exactly [TEXT_LENGTH] base32 characters are taken. What follows them is ignored.
     */
    fun extract(text: CharSequence): Outcome<ByteArray> {
        if (text.length > MAX_INPUT_LENGTH) return invalid()
        val start = text.indexOf(PREFIX, ignoreCase = true)
        if (start < 0) return invalid()
        val code = CharArray(TEXT_LENGTH)
        try {
            var taken = 0
            var index = start + PREFIX.length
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

    /** Checksum first, then version, then every field. [knownBrokers] is the size of the built-in broker list. */
    fun decode(bytes: ByteArray, knownBrokers: Int): Outcome<Invitation> {
        require(knownBrokers in 1..Short.SIZE_BITS) { "Invariant: broker list size" }
        if (bytes.size != SIZE) return invalid()
        val body = bytes.copyOfRange(0, BODY_SIZE)
        try {
            val expected = checksum(body)
            if (!MessageDigest.isEqual(expected, bytes.copyOfRange(BODY_SIZE, SIZE))) return invalid()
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
                        hints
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

    private fun checksum(body: ByteArray): ByteArray {
        val label = CHECKSUM_LABEL.toByteArray(Charsets.UTF_8)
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
