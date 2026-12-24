package nook.feature.pairing

import kotlinx.coroutines.yield
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.crypto.identity.WrappedIdentity
import nook.core.storage.db.PartnerEntity
import nook.core.storage.db.REVOKED_IDENTITY_CAP
import nook.core.storage.db.USED_INVITATION_CAP
import nook.core.storage.db.VerificationState
import nook.core.storage.partner.PartnerRecords
import nook.core.storage.partner.PendingPairing

/**
 * [PartnerRecords] in memory, with the same semantics as the Room implementation (single rows, caps, transactions
 * as atomic updates). [locked] simulates the storage lock: every call then fails with STORAGE_LOCKED.
 */
class InMemoryPartnerRecords : PartnerRecords {
    @Volatile
    var locked = false

    /** Fault injection: the next completeVerification or beginJoin fails with this code (then it is cleared). */
    var failCompletion: ErrorCode? = null
    var failBeginJoin: ErrorCode? = null
    var failPin: ErrorCode? = null

    /** Fails this many discard and clear calls (then succeeds). */
    var failDiscards: Int = 0

    var identity: WrappedIdentity? = null
        private set
    var partnerRow: PartnerEntity? = null
        private set

    /** A phone that lost its partner row but kept its identity (the lost phone, in a restore test). */
    fun forgetPartner() {
        partnerRow = null
    }
    var pending: PendingPairing? = null
        private set
    val revoked = LinkedHashMap<String, Long>()
    val used = LinkedHashMap<String, Long>()

    /** Restore (ADR-072): the partner a restore is expected from (requester) or approved for (source), and lines. */
    var restoreRequester: String? = null
        private set
    var restoreSource: String? = null
        private set
    val systemLines = ArrayList<String>()

    // Room always suspends (it hops to its query dispatcher); so does the fake, so cancellation bugs show on the JVM.
    private suspend inline fun <T> open(block: () -> T): Outcome<T> = yield().let {
        if (locked) failure(ErrorCode.STORAGE_LOCKED) else synchronized(this) { Outcome.Success(block()) }
    }

    override suspend fun localIdentity(): Outcome<WrappedIdentity?> = open { identity }

    override suspend fun saveLocalIdentity(identity: WrappedIdentity): Outcome<Unit> = flatten {
        open {
            if (this.identity != null) {
                failure(ErrorCode.STORAGE_CONSTRAINT_VIOLATION)
            } else {
                this.identity = identity
                Outcome.Unit
            }
        }
    }

    override suspend fun partner(): Outcome<PartnerEntity?> = open { partnerRow }

    override suspend fun pendingPairing(): Outcome<PendingPairing?> = open { pending }

    override suspend fun savePendingPairing(wrappedState: ByteArray, deadline: Long): Outcome<Unit> =
        open { pending = PendingPairing(wrappedState, deadline) }

    override suspend fun clearPendingPairing(): Outcome<Unit> = flatten {
        open {
            if (failDiscards > 0) {
                failDiscards--
                return@open failure(ErrorCode.STORAGE_IO)
            }
            pending = null
            Outcome.Unit
        }
    }

    override suspend fun pinPartner(partner: PartnerEntity, wrappedState: ByteArray, deadline: Long): Outcome<Unit> =
        flatten {
            open {
                val existing = partnerRow
                val injected = failPin?.also { failPin = null }
                if (injected != null) {
                    failure(injected)
                } else if (existing != null && existing.identityHash != partner.identityHash) {
                    failure(ErrorCode.PEER_ALREADY_PAIRED)
                } else {
                    partnerRow = partner
                    pending = PendingPairing(wrappedState, deadline)
                    Outcome.Unit
                }
            }
        }

    override suspend fun completeVerification(
        identityHash: String,
        lingerState: ByteArray,
        lingerUntil: Long,
        restoreRequester: Boolean,
    ): Outcome<Boolean> = flatten {
        open {
            failCompletion?.let { code ->
                failCompletion = null
                return@open failure(code)
            }
            val row = partnerRow?.takeIf { it.identityHash == identityHash }
            if (row?.verificationState == VerificationState.Unverified) {
                partnerRow = row.copy(verificationState = VerificationState.Verified)
                pending = PendingPairing(lingerState, lingerUntil)
                if (restoreRequester) this.restoreRequester = identityHash
                Outcome.Success(true)
            } else {
                Outcome.Success(false)
            }
        }
    }

    override suspend fun rollBackVerification(identityHash: String, nowMillis: Long): Outcome<Unit> = flatten {
        open {
            if (failDiscards > 0) {
                failDiscards--
                return@open failure(ErrorCode.STORAGE_IO)
            }
            if (partnerRow?.identityHash == identityHash) partnerRow = null
            pending = null
            Outcome.Unit
        }
    }

    override suspend fun discardUnverified(identityHash: String?): Outcome<Unit> = flatten {
        open {
            if (failDiscards > 0) {
                failDiscards--
                return@open failure(ErrorCode.STORAGE_IO)
            }
            val row = partnerRow?.takeIf { identityHash == null || it.identityHash == identityHash }
            if (row?.verificationState == VerificationState.Unverified) {
                partnerRow = null
            }
            pending = null
            Outcome.Unit
        }
    }

    override suspend fun replaceForRestore(partner: PartnerEntity, nowMillis: Long, lineId: String): Outcome<Boolean> =
        open {
            val old = partnerRow?.takeIf { it.verificationState == VerificationState.Verified }
            if (old == null || old.identityHash == partner.identityHash || partner.identityHash in revoked) {
                false
            } else {
                revoked[old.identityHash] = nowMillis
                partnerRow = partner.copy(pairedAt = old.pairedAt)
                pending = null
                restoreSource = partner.identityHash
                systemLines += lineId
                mailboxWipeOwed = true
                true
            }
        }

    /** A restore's swap owes a mailbox wipe. */
    var mailboxWipeOwed = false

    override suspend fun mailboxWipeOwed(): Outcome<Boolean> = open { mailboxWipeOwed }

    override suspend fun clearMailboxWipeOwed(): Outcome<Unit> = open { mailboxWipeOwed = false }

    override suspend fun revokePartner(nowMillis: Long, block: Boolean): Outcome<Unit> = flatten {
        open {
            val row = partnerRow
            if (row == null) {
                failure(ErrorCode.STORAGE_NOT_FOUND)
            } else {
                removePartner(row, nowMillis, block)
                Outcome.Unit
            }
        }
    }

    override suspend fun beginJoin(
        replacedHash: String?,
        nowMillis: Long,
        topic: String,
        invitationExpiry: Long,
        wrappedState: ByteArray,
        deadline: Long,
    ): Outcome<Unit> = flatten {
        open {
            failBeginJoin?.let { code ->
                failBeginJoin = null
                return@open failure(code)
            }
            if (replacedHash != null) partnerRow?.let { removePartner(it, nowMillis, block = false) }
            markUsed(topic, invitationExpiry, nowMillis)
            pending = PendingPairing(wrappedState, deadline)
            Outcome.Unit
        }
    }

    /** Test hook: the stored pairing blob no longer unwraps (a bug, a format change, or a lost Keystore key). */
    fun corruptPending() {
        pending = pending?.let { PendingPairing(ByteArray(it.wrappedState.size) { 7 }, it.deadline) }
    }

    private fun removePartner(row: PartnerEntity, nowMillis: Long, block: Boolean) {
        partnerRow = null
        pending = null
        restoreRequester = null
        restoreSource = null
        if (block) {
            revoked[row.identityHash] = nowMillis
            while (revoked.size > REVOKED_IDENTITY_CAP) revoked.remove(revoked.keys.first())
        }
    }

    private fun markUsed(topic: String, expiresAt: Long, nowMillis: Long) {
        used.entries.removeIf { it.value <= nowMillis }
        used[topic] = expiresAt
        while (used.size > USED_INVITATION_CAP) used.remove(used.keys.first())
    }

    override suspend fun isRevoked(identityHash: String): Outcome<Boolean> = open { identityHash in revoked }

    override suspend fun isInvitationUsed(topic: String): Outcome<Boolean> = open { topic in used }

    override suspend fun markInvitationUsed(topic: String, expiresAt: Long, nowMillis: Long): Outcome<Unit> =
        open { markUsed(topic, expiresAt, nowMillis) }

    private suspend inline fun <T> flatten(block: () -> Outcome<Outcome<T>>): Outcome<T> {
        yield()
        return when (val outer = block()) {
            is Outcome.Failure -> outer
            is Outcome.Success -> outer.value
        }
    }
}
