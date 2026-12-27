package nook.core.storage.location

/**
 * Setting rows of live location (ADR-106, DATA_MODEL.md LocationShare as built). No coordinate is ever stored: the
 * own share row holds its identity, mode, precision and times only, and the partner's points live in memory alone.
 */
object LocationKeys {
    /** This phone's own active share (at most one), so a process death restores it until its end. */
    const val OWN_SHARE = "location.ownShare"

    /** The approximate and city grids' secret offset (16 random bytes, hex), fixed for one pairing. */
    const val GRID_SEED = "location.gridSeed"

    /** "Pause location features": no own share runs and requests are declined. Off by default. */
    const val PAUSED = "location.paused"

    /** "Never accept location requests": every request is declined at once. Off by default. */
    const val NEVER_ACCEPT = "location.neverAccept"

    /** Whether the Location screen may use this phone's own position for distance and direction. Off by default. */
    const val OWN_POSITION = "location.ownPosition"

    /**
     * "Keep updating when not connected" (ADR-117): while the phones have no session, this phone's own share goes to
     * the partner's mailbox through the public brokers (encrypted; brokers see size and timing). Off by default.
     */
    const val MAILBOX = "location.mailbox"

    /**
     * What the partner's last session announced about the mailbox path (ADR-117): "0" not spoken, "1" spoken (Caps bits
     * 31 and 33), "2" spoken with its Companion Link on (bit 24 too), so updates may go to its mailbox. No coordinate.
     */
    const val PARTNER_MAILBOX = "location.partnerMailbox"

    /**
     * Rows that end with the pairing (deleted by resetPairingData): a share was consented to for one partner, and the
     * grid offset must not carry over to the next. The two switches and the own-position choice are this phone's own.
     */
    val PAIRING_SCOPED: List<String> = listOf(OWN_SHARE, GRID_SEED, PARTNER_MAILBOX)
}
