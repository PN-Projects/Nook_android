package nook.feature.restore

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import nook.core.common.platform.NotificationQuiet
import nook.core.designsystem.secure.DiscreetNotice
import nook.core.designsystem.secure.NoticeOpen
import nook.core.designsystem.secure.NoticeText
import nook.core.history.RestoreStatus
import nook.core.storage.notice.NoticeMirror
import nook.core.storage.notice.RestoreCancelMirror
import java.text.DateFormat
import java.util.Date

/**
 * The security delay's notice on the helping phone (FR-HIST-6, ADR-103): "Restore for your partner's new phone starts
 * at 21:40" with "Cancel restore", while the delay runs. It names no content, no partner and no count; it is private on
 * a secure lock screen and follows discreet mode. None when the person hid Nook's notifications (or before that choice
 * was read, failing closed) or during a Private call (ADR-096); the banner in the chat says the same and also cancels.
 *
 * Cancel is an immutable, explicit broadcast to [RestoreCancelReceiver], declared in the manifest and not exported,
 * so it works after a process death too. Pressing it never removes the notice by itself (ADR-103 amendment, security
 * review H2): the engine records the request where a locked Nook can write it, sends nothing but Cancel from then on,
 * and the notice says "Cancelling" until the engine confirms the restore ended (at the next unlock when locked).
 */
object RestoreDelayNotice {
    /** The engine's cancel, set by [install] in Application.onCreate, which runs before any broadcast is delivered. */
    @Volatile
    private var onCancel: (() -> Unit)? = null

    /**
     * Follows the restore engine's [status] for the life of the process: [known] says whether storage was read yet,
     * [cancelPending] whether a cancel waits for the next unlock, and [hidden] the person's choice to hide Nook's
     * notifications. The notice's button calls [cancel]. Call once.
     *
     * The choice to hide and a Private call ([NotificationQuiet]) are followed too, so a notice they held back is
     * posted once they allow it, and one they arrive on is removed (security re-review L-6).
     */
    @Suppress("LongParameterList") // The engine's three states, the choice to hide, its cancel, and where to follow.
    fun install(
        context: Context,
        status: StateFlow<RestoreStatus>,
        known: StateFlow<Boolean>,
        cancelPending: StateFlow<Boolean>,
        hidden: StateFlow<Boolean>,
        cancel: () -> Unit,
        scope: CoroutineScope,
    ) {
        val app = context.applicationContext
        onCancel = cancel
        scope.launch {
            noticeFlow(status, known, cancelPending, hidden, NotificationQuiet.quiet).collect { notice ->
                when (notice) {
                    DelayNotice.Keep -> Unit
                    DelayNotice.Clear -> clear(app)
                    DelayNotice.Cancelling -> show(app, null)
                    is DelayNotice.Starts -> show(app, notice.at)
                }
            }
        }
    }

    /** The notice's "Cancel restore": the engine keeps the request; without one yet, the request is kept for it. */
    internal fun cancelPressed(context: Context) {
        val cancel = onCancel
        if (cancel != null) cancel() else RestoreCancelMirror(context).request()
    }

    /** [startsAt] null: a cancel waits for the next unlock, so the notice says so and offers no second Cancel. */
    private fun show(context: Context, startsAt: Long?) {
        val choice = NoticeMirror(context)
        val wanted = choice.known() && !choice.hidden() && !NotificationQuiet.quiet.value
        if (!wanted || !allowed(context)) return
        ensureChannel(context)
        val launch = NoticeOpen.intent(context) ?: return
        val open = PendingIntent.getActivity(
            context,
            REQUEST_OPEN,
            launch,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val now = System.currentTimeMillis()
        val (title, body) = when {
            startsAt == null -> context.getString(R.string.restore_notice_cancelling) to
                context.getString(R.string.restore_notice_cancelling_text)
            startsAt > now -> context.getString(R.string.restore_notice_starts, startTime(startsAt, now)) to
                context.getString(R.string.restore_notice_text)
            else -> context.getString(R.string.restore_waiting_title) to context.getString(R.string.restore_notice_text)
        }
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(nook.core.assets.R.drawable.ic_launcher_monochrome)
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
        if (startsAt != null) {
            // Explicit, to the manifest receiver of this package: nothing else can receive or forge it.
            val cancel = PendingIntent.getBroadcast(
                context,
                REQUEST_CANCEL,
                Intent(context, RestoreCancelReceiver::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            builder.addAction(0, context.getString(R.string.restore_cancel), cancel)
        }
        val notification = DiscreetNotice.apply(builder, context, NoticeText(title, body, VISIBILITY)).build()
        // The permission was checked just above; a revocation racing that check throws here and posts nothing.
        try {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
        } catch (_: SecurityException) {
            // Nothing was posted, which is all a revoked permission asks for.
        }
    }

    private fun clear(context: Context) {
        NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID)
    }

    private fun allowed(context: Context): Boolean {
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun ensureChannel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.restore_notice_channel),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            lockscreenVisibility = VISIBILITY
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private const val CHANNEL_ID = "nook.restore"
    private const val NOTIFICATION_ID = 4_501
    private const val REQUEST_OPEN = 4_502
    private const val REQUEST_CANCEL = 4_503
    private const val VISIBILITY = NotificationCompat.VISIBILITY_PRIVATE
}

/** What the notice shows: nothing to change, none, "Cancelling", or the start time. */
internal sealed interface DelayNotice {
    data object Keep : DelayNotice

    data object Clear : DelayNotice

    data object Cancelling : DelayNotice

    data class Starts(val at: Long) : DelayNotice
}

/**
 * A cancel still to settle shows "Cancelling" where the notice belongs (the delay runs, or storage was not read yet),
 * so the person sees it was taken; otherwise the delay's start while it runs. Before storage was first read the
 * notice is left as it is (a process started while Nook is locked still offers Cancel); after, a restore that is not
 * waiting removes it, so a cancel elsewhere (the new phone, a transfer under way) never posts one. While notifications
 * are hidden or a Private call is on ([suppressed]) there is none; when that ends the notice is decided again, so one
 * held back is posted then (security re-review L-6). O(1).
 */
internal fun noticeOf(
    status: RestoreStatus,
    known: Boolean,
    cancelPending: Boolean,
    suppressed: Boolean = false,
): DelayNotice = when {
    suppressed -> DelayNotice.Clear
    cancelPending && (!known || status is RestoreStatus.Waiting) -> DelayNotice.Cancelling
    status is RestoreStatus.Waiting && !cancelPending -> DelayNotice.Starts(status.startsAt)
    known -> DelayNotice.Clear
    else -> DelayNotice.Keep
}

/**
 * What the notice shows as each input changes, once per change: the engine's states, the choice to hide notifications
 * and a Private call ([quiet]), so a notice held back by either is posted once both allow it (security re-review L-6).
 */
internal fun noticeFlow(
    status: Flow<RestoreStatus>,
    known: Flow<Boolean>,
    cancelPending: Flow<Boolean>,
    hidden: Flow<Boolean>,
    quiet: Flow<Boolean>,
): Flow<DelayNotice> = combine(status, known, cancelPending, hidden, quiet) { now, read, pending, hide, calm ->
    noticeOf(now, read, pending, suppressed = hide || calm)
}.distinctUntilChanged()

/** "Cancel restore" on the notice (ADR-103): hands the request to the engine, nothing else. Not exported. */
class RestoreCancelReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        RestoreDelayNotice.cancelPressed(context)
    }
}

/** The start time alone when it is within the day, else with its date. O(1). */
internal fun startTime(startsAt: Long, now: Long): String {
    val format = if (startsAt - now < SAME_DAY_MILLIS) {
        DateFormat.getTimeInstance(DateFormat.SHORT)
    } else {
        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
    }
    return format.format(Date(startsAt))
}

private const val SAME_DAY_MILLIS = 20 * 3_600_000L
