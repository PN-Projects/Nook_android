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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import nook.core.designsystem.component.NookConfirmDialog
import nook.core.designsystem.component.NookQuietButton
import nook.core.designsystem.theme.Nook
import nook.core.history.RestoreStatus
import java.text.DateFormat
import java.text.NumberFormat
import java.util.Date

/**
 * The restore in progress (HISTORY_AND_RESTORE.md section 3, ADR-072), on the room: what moves, how far it is, what
 * is not restored (FR-HIST-10), and "Cancel restore" on either phone (item 11). After the messages: the restored
 * photos and files waiting for the person's choice ([onRestoreMedia], ADR-073 item 4), or, on the partner's phone, the
 * grant serving them and "Stop" ([onStopServing], item 6). Shows nothing when none applies. Counts only: no content.
 */
@Composable
fun RestoreBanner(
    status: RestoreStatus,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
    onRestoreMedia: () -> Unit = {},
    onStopServing: () -> Unit = {},
) {
    when (status) {
        RestoreStatus.None -> return
        is RestoreStatus.MediaWaiting -> return MediaBanner(status, onRestoreMedia, modifier)
        is RestoreStatus.Serving -> return ServingBanner(status, onStopServing, modifier)
        is RestoreStatus.Giving, is RestoreStatus.Receiving -> Unit
    }
    ProgressBanner(status, onCancel, onStopServing, modifier)
}

/** A text restore in progress, on either phone; on the source, the grant serving files too, with its own "Stop". */
@Composable
private fun ProgressBanner(status: RestoreStatus, onCancel: () -> Unit, onStopServing: () -> Unit, modifier: Modifier) {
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
            else -> return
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
        val servingUntil = (status as? RestoreStatus.Giving)?.servingUntil
        if (servingUntil != null) {
            // The files are served while the messages still go: the person sees it and can stop it (protocol M7).
            Spacer(Modifier.height(Nook.spacing.sm))
            Text(
                text = stringResource(R.string.restore_serving_until, dateOf(servingUntil)),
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
        if (servingUntil != null) {
            NookQuietButton(
                text = stringResource(R.string.restore_serving_stop_files),
                onClick = onStopServing,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
    Spacer(Modifier.height(Nook.spacing.md))
}

/**
 * Restored photos and files (ADR-073 items 3 and 4): nothing is fetched until the person chooses, all at once here or
 * one at a time in the chat. Their size is shown before, so the person can check the phone has room.
 */
@Composable
private fun MediaBanner(status: RestoreStatus.MediaWaiting, onRestore: () -> Unit, modifier: Modifier) {
    val format = NumberFormat.getIntegerInstance()
    val context = LocalContext.current
    val size = android.text.format.Formatter.formatShortFileSize(context, status.bytes)
    // One tap fetches everything, private items included: it is confirmed first (security review L10).
    var confirming by rememberSaveable { mutableStateOf(false) }
    if (confirming) {
        NookConfirmDialog(
            title = stringResource(R.string.restore_media_confirm_title),
            body = stringResource(R.string.restore_media_confirm_body, format.format(status.unaccepted), size),
            confirmText = stringResource(R.string.restore_media_confirm_yes),
            dismissText = stringResource(R.string.restore_media_confirm_no),
            onConfirm = {
                confirming = false
                onRestore()
            },
            onDismiss = { confirming = false },
        )
    }
    BannerCard(modifier) {
        BannerTitle(stringResource(R.string.restore_media_title))
        val line = if (status.unaccepted > 0) {
            stringResource(
                R.string.restore_media_ready,
                format.format(status.unaccepted),
                size,
            )
        } else {
            stringResource(R.string.restore_media_fetching, format.format(status.waiting))
        }
        BannerLine(line)
        if (status.unaccepted > 0) {
            Spacer(Modifier.height(Nook.spacing.sm))
            NookQuietButton(
                text = stringResource(R.string.restore_media_all),
                onClick = { confirming = true },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/** The partner's new phone may still fetch restored files from this one (ADR-073 item 6), until a date or "Stop". */
@Composable
private fun ServingBanner(status: RestoreStatus.Serving, onStop: () -> Unit, modifier: Modifier) {
    BannerCard(modifier) {
        BannerTitle(stringResource(R.string.restore_serving_title))
        BannerLine(stringResource(R.string.restore_serving_until, dateOf(status.until)))
        Spacer(Modifier.height(Nook.spacing.sm))
        NookQuietButton(
            text = stringResource(R.string.restore_serving_stop),
            onClick = onStop,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun BannerCard(modifier: Modifier, content: @Composable () -> Unit) {
    Column(
        modifier
            .fillMaxWidth()
            .background(Nook.colors.surface, Nook.shapes.card)
            .padding(Nook.spacing.md),
    ) {
        content()
    }
    Spacer(Modifier.height(Nook.spacing.md))
}

@Composable
private fun BannerTitle(text: String) {
    Text(
        text = text,
        style = Nook.type.title,
        color = Nook.colors.textPrimary,
        modifier = Modifier.semantics { heading() },
    )
    Spacer(Modifier.height(Nook.spacing.xs))
}

@Composable
private fun BannerLine(text: String) {
    Text(
        text = text,
        style = Nook.type.body,
        color = Nook.colors.textSecondary,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
}

private fun dateOf(epochMillis: Long): String = DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(epochMillis))

private fun fractionOf(done: Long, total: Long): Float =
    if (total <= 0L) 0f else (done.toFloat() / total.toFloat()).coerceIn(0f, 1f)
