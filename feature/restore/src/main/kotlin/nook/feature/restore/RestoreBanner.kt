package nook.feature.restore

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import nook.core.designsystem.component.NookQuietButton
import nook.core.designsystem.theme.Nook
import nook.core.history.RestoreStatus
import java.text.NumberFormat

/**
 * The restore in progress (HISTORY_AND_RESTORE.md section 3, ADR-072), on the room: what moves, how far it is, what
 * is not restored (FR-HIST-10), and "Cancel restore" on either phone (item 11). Shows nothing when no restore runs.
 * Counts only: no content.
 */
@Composable
fun RestoreBanner(status: RestoreStatus, onCancel: () -> Unit, modifier: Modifier = Modifier) {
    if (status == RestoreStatus.None) return
    val format = NumberFormat.getIntegerInstance()
    Column(
        modifier
            .fillMaxWidth()
            .background(Nook.colors.surface, Nook.shapes.card)
            .padding(Nook.spacing.md),
    ) {
        val (title, line, fraction) = when (status) {
            is RestoreStatus.Giving -> Triple(
                stringResource(R.string.restore_giving_title),
                stringResource(
                    R.string.restore_giving_progress,
                    format.format(status.sent),
                    format.format(status.total)
                ),
                fractionOf(status.sent, status.total),
            )
            is RestoreStatus.Receiving -> Triple(
                stringResource(R.string.restore_receiving_title),
                if (status.total == 0L) {
                    stringResource(R.string.restore_receiving_waiting)
                } else {
                    stringResource(
                        R.string.restore_receiving_progress,
                        format.format(status.received),
                        format.format(status.total),
                    )
                },
                fractionOf(status.received, status.total),
            )
            RestoreStatus.None -> return@Column
        }
        Text(
            text = title,
            style = Nook.type.title,
            color = Nook.colors.textPrimary,
            modifier = Modifier.semantics { heading() },
        )
        Spacer(Modifier.height(Nook.spacing.xs))
        Text(
            text = line,
            style = Nook.type.body,
            color = Nook.colors.textSecondary,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        Spacer(Modifier.height(Nook.spacing.sm))
        LinearProgressIndicator(
            progress = { fraction },
            color = Nook.colors.textPrimary,
            trackColor = Nook.colors.background,
            modifier = Modifier.fillMaxWidth(),
        )
        if (status is RestoreStatus.Receiving) {
            Spacer(Modifier.height(Nook.spacing.sm))
            Text(
                text = stringResource(R.string.restore_not_restored),
                style = Nook.type.caption,
                color = Nook.colors.textSecondary,
            )
        }
        Spacer(Modifier.height(Nook.spacing.sm))
        NookQuietButton(
            text = stringResource(R.string.restore_cancel),
            onClick = onCancel,
            modifier = Modifier.fillMaxWidth(),
        )
    }
    Spacer(Modifier.height(Nook.spacing.md))
}

private fun fractionOf(done: Long, total: Long): Float =
    if (total <= 0L) 0f else (done.toFloat() / total.toFloat()).coerceIn(0f, 1f)
