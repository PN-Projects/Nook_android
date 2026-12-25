package nook.core.designsystem.secure

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import androidx.core.app.NotificationCompat
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import nook.core.common.platform.NotificationQuiet
import nook.core.designsystem.R

/**
 * Discreet mode (FR-SEC-5, ADR-098): what Nook shows outside its own screens gives nothing away.
 *
 * While it is on:
 * - every notification Nook posts says only "New activity": no partner name, no avatar, no kind of event, no body,
 *   and it is hidden on the lock screen ([NotificationCompat.VISIBILITY_SECRET]); see [DiscreetNotice];
 * - below Android 13 Nook's windows carry the secure flag, which is what hides the recents thumbnail there (Android
 *   13 and later never take one, ADR-059), so on those phones screenshots of Nook are blocked too while it is on.
 *
 * The launcher label and icon do not change (ADR-098 item 6: not built).
 *
 * Turning the mode on also reaches what is already showing (security review M, ADR-098 item 7, ADR-102): a
 * notification whose owner keeps it on screen (the Companion Link and its ring, a call in progress, the delivery hold;
 * marked through [DiscreetNotice.applyOwned]) is posted again in the neutral form by that owner, ordered with its own
 * stop, through [OwnedNotice]; every other one (a message, something for you) is withdrawn here, and its owner posts it
 * again, already neutral, on its next event. Nothing here ever posts, so nothing can come back once its owner removed
 * it. Turning it off applies from the next notification posted; those showing keep the neutral words until replaced
 * (fail closed).
 *
 * One switch, not personal data, so it lives in an app-private preferences file like [ScreenCapture]'s, read before
 * any notification can be posted (Application.onCreate) and written synchronously. Until [load] runs the mode counts
 * as on, so nothing posted that early can show more than the neutral text (fail closed). Main thread only for
 * [load] and [set], as the window policy is UI state. O(1) per operation.
 */
object DiscreetMode {
    private const val FILE = "nook_privacy"
    private const val KEY = "discreet_mode"

    /** Off unless the person turns it on. */
    const val DEFAULT_ON = false

    private val onFlow = MutableStateFlow(true)
    private val choiceFlow = MutableStateFlow(DEFAULT_ON)
    private var recentsGuard: AutoCloseable? = null

    /** Whether notifications must be neutral now: true until [load], then the person's choice. */
    val on: StateFlow<Boolean> = onFlow.asStateFlow()

    /** The person's choice, for the Settings switch. */
    val choice: StateFlow<Boolean> = choiceFlow.asStateFlow()

    /** Reads the saved choice. Called once from Application.onCreate; a tiny private file, read synchronously. */
    fun load(context: Context) {
        publish(prefs(context).getBoolean(KEY, DEFAULT_ON))
    }

    fun set(context: Context, on: Boolean) {
        // commit, not apply: a lost write must not turn the mode back off silently.
        prefs(context).edit(commit = true) { putBoolean(KEY, on) }
        publish(on)
        if (on) neutralizePosted(context)
    }

    /** Pure, unit-tested: the window flag is needed to hide the recents thumbnail only below Android 13. */
    fun hidesRecentsWithSecureFlag(discreet: Boolean, sdk: Int): Boolean =
        discreet && sdk < Build.VERSION_CODES.TIRAMISU

    private fun publish(on: Boolean) {
        choiceFlow.value = on
        onFlow.value = on
        val guard = hidesRecentsWithSecureFlag(on, Build.VERSION.SDK_INT)
        if (guard && recentsGuard == null) recentsGuard = ScreenCapture.protect()
        if (!guard) {
            recentsGuard?.close()
            recentsGuard = null
        }
    }

    /**
     * Withdraws every notification Nook shows now that [DiscreetNotice.withdraws] says must go (ADR-102): never posts,
     * so it cannot race an owner's cancel into a fresh or orphaned notice, and needs no [NotificationQuiet] check.
     * Owner-marked notifications are left to their owners, which watch [on], only while an owner is known to hold them
     * (a running foreground service, or an [OwnedNotice] alive in this process); one left by an owner that died is
     * withdrawn. Only Nook's own notifications are visible to it. O(n) for the n notifications Nook shows (a handful:
     * one per kind, each replaced, never stacked).
     */
    private fun neutralizePosted(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val neutralTitle = context.getString(R.string.discreet_notification_title)
        val showing = try {
            manager.activeNotifications
        } catch (_: RuntimeException) {
            return
        }
        showing.forEach { posted ->
            val notification = posted.notification
            val extras = notification.extras
            val current = PostedNotice(
                text = NoticeText(
                    title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty(),
                    text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString(),
                    visibility = notification.visibility,
                ),
                hasPublicVersion = notification.publicVersion != null,
                ownerReposts = extras.getBoolean(DiscreetNotice.EXTRA_OWNER_REPOSTS, false),
                foregroundService = (notification.flags and Notification.FLAG_FOREGROUND_SERVICE) != 0,
                ownerAlive = posted.tag == null && OwnedNotice.isHeld(posted.id),
            )
            if (DiscreetNotice.withdraws(true, current, neutralTitle)) withdraw(manager, posted.tag, posted.id)
        }
    }

    private fun withdraw(manager: NotificationManager, tag: String?, id: Int) {
        try {
            manager.cancel(tag, id)
        } catch (_: RuntimeException) {
            // Nothing more can be done from here; the owner's next post is already neutral.
        }
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
}

/** What a notification says and where it shows (FR-SEC-5). */
data class NoticeText(
    val title: String,
    val text: String?,
    /** A NotificationCompat VISIBILITY_ constant. */
    val visibility: Int,
)

/**
 * The single place that decides a notification's words under discreet mode (FR-SEC-5, ADR-098 item 5). Every notifier
 * passes its ordinary, already neutral text through [content]; with discreet mode on, what comes back is only the
 * neutral title (a string resource, never built from data), no body, and hidden on the lock screen. Pure: the output
 * depends only on its inputs, so no name, avatar or content can reach it from anywhere else. O(1).
 */
object DiscreetNotice {
    fun content(discreet: Boolean, ordinary: NoticeText, neutralTitle: String): NoticeText =
        if (discreet) NoticeText(neutralTitle, null, NotificationCompat.VISIBILITY_SECRET) else ordinary

    /** Notification extra marking a notification whose owner re-posts it under discreet mode (ADR-102). */
    const val EXTRA_OWNER_REPOSTS = "nook.discreet.owner_reposts"

    /**
     * Whether turning the mode on withdraws a notification already showing ([posted]) (ADR-098 item 7, ADR-102). Pure,
     * O(1):
     * - mode off, or already neutral with no separate lock-screen version: false (turning the mode off changes nothing
     *   already shown, fail closed);
     * - marked owner-managed ([applyOwned]) and held by a known owner (a running foreground service, or an
     *   [OwnedNotice] alive in this process): false; its owner posts it again in the neutral form while it still shows
     *   it, ordered with its own stop ([ownerReposts], [OwnedNotice]). The marker alone is not trusted: a ring posted
     *   by a process that has since died has no owner left (security review L1);
     * - anything else (a message, something for you, any unmarked ongoing notice, an orphan): true. Withdrawing never
     *   creates a notification; its owner posts it again, already neutral, on its next event.
     */
    fun withdraws(discreet: Boolean, posted: PostedNotice, neutralTitle: String): Boolean {
        if (!discreet) return false
        val alreadyNeutral = posted.text == content(true, posted.text, neutralTitle) && !posted.hasPublicVersion
        val ownerKeeps = posted.ownerReposts && (posted.foregroundService || posted.ownerAlive)
        return !alreadyNeutral && !ownerKeeps
    }

    /**
     * Whether an owner posts its own notification again in place, neutral, now (ADR-102). Pure, O(1): only with the
     * mode [discreet], only while the owner still [showing] it (never after its stop or cancel, so a re-post can never
     * create a notification nobody owns), and only when it was built in the ordinary form ([shownNeutral] false).
     */
    fun ownerReposts(discreet: Boolean, showing: Boolean, shownNeutral: Boolean): Boolean =
        discreet && showing && !shownNeutral

    /**
     * Sets the title, text and visibility of [builder] from [ordinary] under the current mode. A notification that
     * keeps a separate lock-screen version must not set it while [DiscreetMode.on] (the visibility is secret then).
     */
    fun apply(builder: NotificationCompat.Builder, context: Context, ordinary: NoticeText): NotificationCompat.Builder {
        val shown = content(DiscreetMode.on.value, ordinary, context.getString(R.string.discreet_notification_title))
        return builder.setContentTitle(shown.title).setContentText(shown.text).setVisibility(shown.visibility)
    }

    /**
     * [apply] for a notification its owner keeps on screen and re-posts itself (ADR-102), with the mode read once by
     * the caller ([discreet]) so it can record what it built in its [OwnedNotice]. Marks the notification so that
     * [DiscreetMode] leaves it to its owner, and sets onlyAlertOnce, so a re-post in place never alerts again.
     */
    fun applyOwned(
        builder: NotificationCompat.Builder,
        context: Context,
        ordinary: NoticeText,
        discreet: Boolean,
    ): NotificationCompat.Builder {
        val shown = content(discreet, ordinary, context.getString(R.string.discreet_notification_title))
        return builder.setContentTitle(shown.title)
            .setContentText(shown.text)
            .setVisibility(shown.visibility)
            .setOnlyAlertOnce(true)
            .addExtras(Bundle().apply { putBoolean(EXTRA_OWNER_REPOSTS, true) })
    }
}

/**
 * What an owner knows about one notification [id] (posted with no tag) that it keeps on screen, for re-posting it under
 * discreet mode (ADR-102).
 *
 * Not thread-safe by itself: the owner calls every method under the one lock, or on the one thread, that also orders
 * its post and its stop (stopForeground, cancel). [claim] (or [posted]) before or at each post, [ended] before each
 * stop or cancel, and [needsRepost] just before a re-post: so a re-post can never follow the stop. While claimed, the
 * id is held in a process-wide set that [DiscreetMode] reads to tell a living owner from a dead one (thread-safe).
 * O(1), two booleans and one set entry.
 */
class OwnedNotice(private val id: Int) {
    private var showing = false
    private var shownNeutral = false

    /** About to post it: from now [DiscreetMode] leaves it to this owner, even before [posted] (ADR-102). */
    fun claim() {
        hold(id, true)
    }

    /** The owner posted it (startForeground or notify), built with discreet mode [neutral]. */
    fun posted(neutral: Boolean) {
        hold(id, true)
        showing = true
        shownNeutral = neutral
    }

    /** The owner is about to remove it, or its service stops: no re-post from now on. Idempotent. */
    fun ended() {
        showing = false
        hold(id, false)
    }

    /** Whether the owner still shows it. */
    val isShowing: Boolean get() = showing

    /** Whether it was last built in the neutral form. */
    val isNeutral: Boolean get() = shownNeutral

    /** Whether the owner must post it again now, neutral, in place ([DiscreetNotice.ownerReposts]). */
    fun needsRepost(discreet: Boolean): Boolean = DiscreetNotice.ownerReposts(discreet, showing, shownNeutral)

    companion object {
        /** Ids an owner alive in this process holds; empty in a new process, so an orphan is never trusted. */
        private val held = HashSet<Int>()

        /** Whether an owner in this process holds notification [id]. O(1), thread-safe. */
        fun isHeld(id: Int): Boolean = synchronized(held) { id in held }

        private fun hold(id: Int, on: Boolean) {
            synchronized(held) { if (on) held += id else held -= id }
        }
    }
}

/** A notification already showing, as [DiscreetNotice.withdraws] sees it (FR-SEC-5, ADR-098 item 7, ADR-102). */
data class PostedNotice(
    val text: NoticeText,
    /** It carries a separate lock-screen version. */
    val hasPublicVersion: Boolean,
    /** Marked [DiscreetNotice.EXTRA_OWNER_REPOSTS]: its owner re-posts it in the neutral form. */
    val ownerReposts: Boolean,
    /** Notification.FLAG_FOREGROUND_SERVICE: its service runs, so it has an owner. */
    val foregroundService: Boolean = false,
    /** An [OwnedNotice] in this process holds it ([OwnedNotice.isHeld]). */
    val ownerAlive: Boolean = false,
)
