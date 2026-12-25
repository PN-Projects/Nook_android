package nook.core.storage.db

/**
 * Setting keys of buddy backup (ADR-104), kept in the encrypted database's setting table. They live here, not in
 * core:history, because the startup sweep must know which vault and partial files they name, and because ending a
 * pairing deletes them in the same transaction that removes the partner (PairingDao.resetPairingData, run by every
 * path that ends a pairing, and PairingDao.unpair).
 * Values are written and read by core:history's buddy backup only; every key, sealed transfer key and wrapped file key
 * in them is sealed under the vault key, so the database key alone opens none of them.
 */
object BuddyKeys {
    /**
     * Owner: on, what it carries, the blob header, the derived key sealed under the vault key, and the return check
     * (SHA-256 of the return token) that every Keep offer carries.
     */
    const val OWN_STATE = "buddy.own.state"

    /** Owner: the vault file holding the newest built blob (still encrypted under the buddy key inside). */
    const val OWN_FILE = "buddy.own.file"

    /** Owner: the built blob's size, hash, wrapped file key, build time, content fingerprint and its live offer. */
    const val OWN_BLOB = "buddy.own.blob"

    /** Owner: the live offer of the built blob (its id and sealed transfer key), so a cut transfer resumes. */
    const val OWN_OFFER = "buddy.own.offer"

    /** Owner: what the partner's phone last said it keeps, and whether it refused or deleted the latest blob. */
    const val OWN_PARTNER = "buddy.own.partner"

    /** Owner's new phone: the person asked for the backup back; a pending fetch and its partial file. */
    const val FETCH_WANTED = "buddy.fetch.wanted"

    /**
     * Owner's new phone: the header the keeper described and the key derived from the typed recovery code, sealed under
     * the vault key bound to that header. Each Fetch carries the return token derived from it, and the fetched blob
     * opens with it, so the code is typed once.
     */
    const val FETCH_KEY = "buddy.fetch.key"
    const val FETCH_PENDING = "buddy.fetch.pending"
    const val FETCH_PARTIAL = "buddy.fetch.partial"

    /** Owner's new phone: the fetched blob in the vault (opaque until the recovery code opens it) and its facts. */
    const val FETCH_FILE = "buddy.fetch.file"
    const val FETCH_BLOB = "buddy.fetch.blob"

    /** Owner's new phone: the hash of the backup already restored here, so it is not offered as available again. */
    const val FETCH_RESTORED = "buddy.fetch.restored"

    /** Keeper: the partner's blob in the vault (opaque bytes) and its facts, including the pairing it belongs to. */
    const val HELD_FILE = "buddy.held.file"
    const val HELD_BLOB = "buddy.held.blob"

    /** Keeper: a newer blob on its way (the kept one stays until it is whole and verified) and its partial file. */
    const val HELD_PENDING = "buddy.held.pending"
    const val HELD_PARTIAL = "buddy.held.partial"

    /** Keeper: the live Return offer to the owner's new phone (its id and sealed transfer key), for resuming. */
    const val HELD_RETURN = "buddy.held.return"

    /** Keeper: the person deleted the partner's blob while apart; the partner's phone is told at the next session. */
    const val HELD_DELETE_OWED = "buddy.held.deleteOwed"

    /** Vault files named by buddy backup: the startup sweep keeps them. */
    val VAULT_FILES = listOf(OWN_FILE, FETCH_FILE, HELD_FILE)

    /** Partial transfer files named by buddy backup: the startup sweep keeps them (they resume). */
    val PARTIAL_FILES = listOf(FETCH_PARTIAL, HELD_PARTIAL)

    /**
     * Deleted whenever a pairing ends (removal or replacement): this phone's own backup was made for that partner,
     * a fetch belongs to the pairing that asked, and a half-received blob (its sealed transfer key in HELD_PENDING)
     * came from the partner that is going. Deleting a wrapped or sealed key crypto-shreds its file at once; the file
     * itself goes at the next startup sweep. Before the transaction, the buddy engine tells a connected partner's
     * phone to delete this phone's backup (ADR-104 item 9).
     */
    val ENDS_WITH_PAIRING = listOf(OWN_STATE, OWN_FILE, OWN_BLOB, OWN_OFFER, OWN_PARTNER) +
        listOf(FETCH_WANTED, FETCH_KEY, FETCH_PENDING, FETCH_PARTIAL, FETCH_FILE, FETCH_BLOB, FETCH_RESTORED) +
        listOf(HELD_PENDING, HELD_PARTIAL, HELD_RETURN, HELD_DELETE_OWED)

    /**
     * Deleted when the person removes their partner (unpairing). A pairing replaced by re-pairing keeps the
     * partner's whole blob for at most the orphan time (ADR-104 item 7), so the owner's new phone can still ask for it.
     */
    val ENDS_WITH_UNPAIR = listOf(HELD_FILE, HELD_BLOB, HELD_PENDING, HELD_PARTIAL)
}
