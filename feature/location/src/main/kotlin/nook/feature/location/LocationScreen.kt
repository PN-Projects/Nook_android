package nook.feature.location

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import nook.core.designsystem.component.BannerTone
import nook.core.designsystem.component.NookBanner
import nook.core.designsystem.component.NookCompactButton
import nook.core.designsystem.component.NookDangerButton
import nook.core.designsystem.component.NookGroup
import nook.core.designsystem.component.NookListRow
import nook.core.designsystem.component.NookQuietButton
import nook.core.designsystem.component.NookSwitchRow
import nook.core.designsystem.component.NookTopBar
import nook.core.designsystem.theme.Nook
import nook.core.location.GeoPoint
import nook.core.location.SourceAccess
import nook.core.protocol.location.ShareMode
import nook.core.protocol.location.StopReason

/**
 * The Location screen (LOCATION_SHARING.md sections 2, 5 and 10; UX_SPEC.md "Location"): this phone's share with its
 * one-tap Stop, the partner's share as a radar with accuracy and freshness, requests, and the location switches. No
 * map tiles and no network: the radar is drawn here from the two positions. Coordinates never appear as text; they
 * leave Nook only through "Open in another maps app", after a warning.
 */
@Composable
fun LocationScreen(viewModel: LocationViewModel, onBack: () -> Unit) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val problem by viewModel.problem.collectAsStateWithLifecycle()
    val me by viewModel.myPoint.collectAsStateWithLifecycle()
    var sheet by rememberSaveable { mutableStateOf<SheetMode?>(null) }
    var mapsFor by rememberSaveable { mutableStateOf(false) }
    val gate = rememberLocationGate(viewModel) { sheet = it }
    LaunchedEffect(state.own != null) { if (state.own != null) viewModel.keepVisible() }
    // Share once reads positions only while this screen is in front (re-review L-F).
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { viewModel.screenStopped() }
    Column(Modifier.fillMaxSize().background(Nook.colors.background)) {
        NookTopBar(
            title = stringResource(R.string.location_title),
            onBack = onBack,
            backLabel = stringResource(R.string.location_back),
        )
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(Nook.spacing.md),
            verticalArrangement = Arrangement.spacedBy(Nook.spacing.md),
        ) {
            problem?.let { ProblemBanner(it, viewModel::dismissProblem) }
            state.notice?.let { ProblemBanner(it, viewModel::dismissNotice) }
            state.interrupted?.let { InterruptedCard(it, viewModel) }
            OwnSection(state, viewModel, open = gate)
            FindSection(state, viewModel)
            state.incoming?.let {
                IncomingCard(
                    onAccept = { gate(SheetMode.Answer) },
                    onDecline = { viewModel.answer(false, 0, it.precision) },
                )
            }
            PartnerSection(state, me, viewModel, onOpenMaps = { mapsFor = true })
            SettingsSection(viewModel)
            Text(
                text = stringResource(R.string.location_live_only),
                style = Nook.type.caption,
                color = Nook.colors.textSecondary,
            )
        }
    }
    sheet?.let { mode -> LocationSheet(mode, state, viewModel, onDismiss = { sheet = null }) }
    val partner = (state.partner as? PartnerView.Sharing)?.share
    if (mapsFor && partner != null) MapsWarning(partner.point, onDismiss = { mapsFor = false })
    // The share ended while the warning was open: its point is gone, and so is the warning.
    LaunchedEffect(partner == null) { if (partner == null) mapsFor = false }
}

@Composable
private fun OwnSection(state: LocationState, viewModel: LocationViewModel, open: (SheetMode) -> Unit) {
    val own = state.own
    NookGroup(header = stringResource(R.string.location_you)) {
        if (own == null) {
            NookListRow(
                title = stringResource(R.string.location_share),
                icon = LocationIcons.Pin,
                onClick = { open(SheetMode.Share) },
            )
            NookListRow(title = stringResource(R.string.location_share_once), onClick = { open(SheetMode.Once) })
            val asking = state.asking
            NookListRow(
                title = stringResource(R.string.location_ask),
                supporting = when (asking) {
                    AskState.Waiting -> stringResource(R.string.location_asking)
                    AskState.Declined -> stringResource(R.string.location_declined)
                    null -> null
                },
                onClick = if (asking == AskState.Waiting) null else ({ open(SheetMode.Ask) }),
            )
        } else if (own.mode != ShareMode.Find) {
            OwnShareRows(own, viewModel, onChangePrecision = { open(SheetMode.Precision) })
        } else {
            // Find each other has its own section below, with its Stop for both (ADR-117).
            NookListRow(title = stringResource(R.string.location_find_banner), icon = LocationIcons.Pin)
        }
    }
}

@Composable
private fun OwnShareRows(own: OwnView, viewModel: LocationViewModel, onChangePrecision: () -> Unit) {
    NookListRow(
        title = stringResource(R.string.location_own_until, timeText(own.endsAtMillis)),
        supporting = stringResource(R.string.location_own_precision, precisionLabel(own.precision)),
        icon = LocationIcons.Pin,
        iconTint = Nook.colors.us,
        trailing = { NookCompactButton(stringResource(R.string.location_change_precision), onChangePrecision) },
    )
    Column(
        Modifier.padding(horizontal = Nook.spacing.md, vertical = Nook.spacing.xs),
        verticalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
    ) {
        if (own.lowBattery) Note(stringResource(R.string.location_low_battery))
        if (own.locationOff) Note(stringResource(R.string.location_off_own))
        when {
            own.reaching -> Unit
            own.viaMailbox -> Note(stringResource(R.string.location_via_mailbox))
            else -> Note(stringResource(R.string.location_not_reaching))
        }
        if (!own.canExtend) Note(stringResource(R.string.location_max_reached))
        own.confirmByMillis?.let { Note(stringResource(R.string.location_confirm_by, timeText(it))) }
        if (own.confirmDue) NookCompactButton(stringResource(R.string.location_confirm), viewModel::confirmShare)
        Row(horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
            NookCompactButton(
                stringResource(R.string.location_extend_15),
                { viewModel.extend(EXTEND_SHORT_MILLIS) },
                enabled = own.canExtend,
            )
            NookCompactButton(
                stringResource(R.string.location_extend_hour),
                { viewModel.extend(EXTEND_LONG_MILLIS) },
                enabled = own.canExtend,
            )
        }
        NookDangerButton(stringResource(R.string.location_stop_sharing), viewModel::stop)
    }
}

@Composable
private fun IncomingCard(onAccept: () -> Unit, onDecline: () -> Unit) {
    NookBanner(
        text = stringResource(R.string.location_incoming_hint),
        title = stringResource(R.string.location_incoming),
        tone = BannerTone.Warning,
        icon = LocationIcons.Pin,
    )
    Row(horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
        NookCompactButton(stringResource(R.string.location_accept), onAccept)
        NookQuietButton(stringResource(R.string.location_decline), onDecline)
    }
}

@Composable
private fun PartnerSection(
    state: LocationState,
    me: GeoPoint?,
    viewModel: LocationViewModel,
    onOpenMaps: () -> Unit,
) {
    val ownPosition by viewModel.ownPosition.collectAsStateWithLifecycle()
    // Read on demand, again with every new state (re-review L-c: the engine does not poll it).
    val access = remember(state) { viewModel.accessNow() }
    NookGroup(header = stringResource(R.string.location_partner)) {
        when (val partner = state.partner) {
            null -> NookListRow(title = stringResource(R.string.location_partner_none))
            is PartnerView.Ended -> {
                NookListRow(title = endedText(partner))
                Row(Modifier.padding(Nook.spacing.md)) {
                    NookCompactButton(stringResource(R.string.location_ended_ok), viewModel::dismissEnded)
                }
            }
            is PartnerView.Sharing -> {
                val why = when {
                    !ownPosition -> stringResource(R.string.location_radar_no_own)
                    access == SourceAccess.Denied || access == SourceAccess.Off ->
                        stringResource(R.string.location_radar_no_access)
                    me == null -> stringResource(R.string.location_radar_waiting)
                    else -> null
                }
                LocationRadar(partner.share, me.takeIf { ownPosition }, why)
                PartnerRows(partner)
                Column(
                    Modifier.padding(Nook.spacing.md),
                    verticalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
                ) {
                    NookCompactButton(stringResource(R.string.location_open_maps), onOpenMaps)
                    NookQuietButton(stringResource(R.string.location_stop_seeing), viewModel::stopViewing)
                }
            }
        }
    }
}

@Composable
private fun PartnerRows(partner: PartnerView.Sharing) {
    val share = partner.share
    NookListRow(
        title = if (share.mode == ShareMode.Once) {
            stringResource(R.string.location_partner_once)
        } else {
            stringResource(R.string.location_partner_sharing, timeText(partner.endsAtMillis))
        },
        supporting = stringResource(
            R.string.location_partner_precision,
            precisionLabel(share.precision),
            distanceText(share.accuracyMeters.toDouble()),
        ),
    )
    NookListRow(title = freshnessText(partner.ageMillis, lastSeen = share.viaMailbox))
    Column(
        Modifier.padding(horizontal = Nook.spacing.md),
        verticalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
    ) {
        if (partner.silent) Note(stringResource(R.string.location_partner_silent))
        if (share.lowBattery) Note(stringResource(R.string.location_partner_low_battery))
    }
}

@Composable
private fun SettingsSection(viewModel: LocationViewModel) {
    val paused by viewModel.paused.collectAsStateWithLifecycle()
    val neverAccept by viewModel.neverAccept.collectAsStateWithLifecycle()
    val ownPosition by viewModel.ownPosition.collectAsStateWithLifecycle()
    val mailbox by viewModel.mailbox.collectAsStateWithLifecycle()
    NookGroup(header = stringResource(R.string.location_settings)) {
        NookSwitchRow(
            title = stringResource(R.string.location_setting_pause),
            supporting = stringResource(R.string.location_setting_pause_hint),
            checked = paused,
            onCheckedChange = viewModel::setPaused,
        )
        NookSwitchRow(
            title = stringResource(R.string.location_setting_never),
            supporting = stringResource(R.string.location_setting_never_hint),
            checked = neverAccept,
            onCheckedChange = viewModel::setNeverAccept,
        )
        NookSwitchRow(
            title = stringResource(R.string.location_setting_own),
            supporting = stringResource(R.string.location_setting_own_hint),
            checked = ownPosition,
            onCheckedChange = viewModel::setOwnPosition,
        )
        NookSwitchRow(
            title = stringResource(R.string.location_setting_mailbox),
            supporting = stringResource(R.string.location_setting_mailbox_hint),
            checked = mailbox,
            onCheckedChange = viewModel::setMailbox,
        )
    }
}

@Composable
private fun ProblemBanner(problem: LocationProblem, onDismiss: () -> Unit) {
    NookBanner(
        text = problemText(problem),
        tone = BannerTone.Warning,
        action = stringResource(R.string.location_problem_dismiss),
        onAction = onDismiss,
    )
}

@Composable
internal fun Note(text: String) {
    Text(text = text, style = Nook.type.caption, color = Nook.colors.textSecondary)
}

@Composable
private fun endedText(ended: PartnerView.Ended): String = stringResource(
    when {
        ended.byMe -> R.string.location_ended_by_me
        ended.reason == StopReason.Stopped -> R.string.location_ended_stopped
        ended.reason == StopReason.Expired -> R.string.location_ended_expired
        else -> R.string.location_ended_unavailable
    },
)

/** "Updated 12 seconds ago" on the live path; "Last seen 4 minutes ago" for an update from the mailbox (ADR-117). */
@Composable
private fun freshnessText(ageMillis: Long, lastSeen: Boolean): String {
    val fresh = LocationDisplay.freshness(ageMillis)
    if (lastSeen) {
        return when (fresh) {
            Freshness.JustNow -> stringResource(R.string.location_freshness_last_seen_now)
            is Freshness.Seconds -> pluralStringResource(R.plurals.location_last_seen_seconds, fresh.count, fresh.count)
            is Freshness.Minutes -> pluralStringResource(R.plurals.location_last_seen_minutes, fresh.count, fresh.count)
            is Freshness.Hours -> pluralStringResource(R.plurals.location_last_seen_hours, fresh.count, fresh.count)
        }
    }
    return when (fresh) {
        Freshness.JustNow -> stringResource(R.string.location_freshness_now)
        is Freshness.Seconds -> pluralStringResource(R.plurals.location_freshness_seconds, fresh.count, fresh.count)
        is Freshness.Minutes -> pluralStringResource(R.plurals.location_freshness_minutes, fresh.count, fresh.count)
        is Freshness.Hours -> pluralStringResource(R.plurals.location_freshness_hours, fresh.count, fresh.count)
    }
}

@Composable
internal fun distanceText(meters: Double): String {
    val (kilometers, value) = LocationDisplay.distanceParts(meters)
    return if (kilometers) {
        stringResource(R.string.location_kilometers, value)
    } else {
        stringResource(R.string.location_meters, value.toInt())
    }
}

@Composable
private fun problemText(problem: LocationProblem): String = stringResource(
    when (problem) {
        LocationProblem.NotPaired -> R.string.location_problem_not_paired
        LocationProblem.Paused -> R.string.location_problem_paused
        LocationProblem.NoPermission -> R.string.location_problem_permission
        LocationProblem.LocationOff -> R.string.location_problem_off
        LocationProblem.NotConnected -> R.string.location_problem_not_connected
        LocationProblem.AlreadySharing -> R.string.location_problem_already
        LocationProblem.StorageLocked -> R.string.location_problem_locked
        LocationProblem.NoFix -> R.string.location_problem_no_fix
        LocationProblem.Busy -> R.string.location_problem_busy
        LocationProblem.Notifications -> R.string.location_problem_notifications
        LocationProblem.Service -> R.string.location_problem_service
        LocationProblem.NoIndicator -> R.string.location_problem_no_indicator
        LocationProblem.NotConfirmed -> R.string.location_problem_not_confirmed
        LocationProblem.FindUnavailable -> R.string.location_problem_find_unavailable
        LocationProblem.FindEnded -> R.string.location_problem_find_ended
    },
)

private const val EXTEND_SHORT_MILLIS = 15L * 60 * 1_000
private const val EXTEND_LONG_MILLIS = 60L * 60 * 1_000
