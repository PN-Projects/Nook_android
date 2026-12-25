package nook.core.storage.partner

/**
 * Runs just before a pairing ends (a removal, a replacing join or a rolled-back verification), while a session with
 * the partner that is going may still be up. Buddy backup uses it to tell that partner's phone to delete this phone's
 * backup (ADR-104 item 9), because the transaction that ends the pairing deletes everything that could still send it.
 *
 * Best effort and bounded: [RoomPartnerRecords] waits at most [MAX_WAIT_MILLIS], and the pairing ends whatever the
 * notice did. It must never block the removal (fail private: the partner goes either way).
 */
fun interface PairingEndingNotice {
    suspend fun beforePairingEnds()

    companion object {
        /** The longest a removal waits for the notice to go out. */
        const val MAX_WAIT_MILLIS = 5_000L
    }
}
