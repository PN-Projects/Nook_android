package nook.core.storage.db

/**
 * Setting keys the chat engine keeps (M5). They live here, not in feature:chat, because revoking a partner resets
 * the pairing-scoped ones in the same transaction that removes the partner (PairingDao.revoke).
 */
object ChatSettingKeys {
    /** The newest incoming message this person has seen. */
    const val READ_MARKER = "chat.readMarker"

    /** The read marker last handed to the partner. */
    const val READ_MARKER_SENT = "chat.readMarkerSent"

    /** Change time of the last own edit, deletion or reaction handed to the partner. */
    const val CHANGES_SENT_AT = "chat.changesSentAt"

    /** The latest change time ever given to an own edit, deletion or reaction (strictly increasing). */
    const val LAST_CHANGE_AT = "chat.lastChangeAt"

    /** Whether message notifications hide that a message arrived at all; a preference, kept across pairings. */
    const val NOTIFICATIONS_HIDDEN = "chat.notificationsHidden"

    /** Reset when the partner changes; [CHANGES_SENT_AT] is then set to the revocation time instead. */
    val PAIRING_SCOPED = listOf(READ_MARKER, READ_MARKER_SENT, CHANGES_SENT_AT)
}
