package nook.core.storage.db

/**
 * Setting keys of Together (M9A, ADR-087). Pairing-scoped: an unpairing deletes them in the same transaction
 * ([PairingDao.resetPairingData]), so a former partner's pulses, questions and "Free to talk" window never stay at rest
 * and never show for the next partner. A restore swap keeps them, like history: it is the same relationship.
 */
object TogetherKeys {
    /** The pairing epoch, a colon, and the Together state in Base64 (feature:together's state codec). */
    const val STATE = "together.state"

    val PAIRING_SCOPED = listOf(STATE)
}
