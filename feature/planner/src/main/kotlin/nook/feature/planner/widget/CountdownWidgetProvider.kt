package nook.feature.planner.widget

import android.app.AlarmManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.TypedValue
import android.view.View
import android.widget.RemoteViews
import androidx.core.content.edit
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import nook.feature.planner.R
import java.text.NumberFormat

/**
 * The countdown widget's receiver (ADR-114). Not exported: the system's AppWidget service delivers its own update
 * broadcasts to it, and the midnight tick is Nook's own immutable, explicit pending intent. It reads nothing itself;
 * it asks [CountdownWidgets] to draw from what is known now, which never includes a countdown while Nook is locked.
 */
class CountdownWidgetProvider : AppWidgetProvider() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION_TICK || intent.action == ACTION_EXPIRE) {
            widgets(context).refresh()
            return
        }
        super.onReceive(context, intent)
    }

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) =
        widgets(context).refresh()

    override fun onEnabled(context: Context) = widgets(context).refresh()

    override fun onDisabled(context: Context) = widgets(context).removed()

    private fun widgets(context: Context): CountdownWidgets =
        EntryPointAccessors.fromApplication(context.applicationContext, WidgetEntryPoint::class.java)
            .countdownWidgets()

    /** How the receiver reaches the app's one [CountdownWidgets] (it is created by the system, not by Hilt). */
    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface WidgetEntryPoint {
        fun countdownWidgets(): CountdownWidgets
    }

    companion object {
        /** The midnight tick; only Nook's own explicit pending intent carries it (the receiver is not exported). */
        const val ACTION_TICK = "nook.feature.planner.widget.TICK"

        /**
         * The end of a departure's lock bound (ADR-114): a title on the home screen goes. Also only Nook's own
         * explicit pending intent; it carries nothing, and the redraw it starts checks the bound itself.
         */
        const val ACTION_EXPIRE = "nook.feature.planner.widget.EXPIRE"
    }
}

/**
 * The home screen as a [WidgetSurface]: RemoteViews through AppWidgetManager. A tap opens Nook's launcher activity
 * with no data (an immutable pending intent of the package's launch intent, no extras), so Nook starts as from its
 * icon, behind its own lock. The tick is AlarmManager.set on the RTC clock: inexact and never waking the phone, so
 * no exact-alarm permission is needed; it comes at midnight or the next time the phone is awake. The expiry is
 * AlarmManager.set on the ELAPSED_REALTIME clock (the boot clock StorageSession.contentShownUntil uses), equally
 * inexact and non-waking: a phone asleep shows no home screen, and the first wake delivers it.
 */
class AppWidgetSurface(context: Context) : WidgetSurface {
    private val context = context.applicationContext
    private val component = ComponentName(this.context, CountdownWidgetProvider::class.java)

    override fun installed(): Boolean = ids().isNotEmpty()

    override fun show(face: WidgetFace) {
        val ids = ids()
        if (ids.isEmpty()) return
        val lines = WidgetText.lines(face, ResourceLabels(context))
        val views = RemoteViews(context.packageName, R.layout.widget_countdown).apply {
            setTextViewText(R.id.widget_large, lines.large)
            setTextViewTextSize(
                R.id.widget_large,
                TypedValue.COMPLEX_UNIT_SP,
                if (face is WidgetFace.Titled) TITLE_SP else NUMBER_SP,
            )
            setViewVisibility(R.id.widget_small, if (lines.small == null) View.GONE else View.VISIBLE)
            setTextViewText(R.id.widget_small, lines.small.orEmpty())
            setContentDescription(R.id.widget_root, lines.description)
            openNook()?.let { setOnClickPendingIntent(R.id.widget_root, it) }
        }
        try {
            AppWidgetManager.getInstance(context).updateAppWidget(ids, views)
        } catch (_: RuntimeException) {
            // The widget host is gone or refused: nothing more to do until the next update.
        }
    }

    override fun armTick(atMillis: Long) {
        val alarms = context.getSystemService(AlarmManager::class.java) ?: return
        alarms.set(AlarmManager.RTC, atMillis + TICK_SLACK_MILLIS, tick())
    }

    override fun cancelTick() {
        context.getSystemService(AlarmManager::class.java)?.cancel(tick())
    }

    override fun armExpiry(atBootMillis: Long) {
        // No alarm service means no guarantee the title goes: throw, and CountdownWidgets draws "Nook" instead.
        val alarms = checkNotNull(context.getSystemService(AlarmManager::class.java))
        alarms.set(AlarmManager.ELAPSED_REALTIME, atBootMillis, expiry())
    }

    override fun cancelExpiry() {
        context.getSystemService(AlarmManager::class.java)?.cancel(expiry())
    }

    private fun ids(): IntArray = try {
        AppWidgetManager.getInstance(context)?.getAppWidgetIds(component) ?: IntArray(0)
    } catch (_: RuntimeException) {
        IntArray(0)
    }

    private fun tick(): PendingIntent = PendingIntent.getBroadcast(
        context,
        REQUEST_TICK,
        Intent(context, CountdownWidgetProvider::class.java).setAction(CountdownWidgetProvider.ACTION_TICK),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun expiry(): PendingIntent = PendingIntent.getBroadcast(
        context,
        REQUEST_EXPIRE,
        Intent(context, CountdownWidgetProvider::class.java).setAction(CountdownWidgetProvider.ACTION_EXPIRE),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** The launcher activity, with no data; null if the package has none (never expected). */
    private fun openNook(): PendingIntent? {
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return null
        val plain = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setComponent(launch.component)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return PendingIntent.getActivity(
            context,
            REQUEST_OPEN,
            plain,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private class ResourceLabels(private val context: Context) : WidgetLabels {
        override val brand: String get() = context.getString(R.string.widget_brand)

        override val today: String get() = context.getString(R.string.widget_today)

        override fun number(days: Long): String = NumberFormat.getIntegerInstance().format(days)

        override fun daysToGo(days: Long): String {
            val count = days.coerceIn(0, WidgetRules.MAX_DAYS).toInt()
            return context.resources.getQuantityString(R.plurals.widget_days_to_go, count, number(days))
        }
    }

    private companion object {
        const val REQUEST_TICK = 4_701
        const val REQUEST_OPEN = 4_702
        const val REQUEST_EXPIRE = 4_703

        /** A minute after midnight, so the new day has begun however the alarm is batched. */
        const val TICK_SLACK_MILLIS = 60_000L
        const val TITLE_SP = 16f
        const val NUMBER_SP = 30f
    }
}

/**
 * [WidgetMemory] in app-private preferences (ADR-114), excluded from backup like every Nook file. It holds a number
 * and a day number only. It is not sealed under a Keystore key, unlike the sealed-letter alarm times (ADR-089): the
 * same number is on the home screen for anyone to read, so sealing it would protect nothing. Read synchronously (the
 * file is tiny and cached by Android after the first read). Malformed values read as nothing.
 */
class PreferencesWidgetMemory(context: Context) : WidgetMemory {
    private val preferences = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    override fun read(): LastDays? {
        val days = preferences.getLong(KEY_DAYS, -1)
        val day = preferences.getLong(KEY_DAY, Long.MIN_VALUE)
        return LastDays(days, day).takeIf { days in 0..WidgetRules.MAX_DAYS && day != Long.MIN_VALUE }
    }

    override fun write(last: LastDays?) {
        if (last == read()) return
        preferences.edit {
            if (last == null) {
                remove(KEY_DAYS)
                remove(KEY_DAY)
            } else {
                putLong(KEY_DAYS, last.days)
                putLong(KEY_DAY, last.onEpochDay)
            }
        }
    }

    private companion object {
        const val FILE = "nook_widget"
        const val KEY_DAYS = "days"
        const val KEY_DAY = "day"
    }
}
