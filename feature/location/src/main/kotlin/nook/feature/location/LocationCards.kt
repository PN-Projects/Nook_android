package nook.feature.location

import android.content.Context
import android.text.format.DateFormat
import android.text.format.DateUtils
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import nook.core.designsystem.component.BannerTone
import nook.core.designsystem.component.NookBanner
import nook.core.designsystem.component.NookChevron
import nook.core.designsystem.component.NookCompactButton
import nook.core.designsystem.component.NookGroup
import nook.core.designsystem.component.NookListRow
import nook.core.designsystem.theme.Nook
import nook.core.protocol.location.ShareMode
import java.util.Date

/**
 * The in-app banners while any share is active (LOCATION_SHARING.md principle 2 and section 10: both partners see on
 * one screen whether sharing is on in either direction). This phone's own share always has a one-tap Stop. Shown on
 * Our space and in the conversation; also restarts the notice if it is not showing ([LocationViewModel.keepVisible]).
 */
@Composable
fun LocationBanner(viewModel: LocationViewModel, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val own = state.own
    LaunchedEffect(own != null) { if (own != null) viewModel.keepVisible() }
    val partnerSharing = state.partner is PartnerView.Sharing
    val interrupted = state.interrupted
    if (!partnerSharing && listOf(own, state.incoming, interrupted, state.find).all { it == null }) return
    Column(modifier, verticalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
        if (interrupted != null) InterruptedCard(interrupted, viewModel)
        if (own != null) OwnBanner(own, viewModel)
        if (state.find?.stage == FindView.Stage.Asked) {
            NookBanner(
                text = stringResource(R.string.location_find_asked),
                tone = BannerTone.Warning,
                icon = LocationIcons.Pin,
                action = stringResource(R.string.location_banner_open),
                onAction = onOpen,
            )
        }
        if (partnerSharing) {
            NookBanner(
                text = stringResource(R.string.location_banner_partner),
                icon = LocationIcons.Pin,
                action = stringResource(R.string.location_banner_open),
                onAction = onOpen,
            )
        }
        if (state.incoming != null) {
            NookBanner(
                text = stringResource(R.string.location_banner_incoming),
                tone = BannerTone.Warning,
                icon = LocationIcons.Pin,
                action = stringResource(R.string.location_banner_open),
                onAction = onOpen,
            )
        }
    }
}

/**
 * This phone's own share in a banner: always with Stop; a Find share stops for both; a long share asks for its daily
 * confirmation here as well as in the notification (ADR-117).
 */
@Composable
private fun OwnBanner(own: OwnView, viewModel: LocationViewModel) {
    when {
        own.mode == ShareMode.Find -> NookBanner(
            text = stringResource(R.string.location_find_banner),
            icon = LocationIcons.Pin,
            action = stringResource(R.string.location_find_stop),
            onAction = viewModel::stopFind,
        )
        own.confirmDue -> {
            NookBanner(
                text = stringResource(R.string.location_banner_confirm),
                tone = BannerTone.Warning,
                icon = LocationIcons.Pin,
                action = stringResource(R.string.location_confirm),
                onAction = viewModel::confirmShare,
            )
            Row(Modifier.padding(horizontal = Nook.spacing.md)) {
                NookCompactButton(stringResource(R.string.location_stop), viewModel::stop)
            }
        }
        else -> NookBanner(
            text = stringResource(R.string.location_banner_own, timeText(own.endsAtMillis)),
            icon = LocationIcons.Pin,
            action = stringResource(R.string.location_stop),
            onAction = viewModel::stop,
        )
    }
}

/** The status card on Our space: what is shared in each direction, and the way to the Location screen. */
@Composable
fun LocationStatusCard(viewModel: LocationViewModel, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val own = state.own
    val partnerSharing = state.partner is PartnerView.Sharing
    val summary = when {
        own != null && partnerSharing -> stringResource(R.string.location_card_both)
        own != null -> stringResource(R.string.location_banner_own, timeText(own.endsAtMillis))
        state.interrupted != null -> stringResource(R.string.location_interrupted)
        partnerSharing -> stringResource(R.string.location_banner_partner)
        state.incoming != null -> stringResource(R.string.location_banner_incoming)
        else -> stringResource(R.string.location_card_idle)
    }
    NookGroup(modifier) {
        NookListRow(
            title = stringResource(R.string.location_title),
            supporting = summary,
            icon = LocationIcons.Pin,
            onClick = onOpen,
            trailing = { NookChevron() },
        )
    }
}

/**
 * A share interrupted by Nook's process ending (re-review M-B): it never resumes by itself. Resume goes through the
 * same visible start as a new share; Stop ends it for good. With no answer it ends at its time and nothing is read or
 * sent. Shown on Our space, in the conversation and on the Location screen.
 */
@Composable
fun InterruptedCard(interrupted: InterruptedView, viewModel: LocationViewModel, modifier: Modifier = Modifier) {
    NookGroup(modifier) {
        NookListRow(
            title = stringResource(R.string.location_interrupted),
            supporting = stringResource(R.string.location_interrupted_hint, timeText(interrupted.endsAtMillis)),
            icon = LocationIcons.Pin,
        )
        Row(
            Modifier.padding(horizontal = Nook.spacing.md, vertical = Nook.spacing.xs),
            horizontalArrangement = Arrangement.spacedBy(Nook.spacing.sm),
        ) {
            NookCompactButton(stringResource(R.string.location_interrupted_resume), viewModel::resumeInterrupted)
            NookCompactButton(stringResource(R.string.location_stop), viewModel::stopInterrupted)
        }
    }
}

/** [millis] (wall clock) as this phone's short time, for "until 18:30"; with the weekday when it is not today's. */
@Composable
internal fun timeText(millis: Long): String = endText(LocalContext.current, millis, System.currentTimeMillis())

/**
 * An end time for display: the time alone within [SAME_DAY_MILLIS] of [nowMillis], else with the short weekday
 * ("Fri 18:30"), since a share can last seven days (ADR-117). O(1).
 */
internal fun endText(context: Context, millis: Long, nowMillis: Long): String =
    if (kotlin.math.abs(millis - nowMillis) < SAME_DAY_MILLIS) {
        DateFormat.getTimeFormat(context).format(Date(millis))
    } else {
        DateUtils.formatDateTime(
            context,
            millis,
            DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_ABBREV_WEEKDAY or DateUtils.FORMAT_SHOW_TIME,
        )
    }

private const val SAME_DAY_MILLIS = 20L * 60 * 60 * 1_000
