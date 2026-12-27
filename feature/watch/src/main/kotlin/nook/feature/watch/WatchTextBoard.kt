package nook.feature.watch

/** One line on screen: shown until [untilMillis] (a monotonic UI clock). [toString] never shows the text. */
internal class ShownText(val id: Long, val text: String, val mine: Boolean, val untilMillis: Long) {
    override fun equals(other: Any?): Boolean = other is ShownText && other.id == id && other.text == text &&
        other.mine == mine && other.untilMillis == untilMillis

    override fun hashCode(): Int = id.hashCode()

    override fun toString(): String = "ShownText($id, mine=$mine)"
}

/**
 * The lines on screen over a film (ADR-113, UX_SPEC.md 3.5), as an immutable value the player swaps on each change.
 * At most [capacity] show; a new one pushes out the oldest. Each shows for [shownMillis]. The partner's are spoken
 * politely, at most one every [announceEveryMillis] ([announcement]); mine are never spoken (the person just wrote
 * them). Every operation is O(capacity) time and space, capacity being 3.
 */
internal data class TextBoard(
    val items: List<ShownText> = emptyList(),
    val announcement: ShownText? = null,
    private val nextId: Long = 0,
    private val announcedAtMillis: Long? = null,
    private val capacity: Int = VISIBLE,
    private val shownMillis: Long = SHOWN_MILLIS,
    private val announceEveryMillis: Long = ANNOUNCE_EVERY_MILLIS,
) {
    /** The earliest time something leaves, or null when nothing shows. */
    val nextExpiryMillis: Long? get() = items.minOfOrNull { it.untilMillis }

    fun add(text: String, mine: Boolean, nowMillis: Long): TextBoard {
        val live = items.filter { it.untilMillis > nowMillis }
        val kept = if (live.size >= capacity) live.drop(live.size - capacity + 1) else live
        val shown = ShownText(nextId, text, mine, nowMillis + shownMillis)
        val announce = !mine && announcedAtMillis.let { it == null || nowMillis - it >= announceEveryMillis }
        return copy(
            items = kept + shown,
            nextId = nextId + 1,
            announcement = if (announce) shown else announcement?.takeIf { it.untilMillis > nowMillis },
            announcedAtMillis = if (announce) nowMillis else announcedAtMillis,
        )
    }

    /** Drops what has had its time; the same value when nothing changed (no recomposition). */
    fun prune(nowMillis: Long): TextBoard {
        val live = items.filter { it.untilMillis > nowMillis }
        val spoken = announcement?.takeIf { it.untilMillis > nowMillis }
        return if (live.size == items.size && spoken === announcement) {
            this
        } else {
            copy(items = live, announcement = spoken)
        }
    }

    companion object {
        /** The lines a screen shows at once (LiveText.VISIBLE). */
        const val VISIBLE = 3

        /** Six seconds on each screen (UX_SPEC.md 3.5). */
        const val SHOWN_MILLIS = 6_000L

        /** TalkBack hears at most one of the partner's lines every two seconds. */
        const val ANNOUNCE_EVERY_MILLIS = 2_000L
    }
}
