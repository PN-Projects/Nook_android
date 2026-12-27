package nook.feature.location

import androidx.core.app.NotificationCompat
import nook.core.designsystem.secure.NoticeText

/**
 * The words of the sharer's persistent notification (LOCATION_SHARING.md principle 2, CLAUDE.md rule 15, ADR-106
 * item 8). Pure: its only inputs are fixed strings and the end time already formatted for display, so no coordinate,
 * no name and no content can reach the notification (acceptance test 7).
 *
 * - Ordinary: "Sharing your location with your partner" / "Until 18:30", private on the lock screen.
 * - Discreet mode (ADR-098): never reduced to "New activity" and never withdrawn, because a share must never be
 *   silent (rule 15 wins). It says only "Location sharing is on" / "Until 18:30", and is secret on the lock screen.
 *
 * - The daily confirmation (ADR-117): from 12 hours after the last confirmation of a share longer than a day, the text
 *   is the reminder "Reminder: still sharing. Open the app and tap Keep sharing by 18:30, or it ends then."
 *   ([confirmBy], formatted), with an action beside Stop that only opens Nook behind its lock (the banner there
 *   confirms; security review). Again only fixed words and a time.
 *
 * O(1).
 */
object LocationNotice {
    /**
     * The string resources, read by the caller. [until] holds one `%1$s` for the formatted end time, [confirm] one for
     * the confirmation deadline.
     */
    data class Words(val title: String, val discreetTitle: String, val until: String, val confirm: String = until)

    fun text(discreet: Boolean, endsAt: String?, words: Words, confirmBy: String? = null): NoticeText = NoticeText(
        title = if (discreet) words.discreetTitle else words.title,
        text = confirmBy?.let { words.confirm.format(it) } ?: endsAt?.let { words.until.format(it) },
        visibility = if (discreet) NotificationCompat.VISIBILITY_SECRET else NotificationCompat.VISIBILITY_PRIVATE,
    )
}
