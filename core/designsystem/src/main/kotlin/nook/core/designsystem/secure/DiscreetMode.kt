package nook.core.designsystem.secure

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.service.notification.StatusBarNotification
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
 * Turning the mode on also reaches what is already showing (security review M, ADR-098 item 7, integration review L5):
 * an ongoing notification (the Companion Link, a call in progress, the delivery hold) is posted again at once in the
 * neutral form, in place (same id, no new alert); every other one (a message, something for you, the ring) is
 * withdrawn, and its owner posts it again, already neutral, on its next event. Withdrawing never races a cancel on
 * another thread into a fresh alert. Turning it off applies from the next notification posted; those showing keep
 * the neutral words until replaced (fail closed).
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
     * Brings every notification Nook shows now into the neutral form as [DiscreetNotice.neutralize] decides: an
     * ongoing one is posted again in place, any other is withdrawn (integration review L5: re-posting one that its
     * owner cancelled on another thread meanwhile, such as the ring at its timeout, would show it again as a fresh
     * alert). One that cannot be rebuilt is withdrawn too (fail closed). [NotificationQuiet] is read for each one just
     * before acting. Only Nook's own notifications are visible to it. O(n) for the n notifications Nook shows (a
     * handful: one per kind, each replaced, never stacked).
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
                ongoing = (notification.flags and Notification.FLAG_ONGOING_EVENT) != 0,
                foregroundService = (notification.flags and Notification.FLAG_FOREGROUND_SERVICE) != 0,
            )
            when (val action = DiscreetNotice.neutralize(true, current, NotificationQuiet.quiet.value, neutralTitle)) {
                NeutralizeAction.Keep -> Unit
                NeutralizeAction.Cancel -> withdraw(manager, posted.tag, posted.id)
                is NeutralizeAction.Repost -> repostInPlace(context, manager, posted, action.text)
            }
        }
    }

    @Suppress("TooGenericExceptionCaught") // A notification that cannot be rebuilt is withdrawn, never left as it was.
    private fun repostInPlace(
        context: Context,
        manager: NotificationManager,
        posted: StatusBarNotification,
        wanted: NoticeText,
    ) {
        try {
            val neutral = Notification.Builder.recoverBuilder(context, posted.notification)
                .setContentTitle(wanted.title)
                .setContentText(wanted.text)
                .setSubText(null)
                .setTicker(null)
                .setVisibility(wanted.visibility)
                .setPublicVersion(null)
                // An update in place: no second sound or heads-up.
                .setOnlyAlertOnce(true)
                .build()
            manager.notify(posted.tag, posted.id, neutral)
        } catch (_: RuntimeException) {
            withdraw(manager, posted.tag, posted.id)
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

    /**
     * What happens to a notification already showing ([posted]) now that the mode is [discreet] (ADR-098 item 7,
     * integration review L5). Pure, O(1):
     * - mode off, or already neutral with no separate lock-screen version: [NeutralizeAction.Keep] (turning the mode
     *   off changes nothing already shown, fail closed; nothing is posted, so nothing can alert again);
     * - a foreground-service notification: [NeutralizeAction.Repost] in place, even while [quiet], because Android
     *   does not let it be withdrawn while its service runs and its words are already content-free;
     * - another ongoing notification: [NeutralizeAction.Repost] in place unless [quiet] (a Private call, ADR-096),
     *   then [NeutralizeAction.Cancel];
     * - anything else (a message, something for you, the ring): [NeutralizeAction.Cancel]. Its owner may have
     *   cancelled it on another thread since it was read, and posting it again would bring it back as a fresh alert;
     *   the owner posts it again, already neutral, on its next event.
     */
    fun neutralize(discreet: Boolean, posted: PostedNotice, quiet: Boolean, neutralTitle: String): NeutralizeAction {
        if (!discreet) return NeutralizeAction.Keep
        val wanted = content(true, posted.text, neutralTitle)
        return when {
            posted.text == wanted && !posted.hasPublicVersion -> NeutralizeAction.Keep
            posted.foregroundService -> NeutralizeAction.Repost(wanted)
            posted.ongoing && !quiet -> NeutralizeAction.Repost(wanted)
            else -> NeutralizeAction.Cancel
        }
    }

    /**
     * Sets the title, text and visibility of [builder] from [ordinary] under the current mode. A notification that
     * keeps a separate lock-screen version must not set it while [DiscreetMode.on] (the visibility is secret then).
     */
    fun apply(builder: NotificationCompat.Builder, context: Context, ordinary: NoticeText): NotificationCompat.Builder {
        val shown = content(DiscreetMode.on.value, ordinary, context.getString(R.string.discreet_notification_title))
        return builder.setContentTitle(shown.title).setContentText(shown.text).setVisibility(shown.visibility)
    }
}

/** A notification already showing, as [DiscreetNotice.neutralize] sees it (FR-SEC-5, ADR-098 item 7). */
data class PostedNotice(
    val text: NoticeText,
    /** It carries a separate lock-screen version. */
    val hasPublicVersion: Boolean,
    /** Notification.FLAG_ONGOING_EVENT. */
    val ongoing: Boolean,
    /** Notification.FLAG_FOREGROUND_SERVICE: Android keeps it while its service runs. */
    val foregroundService: Boolean,
)

/** What turning discreet mode on does to one notification already showing (integration review L5). */
sealed interface NeutralizeAction {
    /** Left as it is: nothing is posted. */
    data object Keep : NeutralizeAction

    /** Withdrawn; its owner posts it again, already neutral, on its next event. */
    data object Cancel : NeutralizeAction

    /** Posted again in place (same id, no new alert) with [text]. */
    data class Repost(val text: NoticeText) : NeutralizeAction
}
