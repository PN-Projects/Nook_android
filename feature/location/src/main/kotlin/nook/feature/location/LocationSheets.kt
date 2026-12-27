package nook.feature.location

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.core.app.NotificationManagerCompat
import androidx.core.net.toUri
import nook.core.designsystem.component.NookAlertDialog
import nook.core.designsystem.component.NookCompactButton
import nook.core.designsystem.component.NookDialog
import nook.core.designsystem.component.NookIcon
import nook.core.designsystem.component.NookListRow
import nook.core.designsystem.component.NookPrimaryButton
import nook.core.designsystem.component.NookQuietButton
import nook.core.designsystem.icon.NookIcons
import nook.core.designsystem.theme.Nook
import nook.core.location.GeoPoint
import nook.core.location.SourceAccess
import nook.core.protocol.location.SharePrecision
import java.util.Locale

/** What the sheet over the Location screen is for. Saveable (an enum). */
enum class SheetMode { Share, Once, Ask, Answer, Precision }

/** Whether [mode] starts a live share on this phone (so it needs the persistent notification). */
private fun SheetMode.startsShare(): Boolean = this == SheetMode.Share || this == SheetMode.Answer

/** Whether [mode] reads this phone's position. Asking for the partner's does not. */
private fun SheetMode.readsPosition(): Boolean = this != SheetMode.Ask && this != SheetMode.Precision

private enum class GateStep { Location, Notifications }

/**
 * The step-by-step permission explanations (LOCATION_SHARING.md section 4): before Android's own prompt, a calm
 * screen says why, and only "while using the app" is ever asked (no background location). A live share also needs
 * notifications on Android 13 and later, because a share always shows one (rule 15): without them it does not start.
 * Returns the function that opens a sheet once its permissions are in place; refusals become a calm problem line.
 */
@Composable
internal fun rememberLocationGate(viewModel: LocationViewModel, onReady: (SheetMode) -> Unit): (SheetMode) -> Unit {
    val context = LocalContext.current
    var pending by rememberSaveable { mutableStateOf<SheetMode?>(null) }
    var step by rememberSaveable { mutableStateOf<GateStep?>(null) }
    val notificationsOn = { NotificationManagerCompat.from(context).areNotificationsEnabled() }

    fun afterNotifications(mode: SheetMode) {
        if (mode.startsShare() && !notificationsOn()) viewModel.report(LocationProblem.Notifications) else onReady(mode)
    }

    fun afterLocation(mode: SheetMode) {
        val access = viewModel.access()
        when {
            mode.readsPosition() && access == SourceAccess.Denied -> viewModel.report(LocationProblem.NoPermission)
            mode.readsPosition() && access == SourceAccess.Off -> viewModel.report(LocationProblem.LocationOff)
            mode.startsShare() && !notificationsOn() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> {
                pending = mode
                step = GateStep.Notifications
            }
            else -> afterNotifications(mode)
        }
    }

    val locationLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        pending?.let(::afterLocation)
    }
    val noticeLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        pending?.let(::afterNotifications)
        pending = null
    }
    when (step) {
        GateStep.Location -> GateDialog(
            title = stringResource(R.string.location_permission_title),
            body = stringResource(R.string.location_permission_body),
            onContinue = {
                step = null
                locationLauncher.launch(
                    arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
                )
            },
            onCancel = {
                step = null
                pending = null
            },
        )
        GateStep.Notifications -> GateDialog(
            title = stringResource(R.string.location_notifications_title),
            body = stringResource(R.string.location_notifications_body),
            onContinue = {
                step = null
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    noticeLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            },
            onCancel = {
                step = null
                pending = null
            },
        )
        null -> Unit
    }
    return { mode ->
        viewModel.dismissProblem()
        if (mode.readsPosition() && viewModel.access() == SourceAccess.Denied) {
            pending = mode
            step = GateStep.Location
        } else {
            afterLocation(mode)
        }
    }
}

@Composable
private fun GateDialog(title: String, body: String, onContinue: () -> Unit, onCancel: () -> Unit) {
    NookAlertDialog(
        onDismissRequest = onCancel,
        icon = { NookIcon(icon = LocationIcons.Pin, tint = Nook.colors.us) },
        title = { Text(title) },
        text = { Text(body) },
        confirmButton = { NookPrimaryButton(stringResource(R.string.location_permission_continue), onContinue) },
        dismissButton = { NookQuietButton(stringResource(R.string.location_sheet_cancel), onCancel) },
    )
}

/**
 * The share sheet (LOCATION_SHARING.md section 2): duration (presets or a custom stepper, at most 7 days; longer than
 * a day asks for a daily confirmation, ADR-117) and precision, for a live share, a snapshot, a request, or the
 * answer to the partner's request (preselected with their suggestion, which the person may change).
 * [SheetMode.Precision] changes a running share's precision.
 */
@Composable
internal fun LocationSheet(mode: SheetMode, state: LocationState, viewModel: LocationViewModel, onDismiss: () -> Unit) {
    val suggestion = state.incoming.takeIf { mode == SheetMode.Answer }
    val coarseOnly = remember(mode) { viewModel.accessNow() } == SourceAccess.ApproximateOnly && mode != SheetMode.Ask
    val initialPrecision = suggestion?.precision ?: state.own?.precision ?: SharePrecision.Approximate
    val allowedPrecision = if (coarseOnly && initialPrecision == SharePrecision.Exact) {
        SharePrecision.Approximate
    } else {
        initialPrecision
    }
    var precision by rememberSaveable { mutableStateOf(allowedPrecision) }
    val initialPreset = if (suggestion == null) {
        DurationPreset.Hour1
    } else {
        DurationPreset.entries.firstOrNull { it.millis == suggestion.durationMillis }
    }
    var preset by rememberSaveable { mutableStateOf(initialPreset) }
    var customMinutes by rememberSaveable {
        mutableIntStateOf(((suggestion?.durationMillis ?: DEFAULT_CUSTOM_MILLIS) / MILLIS_PER_MINUTE).toInt())
    }
    val confirm = {
        val millis = preset?.let(viewModel::presetMillis)
            ?: DurationPreset.custom(customMinutes / MINUTES_PER_HOUR, customMinutes % MINUTES_PER_HOUR)
        when (mode) {
            SheetMode.Share -> viewModel.startShare(millis, precision)
            SheetMode.Once -> viewModel.shareOnce(precision)
            SheetMode.Ask -> viewModel.request(millis, precision)
            SheetMode.Answer -> viewModel.answer(true, millis, precision)
            SheetMode.Precision -> viewModel.setPrecision(precision)
        }
        onDismiss()
    }
    NookDialog(onDismissRequest = onDismiss) {
        Column(
            Modifier
                .clip(Nook.shapes.card)
                .background(Nook.colors.surface)
                .verticalScroll(rememberScrollState())
                .padding(vertical = Nook.spacing.md),
            verticalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
        ) {
            Text(
                text = sheetTitle(mode),
                style = Nook.type.title,
                color = Nook.colors.textPrimary,
                modifier = Modifier.padding(horizontal = Nook.spacing.md),
            )
            if (mode != SheetMode.Once && mode != SheetMode.Precision) {
                DurationChoice(preset, customMinutes, onPreset = { preset = it }, onCustom = {
                    preset = null
                    customMinutes = it
                })
            }
            PrecisionChoice(precision, coarseOnly, onChoose = { precision = it })
            val chosen = preset?.let(viewModel::presetMillis) ?: (customMinutes * MILLIS_PER_MINUTE)
            if (mode.startsShare() && chosen > ShareLimits.CONFIRM_EVERY_MILLIS) {
                Text(
                    text = stringResource(R.string.location_sheet_long_hint),
                    style = Nook.type.caption,
                    color = Nook.colors.textSecondary,
                    modifier = Modifier.padding(horizontal = Nook.spacing.md),
                )
            }
            if (mode.startsShare()) {
                Text(
                    text = stringResource(R.string.location_sheet_hint),
                    style = Nook.type.caption,
                    color = Nook.colors.textSecondary,
                    modifier = Modifier.padding(horizontal = Nook.spacing.md),
                )
            }
            Row(
                Modifier.fillMaxWidth().padding(horizontal = Nook.spacing.md),
                horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs, Alignment.End),
            ) {
                NookQuietButton(stringResource(R.string.location_sheet_cancel), onDismiss)
                NookPrimaryButton(confirmLabel(mode), confirm)
            }
        }
    }
}

@Composable
private fun DurationChoice(
    preset: DurationPreset?,
    customMinutes: Int,
    onPreset: (DurationPreset) -> Unit,
    onCustom: (Int) -> Unit,
) {
    SheetHeader(stringResource(R.string.location_sheet_how_long))
    DurationPreset.entries.forEach { option ->
        ChoiceRow(presetLabel(option), selected = preset == option, onClick = { onPreset(option) })
    }
    val days = customMinutes / MINUTES_PER_DAY
    ChoiceRow(
        title = stringResource(R.string.location_sheet_custom),
        supporting = if (days > 0) {
            stringResource(
                R.string.location_custom_days,
                days,
                customMinutes % MINUTES_PER_DAY / MINUTES_PER_HOUR,
                customMinutes % MINUTES_PER_HOUR,
            )
        } else {
            stringResource(
                R.string.location_custom_value,
                customMinutes / MINUTES_PER_HOUR,
                customMinutes % MINUTES_PER_HOUR,
            )
        },
        selected = preset == null,
        onClick = { onCustom(customMinutes) },
    )
    if (preset == null) {
        Row(
            Modifier.padding(horizontal = Nook.spacing.md),
            horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
        ) {
            NookCompactButton(
                stringResource(R.string.location_sheet_less),
                { onCustom((customMinutes - CUSTOM_STEP_MINUTES).coerceAtLeast(CUSTOM_STEP_MINUTES)) },
                enabled = customMinutes > CUSTOM_STEP_MINUTES,
            )
            NookCompactButton(
                stringResource(R.string.location_sheet_more),
                { onCustom((customMinutes + CUSTOM_STEP_MINUTES).coerceAtMost(MAX_CUSTOM_MINUTES)) },
                enabled = customMinutes < MAX_CUSTOM_MINUTES,
            )
        }
        Row(
            Modifier.padding(horizontal = Nook.spacing.md),
            horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
        ) {
            NookCompactButton(
                stringResource(R.string.location_sheet_day_less),
                { onCustom((customMinutes - MINUTES_PER_DAY).coerceAtLeast(CUSTOM_STEP_MINUTES)) },
                enabled = customMinutes > MINUTES_PER_DAY,
            )
            NookCompactButton(
                stringResource(R.string.location_sheet_day_more),
                { onCustom((customMinutes + MINUTES_PER_DAY).coerceAtMost(MAX_CUSTOM_MINUTES)) },
                enabled = customMinutes + MINUTES_PER_DAY <= MAX_CUSTOM_MINUTES,
            )
        }
    }
}

@Composable
private fun PrecisionChoice(precision: SharePrecision, coarseOnly: Boolean, onChoose: (SharePrecision) -> Unit) {
    SheetHeader(stringResource(R.string.location_sheet_precision))
    SharePrecision.entries.forEach { option ->
        val blocked = coarseOnly && option == SharePrecision.Exact
        ChoiceRow(
            title = precisionLabel(option),
            supporting = if (blocked) {
                stringResource(R.string.location_precision_coarse_only)
            } else {
                precisionHint(option)
            },
            selected = precision == option,
            onClick = if (blocked) null else ({ onChoose(option) }),
        )
    }
}

@Composable
private fun SheetHeader(text: String) {
    Text(
        text = text,
        style = Nook.type.label,
        color = Nook.colors.textSecondary,
        modifier = Modifier.padding(horizontal = Nook.spacing.md, vertical = Nook.spacing.xxs),
    )
}

@Composable
private fun ChoiceRow(title: String, selected: Boolean, onClick: (() -> Unit)?, supporting: String? = null) {
    NookListRow(
        title = title,
        // TalkBack reads which option is chosen; the check mark is decorative.
        modifier = Modifier.semantics { this.selected = selected },
        supporting = supporting,
        titleColor = if (onClick == null) Nook.colors.textSecondary else Nook.colors.textPrimary,
        onClick = onClick,
        trailing = if (selected) ({ NookIcon(icon = NookIcons.Check, tint = Nook.colors.us) }) else null,
    )
}

/**
 * "Open in another maps app" (LOCATION_SHARING.md section 5): only on an explicit tap, after this warning, and the
 * coordinates then go to the app the person picks through Android. The only place a coordinate ever becomes text.
 */
@Composable
internal fun MapsWarning(point: GeoPoint, onDismiss: () -> Unit) {
    val context = LocalContext.current
    var noApp by rememberSaveable { mutableStateOf(false) }
    NookAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.location_maps_title)) },
        text = {
            Text(stringResource(if (noApp) R.string.location_maps_none else R.string.location_maps_body))
        },
        confirmButton = {
            if (!noApp) {
                NookPrimaryButton(stringResource(R.string.location_maps_open), {
                    try {
                        context.startActivity(Intent(Intent.ACTION_VIEW, geoUri(point)))
                        onDismiss()
                    } catch (_: ActivityNotFoundException) {
                        noApp = true
                    }
                })
            }
        },
        dismissButton = { NookQuietButton(stringResource(R.string.location_sheet_cancel), onDismiss) },
    )
}

/** The standard geo URI (RFC 5870 form Android's maps apps read), built only for the explicit hand-off. */
private fun geoUri(point: GeoPoint): Uri {
    val latitude = String.format(Locale.ROOT, COORDINATE_FORMAT, point.latitudeE7 / GeoPoint.E7)
    val longitude = String.format(Locale.ROOT, COORDINATE_FORMAT, point.longitudeE7 / GeoPoint.E7)
    return "geo:$latitude,$longitude?q=$latitude,$longitude".toUri()
}

@Composable
internal fun precisionLabel(precision: SharePrecision): String = stringResource(
    when (precision) {
        SharePrecision.Exact -> R.string.location_precision_exact
        SharePrecision.Approximate -> R.string.location_precision_approximate
        SharePrecision.City -> R.string.location_precision_city
    },
)

@Composable
private fun precisionHint(precision: SharePrecision): String = stringResource(
    when (precision) {
        SharePrecision.Exact -> R.string.location_precision_exact_hint
        SharePrecision.Approximate -> R.string.location_precision_approximate_hint
        SharePrecision.City -> R.string.location_precision_city_hint
    },
)

@Composable
private fun presetLabel(preset: DurationPreset): String = stringResource(
    when (preset) {
        DurationPreset.Minutes15 -> R.string.location_preset_15
        DurationPreset.Hour1 -> R.string.location_preset_hour
        DurationPreset.Hours4 -> R.string.location_preset_4
        DurationPreset.Hours8 -> R.string.location_preset_8
        DurationPreset.Hours24 -> R.string.location_preset_24
        DurationPreset.Days3 -> R.string.location_preset_3_days
        DurationPreset.Days7 -> R.string.location_preset_7_days
        DurationPreset.UntilMidnight -> R.string.location_preset_midnight
    },
)

@Composable
private fun sheetTitle(mode: SheetMode): String = stringResource(
    when (mode) {
        SheetMode.Share, SheetMode.Answer, SheetMode.Precision -> R.string.location_sheet_title
        SheetMode.Once -> R.string.location_sheet_once_title
        SheetMode.Ask -> R.string.location_sheet_ask_title
    },
)

@Composable
private fun confirmLabel(mode: SheetMode): String = stringResource(
    when (mode) {
        SheetMode.Share, SheetMode.Answer -> R.string.location_sheet_start
        SheetMode.Once -> R.string.location_sheet_send_once
        SheetMode.Ask -> R.string.location_sheet_send_ask
        SheetMode.Precision -> R.string.location_change_precision
    },
)

private const val MILLIS_PER_MINUTE = 60_000L
private const val MINUTES_PER_HOUR = 60
private const val CUSTOM_STEP_MINUTES = 15
private const val MINUTES_PER_DAY = 24 * 60
private const val MAX_CUSTOM_MINUTES = 7 * MINUTES_PER_DAY
private const val DEFAULT_CUSTOM_MILLIS = 2L * 60 * 60 * 1_000
private const val COORDINATE_FORMAT = "%.6f"
