package nook.core.storage.partner

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.crypto.identity.IdentityKeyManager
import nook.core.crypto.identity.LocalIdentityKeys
import nook.core.storage.db.VerificationState

/** What a feature wants to do with the partner; each maps to a gate (ADR-045 item 2). */
enum class PartnerCapability { Chat, Calls, Media, Vault, Watch, Location, Sharing }

/** The partner relationship as the UI and features see it. */
sealed interface PartnerStatus {
    /** Storage is locked or not read yet: nothing is allowed. */
    data object Unknown : PartnerStatus

    data object None : PartnerStatus

    /** [identityHash] is the stable hex fingerprint; it never appears in logs (toString is redacted). */
    class Paired(val identityHash: String, val verified: Boolean) : PartnerStatus {
        override fun equals(other: Any?): Boolean =
            other is Paired && other.identityHash == identityHash && other.verified == verified

        override fun hashCode(): Int = identityHash.hashCode() * 31 + verified.hashCode()

        override fun toString(): String = "Paired(verified=$verified)"
    }
}

/**
 * The one trust policy every feature checks before acting (FR-PAIR-5, FR-PAIR-6, ADR-045). [status] is refreshed on
 * unlock and after every pairing change; [check] is O(1) and never touches storage.
 */
class PartnerTrust(private val records: PartnerRecords) {
    private val state = MutableStateFlow<PartnerStatus>(PartnerStatus.Unknown)
    val status: StateFlow<PartnerStatus> = state.asStateFlow()

    suspend fun refresh(): Outcome<PartnerStatus> = when (val partner = records.partner()) {
        is Outcome.Failure -> {
            state.value = PartnerStatus.Unknown
            partner
        }
        is Outcome.Success -> {
            val row = partner.value
            val next = when {
                row == null -> PartnerStatus.None
                // A Revoked row is never kept (revoke deletes it); treat one defensively as no partner.
                row.verificationState == VerificationState.Revoked -> PartnerStatus.None
                else -> PartnerStatus.Paired(row.identityHash, row.verificationState == VerificationState.Verified)
            }
            state.value = next
            Outcome.Success(next)
        }
    }

    /** Locking forgets the status, so nothing is allowed until storage is read again. */
    fun forget() {
        state.value = PartnerStatus.Unknown
    }

    fun check(capability: PartnerCapability): Outcome<Unit> =
        denial(status.value, capability)?.let { failure(it) } ?: Outcome.Unit

    companion object {
        /** The gate table of ADR-045 item 2; null means allowed. */
        fun denial(status: PartnerStatus, capability: PartnerCapability): ErrorCode? = when (status) {
            PartnerStatus.Unknown -> ErrorCode.STORAGE_LOCKED
            PartnerStatus.None -> ErrorCode.PEER_NO_PARTNER
            is PartnerStatus.Paired -> when {
                status.verified -> null
                capability == PartnerCapability.Chat -> null
                else -> ErrorCode.PEER_UNVERIFIED
            }
        }
    }
}

/**
 * The local long-term identity (FR-PAIR-1, ADR-045 item 5): created once in onboarding, unlocked on demand. Unlocked
 * keys are the caller's to close. Never regenerates silently.
 */
class IdentityStore(private val records: PartnerRecords, private val manager: IdentityKeyManager) {
    suspend fun exists(): Outcome<Boolean> = when (val identity = records.localIdentity()) {
        is Outcome.Failure -> identity
        is Outcome.Success -> Outcome.Success(identity.value != null)
    }

    /**
     * Creates the identity. STORAGE_CONSTRAINT_VIOLATION if one exists; STORAGE_CORRUPT if a partner exists without
     * one (the old identity was lost, and a new one would silently break the pinned relationship).
     */
    suspend fun create(): Outcome<LocalIdentityKeys> {
        when (val existing = records.localIdentity()) {
            is Outcome.Failure -> return existing
            is Outcome.Success -> if (existing.value != null) return failure(ErrorCode.STORAGE_CONSTRAINT_VIOLATION)
        }
        when (val partner = records.partner()) {
            is Outcome.Failure -> return partner
            is Outcome.Success -> if (partner.value != null) return failure(ErrorCode.STORAGE_CORRUPT)
        }
        val (wrapped, keys) = when (val created = manager.create()) {
            is Outcome.Failure -> return created
            is Outcome.Success -> created.value
        }
        return when (val saved = records.saveLocalIdentity(wrapped)) {
            is Outcome.Failure -> {
                keys.close()
                saved
            }
            is Outcome.Success -> Outcome.Success(keys)
        }
    }

    /** STORAGE_NOT_FOUND before onboarding created the identity. */
    suspend fun unlock(): Outcome<LocalIdentityKeys> = when (val identity = records.localIdentity()) {
        is Outcome.Failure -> identity
        is Outcome.Success -> identity.value?.let { manager.unlock(it) } ?: failure(ErrorCode.STORAGE_NOT_FOUND)
    }
}
