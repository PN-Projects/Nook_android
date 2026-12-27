package nook.feature.room

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import nook.core.designsystem.component.NookIcon
import nook.core.designsystem.component.NookIconButton
import nook.core.designsystem.component.UnverifiedBanner
import nook.core.designsystem.component.UsMotif
import nook.core.designsystem.icon.NookIcons
import nook.core.designsystem.theme.Nook

/**
 * Our space (UX_SPEC.md 3.3, ADR-074 item 2), reached from the conversation header, or the home screen while the
 * partner is unverified: who is paired, whether the pairing is verified, the call panel, "Thinking of you" and "Can you
 * talk?" ([together], ADR-087), any restore banner ([banners]), the next countdown ([countdown], ADR-088), the Two
 * Skies hero ([skies], ADR-092), and the ways to the vault and Settings. The panel, together, banners and cards come
 * from the app, because features never import each other. The amber banner shows while unverified (UX_SPEC.md 3.2).
 */
@Composable
fun RoomScreen(
    verified: Boolean,
    onOpenSettings: () -> Unit,
    onBack: (() -> Unit)? = null,
    onOpenVault: (() -> Unit)? = null,
    /** Watch together (ADR-075); null until the pair is verified. */
    onWatch: (() -> Unit)? = null,
    /** Sealed letters (ADR-089); null until the pair is verified. */
    onSealed: (() -> Unit)? = null,
    /** Shared lists (ADR-094); null until the pair is verified. */
    onLists: (() -> Unit)? = null,
    /** Plans: dates and Our story (ADR-110); null until the pair is verified. */
    onPlans: (() -> Unit)? = null,
    /** Play: games together (ADR-099); null until the pair is verified. */
    onPlay: (() -> Unit)? = null,
    /** Shared doodle boards (ADR-115); null until the pair is verified. */
    onDoodle: (() -> Unit)? = null,
    callPanel: @Composable () -> Unit = {},
    /** Pulses and "Can you talk?" (ADR-087); empty until the pair is verified. */
    together: @Composable () -> Unit = {},
    banners: @Composable () -> Unit = {},
    /** The next countdown card (ADR-088), from feature:planner through the app; nothing when not given. */
    countdown: (@Composable () -> Unit)? = null,
    /** The Two Skies hero (ADR-092), from feature:together through the app; nothing when not given. */
    skies: (@Composable () -> Unit)? = null,

    /** The daily question card (ADR-095), from feature:play through the app; nothing when not given. */
    dailyQuestion: (@Composable () -> Unit)? = null,
    /** The small "Just us" tile (ADR-109), from feature:intimacy through the app; nothing when not given. */
    justUs: (@Composable () -> Unit)? = null,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Nook.colors.background)
            .safeDrawingPadding(),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(Nook.spacing.xxs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (onBack != null) {
                NookIconButton(NookIcons.Back, stringResource(R.string.room_back), onClick = onBack)
            } else {
                Spacer(Modifier.size(Nook.spacing.sm))
            }
            Text(
                text = stringResource(R.string.room_title),
                style = Nook.type.title,
                color = Nook.colors.textPrimary,
                modifier = Modifier.weight(1f).semantics { heading() },
            )
            NookIconButton(NookIcons.Settings, stringResource(R.string.room_settings), onClick = onOpenSettings)
        }
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Nook.spacing.lg, vertical = Nook.spacing.md),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(Modifier.widthIn(max = PAGE_MAX_WIDTH), horizontalAlignment = Alignment.CenterHorizontally) {
                if (!verified) {
                    UnverifiedBanner(
                        title = stringResource(R.string.room_unverified_title),
                        body = stringResource(R.string.room_unverified_body),
                    )
                    Spacer(Modifier.height(Nook.spacing.lg))
                }
                UsMotif(
                    closeness = 1f,
                    contentDescription = stringResource(R.string.room_us_description),
                    size = 120.dp
                )
                Spacer(Modifier.height(Nook.spacing.lg))
                skies?.let {
                    it()
                    Spacer(Modifier.height(Nook.spacing.md))
                }
                callPanel()
                Spacer(Modifier.height(Nook.spacing.md))
                together()
                Spacer(Modifier.height(Nook.spacing.md))
                banners()
                Spacer(Modifier.height(Nook.spacing.md))
                countdown?.let {
                    it()
                    Spacer(Modifier.height(Nook.spacing.md))
                }
                dailyQuestion?.let {
                    it()
                    Spacer(Modifier.height(Nook.spacing.md))
                }
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(Nook.shapes.card)
                        .background(Nook.colors.surface),
                ) {
                    onWatch?.let {
                        SpaceRow(NookIcons.Watch, R.string.room_watch, R.string.room_watch_hint, onClick = it)
                    }
                    onSealed?.let {
                        SpaceRow(NookIcons.Envelope, R.string.room_sealed, R.string.room_sealed_hint, onClick = it)
                    }
                    onLists?.let {
                        SpaceRow(NookIcons.CheckCircle, R.string.room_lists, R.string.room_lists_hint, onClick = it)
                    }
                    onPlans?.let {
                        SpaceRow(NookIcons.Clock, R.string.room_plans, R.string.room_plans_hint, onClick = it)
                    }
                    onPlay?.let {
                        SpaceRow(NookIcons.Smile, R.string.room_play, R.string.room_play_hint, onClick = it)
                    }
                    onDoodle?.let {
                        SpaceRow(NookIcons.Edit, R.string.room_doodle, R.string.room_doodle_hint, onClick = it)
                    }
                    onOpenVault?.let {
                        SpaceRow(NookIcons.Vault, R.string.room_vault, R.string.room_vault_hint, onClick = it)
                    }
                    SpaceRow(NookIcons.Settings, R.string.room_settings, R.string.room_settings_hint, onOpenSettings)
                }
                justUs?.let {
                    Spacer(Modifier.height(Nook.spacing.md))
                    it()
                }
            }
        }
    }
}

/** One way out of Our space: an icon, a title and a quiet line under it; the whole row is the target. */
@Composable
private fun SpaceRow(icon: ImageVector, title: Int, hint: Int, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = onClick)
            .sizeIn(minHeight = ROW_HEIGHT)
            .padding(horizontal = Nook.spacing.md, vertical = Nook.spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Nook.spacing.md),
    ) {
        NookIcon(icon, tint = Nook.colors.us)
        Column(Modifier.weight(1f)) {
            Text(stringResource(title), style = Nook.type.body, color = Nook.colors.textPrimary)
            Text(stringResource(hint), style = Nook.type.caption, color = Nook.colors.textSecondary)
        }
    }
}

private val PAGE_MAX_WIDTH = 480.dp
private val ROW_HEIGHT = 64.dp
