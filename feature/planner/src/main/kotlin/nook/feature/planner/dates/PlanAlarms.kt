package nook.feature.planner.dates

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.core.content.edit
import nook.core.common.result.Outcome
import nook.core.crypto.DomainLabel
import nook.core.crypto.SecretBytes
import nook.core.crypto.keystore.AndroidKeystoreKeyWrapper
import nook.core.crypto.keystore.KeyWrapper
import java.util.Base64

/**
 * Reminder instants as text (ADR-110 item 3): sorted, distinct, in the date range, at most
 * [ReminderPlan.MAX_UPCOMING]. Total: anything malformed is dropped. O(k log k).
 */
object PlanDues {
    private const val SEPARATOR = ','
    private const val MAX_TEXT = 512

    fun encode(dues: List<Long>): String = normalize(dues).joinToString(SEPARATOR.toString())

    fun decode(text: String?): List<Long> {
        if (text.isNullOrEmpty() || text.length > MAX_TEXT) return emptyList()
        return normalize(text.split(SEPARATOR).mapNotNull(String::toLongOrNull))
    }

    fun normalize(dues: List<Long>): List<Long> = dues
        .filter { it in DateLimits.MIN_MILLIS - DAY_MILLIS..DateLimits.MAX_MILLIS }
        .distinct()
        .sorted()
        .take(ReminderPlan.MAX_UPCOMING)

    /**
     * [dues] wrapped for storage (AES-256-GCM in the Keystore through [wrapper], bound to its own label), Base64; null
     * when there is nothing to keep or the key cannot be used (then nothing is written in the clear).
     */
    fun seal(dues: List<Long>, wrapper: KeyWrapper): String? {
        val text = encode(dues)
        if (text.isEmpty()) return null
        return SecretBytes.adopt(text.toByteArray(Charsets.UTF_8)).use { plain ->
            when (val wrapped = wrapper.wrap(plain, AD)) {
                is Outcome.Failure -> null
                is Outcome.Success -> Base64.getEncoder().encodeToString(wrapped.value)
            }
        }
    }

    /** The instants in [stored], or none when it is missing, malformed, tampered with or its key is gone. */
    fun open(stored: String?, wrapper: KeyWrapper): List<Long> {
        if (stored.isNullOrEmpty() || stored.length > MAX_STORED) return emptyList()
        val blob = try {
            Base64.getDecoder().decode(stored)
        } catch (_: IllegalArgumentException) {
            return emptyList()
        }
        return when (val opened = wrapper.unwrap(blob, AD)) {
            is Outcome.Failure -> emptyList()
            is Outcome.Success -> opened.value.use { plain -> plain.read { decode(String(it, Charsets.UTF_8)) } }
        }
    }

    private val AD = DomainLabel.WrapPlanAlarm.associatedData()
    private const val MAX_STORED = 1_024
    private const val DAY_MILLIS = 24L * 60 * 60 * 1000
}

/**
 * The reminder instants outside the encrypted database, so a reboot or the alarm itself can arm the next one while
 * Nook is closed and locked (ADR-110 item 3, as ADR-089 item 7). Times only: no title, kind, name or identifier, and
 * those wrapped under a Keystore key of their own (no user authentication, since the receivers run while locked). In
 * app-private preferences, excluded from backup; the wipe deletes the file and the key.
 */
class PlanAlarmMirror(context: Context, private val wrapper: KeyWrapper = AndroidKeystoreKeyWrapper(ALIAS)) {
    private val preferences = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun dues(): List<Long> = PlanDues.open(preferences.getString(KEY, null), wrapper)

    fun write(dues: List<Long>) {
        val sealed = PlanDues.seal(dues, wrapper)
        preferences.edit { if (sealed == null) remove(KEY) else putString(KEY, sealed) }
    }

    private companion object {
        const val FILE = "nook_plan_alarm"
        const val KEY = "dues"
        const val ALIAS = "plan-alarm"
    }
}

/**
 * The reminder alarm: one at a time, on the elapsed-realtime clock (moving the wall clock neither fires it early nor
 * holds it back). Exact only below Android 12, where no permission is needed; from Android 12 inexact
 * (setAndAllowWhileIdle), so it may come some minutes late in Doze. SCHEDULE_EXACT_ALARM is not requested (ADR-089).
 */
object PlanAlarms {
    const val ACTION_REMIND = "nook.feature.planner.REMIND"
    private const val REQUEST = 4_602

    fun arm(context: Context, due: Long?, now: Long) {
        val alarms = context.getSystemService(AlarmManager::class.java) ?: return
        val intent = Intent(context, PlanAlarmReceiver::class.java).setAction(ACTION_REMIND)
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

    /** Below Android 12 exact alarms need no permission; lint cannot see the guard at the only call site. */
    @SuppressLint("MissingPermission")
    private fun armExactBeforeS(alarms: AlarmManager, at: Long, pending: PendingIntent) {
        alarms.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pending)
    }
}

/**
 * [ReminderScheduler] for the app: keeps the instants and arms the alarm for the soonest. It skips the work only when
 * this process armed the alarm and the mirror still holds the same instants (the receiver rewrites the mirror while
 * Nook is closed, and a force stop clears alarms but not the mirror), so any edit that changes a reminder re-arms.
 */
class AlarmReminderScheduler(context: Context) : ReminderScheduler {
    private val context = context.applicationContext
    private val mirror = PlanAlarmMirror(this.context)

    @Volatile
    private var armed = false

    override fun plan(upcoming: List<Long>, now: Long) {
        val wanted = PlanDues.normalize(upcoming.filter { it > now })
        if (armed && mirror.dues() == wanted) return
        mirror.write(wanted)
        PlanAlarms.arm(context, wanted.firstOrNull(), now)
        armed = true
    }
}

/**
 * A reminder came: one neutral notification for every instant that has come, then the alarm for the next. Nook may
 * be closed and locked, so nothing here reads the database. Security: not exported; only Nook's own immutable
 * pending intent reaches it, and any other action is ignored.
 */
class PlanAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != PlanAlarms.ACTION_REMIND) return
        val now = System.currentTimeMillis()
        val mirror = PlanAlarmMirror(context)
        val (due, later) = mirror.dues().partition { it <= now + SLACK_MILLIS }
        // A reminder whose time passed long ago (the phone was off) is not announced late.
        if (due.any { now - it <= STALE_MILLIS }) AndroidPlanNotifier(context).announce()
        mirror.write(later)
        PlanAlarms.arm(context, later.firstOrNull(), now)
    }

    private companion object {
        const val SLACK_MILLIS = 1_000L
        const val STALE_MILLIS = 60L * 60 * 1000
    }
}

/**
 * Arms the reminder alarm again after a reboot or an update (alarms survive neither). Security: not exported; the
 * system still delivers its own protected broadcasts to it, and it carries nothing.
 */
class PlanBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action !in ACTIONS) return
        val now = System.currentTimeMillis()
        val mirror = PlanAlarmMirror(context)
        val later = mirror.dues().filter { it > now }
        mirror.write(later)
        PlanAlarms.arm(context, later.firstOrNull(), now)
    }

    private companion object {
        val ACTIONS = setOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)
    }
}
