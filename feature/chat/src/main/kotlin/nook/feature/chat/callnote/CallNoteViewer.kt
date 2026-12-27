package nook.feature.chat.callnote

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import nook.core.common.error.ErrorCode
import nook.core.common.platform.DispatcherProvider
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.designsystem.component.NookConfirmDialog
import nook.core.designsystem.component.NookDangerButton
import nook.core.designsystem.component.NookDialog
import nook.core.designsystem.component.NookQuietButton
import nook.core.designsystem.theme.Nook
import nook.core.storage.StorageSession
import nook.feature.chat.R
import java.text.DateFormat
import java.util.Date
import javax.inject.Inject

/** A call note as the chat shows it (ADR-114): its text and when it was last written. Never in string conversion. */
class CallNoteView(val body: String, val updatedAt: Long) {
    override fun toString(): String = "CallNoteView(redacted)"
}

/**
 * Where the chat reads call notes (ADR-114): the encrypted database, this phone only. Reads follow
 * StorageSession.contentShown, so nothing is read behind the lock screen; a delete fails with STORAGE_LOCKED there.
 */
interface CallNoteReader {
    /** The note behind chat line [lineId], live; null when there is none or content does not show. */
    fun note(lineId: String): Flow<CallNoteView?>

    /** Removes the line and its note together (by cascade, in one transaction). */
    suspend fun delete(lineId: String): Outcome<Unit>
}

/** [CallNoteReader] over the SQLCipher database: one Room transaction per write, on the IO dispatcher. */
@OptIn(ExperimentalCoroutinesApi::class)
class RoomCallNoteReader(
    private val session: StorageSession,
    private val dispatchers: DispatcherProvider,
) : CallNoteReader {
    override fun note(lineId: String): Flow<CallNoteView?> = session.contentShown.flatMapLatest { shown ->
        if (!shown) {
            flowOf(null)
        } else {
            flow {
                when (val dao = session.withStorage { it.database.callNoteDao() }) {
                    is Outcome.Failure -> emit(null)
                    is Outcome.Success -> emitAll(
                        dao.value.byLine(lineId).map { row -> row?.let { CallNoteView(it.body, it.updatedAt) } },
                    )
                }
            }.catch { emit(null) } // The database closed under the query (a lock): nothing until unlock.
        }
    }

    override suspend fun delete(lineId: String): Outcome<Unit> =
        withTimeoutOrNull(WRITE_TIMEOUT_MILLIS) {
            session.withStorage { storage ->
                withContext(dispatchers.io) {
                    val database = storage.database
                    database.runInTransaction<Unit> {
                        val dao = database.callNoteDao()
                        dao.deleteLine(lineId)
                        // A note whose line was not a call-note line (never expected) still goes.
                        dao.deleteByLine(lineId)
                    }
                }
            }
        } ?: failure(ErrorCode.STORAGE_IO)

    private companion object {
        const val WRITE_TIMEOUT_MILLIS = 10_000L
    }
}

/** The open call note's state for the chat (ADR-114). */
@HiltViewModel
class CallNoteViewModel @Inject constructor(private val reader: CallNoteReader) : ViewModel() {
    private val failed = MutableStateFlow(false)

    /** A delete that failed (for example, Nook locked meanwhile); cleared when the dialog closes. */
    val problem: StateFlow<Boolean> = failed.asStateFlow()

    fun note(lineId: String): Flow<CallNoteView?> = reader.note(lineId)

    fun delete(lineId: String, onDone: () -> Unit) {
        viewModelScope.launch {
            when (reader.delete(lineId)) {
                is Outcome.Success -> onDone()
                is Outcome.Failure -> failed.value = true
            }
        }
    }

    fun clearProblem() {
        failed.value = false
    }
}

/** Opens the note of a "Call note" line (ADR-114); null where the chat offers no viewer. */
val LocalCallNoteOpener = staticCompositionLocalOf<((String) -> Unit)?> { null }

/**
 * The call note behind a chat line (ADR-114): its text, when it was written, "Only on this phone. Never sent.",
 * Delete (with a confirmation) and Close. The dialog's window inherits the activity's secure flag. A note that is gone
 * (deleted, pruned, or Nook locked) closes the dialog. Nothing shows while [lineId] is null.
 */
@Composable
fun CallNoteDialog(lineId: String?, viewModel: CallNoteViewModel, onClose: () -> Unit) {
    if (lineId != null) OpenCallNote(lineId, viewModel, onClose)
}

@Composable
private fun OpenCallNote(lineId: String, viewModel: CallNoteViewModel, onClose: () -> Unit) {
    val flow = remember(lineId) { viewModel.note(lineId) }
    val note by flow.collectAsStateWithLifecycle(initialValue = LOADING)
    val problem by viewModel.problem.collectAsStateWithLifecycle()
    var confirming by rememberSaveable(lineId) { mutableStateOf(false) }
    val close = {
        viewModel.clearProblem()
        onClose()
    }
    val shown = note
    // Gone (deleted, pruned, or Nook locked): the dialog closes, outside composition.
    LaunchedEffect(shown == null) { if (shown == null) close() }
    if (shown == null) return
    NookDialog(onDismissRequest = close, properties = DialogProperties(securePolicy = SecureFlagPolicy.Inherit)) {
        Column(
            Modifier
                .background(Nook.colors.surfaceRaised, Nook.shapes.card)
                .padding(Nook.spacing.lg),
            verticalArrangement = Arrangement.spacedBy(Nook.spacing.sm),
        ) {
            Text(
                text = stringResource(R.string.call_note_title),
                style = Nook.type.title,
                color = Nook.colors.textPrimary,
                modifier = Modifier.semantics { heading() },
            )
            if (shown !== LOADING) {
                val written = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
                    .format(Date(shown.updatedAt))
                Text(
                    text = written,
                    style = Nook.type.caption,
                    color = Nook.colors.textSecondary,
                )
                Text(
                    text = shown.body,
                    style = Nook.type.body,
                    color = Nook.colors.textPrimary,
                    modifier = Modifier.heightIn(max = NOTE_MAX_HEIGHT).verticalScroll(rememberScrollState()),
                )
            }
            Text(
                text = stringResource(R.string.call_note_private),
                style = Nook.type.caption,
                color = Nook.colors.textSecondary,
            )
            if (problem) {
                Text(
                    text = stringResource(R.string.call_note_delete_failed),
                    style = Nook.type.caption,
                    color = Nook.colors.danger,
                )
            }
            NookDangerButton(
                text = stringResource(R.string.call_note_delete),
                onClick = { confirming = true },
                modifier = Modifier.fillMaxWidth(),
                enabled = shown !== LOADING,
            )
            NookQuietButton(
                text = stringResource(R.string.call_note_close),
                onClick = close,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
    if (confirming) {
        NookConfirmDialog(
            title = stringResource(R.string.call_note_delete_title),
            body = stringResource(R.string.call_note_delete_body),
            confirmText = stringResource(R.string.call_note_delete),
            dismissText = stringResource(R.string.call_note_keep),
            onConfirm = {
                confirming = false
                viewModel.delete(lineId, onDone = close)
            },
            onDismiss = { confirming = false },
            danger = true,
        )
    }
}

/** Shown while the note is being read: never null, so the dialog does not close before the first read. */
private val LOADING = CallNoteView("", 0)

private val NOTE_MAX_HEIGHT = 320.dp
