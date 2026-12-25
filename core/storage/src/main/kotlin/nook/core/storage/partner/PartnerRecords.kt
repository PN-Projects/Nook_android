package nook.core.storage.partner

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.crypto.identity.WrappedIdentity
import nook.core.storage.StorageSession
import nook.core.storage.db.Direction
import nook.core.storage.db.LocalIdentityEntity
import nook.core.storage.db.MessageEntity
import nook.core.storage.db.MessageKind
import nook.core.storage.db.MessageState
import nook.core.storage.db.PairingSessionEntity
import nook.core.storage.db.PartnerEntity
import nook.core.storage.db.RestoreKeys
import nook.core.storage.db.SystemLines
import nook.core.storage.sharing.SharingSettings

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
    suspend fun completeVerification(
        identityHash: String,
        lingerState: ByteArray,
        lingerUntil: Long,
        restoreRequester: Boolean = false,
    ): Outcome<Boolean>

    /**
     * Partner-assisted restore, source side (ADR-072 item 4): blocks the Verified partner and makes [partner] (the
     * same person's new phone) the Verified partner, keeping the history, and adds the permanent chat line with
     * identifier [lineId]. False, with nothing changed, when there is no Verified partner to replace or [partner] is
     * blocked.
     */
    suspend fun replaceForRestore(partner: PartnerEntity, nowMillis: Long, lineId: String): Outcome<Boolean>

    /** A restore's swap left the mailbox to be crypto-shredded (ADR-072 amendment item 15) and it was not yet. */
    suspend fun mailboxWipeOwed(): Outcome<Boolean>

    /** The owed mailbox wipe was done. */
    suspend fun clearMailboxWipeOwed(): Outcome<Unit>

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

/**
 * [PartnerRecords] over the encrypted database. Each call takes one storage lease; transactions are in the DAO.
 *
 * Every call that ends a pairing runs inside [SharingSettings.resettingPairing] when [sharing] is given (ADR-092 item
 * 10): the choices consented to for the old partner read off before the transaction deletes them, so no sender acts
 * on them in between, and they are read again after it. Before that, [notice] (when given) may tell the partner
 * that is going what ends with the pairing (ADR-104 item 9), waiting at most [PairingEndingNotice.MAX_WAIT_MILLIS].
 */
class RoomPartnerRecords(
    private val session: StorageSession,
    private val sharing: SharingSettings? = null,
    private val notice: PairingEndingNotice? = null,
) : PartnerRecords {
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
        restoreRequester: Boolean,
    ): Outcome<Boolean> = session.withStorage {
        val linger = PairingSessionEntity(wrappedState = lingerState, deadline = lingerUntil)
        it.database.pairingDao().completeVerification(identityHash, linger, restoreRequester) > 0
    }

    override suspend fun replaceForRestore(partner: PartnerEntity, nowMillis: Long, lineId: String): Outcome<Boolean> =
        session.withStorage {
            it.database.pairingDao().replaceForRestore(partner, nowMillis, systemLine(lineId, nowMillis))
        }

    override suspend fun mailboxWipeOwed(): Outcome<Boolean> = session.withStorage {
        it.database.pairingDao().setting(RestoreKeys.MAILBOX_WIPE_OWED) != null
    }

    override suspend fun clearMailboxWipeOwed(): Outcome<Unit> = session.withStorage {
        it.database.pairingDao().deleteSettings(listOf(RestoreKeys.MAILBOX_WIPE_OWED))
    }

    /**
     * A permanent chat line (ADR-072 item 4): local only, never sent, never covered by history checks. It is an own,
     * delivered row: an incoming one could become the read position handed to the partner.
     */
    private fun systemLine(id: String, now: Long) = MessageEntity(
        id = id,
        direction = Direction.Outgoing,
        kind = MessageKind.System,
        body = SystemLines.RESTORE_IDENTITY_CHANGED,
        replyTo = null,
        state = MessageState.Delivered,
        failureCode = null,
        createdAt = now,
        sentAt = null,
        deliveredAt = now,
        readAt = null,
        disappearAfterSeconds = null,
        disappearDeadline = null,
        viewOnce = false,
        viewOnceConsumed = false,
        edited = false,
        deleted = false,
        attachmentId = null,
        retryCount = 0,
        nextAttemptAt = null,
    )

    override suspend fun beginJoin(
        replacedHash: String?,
        nowMillis: Long,
        topic: String,
        invitationExpiry: Long,
        wrappedState: ByteArray,
        deadline: Long,
    ): Outcome<Unit> {
        val join: suspend () -> Outcome<Unit> = {
            session.withStorage {
                val pending = PairingSessionEntity(wrappedState = wrappedState, deadline = deadline)
                it.database.pairingDao().beginJoin(replacedHash, nowMillis, topic, invitationExpiry, pending)
            }
        }
        // Only a join that replaces a partner ends a pairing.
        return if (replacedHash != null) endingPairing(join) else join()
    }

    override suspend fun discardUnverified(identityHash: String?): Outcome<Unit> =
        session.withStorage { it.database.pairingDao().discardUnverified(identityHash) }

    override suspend fun revokePartner(nowMillis: Long, block: Boolean): Outcome<Unit> = endingPairing {
        revoke(nowMillis, block)
    }

    private suspend fun revoke(nowMillis: Long, block: Boolean): Outcome<Unit> = flatten {
        session.withStorage { storage ->
            val partner = storage.database.identityDao().partner()
            if (partner == null) {
                failure(ErrorCode.STORAGE_NOT_FOUND)
            } else {
                // Unpairing, not a replacement: the partner's buddy backup goes too (ADR-104 item 7).
                storage.database.pairingDao().unpair(partner.identityHash, nowMillis, block)
                Outcome.Unit
            }
        }
    }

    override suspend fun rollBackVerification(identityHash: String, nowMillis: Long): Outcome<Unit> = endingPairing {
        session.withStorage { it.database.pairingDao().rollBackVerification(identityHash, nowMillis) }
    }

    private suspend fun <T> endingPairing(reset: suspend () -> Outcome<T>): Outcome<T> {
        tellEnding()
        return sharing?.resettingPairing(reset) ?: reset()
    }

    /** Best effort and bounded: the pairing ends whatever the notice did (ENGINEERING_STANDARDS 2.10). */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun tellEnding() {
        val current = notice ?: return
        try {
            withTimeoutOrNull(PairingEndingNotice.MAX_WAIT_MILLIS) { current.beforePairingEnds() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Nothing to report: the removal goes on, and the keeper's own time limit still applies.
        }
    }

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
