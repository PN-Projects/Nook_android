package nook.core.storage.db

/**
 * Setting keys the chat engine keeps (M5). They live here, not in feature:chat, because revoking a partner resets
 * the pairing-scoped ones in the same transaction that removes the partner (PairingDao.revoke).
 */
object ChatSettingKeys {
    /** Whether the partner's last session announced its Companion Link on ("1"), so Waiting alerts reach someone. */
    const val PARTNER_ALERTS = "chat.partnerAlerts"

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

    /** The chat's disappearing timer for new messages, in seconds (absent or 0: off), and when it was set (M6). */
    const val DISAPPEAR_SECONDS = "chat.disappearSeconds"
    const val DISAPPEAR_AT = "chat.disappearAt"

    /** The timer change last handed to the partner (or received from it). */
    const val DISAPPEAR_SENT_AT = "chat.disappearSentAt"

    /** Offers are fetched without a tap (off by default, FR-MEDIA-6); a preference, kept across pairings. */
    const val AUTO_ACCEPT_MEDIA = "chat.autoAcceptMedia"

    /** "Pause incoming media": nothing is fetched, offers wait (FR-MEDIA-6); a preference. */
    const val MEDIA_PAUSED = "chat.mediaPaused"

    /** The once-only notice before the first media send was shown (INTIMATE_MEDIA_PROTECTION.md section 6). */
    const val MEDIA_INTRO_SEEN = "chat.mediaIntroSeen"

    /** The first-use warning about gallery originals was shown (FR-MEDIA-9). */
    const val GALLERY_NOTICE_SEEN = "chat.galleryNoticeSeen"

    /** Received items whose Done is still sent again each session, with the sessions so far (protocol review H2). */
    const val TRANSFER_DONE_OWED = "transfer.doneOwed"

    /**
     * ADR-086: ids of the partner's messages the partner deleted, newest last, at most 128 (comma-separated). An early
     * copy of one of them (a SmallChat still waiting on this phone) is never stored afterwards.
     */
    const val WITHDRAWN_IDS = "chat.withdrawnIds"

    /**
     * ADR-086: the oldest message stored after a newer one was read (empty: none). The read marker is not sent while
     * it covers this id, and the next read clears it.
     */
    const val READ_GAP = "chat.readGap"

    /**
     * ADR-108: the partner's pins this phone has already announced with a chat line (message ids, comma-separated, the
     * newest 128). The record only grows, dropping its oldest: a pin removed and made again is not announced again
     * while its id is remembered (amendment, review L4).
     */
    const val PINS_ANNOUNCED = "chat.pinsAnnounced"

    /**
     * ADR-108 amendment (review L2): the hour window of "[Partner] pinned a message" lines, as `start,count` (epoch
     * milliseconds, lines written since). At most PinAnnouncer.MAX_LINES lines are written in one window.
     */
    const val PIN_LINES = "chat.pinLines"

    /**
     * ADR-108 amendment (review L1): pinned messages removed when their disappearing time came whose pins this phone
     * has still to remove (message ids, comma-separated, at most 64). Written in the transaction that removes the row,
     * cleared once the unpin went through, so an unpin lost to a lock or a process death is retried.
     */
    const val PINS_TO_FORGET = "chat.pinsToForget"

    /** Reset when the partner changes; [CHANGES_SENT_AT] is then set to the revocation time instead. */
    val PAIRING_SCOPED = listOf(
        READ_MARKER,
        READ_MARKER_SENT,
        CHANGES_SENT_AT,
        DISAPPEAR_SECONDS,
        DISAPPEAR_AT,
        DISAPPEAR_SENT_AT,
        // Message ids of one pairing: never sent to the next partner (protocol re-review M4).
        TRANSFER_DONE_OWED,
        // What one partner's phone said about its alerts never carries over to the next (ADR-083, review L1).
        PARTNER_ALERTS,
        // Message ids of one pairing (ADR-086).
        WITHDRAWN_IDS,
        READ_GAP,
        // Message ids of one pairing (ADR-108).
        PINS_ANNOUNCED,
        PIN_LINES,
        PINS_TO_FORGET,
    )
}
