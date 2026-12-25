package nook.feature.restore

import android.text.format.Formatter
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import nook.core.common.error.ErrorCode
import nook.core.crypto.archive.ArchiveCipher
import nook.core.crypto.buddy.BuddySecretKind
import nook.core.crypto.buddy.RecoveryCode
import nook.core.designsystem.component.NookAlertDialog
import nook.core.designsystem.component.NookCompactButton
import nook.core.designsystem.component.NookPrimaryButton
import nook.core.designsystem.component.NookQuietButton
import nook.core.designsystem.component.NookSecretTextField
import nook.core.designsystem.component.NookSwitchRow
import nook.core.designsystem.secure.ProtectFromCapture
import nook.core.designsystem.theme.Nook
import nook.core.history.buddy.BuddyFetch
import nook.core.history.buddy.BuddyKept
import nook.core.history.buddy.BuddyLimits
import nook.core.history.buddy.BuddyOwn
import nook.core.media.reauthenticate
import java.text.DateFormat
import java.util.Date

/**
 * "Backup on your partner's phone" (ADR-104, UX_SPEC Backup and archive). Off by default. Turning it on asks for a
 * fresh device credential or biometric check, then what to carry, then shows a recovery code once (capture-protected)
 * and asks for it to be typed back; a passphrase is the alternative. Below it: the partner's backup this phone keeps
 * (size only, with Delete), and bringing this phone's own backup back after a re-pairing.
 */
@Composable
fun BuddyBackupSection(viewModel: BuddyViewModel) {
    val status by viewModel.status.collectAsStateWithLifecycle()
    val setup by viewModel.setup.collectAsStateWithLifecycle()
    DisposableEffect(Unit) { onDispose { viewModel.cancelSetup() } }
    SectionCard {
        SectionTitle(stringResource(R.string.buddy_title))
        SectionBody(stringResource(R.string.buddy_intro))
        Spacer(Modifier.height(Nook.spacing.sm))
        when (val current = setup) {
            BuddySetup.None -> Own(status.own, viewModel)
            is BuddySetup.Choosing -> Choosing(current, viewModel)
            is BuddySetup.Showing -> ShowingCode(current, viewModel)
            is BuddySetup.Confirming -> ConfirmCode(viewModel)
            is BuddySetup.Passphrase -> PassphraseSetup(viewModel)
            BuddySetup.Working -> Working(stringResource(R.string.buddy_working))
            is BuddySetup.Failed -> {
                SectionBody(stringResource(R.string.buddy_setup_failed), danger = true, live = true)
                NookQuietButton(stringResource(R.string.archive_try_again), onClick = viewModel::cancelSetup)
            }
        }
        Spacer(Modifier.height(Nook.spacing.sm))
        SectionBody(stringResource(R.string.buddy_not_included))
    }
    status.kept?.let {
        Spacer(Modifier.height(Nook.spacing.md))
        Kept(it, viewModel)
    }
    if (status.fetch != BuddyFetch.None) {
        Spacer(Modifier.height(Nook.spacing.md))
        Fetch(status.fetch, viewModel)
    }
}

@Composable
private fun Own(own: BuddyOwn, viewModel: BuddyViewModel) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val reauth = stringResource(R.string.buddy_reauth)
    var confirmOff by remember { mutableStateOf(false) }
    NookSwitchRow(
        title = stringResource(R.string.buddy_switch),
        checked = own is BuddyOwn.On,
        onCheckedChange = { on ->
            if (on) {
                scope.launch { if (reauthenticate(context, reauth)) viewModel.startSetup() }
            } else {
                confirmOff = true
            }
        },
    )
    if (confirmOff) {
        NookAlertDialog(
            onDismissRequest = { confirmOff = false },
            confirmButton = {
                NookCompactButton(stringResource(R.string.buddy_off_confirm), onClick = {
                    confirmOff = false
                    viewModel.turnOff()
                })
            },
            dismissButton = {
                NookQuietButton(stringResource(R.string.archive_cancel), onClick = { confirmOff = false })
            },
            title = { Text(stringResource(R.string.buddy_off_title), style = Nook.type.title) },
            text = { Text(stringResource(R.string.buddy_off_body), style = Nook.type.body) },
        )
    }
    if (own !is BuddyOwn.On) return
    PartSwitches(own.parts) { settings, stickers -> viewModel.setParts(settings, stickers) }
    SectionBody(ownLine(own), live = true)
    SectionBody(
        stringResource(
            if (own.kind == BuddySecretKind.Passphrase) R.string.buddy_opens_passphrase else R.string.buddy_opens_code,
        ),
    )
    if (own.refused || own.deleted) {
        NookQuietButton(stringResource(R.string.buddy_send_again), onClick = viewModel::sendAgain)
    }
}

@Composable
private fun ownLine(own: BuddyOwn.On): String {
    val context = LocalContext.current
    val size = own.size
    return when {
        own.tooLarge -> stringResource(R.string.buddy_too_large, Formatter.formatShortFileSize(context, CAP))
        own.deleted -> stringResource(R.string.buddy_partner_deleted)
        own.refused -> stringResource(R.string.buddy_refused)
        size == null -> stringResource(R.string.buddy_first)
        own.partnerKeeps -> stringResource(
            R.string.buddy_kept_by_partner,
            Formatter.formatShortFileSize(context, size),
            DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(own.builtAt ?: 0)),
        )
        else -> stringResource(R.string.buddy_waiting)
    }
}

@Composable
private fun PartSwitches(parts: Int, onChange: (Boolean, Boolean) -> Unit) {
    val settings = parts and BuddyLimits.PART_SETTINGS != 0
    val stickers = parts and BuddyLimits.PART_STICKERS != 0
    NookSwitchRow(
        title = stringResource(R.string.buddy_part_settings),
        supporting = stringResource(R.string.buddy_part_settings_hint),
        checked = settings,
        // At least one part stays on.
        enabled = stickers || !settings,
        onCheckedChange = { onChange(it, stickers) },
    )
    NookSwitchRow(
        title = stringResource(R.string.buddy_part_stickers),
        supporting = stringResource(R.string.buddy_part_stickers_hint),
        checked = stickers,
        enabled = settings || !stickers,
        onCheckedChange = { onChange(settings, it) },
    )
}

@Composable
private fun Choosing(choosing: BuddySetup.Choosing, viewModel: BuddyViewModel) {
    SectionBody(stringResource(R.string.buddy_choose))
    PartSwitches(choosing.parts, viewModel::chooseParts)
    Spacer(Modifier.height(Nook.spacing.sm))
    // The recovery code is the default and the recommended choice (ADR-104 item 2).
    NookPrimaryButton(stringResource(R.string.buddy_use_code), viewModel::useCode, Modifier.fillMaxWidth())
    NookQuietButton(stringResource(R.string.buddy_use_passphrase), viewModel::usePassphrase, Modifier.fillMaxWidth())
    NookQuietButton(stringResource(R.string.archive_cancel), viewModel::cancelSetup, Modifier.fillMaxWidth())
}

/** The code, once, on a capture-protected screen; never selectable or copyable. */
@Composable
private fun ShowingCode(showing: BuddySetup.Showing, viewModel: BuddyViewModel) {
    ProtectFromCapture()
    SectionTitle(stringResource(R.string.buddy_code_title))
    Spacer(Modifier.height(Nook.spacing.sm))
    Text(
        showing.grouped.replace('-', ' '),
        style = Nook.type.title.copy(fontFamily = FontFamily.Monospace),
        color = Nook.colors.textPrimary,
    )
    Spacer(Modifier.height(Nook.spacing.sm))
    SectionBody(stringResource(R.string.buddy_code_body))
    Spacer(Modifier.height(Nook.spacing.md))
    NookPrimaryButton(stringResource(R.string.buddy_code_written), viewModel::codeWritten, Modifier.fillMaxWidth())
    NookQuietButton(stringResource(R.string.archive_cancel), viewModel::cancelSetup, Modifier.fillMaxWidth())
}

@Composable
private fun ConfirmCode(viewModel: BuddyViewModel) {
    val field = rememberClearedField()
    var wrong by remember { mutableStateOf(false) }
    SectionTitle(stringResource(R.string.buddy_confirm_title))
    NookSecretTextField(
        field,
        stringResource(R.string.buddy_code_field),
        RecoveryCode.MAX_TYPED_CHARS,
        Modifier.fillMaxWidth(),
    )
    if (wrong) SectionBody(stringResource(R.string.buddy_confirm_wrong), danger = true, live = true)
    Spacer(Modifier.height(Nook.spacing.md))
    NookPrimaryButton(
        stringResource(R.string.archive_continue),
        onClick = {
            wrong = !viewModel.confirmCode(field.text)
            field.clearText()
        },
        modifier = Modifier.fillMaxWidth(),
    )
    NookQuietButton(stringResource(R.string.buddy_start_over), viewModel::cancelSetup, Modifier.fillMaxWidth())
}

@Composable
private fun PassphraseSetup(viewModel: BuddyViewModel) {
    val first = rememberClearedField()
    val second = rememberClearedField()
    var problem by remember { mutableStateOf<Int?>(null) }
    SectionBody(stringResource(R.string.buddy_passphrase_body))
    NookSecretTextField(
        first,
        stringResource(R.string.archive_passphrase),
        ArchiveCipher.MAX_PASSPHRASE_CHARS,
        Modifier.fillMaxWidth(),
        imeAction = ImeAction.Next,
    )
    NookSecretTextField(
        second,
        stringResource(R.string.archive_passphrase_again),
        ArchiveCipher.MAX_PASSPHRASE_CHARS,
        Modifier.fillMaxWidth(),
    )
    problem?.let { SectionBody(stringResource(it), danger = true, live = true) }
    Spacer(Modifier.height(Nook.spacing.md))
    NookPrimaryButton(
        stringResource(R.string.archive_continue),
        onClick = {
            problem = when {
                first.text.toString() != second.text.toString() -> R.string.archive_passphrase_mismatch
                !viewModel.submitPassphrase(first.text) -> R.string.buddy_passphrase_weak
                else -> null
            }
            first.clearText()
            second.clearText()
        },
        modifier = Modifier.fillMaxWidth(),
    )
    NookQuietButton(stringResource(R.string.archive_cancel), viewModel::cancelSetup, Modifier.fillMaxWidth())
}

/** The partner's backup this phone keeps: its size and nothing else, with Delete (and Give it back when orphaned). */
@Composable
private fun Kept(kept: BuddyKept, viewModel: BuddyViewModel) = SectionCard {
    val context = LocalContext.current
    var confirm by remember { mutableStateOf(false) }
    SectionTitle(stringResource(R.string.buddy_kept_title))
    SectionBody(stringResource(R.string.buddy_kept_body, Formatter.formatShortFileSize(context, kept.size)))
    SectionBody(stringResource(R.string.buddy_kept_limit))
    if (kept.orphaned) {
        SectionBody(stringResource(R.string.buddy_kept_orphaned))
        NookQuietButton(stringResource(R.string.buddy_give_back), viewModel::giveBack, Modifier.fillMaxWidth())
    }
    NookQuietButton(stringResource(R.string.buddy_kept_delete), { confirm = true }, Modifier.fillMaxWidth())
    if (confirm) {
        NookAlertDialog(
            onDismissRequest = { confirm = false },
            confirmButton = {
                NookCompactButton(stringResource(R.string.buddy_kept_delete), onClick = {
                    confirm = false
                    viewModel.deleteKept()
                })
            },
            dismissButton = { NookQuietButton(stringResource(R.string.archive_cancel), onClick = { confirm = false }) },
            title = { Text(stringResource(R.string.buddy_kept_delete_title), style = Nook.type.title) },
            text = { Text(stringResource(R.string.buddy_kept_delete_body), style = Nook.type.body) },
        )
    }
}

/** Bringing this phone's own backup back from the partner's phone, then opening it with the code. */
@Composable
private fun Fetch(fetch: BuddyFetch, viewModel: BuddyViewModel) = SectionCard {
    val context = LocalContext.current
    val opening by viewModel.opening.collectAsStateWithLifecycle()
    SectionTitle(stringResource(R.string.buddy_fetch_title))
    when (fetch) {
        BuddyFetch.None -> Unit
        is BuddyFetch.Available -> {
            val size = Formatter.formatShortFileSize(context, fetch.size)
            SectionBody(stringResource(R.string.buddy_fetch_available, size))
            NookPrimaryButton(stringResource(R.string.buddy_fetch_ask), viewModel::askBack, Modifier.fillMaxWidth())
        }
        is BuddyFetch.Fetching -> FetchProgress(fetch)
        is BuddyFetch.Ready -> Open(fetch, opening, viewModel)
    }
    if (opening is BuddyOpening.Done) {
        val merged = (opening as BuddyOpening.Done).merged
        SectionBody(
            stringResource(R.string.buddy_open_done, merged.settings, merged.stickers, merged.packs),
            live = true,
        )
        NookQuietButton(stringResource(R.string.archive_done), viewModel::openingSeen, Modifier.fillMaxWidth())
    }
}

@Composable
private fun FetchProgress(fetch: BuddyFetch.Fetching) {
    val context = LocalContext.current
    SectionBody(
        if (fetch.size > 0) {
            stringResource(
                R.string.buddy_fetching,
                Formatter.formatShortFileSize(context, fetch.received),
                Formatter.formatShortFileSize(context, fetch.size),
            )
        } else {
            stringResource(R.string.buddy_fetch_asked)
        },
        live = true,
    )
    if (fetch.size > 0) {
        LinearProgressIndicator(
            progress = { (fetch.received.toFloat() / fetch.size).coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth(),
            color = Nook.colors.us,
        )
    }
}

@Composable
private fun Open(ready: BuddyFetch.Ready, opening: BuddyOpening, viewModel: BuddyViewModel) {
    val context = LocalContext.current
    val field = rememberClearedField()
    val passphrase = ready.kind == BuddySecretKind.Passphrase
    SectionBody(
        stringResource(
            if (passphrase) R.string.buddy_open_body_passphrase else R.string.buddy_open_body,
            Formatter.formatShortFileSize(context, ready.size),
        ),
    )
    NookSecretTextField(
        field,
        stringResource(if (passphrase) R.string.archive_passphrase else R.string.buddy_code_field),
        if (passphrase) ArchiveCipher.MAX_PASSPHRASE_CHARS else RecoveryCode.MAX_TYPED_CHARS,
        Modifier.fillMaxWidth(),
    )
    when (opening) {
        BuddyOpening.Working -> Working(stringResource(R.string.buddy_opening))
        is BuddyOpening.Failed -> SectionBody(stringResource(openFailure(opening.code)), danger = true, live = true)
        else -> Unit
    }
    Spacer(Modifier.height(Nook.spacing.sm))
    NookPrimaryButton(
        stringResource(R.string.buddy_open),
        onClick = {
            viewModel.open(field.text, ready.kind)
            field.clearText()
        },
        modifier = Modifier.fillMaxWidth(),
        enabled = opening != BuddyOpening.Working,
    )
    SectionBody(stringResource(R.string.buddy_lost_code))
    NookQuietButton(stringResource(R.string.buddy_forget), viewModel::forgetFetched, Modifier.fillMaxWidth())
}

private fun openFailure(code: ErrorCode): Int = when (code) {
    ErrorCode.STORAGE_ARCHIVE_UNREADABLE -> R.string.buddy_open_wrong
    ErrorCode.STORAGE_ARCHIVE_UNSUPPORTED -> R.string.archive_failed_unsupported
    ErrorCode.STORAGE_ARCHIVE_INVALID -> R.string.buddy_open_damaged
    ErrorCode.STORAGE_LOCKED, ErrorCode.STORAGE_WIPED -> R.string.archive_failed_locked
    else -> R.string.archive_failed_other
}

/**
 * A secret field whose text is cleared when it leaves the screen. In memory only, never rememberTextFieldState
 * (saveable): the saved-instance Bundle would carry the code or passphrase into system_server, beyond zeroing
 * (as PairingScreen does for the pairing secret).
 */
@Composable
private fun rememberClearedField(): TextFieldState {
    val state = remember { TextFieldState() }
    DisposableEffect(Unit) { onDispose { state.clearText() } }
    return state
}

@Composable
private fun Working(text: String) {
    SectionBody(text, live = true)
    LinearProgressIndicator(Modifier.fillMaxWidth(), color = Nook.colors.us)
}

@Composable
private fun SectionCard(content: @Composable ColumnScope.() -> Unit) = Column(
    Modifier
        .fillMaxWidth()
        .background(Nook.colors.surface, Nook.shapes.card)
        .padding(Nook.spacing.md),
    content = content,
)

@Composable
private fun SectionTitle(text: String) = Text(
    text,
    style = Nook.type.title,
    color = Nook.colors.textPrimary,
    modifier = Modifier.semantics { heading() },
)

@Composable
private fun SectionBody(text: String, danger: Boolean = false, live: Boolean = false) = Text(
    text,
    style = Nook.type.body,
    color = if (danger) Nook.colors.danger else Nook.colors.textSecondary,
    modifier = if (live) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier,
)

/** The one size cap, as Settings states it. */
private const val CAP = BuddyLimits.MAX_BLOB_BYTES
