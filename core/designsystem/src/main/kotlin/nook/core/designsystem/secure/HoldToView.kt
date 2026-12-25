package nook.core.designsystem.secure

/**
 * Hold to view (FR-MEDIA-12, ADR-101): protected and view-once media are visible only while a finger is held on them.
 * Releasing hides them and counts as closing. People who cannot hold a press (TalkBack, switch access) get a timed
 * reveal instead, which closes the same way when its time is up. A pure state machine: every transition is O(1) and
 * [Closed] is final, so the viewer closes exactly once.
 */
sealed interface HoldToView {
    /** Opened and hidden: nothing of the item is drawn. */
    data object Covered : HoldToView

    /** A finger is down: shown. */
    data object Held : HoldToView

    /** Shown without a held finger until [untilMillis] (the accessible alternative). */
    data class Timed(val untilMillis: Long) : HoldToView

    /** Released, timed out or closed: the viewer goes. */
    data object Closed : HoldToView

    val visible: Boolean get() = this == Held || this is Timed

    /** A finger went down on the item. A timed reveal stays timed: lifting that finger must not close it early. */
    fun press(): HoldToView = if (this == Covered) Held else this

    /** Every finger is up: a held item closes. */
    fun release(): HoldToView = if (this == Held) Closed else this

    /** The accessible reveal: shown for [durationMillis] from [nowMillis], only from covered. */
    fun reveal(nowMillis: Long, durationMillis: Long): HoldToView =
        if (this == Covered) Timed(nowMillis + durationMillis.coerceIn(0, MAX_TIMED_MILLIS)) else this

    /** The clock moved: a timed reveal whose time is up closes. */
    fun tick(nowMillis: Long): HoldToView = if (this is Timed && nowMillis >= untilMillis) Closed else this

    /** Closed by the close button, Back, the lock or the screen going away. */
    fun close(): HoldToView = Closed

    companion object {
        /** How long the accessible reveal shows an item. */
        const val TIMED_MILLIS = 10_000L

        /** The longest timed reveal any caller may ask for. */
        const val MAX_TIMED_MILLIS = 30_000L
    }
}
