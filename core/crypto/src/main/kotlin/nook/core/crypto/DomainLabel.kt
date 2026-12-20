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

    // Signaling and pairing (PROTOCOL.md sections 2.6 to 2.8, ADR-039 to ADR-042).
    SignalingSenderTag("nook/v1/signaling/sender-tag"),
    SignalingSeal("nook/v1/signaling/seal"),
    SignalingSignature("nook/v1/signaling/signature"),
    SignalingSignatureMask("nook/v1/signaling/signature-mask"),
    TopicRoom("nook/v1/topic/room"),
    TopicPair("nook/v1/topic/pair"),
    PairingSeal("nook/v1/pair/seal"),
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
