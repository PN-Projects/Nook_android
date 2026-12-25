package nook.feature.restore

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DateRangePicker
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDateRangePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import nook.core.designsystem.component.NookCompactButton
import nook.core.designsystem.component.NookDatePickerDialog
import nook.core.designsystem.component.NookDialog
import nook.core.designsystem.component.NookListRow
import nook.core.designsystem.component.NookPrimaryButton
import nook.core.designsystem.component.NookQuietButton
import nook.core.designsystem.component.NookSwitchRow
import nook.core.designsystem.theme.Nook
import nook.core.protocol.history.RestoreScope
import java.text.DateFormat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Date

/**
 * "What to give" on the helping phone (HISTORY_AND_RESTORE.md section 3 step 5, ADR-103): Everything (the default),
 * Chat only, or a choice of dates, photos and files, stickers and shared collections. Text messages in the dates are
 * always given. Shown only until the restore starts sending (the scope is fixed then); the new phone is told what it
 * receives.
 */
@Composable
internal fun RestoreScopeDialog(current: RestoreScope, onChoose: (RestoreScope) -> Unit, onDismiss: () -> Unit) {
    var media by rememberSaveable { mutableStateOf(current.media) }
    var stickers by rememberSaveable { mutableStateOf(current.stickers) }
    var collections by rememberSaveable { mutableStateOf(current.collections) }
    var from by rememberSaveable { mutableStateOf(current.from) }
    var to by rememberSaveable { mutableStateOf(current.to) }
    var picking by rememberSaveable { mutableStateOf(false) }
    NookDialog(onDismissRequest = onDismiss, properties = DialogProperties(securePolicy = SecureFlagPolicy.Inherit)) {
        Column(
            Modifier
                .background(Nook.colors.surfaceRaised, Nook.shapes.card)
                .verticalScroll(rememberScrollState())
                .padding(Nook.spacing.lg),
            verticalArrangement = Arrangement.spacedBy(Nook.spacing.sm),
        ) {
            Text(
                text = stringResource(R.string.restore_scope_title),
                style = Nook.type.title,
                color = Nook.colors.textPrimary,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                text = stringResource(R.string.restore_scope_body),
                style = Nook.type.body,
                color = Nook.colors.textSecondary,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(Nook.spacing.sm)) {
                NookCompactButton(
                    text = stringResource(R.string.restore_scope_everything),
                    onClick = {
                        media = true
                        stickers = true
                        collections = true
                        from = null
                        to = null
                    },
                )
                NookCompactButton(
                    text = stringResource(R.string.restore_scope_chat_only),
                    onClick = {
                        media = false
                        stickers = false
                        collections = false
                        from = null
                        to = null
                    },
                )
            }
            NookSwitchRow(
                title = stringResource(R.string.restore_scope_media),
                checked = media,
                onCheckedChange = { media = it },
            )
            NookSwitchRow(
                title = stringResource(R.string.restore_scope_stickers),
                checked = stickers,
                onCheckedChange = { stickers = it },
            )
            NookSwitchRow(
                title = stringResource(R.string.restore_scope_collections),
                supporting = stringResource(R.string.restore_scope_collections_hint),
                checked = collections,
                onCheckedChange = { collections = it },
            )
            NookListRow(
                title = stringResource(R.string.restore_scope_dates),
                supporting = rangeText(from, to),
                onClick = { picking = true },
            )
            if (from != null || to != null) {
                NookQuietButton(
                    text = stringResource(R.string.restore_scope_all_dates),
                    onClick = {
                        from = null
                        to = null
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            NookPrimaryButton(
                text = stringResource(R.string.restore_scope_confirm),
                onClick = { onChoose(RestoreScope(media, stickers, collections, from, to)) },
                modifier = Modifier.fillMaxWidth(),
            )
            NookQuietButton(
                text = stringResource(R.string.restore_scope_back),
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
    if (picking) {
        RangePicker(
            from = from,
            to = to,
            onPicked = { start, end ->
                from = start
                to = end
            },
            onDone = { picking = false },
        )
    }
}

/**
 * The date range. The picker speaks dates as UTC midnights; the person means days on this phone's clock, so the range
 * runs from the start of the local first day to the last millisecond of the local last day (security review L2).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RangePicker(from: Long?, to: Long?, onPicked: (Long?, Long?) -> Unit, onDone: () -> Unit) {
    val zone = ZoneId.systemDefault()
    val state = rememberDateRangePickerState(
        initialSelectedStartDateMillis = from?.let { pickerDay(it, zone) },
        initialSelectedEndDateMillis = to?.let { pickerDay(it, zone) },
        yearRange = FIRST_YEAR..LAST_YEAR,
    )
    NookDatePickerDialog(
        onDismissRequest = onDone,
        properties = DialogProperties(usePlatformDefaultWidth = false, securePolicy = SecureFlagPolicy.Inherit),
        confirmButton = {
            NookCompactButton(
                text = stringResource(R.string.restore_scope_dates_ok),
                onClick = {
                    val start = state.selectedStartDateMillis
                    val end = state.selectedEndDateMillis ?: start
                    if (start != null) {
                        val range = localRange(start, end ?: start, zone)
                        onPicked(range.first, range.second)
                    }
                    onDone()
                },
            )
        },
        dismissButton = { NookQuietButton(text = stringResource(R.string.restore_scope_back), onClick = onDone) },
    ) {
        DateRangePicker(state = state, modifier = Modifier.weight(1f))
    }
}

/** What the scope gives, in one calm line (the banner on either phone). */
@Composable
internal fun scopeText(scope: RestoreScope): String = when {
    scope.everything -> stringResource(R.string.restore_scope_is_everything)
    scope == RestoreScope.CHAT_ONLY -> stringResource(R.string.restore_scope_is_chat_only)
    else -> stringResource(R.string.restore_scope_is_part, rangeText(scope.from, scope.to))
}

@Composable
internal fun rangeText(from: Long?, to: Long?): String {
    if (from == null && to == null) return stringResource(R.string.restore_scope_dates_all)
    val format = DateFormat.getDateInstance(DateFormat.MEDIUM)
    return when {
        from == null -> stringResource(R.string.restore_scope_dates_until, format.format(Date(checkNotNull(to))))
        to == null -> stringResource(R.string.restore_scope_dates_since, format.format(Date(from)))
        else -> stringResource(R.string.restore_scope_dates_between, format.format(Date(from)), format.format(Date(to)))
    }
}

/**
 * The picker's days ([startDay] and [endDay], UTC midnights) as this phone's days in [zone]: from the first local
 * millisecond of the first to the last of the last, inside what the wire carries (0 to RestoreCodec.MAX_TIME), so the
 * scope is always valid. O(1).
 */
internal fun localRange(startDay: Long, endDay: Long, zone: ZoneId): Pair<Long, Long> {
    val first = dayOf(minOf(startDay, endDay)).atStartOfDay(zone).toInstant().toEpochMilli()
    val last = dayOf(maxOf(startDay, endDay)).plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() - 1
    return first.coerceIn(0, LATEST) to last.coerceIn(0, LATEST)
}

/** The picker's UTC midnight for the local day of [epochMillis] in [zone]. O(1). */
internal fun pickerDay(epochMillis: Long, zone: ZoneId): Long =
    Instant.ofEpochMilli(epochMillis).atZone(zone).toLocalDate().atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()

private fun dayOf(utcMidnight: Long): LocalDate = Instant.ofEpochMilli(utcMidnight).atZone(ZoneOffset.UTC).toLocalDate()

private const val FIRST_YEAR = 1970
private const val LAST_YEAR = 2100

/** 2100-12-31, far inside RestoreCodec.MAX_TIME. */
private const val LATEST = 4_133_980_799_999L
