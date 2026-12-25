package nook.feature.sealed

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.core.content.edit
import nook.core.protocol.sealed.SealedCodec

/**
 * The opening instants waiting for an alarm, as text (ADR-089): sorted, distinct, at most
 * [SealedLedger.MAX_UPCOMING], each within the letter time range. Total: anything malformed is dropped. O(k log k).
 */
object RevealDues {
    private const val SEPARATOR = ','
    private const val MAX_TEXT = 512

    fun encode(dues: List<Long>): String = clean(dues).joinToString(SEPARATOR.toString())

    fun decode(text: String?): List<Long> {
        if (text.isNullOrEmpty() || text.length > MAX_TEXT) return emptyList()
        return clean(text.split(SEPARATOR).mapNotNull(String::toLongOrNull))
    }

    private fun clean(dues: List<Long>): List<Long> = dues
        .filter { it in SealedCodec.MIN_EPOCH_MILLIS..SealedCodec.MAX_EPOCH_MILLIS + DAY_MILLIS }
        .distinct()
        .sorted()
        .take(SealedLedger.MAX_UPCOMING)

    // A local minute near the end of the range opens up to a day later in the far west.
    private const val DAY_MILLIS = 24L * 60 * 60 * 1000
}

/**
 * The opening instants of sealed letters, outside the encrypted database so that a reboot, or the alarm itself, can
 * arm the next alarm while Nook is closed and locked (ADR-089). Times only: no text, no names, no identifiers. In
 * app-private preferences, excluded from backup like every Nook file, deleted by the phone wipe.
 */
class RevealMirror(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun dues(): List<Long> = RevealDues.decode(preferences.getString(KEY, null))

    fun write(dues: List<Long>) {
        preferences.edit { putString(KEY, RevealDues.encode(dues)) }
    }

    private companion object {
        const val FILE = "nook_sealed_alarm"
        const val KEY = "dues"
    }
}

/**
 * The reveal alarm (ADR-089). One alarm at a time on the elapsed-realtime clock, so moving the wall clock neither
 * fires it early nor holds it back. Exact (setExactAndAllowWhileIdle) only below Android 12, where no permission is
 * needed. Nook does not declare SCHEDULE_EXACT_ALARM, so from Android 12 the alarm is inexact (setAndAllowWhileIdle)
 * and may come some minutes late in Doze. Opening Nook always checks again at once.
 */
object RevealAlarms {
    const val ACTION_REVEAL = "nook.feature.sealed.REVEAL"
    private const val REQUEST = 4_402

    /** Arms the alarm for [due] (a wall instant; null cancels it), [now] being the trusted wall time. */
    fun arm(context: Context, due: Long?, now: Long) {
        val alarms = context.getSystemService(AlarmManager::class.java) ?: return
        val intent = Intent(context, RevealAlarmReceiver::class.java).setAction(ACTION_REVEAL)
        val pending = PendingIntent.getBroadcast(
            context,
            REQUEST,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        if (due == null) {
            alarms.cancel(pending)
            return
        }
        val at = SystemClock.elapsedRealtime() + (due - now).coerceAtLeast(0)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            armExactBeforeS(alarms, at, pending)
        } else {
            alarms.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pending)
        }
    }

    /**
     * Below Android 12 exact alarms need no permission; the lint check cannot see the version guard at the only call
     * site, hence the suppression. SCHEDULE_EXACT_ALARM stays undeclared (ADR-089).
     */
    @SuppressLint("MissingPermission")
    private fun armExactBeforeS(alarms: AlarmManager, at: Long, pending: PendingIntent) {
        alarms.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pending)
    }
}

/** [RevealScheduler] for the app: remembers the instants and arms the alarm for the soonest. */
class AlarmRevealScheduler(context: Context) : RevealScheduler {
    private val context = context.applicationContext
    private val mirror = RevealMirror(this.context)

    override fun plan(upcoming: List<Long>, now: Long) {
        mirror.write(upcoming)
        RevealAlarms.arm(context, upcoming.minOrNull(), now)
    }
}

/**
 * The reveal alarm went off: the neutral notification for every instant that has come, then the alarm for the next.
 * Nook may be closed and locked, so nothing here reads the database; the screen decides what is actually open when
 * the person comes in (a clock moved forward can bring this notification early, never a letter).
 *
 * Security: not exported (manifest); only Nook's own immutable pending intent reaches it, and any other action is
 * ignored.
 */
class RevealAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != RevealAlarms.ACTION_REVEAL) return
        val now = System.currentTimeMillis()
        val mirror = RevealMirror(context)
        val (due, later) = mirror.dues().partition { it <= now + SLACK_MILLIS }
        if (due.isNotEmpty()) AndroidRevealNotifier(context).announce()
        mirror.write(later)
        RevealAlarms.arm(context, later.firstOrNull(), now)
    }

    private companion object {
        const val SLACK_MILLIS = 1_000L
    }
}

/**
 * Arms the reveal alarm again after a reboot or an update (alarms do not survive either). A letter whose time came
 * while the phone was off is announced at once. Security: not exported; the system still delivers its own protected
 * broadcasts to it, and it carries nothing.
 */
class SealedBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action !in ACTIONS) return
        RevealAlarms.arm(context, RevealMirror(context).dues().firstOrNull(), System.currentTimeMillis())
    }

    private companion object {
        val ACTIONS = setOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)
    }
}
