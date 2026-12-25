package nook.feature.restore

import android.net.Uri
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import nook.core.common.error.ErrorCode
import nook.core.crypto.archive.ArchiveCipher
import nook.core.designsystem.component.NookPrimaryButton
import nook.core.designsystem.component.NookQuietButton
import nook.core.designsystem.component.NookSecretTextField
import nook.core.designsystem.secure.ProtectFromCapture
import nook.core.designsystem.theme.Nook
import nook.core.history.archive.ArchiveKind
import nook.core.history.archive.ArchiveProgress
import nook.core.history.archive.EarlierMessage
import nook.core.media.reauthenticate
import java.text.DateFormat
import java.text.NumberFormat
import java.time.LocalDate
import java.util.Date

/** What the passphrase card is asking for. */
private sealed interface Asking {
    data object Export : Asking
    data class Import(val uri: Uri) : Asking
}

/**
 * Backup and archive (ADR-082, HISTORY_AND_RESTORE.md section 6): save an encrypted archive to a file the person
 * creates, or bring one back in two passes with a confirmation between them; what an archive does not keep
 * (FR-HIST-10); and the earlier history it brought back. Export asks for the passphrase twice, then a fresh device
 * credential or biometric check, then the system's "save as" screen; nothing is written before all three. The
 * passphrase fields are secret fields (never capturable, never autofilled) and are cleared once read.
 */
@Composable
fun ArchiveScreen(viewModel: ArchiveViewModel, onBack: () -> Unit) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val earlierCount by viewModel.earlierCount.collectAsStateWithLifecycle()
    var asking by remember { mutableStateOf<Asking?>(null) }
    var earlier by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val reauthTitle = stringResource(R.string.archive_reauth)

    if (earlier) {
        EarlierHistoryScreen(viewModel, onBack = { earlier = false })
        return
    }
    BackHandler(onBack = onBack)
    KeepScreenOnWhile(
        state is ArchiveState.Exporting || state is ArchiveState.Checking || state is ArchiveState.Importing
    )

    val create = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(ARCHIVE_TYPE)) { uri ->
        viewModel.pickerReturned()
        if (uri == null) viewModel.clearPassphrase() else viewModel.export(context.contentResolver, uri)
    }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        viewModel.pickerReturned()
        if (uri != null) asking = Asking.Import(uri)
    }
    Page {
        Text(
            stringResource(R.string.archive_title),
            style = Nook.type.headline,
            color = Nook.colors.textPrimary,
            modifier = Modifier.semantics { heading() },
        )
        Spacer(Modifier.height(Nook.spacing.sm))
        Text(stringResource(R.string.archive_intro), style = Nook.type.body, color = Nook.colors.textSecondary)
        Spacer(Modifier.height(Nook.spacing.lg))
        when (val current = asking) {
            null -> Status(state, viewModel)
            else -> PassphraseCard(
                confirm = current == Asking.Export,
                onCancel = { asking = null },
                onAccepted = { text ->
                    if (!viewModel.setPassphrase(text)) return@PassphraseCard false
                    asking = null
                    when (current) {
                        Asking.Export -> scope.launch {
                            if (reauthenticate(context, reauthTitle)) {
                                viewModel.pickerOpening()
                                create.launch("nook-archive-${LocalDate.now()}.nook")
                            } else {
                                viewModel.clearPassphrase()
                            }
                        }
                        is Asking.Import -> viewModel.check(context.contentResolver, current.uri)
                    }
                    true
                },
            )
        }
        if (asking == null && state.idleLike()) {
            Card {
                Title(stringResource(R.string.archive_export_section))
                Body(stringResource(R.string.archive_export_hint))
                Spacer(Modifier.height(Nook.spacing.md))
                NookPrimaryButton(
                    stringResource(R.string.archive_export),
                    onClick = { asking = Asking.Export },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Spacer(Modifier.height(Nook.spacing.md))
            Card {
                Title(stringResource(R.string.archive_import_section))
                Body(stringResource(R.string.archive_import_hint))
                Spacer(Modifier.height(Nook.spacing.md))
                NookQuietButton(
                    stringResource(R.string.archive_import),
                    onClick = {
                        viewModel.pickerOpening()
                        open.launch(arrayOf("*/*"))
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        if (earlierCount > 0) {
            Spacer(Modifier.height(Nook.spacing.md))
            NookQuietButton(
                stringResource(R.string.archive_earlier, NumberFormat.getIntegerInstance().format(earlierCount)),
                onClick = { earlier = true },
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (asking == null && state.idleLike()) {
            Spacer(Modifier.height(Nook.spacing.md))
            // ADR-104: the buddy backup lives with the archive; its own view model owns its secrets.
            BuddyBackupSection(hiltViewModel())
        }
        Spacer(Modifier.height(Nook.spacing.md))
        Card {
            Title(stringResource(R.string.archive_not_included_title))
            Body(stringResource(R.string.archive_not_included))
        }
        Spacer(Modifier.height(Nook.spacing.xl))
        NookQuietButton(stringResource(R.string.archive_back), onClick = onBack)
    }
}

private fun ArchiveState.idleLike() = this is ArchiveState.Idle

@Composable
private fun Status(state: ArchiveState, viewModel: ArchiveViewModel) {
    val context = LocalContext.current
    val numbers = NumberFormat.getIntegerInstance()
    when (state) {
        ArchiveState.Idle -> Unit
        is ArchiveState.Exporting -> Working(
            if (state.progress == null) {
                stringResource(R.string.archive_deriving)
            } else {
                stringResource(R.string.archive_exporting, percent(state.progress))
            },
            state.progress,
        )
        is ArchiveState.Exported -> Finished(
            stringResource(
                R.string.archive_exported,
                numbers.format(state.messages),
                Formatter.formatShortFileSize(context, state.fileBytes),
            ) + if (state.omitted > 0) {
                " " + stringResource(R.string.archive_exported_omitted, numbers.format(state.omitted))
            } else {
                ""
            },
            onDone = viewModel::reset,
        )
        is ArchiveState.Checking -> Working(
            if (state.progress == null) {
                stringResource(R.string.archive_checking_start)
            } else {
                stringResource(R.string.archive_checking, percent(state.progress))
            },
            state.progress,
        )
        is ArchiveState.Ready -> Card {
            val counts = state.summary.counts
            Title(stringResource(R.string.archive_ready_title))
            Body(
                stringResource(
                    R.string.archive_ready_body,
                    DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(state.summary.exportedAt)),
                    numbers.format(counts.messages),
                    numbers.format(counts.attachments),
                    Formatter.formatShortFileSize(context, counts.fileBytes),
                    numbers.format(counts.watch),
                ),
            )
            Spacer(Modifier.height(Nook.spacing.sm))
            // Nothing inside an archive proves which phone wrote it (security review M4): say so before applying.
            Body(
                stringResource(
                    if (state.summary.exporterKnown) R.string.archive_ready_origin else R.string.archive_ready_unknown,
                ),
            )
            Spacer(Modifier.height(Nook.spacing.md))
            NookPrimaryButton(
                stringResource(R.string.archive_apply),
                onClick = viewModel::apply,
                modifier = Modifier.fillMaxWidth()
            )
            NookQuietButton(
                stringResource(R.string.archive_cancel),
                onClick = viewModel::reset,
                modifier = Modifier.fillMaxWidth()
            )
        }
        is ArchiveState.Importing -> Working(
            stringResource(R.string.archive_importing, percent(state.progress)),
            state.progress,
        )
        is ArchiveState.Imported -> Finished(
            stringResource(
                R.string.archive_imported,
                numbers.format(state.report.imported),
                numbers.format(state.report.skipped),
            ),
            onDone = viewModel::reset,
        )
        is ArchiveState.Failed -> Finished(stringResource(failure(state)), onDone = viewModel::reset, failed = true)
    }
    if (state !is ArchiveState.Idle) Spacer(Modifier.height(Nook.spacing.md))
}

private fun failure(state: ArchiveState.Failed): Int = when (state.code) {
    ErrorCode.STORAGE_ARCHIVE_UNREADABLE -> R.string.archive_failed_unreadable
    ErrorCode.STORAGE_ARCHIVE_INVALID -> R.string.archive_failed_invalid
    ErrorCode.STORAGE_ARCHIVE_FOREIGN -> R.string.archive_failed_foreign
    ErrorCode.STORAGE_ARCHIVE_UNSUPPORTED -> R.string.archive_failed_unsupported
    ErrorCode.STORAGE_FULL -> R.string.archive_failed_full
    ErrorCode.STORAGE_CORRUPT -> R.string.archive_failed_corrupt
    ErrorCode.STORAGE_LOCKED, ErrorCode.STORAGE_WIPED -> R.string.archive_failed_locked
    else -> if (state.export) R.string.archive_failed_export_other else R.string.archive_failed_other
}

private fun percent(progress: ArchiveProgress?): String {
    val total = progress?.total?.takeIf { it > 0 } ?: return "…"
    return (progress.done * PERCENT / total).coerceIn(0, PERCENT).toString()
}

@Composable
private fun Working(text: String, progress: ArchiveProgress?) = Card {
    Body(text, live = true)
    Spacer(Modifier.height(Nook.spacing.sm))
    val total = progress?.total?.takeIf { it > 0 }
    if (total == null) {
        LinearProgressIndicator(Modifier.fillMaxWidth(), color = Nook.colors.us)
    } else {
        LinearProgressIndicator(
            progress = { (progress.done.toFloat() / total).coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth(),
            color = Nook.colors.us,
        )
    }
}

@Composable
private fun Finished(text: String, onDone: () -> Unit, failed: Boolean = false) = Card {
    Text(
        text,
        style = Nook.type.body,
        color = if (failed) Nook.colors.danger else Nook.colors.textPrimary,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
    Spacer(Modifier.height(Nook.spacing.md))
    NookQuietButton(
        stringResource(if (failed) R.string.archive_try_again else R.string.archive_done),
        onClick = onDone,
        modifier = Modifier.fillMaxWidth(),
    )
}

/**
 * The passphrase, twice for an export. [onAccepted] gets the text and returns false when it was refused (too short);
 * the fields are cleared either way once read.
 */
@Composable
private fun PassphraseCard(confirm: Boolean, onCancel: () -> Unit, onAccepted: (CharSequence) -> Boolean) = Card {
    // In memory only, never rememberTextFieldState (saveable): the saved-instance Bundle would carry the passphrase
    // into system_server, beyond zeroing (security review M4, as PairingScreen does for the pairing secret).
    val first = remember { TextFieldState() }
    val second = remember { TextFieldState() }
    var problem by remember { mutableStateOf<Int?>(null) }
    DisposableEffect(Unit) {
        onDispose {
            first.clearText()
            second.clearText()
        }
    }
    Title(
        stringResource(
            if (confirm) R.string.archive_passphrase_title_export else R.string.archive_passphrase_title_import
        )
    )
    if (confirm) Body(stringResource(R.string.archive_passphrase_body_export))
    Spacer(Modifier.height(Nook.spacing.sm))
    NookSecretTextField(
        first,
        stringResource(R.string.archive_passphrase),
        ArchiveCipher.MAX_PASSPHRASE_CHARS,
        Modifier.fillMaxWidth(),
        imeAction = if (confirm) ImeAction.Next else ImeAction.Done,
    )
    if (confirm) {
        Spacer(Modifier.height(Nook.spacing.sm))
        NookSecretTextField(
            second,
            stringResource(R.string.archive_passphrase_again),
            ArchiveCipher.MAX_PASSPHRASE_CHARS,
            Modifier.fillMaxWidth(),
        )
    }
    problem?.let {
        Spacer(Modifier.height(Nook.spacing.xs))
        Text(
            stringResource(it),
            style = Nook.type.caption,
            color = Nook.colors.danger,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
    Spacer(Modifier.height(Nook.spacing.md))
    NookPrimaryButton(
        stringResource(R.string.archive_continue),
        onClick = { problem = submit(first, second, confirm, onAccepted) },
        modifier = Modifier.fillMaxWidth(),
    )
    NookQuietButton(stringResource(R.string.archive_cancel), onClick = onCancel, modifier = Modifier.fillMaxWidth())
}

/** Checks the two fields; returns the problem to show, or null once [onAccepted] took the passphrase. */
private fun submit(
    first: TextFieldState,
    second: TextFieldState,
    confirm: Boolean,
    onAccepted: (CharSequence) -> Boolean,
): Int? {
    val text = first.text
    val problem = when {
        text.codePoints().count() < ArchiveCipher.MIN_PASSPHRASE_CHARS -> R.string.archive_passphrase_short
        confirm && text.toString() != second.text.toString() -> R.string.archive_passphrase_mismatch
        !onAccepted(text) -> R.string.archive_passphrase_short
        else -> null
    }
    if (problem == null) {
        first.clearText()
        second.clearText()
    }
    return problem
}

/** The read-only earlier history (ADR-082 item 7): pages of 100, newest first. */
@Composable
private fun EarlierHistoryScreen(viewModel: ArchiveViewModel, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    // Imported messages may carry their sender's capture protection; the whole view is protected rather than
    // tracking which rows are on screen (ADR-059, security re-review H-1).
    ProtectFromCapture()
    val messages = remember { mutableStateListOf<EarlierMessage>() }
    var more by remember { mutableStateOf(true) }
    var loading by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val load: () -> Unit = {
        if (!loading && more) {
            loading = true
            scope.launch {
                val page = viewModel.earlierPage(messages.lastOrNull(), EARLIER_PAGE).orEmpty()
                messages += page
                more = page.size == EARLIER_PAGE
                loading = false
            }
        }
    }
    LaunchedEffect(Unit) { load() }
    Box(Modifier.fillMaxSize().background(Nook.colors.background).safeDrawingPadding()) {
        LazyColumn(
            Modifier.fillMaxSize().padding(horizontal = Nook.spacing.md),
            reverseLayout = true,
            verticalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
        ) {
            item { Spacer(Modifier.height(Nook.spacing.md)) }
            items(messages, key = { it.id }) { Bubble(it) }
            item {
                Column(Modifier.fillMaxWidth().padding(vertical = Nook.spacing.md)) {
                    Text(
                        stringResource(R.string.earlier_title),
                        style = Nook.type.headline,
                        color = Nook.colors.textPrimary,
                        modifier = Modifier.semantics { heading() },
                    )
                    Body(
                        stringResource(
                            if (messages.isEmpty() && !more) R.string.earlier_empty else R.string.earlier_hint
                        )
                    )
                    if (more && messages.isNotEmpty()) {
                        NookQuietButton(stringResource(R.string.earlier_more), onClick = load, enabled = !loading)
                    }
                    NookQuietButton(stringResource(R.string.archive_back), onClick = onBack)
                }
            }
        }
    }
}

@Composable
private fun Bubble(message: EarlierMessage) {
    val text = message.body ?: stringResource(
        when (message.kind) {
            ArchiveKind.Photo -> R.string.earlier_photo
            ArchiveKind.Video -> R.string.earlier_video
            ArchiveKind.VoiceNote -> R.string.earlier_voice
            ArchiveKind.File -> R.string.earlier_file
            ArchiveKind.Sticker -> R.string.earlier_sticker
            ArchiveKind.Text -> R.string.earlier_file
        },
    )
    val time = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(message.createdAt))
    Box(
        Modifier.fillMaxWidth(),
        contentAlignment = if (message.outgoing) Alignment.CenterEnd else Alignment.CenterStart
    ) {
        Column(
            Modifier
                .widthIn(max = BUBBLE_MAX_WIDTH)
                .background(
                    if (message.outgoing) Nook.colors.bubbleMine else Nook.colors.bubblePartner,
                    Nook.shapes.card
                )
                .padding(horizontal = Nook.spacing.md, vertical = Nook.spacing.sm),
        ) {
            Text(text, style = Nook.type.body, color = Nook.colors.textPrimary)
            Text(
                if (message.edited) "$time · ${stringResource(R.string.earlier_edited)}" else time,
                style = Nook.type.caption,
                color = Nook.colors.textSecondary,
            )
        }
    }
}

@Composable
private fun Page(content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier
            .fillMaxSize()
            .background(Nook.colors.background)
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Nook.spacing.lg, vertical = Nook.spacing.xl),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(Modifier.widthIn(max = PAGE_MAX_WIDTH).fillMaxWidth(), content = content)
    }
}

@Composable
private fun Card(content: @Composable ColumnScope.() -> Unit) = Column(
    Modifier
        .fillMaxWidth()
        .background(Nook.colors.surface, Nook.shapes.card)
        .padding(Nook.spacing.md),
    content = content,
)

@Composable
private fun Title(text: String) = Text(
    text,
    style = Nook.type.title,
    color = Nook.colors.textPrimary,
    modifier = Modifier.semantics { heading() },
)

@Composable
private fun Body(text: String, live: Boolean = false) = Text(
    text,
    style = Nook.type.body,
    color = Nook.colors.textSecondary,
    modifier = if (live) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier,
)

/** The screen stays on while an archive is written or read, so the work is not cut by the screen turning off. */
@Composable
private fun KeepScreenOnWhile(on: Boolean) {
    val view = LocalView.current
    DisposableEffect(on) {
        view.keepScreenOn = on
        onDispose { view.keepScreenOn = false }
    }
}

/** A generic type: the file's content is opaque, and the name carries no partner name. */
private const val ARCHIVE_TYPE = "application/octet-stream"
private const val PERCENT = 100L
private const val EARLIER_PAGE = 100
private val PAGE_MAX_WIDTH = 480.dp
private val BUBBLE_MAX_WIDTH = 320.dp
