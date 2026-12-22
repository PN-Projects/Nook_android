package nook.core.rtc.session

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure

/**
 * Extracts the DTLS certificate fingerprint from an SDP (SECURITY_AND_THREAT_MODEL.md section 4.3): the session is
 * rejected unless the fingerprint inside the WebRTC description equals the one the partner signed.
 *
 * Total and strict: every `a=fingerprint:` line must be SHA-256 with 32 colon-separated hex bytes, there must be at
 * least one, and all must be equal (a description with two different certificates is refused, so a relay cannot
 * slip in a second one). Input is bounded by the signaling layer (10 KiB). O(n) in the SDP length.
 */
object SdpFingerprint {
    const val SIZE = 32
    private const val PREFIX = "a=fingerprint:"
    private const val ALGORITHM = "sha-256"
    private const val HEX_RADIX = 16
    private const val NIBBLE_BITS = 4

    fun sha256(sdp: String): Outcome<ByteArray> {
        var found: ByteArray? = null
        for (raw in sdp.lineSequence()) {
            val line = raw.trimEnd('\r')
            if (!line.startsWith(PREFIX)) continue
            val parsed = parseLine(line.substring(PREFIX.length))
            val previous = found
            if (parsed == null || (previous != null && !previous.contentEquals(parsed))) {
                return failure(ErrorCode.CRYPTO_FINGERPRINT_MISMATCH)
            }
            found = parsed
        }
        return found?.let { Outcome.Success(it) } ?: failure(ErrorCode.CRYPTO_FINGERPRINT_MISMATCH)
    }

    private fun parseLine(value: String): ByteArray? {
        val space = value.indexOf(' ')
        if (space <= 0 || !value.substring(0, space).equals(ALGORITHM, ignoreCase = true)) return null
        val parts = value.substring(space + 1).trim().split(':')
        if (parts.size != SIZE) return null
        val out = ByteArray(SIZE)
        parts.forEachIndexed { index, part ->
            if (part.length != 2) return null
            val high = Character.digit(part[0], HEX_RADIX)
            val low = Character.digit(part[1], HEX_RADIX)
            if (high < 0 || low < 0) return null
            out[index] = ((high shl NIBBLE_BITS) or low).toByte()
        }
        return out
    }
}
