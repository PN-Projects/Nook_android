package nook.feature.room

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import nook.core.designsystem.component.NookQuietButton
import nook.core.designsystem.component.UnverifiedBanner
import nook.core.designsystem.component.UsMotif
import nook.core.designsystem.theme.Nook

/**
 * The room (UX_SPEC.md 3.3), in its M3 form: who is paired and whether the pairing is verified. Presence, Connect
 * and the quick actions arrive with the peer session (M4). The amber banner shows while unverified (UX_SPEC.md 3.2).
 */
@Composable
fun RoomScreen(verified: Boolean, onOpenSettings: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Nook.colors.background)
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Nook.spacing.lg, vertical = Nook.spacing.xl),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Column(Modifier.widthIn(max = PAGE_MAX_WIDTH), horizontalAlignment = Alignment.CenterHorizontally) {
            if (!verified) {
                UnverifiedBanner(
                    title = stringResource(R.string.room_unverified_title),
                    body = stringResource(R.string.room_unverified_body),
                )
                Spacer(Modifier.height(Nook.spacing.xl))
            }
            UsMotif(closeness = 1f, contentDescription = stringResource(R.string.room_us_description))
            Spacer(Modifier.height(Nook.spacing.xl))
            Text(
                text = stringResource(R.string.room_title),
                style = Nook.type.display,
                color = Nook.colors.textPrimary,
                modifier = Modifier.semantics { heading() },
            )
            Spacer(Modifier.height(Nook.spacing.xs))
            Text(
                text = stringResource(R.string.room_presence_offline),
                style = Nook.type.label,
                color = Nook.colors.textSecondary,
            )
            Spacer(Modifier.height(Nook.spacing.md))
            Text(
                text = stringResource(R.string.room_body),
                style = Nook.type.body,
                color = Nook.colors.textSecondary,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(Nook.spacing.xl))
            NookQuietButton(text = stringResource(R.string.room_settings), onClick = onOpenSettings)
        }
    }
}

private val PAGE_MAX_WIDTH = 480.dp
