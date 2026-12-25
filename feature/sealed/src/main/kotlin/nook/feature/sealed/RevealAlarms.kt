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
import nook.core.common.result.Outcome
import nook.core.crypto.DomainLabel
import nook.core.crypto.SecretBytes
import nook.core.crypto.keystore.AndroidKeystoreKeyWrapper
import nook.core.crypto.keystore.KeyWrapper
import nook.core.protocol.sealed.SealedCodec
import java.util.Base64

/**
 * The opening instants waiting for an alarm, as text (ADR-089): sorted, distinct, at most
 * [SealedLedger.MAX_UPCOMING], each within the letter time range. Total: anything malformed is dropped. O(k log k).
 */
object RevealDues {
    private const val SEPARATOR = ','
    private const val MAX_TEXT = 512

    fun encode(dues: List<Long>): String = normalize(dues).joinToString(SEPARATOR.toString())

    fun decode(text: String?): List<Long> {
        if (text.isNullOrEmpty() || text.length > MAX_TEXT) return emptyList()
        return normalize(text.split(SEPARATOR).mapNotNull(String::toLongOrNull))
    }

    /** What the mirror would hold for [dues]: in range, distinct, sorted, at most [SealedLedger.MAX_UPCOMING]. */
    fun normalize(dues: List<Long>): List<Long> = dues
        .filter { it in SealedCodec.MIN_EPOCH_MILLIS..SealedCodec.MAX_EPOCH_MILLIS + DAY_MILLIS }
        .distinct()
        .sorted()
        .take(SealedLedger.MAX_UPCOMING)

    // A local minute near the end of the range opens up to a day later in the far west.
    private const val DAY_MILLIS = 24L * 60 * 60 * 1000
}

/**
 * The mirror's stored form (ADR-089 item 7, security review M3): the instants' text wrapped (AES-256-GCM in the
 * Keystore, through [KeyWrapper]) under associated data that binds it to this purpose, then Base64. A copy of the
 * preferences file alone reveals nothing. Total: anything that does not open reads as no instants (the letters then
 * open at the next unlock instead of by the alarm). O(k) for k ≤ [SealedLedger.MAX_UPCOMING] instants.
 */
object SealedDues {
    private val AD = DomainLabel.WrapSealedAlarm.associatedData()

    /** The largest stored text accepted: 16 instants, the wrapping and Base64 fit well inside. */
    private const val MAX_STORED = 1_024

    /** [dues] sealed for storage, or null when there is nothing to keep or the key cannot be used. */
    fun seal(dues: List<Long>, wrapper: KeyWrapper): String? {
        val text = RevealDues.encode(dues)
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
            is Outcome.Success -> opened.value.use { plain ->
                plain.read { RevealDues.decode(String(it, Charsets.UTF_8)) }
            }
        }
    }
}

/**
 * The opening instants of sealed letters, outside the encrypted database so that a reboot, or the alarm itself, can
 * arm the next alarm while Nook is closed and locked (ADR-089). Times only: no text, no names, no identifiers, and
 * those sealed ([SealedDues]) under a Keystore key of their own. It needs no user authentication and no unlocked
 * device, since the alarm and the boot receiver run while the phone is locked; a wipe deletes it with every Nook key
 * and the preferences file with every other. In app-private preferences, excluded from backup like every Nook file.
 * Never written in the clear: when the key cannot be used the entry is removed instead.
 */
class RevealMirror(context: Context, private val wrapper: KeyWrapper = AndroidKeystoreKeyWrapper(ALIAS)) {
    private val preferences = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun dues(): List<Long> = SealedDues.open(preferences.getString(KEY, null), wrapper)

    fun write(dues: List<Long>) {
        val sealed = SealedDues.seal(dues, wrapper)
        preferences.edit { if (sealed == null) remove(KEY) else putString(KEY, sealed) }
    }

    private companion object {
        const val FILE = "nook_sealed_alarm"
        const val KEY = "dues"

        /** Keystore alias base; the wrapper adds the "nook." prefix (wiped with every Nook key) and the policy. */
        const val ALIAS = "sealed-alarm"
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

/**
 * [RevealScheduler] for the app: remembers the instants and arms the alarm for the soonest. Skips the work only when
 * this process already armed the alarm and the mirror still holds the same instants: the alarm receiver rewrites the
 * mirror while Nook is closed, and a force stop clears alarms but not the mirror, so either way the next pass re-arms
 * (security review L2). One Keystore unwrap per pass when nothing changed.
 */
class AlarmRevealScheduler(context: Context) : RevealScheduler {
    private val context = context.applicationContext
    private val mirror = RevealMirror(this.context)

    @Volatile
    private var armed = false

    override fun plan(upcoming: List<Long>, now: Long) {
        val wanted = RevealDues.normalize(upcoming)
        if (armed && mirror.dues() == wanted) return
        mirror.write(wanted)
        RevealAlarms.arm(context, wanted.firstOrNull(), now)
        armed = true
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
