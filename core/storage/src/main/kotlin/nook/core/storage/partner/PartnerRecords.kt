package nook.core.storage.partner

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.crypto.identity.WrappedIdentity
import nook.core.storage.StorageSession
import nook.core.storage.db.LocalIdentityEntity
import nook.core.storage.db.PairingSessionEntity
import nook.core.storage.db.PartnerEntity

/** The pending pairing row: an opaque wrapped blob and its deadline (ADR-043 item 11). */
class PendingPairing(wrappedState: ByteArray, val deadline: Long) {
    private val blob = wrappedState.copyOf()
    val wrappedState: ByteArray get() = blob.copyOf()

    override fun toString(): String = "PendingPairing(redacted)"
}

/**
 * Everything pairing and trust need from storage (ADR-043 to ADR-045), as one narrow port so the pairing coordinator
 * is testable on the JVM with an in-memory implementation. Every call fails with STORAGE_LOCKED while locked.
 */
interface PartnerRecords {
    suspend fun localIdentity(): Outcome<WrappedIdentity?>

    /** Refuses to replace an existing identity (STORAGE_CONSTRAINT_VIOLATION). */
    suspend fun saveLocalIdentity(identity: WrappedIdentity): Outcome<Unit>

    suspend fun partner(): Outcome<PartnerEntity?>

    suspend fun pendingPairing(): Outcome<PendingPairing?>

    suspend fun savePendingPairing(wrappedState: ByteArray, deadline: Long): Outcome<Unit>

    suspend fun clearPendingPairing(): Outcome<Unit>

    /**
     * Pins [partner] (Unverified) and saves the pairing state in one transaction. PEER_ALREADY_PAIRED when a
     * different partner exists; re-pinning the same identity is idempotent.
     */
    suspend fun pinPartner(partner: PartnerEntity, wrappedState: ByteArray, deadline: Long): Outcome<Unit>

    /**
     * Marks the pinned partner Verified and replaces the pairing state with the linger state, in one transaction
     * (ADR-047 item 4). False, with nothing changed, when no Unverified row matched.
     */
    suspend fun completeVerification(identityHash: String, lingerState: ByteArray, lingerUntil: Long): Outcome<Boolean>

    /**
     * Deletes the pairing state, and the partner only if it is still Unverified and matches [identityHash]. A null
     * hash deletes any Unverified partner (ADR-047 item 6).
     */
    suspend fun discardUnverified(identityHash: String?): Outcome<Unit>

    /**
     * Removes the current partner (ADR-045 item 4). With [block] that identity can never pair again (ADR-047 item 7).
     * STORAGE_NOT_FOUND when there is none.
     */
    suspend fun revokePartner(nowMillis: Long, block: Boolean): Outcome<Unit>

    /**
     * Undoes a verification during the linger (ADR-047 item 10): removes only the partner with [identityHash] and the
     * linger row, without blocking, and erases chat state with that partner. Idempotent, so a failed attempt can
     * simply be repeated.
     */
    suspend fun rollBackVerification(identityHash: String, nowMillis: Long): Outcome<Unit>

    /**
     * Joining's commit step (ADR-047 item 1): removes (never blocks) the current partner when [replacedHash] is set,
     * records the invitation's [topic] as used and saves the pairing state, all in one transaction.
     */
    @Suppress("LongParameterList") // One value per column the transaction writes.
    suspend fun beginJoin(
        replacedHash: String?,
        nowMillis: Long,
        topic: String,
        invitationExpiry: Long,
        wrappedState: ByteArray,
        deadline: Long,
    ): Outcome<Unit>

    suspend fun isRevoked(identityHash: String): Outcome<Boolean>

    suspend fun isInvitationUsed(topic: String): Outcome<Boolean>

    suspend fun markInvitationUsed(topic: String, expiresAt: Long, nowMillis: Long): Outcome<Unit>
}

/** [PartnerRecords] over the encrypted database. Each call takes one storage lease; transactions are in the DAO. */
class RoomPartnerRecords(private val session: StorageSession) : PartnerRecords {
    override suspend fun localIdentity(): Outcome<WrappedIdentity?> = session.withStorage { storage ->
        storage.database.identityDao().localIdentity()?.let { row ->
            WrappedIdentity(
                signingPublicKey = row.signingPublicKey,
                agreementPublicKey = row.agreementPublicKey,
                wrappedSigningSeed = row.wrappedSigningSeed,
                wrappedAgreementPrivateKey = row.wrappedAgreementKey,
                createdAtEpochMillis = row.createdAt,
                keyEpoch = row.keyEpoch,
            )
        }
    }

    override suspend fun saveLocalIdentity(identity: WrappedIdentity): Outcome<Unit> = flatten {
        session.withStorage { storage ->
            val dao = storage.database.identityDao()
            if (dao.localIdentity() != null) {
                failure(ErrorCode.STORAGE_CONSTRAINT_VIOLATION)
            } else {
                dao.insertLocalIdentity(
                    LocalIdentityEntity(
                        signingPublicKey = identity.signingPublicKey,
                        agreementPublicKey = identity.agreementPublicKey,
                        wrappedSigningSeed = identity.wrappedSigningSeed,
                        wrappedAgreementKey = identity.wrappedAgreementPrivateKey,
                        createdAt = identity.createdAtEpochMillis,
                        keyEpoch = identity.keyEpoch,
                    ),
                )
                Outcome.Unit
            }
        }
    }

    override suspend fun partner(): Outcome<PartnerEntity?> =
        session.withStorage { it.database.identityDao().partner() }

    override suspend fun pendingPairing(): Outcome<PendingPairing?> = session.withStorage { storage ->
        storage.database.pairingDao().pairingSession()?.let { PendingPairing(it.wrappedState, it.deadline) }
    }

    override suspend fun savePendingPairing(wrappedState: ByteArray, deadline: Long): Outcome<Unit> =
        session.withStorage {
            it.database.pairingDao().upsertPairingSession(
                PairingSessionEntity(
                    wrappedState = wrappedState,
                    deadline = deadline
                )
            )
        }

    override suspend fun clearPendingPairing(): Outcome<Unit> =
        session.withStorage { it.database.pairingDao().deletePairingSession() }

    override suspend fun pinPartner(partner: PartnerEntity, wrappedState: ByteArray, deadline: Long): Outcome<Unit> =
        flatten {
            session.withStorage { storage ->
                val existing = storage.database.identityDao().partner()
                if (existing != null && existing.identityHash != partner.identityHash) {
                    failure(ErrorCode.PEER_ALREADY_PAIRED)
                } else {
                    storage.database.pairingDao().pinPartner(
                        partner,
                        PairingSessionEntity(
                            wrappedState = wrappedState,
                            deadline = deadline
                        )
                    )
                    Outcome.Unit
                }
            }
        }

    override suspend fun completeVerification(
        identityHash: String,
        lingerState: ByteArray,
        lingerUntil: Long,
    ): Outcome<Boolean> = session.withStorage {
        val linger = PairingSessionEntity(wrappedState = lingerState, deadline = lingerUntil)
        it.database.pairingDao().completeVerification(identityHash, linger) > 0
    }

    override suspend fun beginJoin(
        replacedHash: String?,
        nowMillis: Long,
        topic: String,
        invitationExpiry: Long,
        wrappedState: ByteArray,
        deadline: Long,
    ): Outcome<Unit> = session.withStorage {
        val pending = PairingSessionEntity(wrappedState = wrappedState, deadline = deadline)
        it.database.pairingDao().beginJoin(replacedHash, nowMillis, topic, invitationExpiry, pending)
    }

    override suspend fun discardUnverified(identityHash: String?): Outcome<Unit> =
        session.withStorage { it.database.pairingDao().discardUnverified(identityHash) }

    override suspend fun revokePartner(nowMillis: Long, block: Boolean): Outcome<Unit> = flatten {
        session.withStorage { storage ->
            val partner = storage.database.identityDao().partner()
            if (partner == null) {
                failure(ErrorCode.STORAGE_NOT_FOUND)
            } else {
                storage.database.pairingDao().revoke(partner.identityHash, nowMillis, block)
                Outcome.Unit
            }
        }
    }

    override suspend fun rollBackVerification(identityHash: String, nowMillis: Long): Outcome<Unit> =
        session.withStorage { it.database.pairingDao().rollBackVerification(identityHash, nowMillis) }

    override suspend fun isRevoked(identityHash: String): Outcome<Boolean> =
        session.withStorage { it.database.pairingDao().isRevoked(identityHash) }

    override suspend fun isInvitationUsed(topic: String): Outcome<Boolean> =
        session.withStorage { it.database.pairingDao().isInvitationUsed(topic) }

    override suspend fun markInvitationUsed(topic: String, expiresAt: Long, nowMillis: Long): Outcome<Unit> =
        session.withStorage { it.database.pairingDao().markInvitationUsed(topic, expiresAt, nowMillis) }

    private inline fun <T> flatten(block: () -> Outcome<Outcome<T>>): Outcome<T> = when (val outer = block()) {
        is Outcome.Failure -> outer
        is Outcome.Success -> outer.value
    }
}
