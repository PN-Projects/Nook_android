package nook.feature.together.skies

import android.content.Context
import android.provider.Settings
import android.text.format.DateFormat
import android.text.format.DateUtils
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import nook.core.designsystem.color.SkyPalette
import nook.core.designsystem.component.NookCompactButton
import nook.core.designsystem.theme.Nook
import nook.core.protocol.skies.SleepWindow
import nook.feature.together.R
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs

/**
 * The Two Skies hero of Our space (COUPLE_FEATURES.md A1 and A2, COUPLE_UI_AND_ASSETS.md section 1.4, ADR-092): this
 * person's sky and the partner's side by side, each with its local time and day, the time difference, and the next
 * good time to talk. The skies are drawn from the local hour alone (no network, no sunrise data); the clocks change on
 * the minute. Without the partner's shared zone their half says so calmly. With reduce motion the sky changes colour
 * without a fade.
 */
@Composable
fun TwoSkiesCard(viewModel: SkiesViewModel, modifier: Modifier = Modifier) {
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    val saveFailed by viewModel.saveFailed.collectAsStateWithLifecycle()
    val skies = ui ?: return
    var editing by rememberSaveable { mutableStateOf(false) }
    Column(
        modifier
            .fillMaxWidth()
            .clip(Nook.shapes.card)
            .background(Nook.colors.surface)
            .padding(Nook.spacing.md),
        verticalArrangement = Arrangement.spacedBy(Nook.spacing.sm),
    ) {
        Text(
            stringResource(R.string.skies_title),
            style = Nook.type.label,
            color = Nook.colors.textSecondary,
            modifier = Modifier.semantics { heading() },
        )
        Row(
            Modifier.fillMaxWidth().height(SKY_HEIGHT),
            horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
        ) {
            MySky(skies.mine, Modifier.weight(1f))
            val partner = skies.partner
            if (partner != null) {
                PartnerSky(partner, skies.differenceMinutes ?: 0, Modifier.weight(1f))
            } else {
                NotShared(Modifier.weight(1f))
            }
        }
        GoodTimeLine(skies.goodTime)
        SleepRow(skies.mySleep, onEdit = { editing = true })
        when {
            skies.paused -> Hint(stringResource(R.string.skies_paused))
            !skies.sharingMine -> Hint(stringResource(R.string.skies_mine_hidden))
        }
        if (saveFailed) Hint(stringResource(R.string.skies_save_failed))
    }
    if (editing) {
        SleepHoursDialog(
            initial = skies.mySleep,
            onSave = { window ->
                viewModel.saveSleep(window)
                editing = false
            },
            onDismiss = { editing = false },
        )
    }
}

@Composable
private fun MySky(half: SkyHalf, modifier: Modifier) {
    val time = timeText(half)
    val day = dayText(half)
    val description = stringResource(R.string.skies_mine_description, time, day)
    Sky(half.minuteOfDay, modifier.clearAndSetSemantics { contentDescription = description }) {
        SkyText(stringResource(R.string.skies_you), time, day, null)
    }
}

@Composable
private fun PartnerSky(half: SkyHalf, differenceMinutes: Int, modifier: Modifier) {
    val time = timeText(half)
    val day = dayText(half)
    val difference = differenceText(differenceMinutes)
    val description = stringResource(R.string.skies_partner_description, time, day, difference)
    Sky(half.minuteOfDay, modifier.clearAndSetSemantics { contentDescription = description }) {
        SkyText(stringResource(R.string.skies_partner), time, day, difference)
    }
}

/** The partner's half when they share no zone: a quiet surface, no sky. */
@Composable
private fun NotShared(modifier: Modifier) {
    Column(
        modifier
            .fillMaxSize()
            .clip(Nook.shapes.input)
            .background(Nook.colors.surfaceRaised)
            .padding(Nook.spacing.sm),
        verticalArrangement = Arrangement.spacedBy(Nook.spacing.xxs, Alignment.CenterVertically),
    ) {
        Text(stringResource(R.string.skies_partner), style = Nook.type.caption, color = Nook.colors.textSecondary)
        Text(stringResource(R.string.skies_not_shared), style = Nook.type.body, color = Nook.colors.textPrimary)
        Text(
            stringResource(R.string.skies_not_shared_hint),
            style = Nook.type.caption,
            color = Nook.colors.textSecondary,
        )
    }
}

/** One sky: the gradient of its local minute, the sun by day or a crescent and a few stars by night. */
@Composable
private fun Sky(minuteOfDay: Int, modifier: Modifier, content: @Composable () -> Unit) {
    val tones = SkyPalette.at(minuteOfDay)
    val duration = if (reduceMotion()) 0 else Nook.motion.longMillis * FADE_FACTOR
    val top by animateColorAsState(rgb(tones.top), tween(duration), label = "skyTop")
    val bottom by animateColorAsState(rgb(tones.bottom), tween(duration), label = "skyBottom")
    val night = SkyPalette.isNight(minuteOfDay)
    Box(modifier.fillMaxSize().clip(Nook.shapes.input)) {
        Canvas(Modifier.fillMaxSize()) {
            drawRect(Brush.verticalGradient(listOf(top, bottom)))
            if (night) drawNight(top) else drawSun(minuteOfDay)
        }
        Box(Modifier.fillMaxSize().padding(Nook.spacing.sm)) { content() }
    }
}

@Composable
private fun SkyText(label: String, time: String, day: String, difference: String?) {
    val ink = rgb(SkyPalette.INK)
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Bottom) {
        Text(label, style = Nook.type.caption, color = ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(time, style = Nook.type.headline, color = ink, maxLines = 1)
        Text(day, style = Nook.type.caption, color = ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (difference != null) {
            Text(difference, style = Nook.type.caption, color = ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

private fun DrawScope.drawSun(minuteOfDay: Int) {
    // The sun climbs to the top of the sky at midday and sinks towards evening: a gentle hint, not astronomy.
    val fromNoon = abs(minuteOfDay - NOON_MINUTE).toFloat() / HALF_DAYLIGHT_MINUTES
    val height = fromNoon.coerceIn(0f, 1f)
    val center = Offset(size.width * SUN_X, size.height * (SUN_TOP + SUN_TRAVEL * height))
    drawCircle(rgb(SkyPalette.INK).copy(alpha = GLOW_ALPHA), radius = size.minDimension * SUN_GLOW, center = center)
    drawCircle(rgb(SkyPalette.INK), radius = size.minDimension * SUN_RADIUS, center = center)
}

private fun DrawScope.drawNight(sky: Color) {
    val ink = rgb(SkyPalette.INK)
    STARS.forEach { (x, y) ->
        drawCircle(ink.copy(alpha = STAR_ALPHA), radius = size.minDimension * STAR_RADIUS, center = at(x, y))
    }
    val moon = at(SUN_X, SUN_TOP)
    val radius = size.minDimension * SUN_RADIUS
    drawCircle(ink, radius = radius, center = moon)
    drawCircle(sky, radius = radius, center = moon + Offset(radius * CRESCENT_SHIFT, -radius * CRESCENT_SHIFT))
}

private fun DrawScope.at(x: Float, y: Float) = Offset(size.width * x, size.height * y)

@Composable
private fun GoodTimeLine(goodTime: GoodTime) {
    val context = LocalContext.current
    val text = when (goodTime) {
        GoodTime.NeedMine -> stringResource(R.string.skies_good_need_mine)
        GoodTime.NeedPartner -> stringResource(R.string.skies_good_need_partner)
        GoodTime.None -> stringResource(R.string.skies_good_none)
        is GoodTime.Now -> stringResource(
            R.string.skies_good_now,
            DateUtils.formatDateTime(context, goodTime.until.toEpochMilli(), DateUtils.FORMAT_SHOW_TIME),
        )
        is GoodTime.Later -> stringResource(
            R.string.skies_good_later,
            DateUtils.formatDateRange(
                context,
                goodTime.start.toEpochMilli(),
                goodTime.end.toEpochMilli(),
                DateUtils.FORMAT_SHOW_TIME,
            ),
        )
    }
    val strong = goodTime is GoodTime.Now || goodTime is GoodTime.Later
    Text(
        text,
        style = if (strong) Nook.type.body else Nook.type.caption,
        color = if (strong) Nook.colors.textPrimary else Nook.colors.textSecondary,
    )
}

@Composable
private fun SleepRow(window: SleepWindow?, onEdit: () -> Unit) {
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Nook.spacing.sm),
    ) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.skies_sleep_hours), style = Nook.type.body, color = Nook.colors.textPrimary)
            Text(
                window?.let { sleepText(LocalContext.current, it) } ?: stringResource(R.string.skies_sleep_not_set),
                style = Nook.type.caption,
                color = Nook.colors.textSecondary,
            )
        }
        NookCompactButton(
            stringResource(if (window == null) R.string.skies_sleep_set else R.string.skies_sleep_change),
            onClick = onEdit,
        )
    }
}

@Composable
private fun Hint(text: String) {
    Text(text, style = Nook.type.caption, color = Nook.colors.textSecondary)
}

/** "5 h 30 min ahead", "2 h behind", or "Same time as you". */
@Composable
private fun differenceText(minutes: Int): String {
    if (minutes == 0) return stringResource(R.string.skies_same_time)
    val total = abs(minutes)
    val hours = total / MINUTES_PER_HOUR
    val rest = total % MINUTES_PER_HOUR
    val amount = when {
        hours == 0 -> stringResource(R.string.skies_minutes, rest)
        rest == 0 -> stringResource(R.string.skies_hours, hours)
        else -> stringResource(R.string.skies_hours_minutes, hours, rest)
    }
    return stringResource(if (minutes > 0) R.string.skies_ahead else R.string.skies_behind, amount)
}

/** The local time in the person's 12 or 24 hour choice. */
@Composable
private fun timeText(half: SkyHalf): String {
    val formatter = timeFormatter(LocalContext.current, LocalConfiguration.current.locales[0])
    return formatter.format(half.now.atZone(half.zone))
}

@Composable
private fun dayText(half: SkyHalf): String {
    val locale = LocalConfiguration.current.locales[0]
    val formatter = remember(locale) { DateTimeFormatter.ofPattern(DAY_PATTERN, locale) }
    return formatter.format(half.now.atZone(half.zone))
}

/** "11:00 pm – 7:00 am" for a sleep window, in wall-clock time (no zone involved). */
internal fun sleepText(context: Context, window: SleepWindow): String {
    val locale = context.resources.configuration.locales[0]
    val formatter = timeFormatter(context, locale)
    return context.getString(
        R.string.skies_sleep_value,
        minuteText(formatter, window.sleepMinute),
        minuteText(formatter, window.wakeMinute),
    )
}

internal fun minuteText(formatter: DateTimeFormatter, minute: Int): String =
    formatter.format(LocalTime.of(minute / MINUTES_PER_HOUR, minute % MINUTES_PER_HOUR))

internal fun timeFormatter(context: Context, locale: Locale): DateTimeFormatter {
    val skeleton = if (DateFormat.is24HourFormat(context)) "Hm" else "hm"
    return DateTimeFormatter.ofPattern(DateFormat.getBestDateTimePattern(locale, skeleton), locale)
}

@Composable
internal fun reduceMotion(): Boolean {
    val context = LocalContext.current
    val system = remember(context) {
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    }
    return Nook.motion.reduceMotion || system
}

private fun rgb(value: Int): Color = Color(OPAQUE or value)

private const val OPAQUE = 0xFF000000.toInt()
private val SKY_HEIGHT = 148.dp
private const val FADE_FACTOR = 4
private const val MINUTES_PER_HOUR = 60
private const val NOON_MINUTE = 12 * 60 + 30
private const val HALF_DAYLIGHT_MINUTES = 7 * 60f
private const val SUN_X = 0.78f
private const val SUN_TOP = 0.2f
private const val SUN_TRAVEL = 0.25f
private const val SUN_RADIUS = 0.09f
private const val SUN_GLOW = 0.16f
private const val GLOW_ALPHA = 0.18f
private const val STAR_RADIUS = 0.012f
private const val STAR_ALPHA = 0.75f
private const val CRESCENT_SHIFT = 0.45f
private const val DAY_PATTERN = "EEEE"

/** Fixed star positions (fractions of the sky's width and height): the same few stars every night. */
private val STARS = listOf(
    0.12f to 0.14f,
    0.3f to 0.3f,
    0.5f to 0.1f,
    0.62f to 0.34f,
    0.92f to 0.45f,
)
