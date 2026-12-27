package nook.feature.call.notes

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import nook.core.common.result.Outcome
import nook.core.designsystem.component.NookDialog
import nook.core.designsystem.component.NookMessageField
import nook.core.designsystem.component.NookPrimaryButton
import nook.core.designsystem.component.NookQuietButton
import nook.core.designsystem.theme.Nook
import nook.core.storage.db.CallNoteLimits
import nook.feature.call.R

/** What the editor needs from the call screen's view model (ADR-114). */
interface CallNoteActions {
    /** Whether "Note" is offered now: a running Standard call only. */
    val notesAvailable: StateFlow<Boolean>

    /** The current call's note text ("" when none yet). */
    suspend fun openNote(): Outcome<String>

    /** Saves the note (deletes it for empty text). */
    suspend fun saveNote(text: String): Outcome<Unit>
}

/**
 * The call note editor (ADR-114): over a running Standard call, a private note for this call, kept on this phone and
 * never sent. Its window inherits the activity's secure flag. It closes by itself when the call stops offering notes
 * (it ends, or is made private). Save keeps the text; empty text deletes the note; Cancel keeps what was saved before.
 */
@Composable
fun CallNoteEditor(actions: CallNoteActions, onClose: () -> Unit) {
    val available by actions.notesAvailable.collectAsStateWithLifecycle()
    LaunchedEffect(available) { if (!available) onClose() }
    val state = rememberTextFieldState()
    var loaded by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    // The copy for what went wrong, or null: each reason has its own words (security review).
    var problem by remember { mutableStateOf<Int?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(actions) {
        when (val opened = actions.openNote()) {
            is Outcome.Success -> {
                state.setTextAndPlaceCursorAtEnd(opened.value)
                loaded = true
            }
            // Never saved over a note that could not be read: Save stays off.
            is Outcome.Failure -> problem = R.string.call_notepad_problem
        }
    }
    NookDialog(onDismissRequest = onClose, properties = DialogProperties(securePolicy = SecureFlagPolicy.Inherit)) {
        Column(
            Modifier
                .background(Nook.colors.surfaceRaised, Nook.shapes.card)
                .padding(Nook.spacing.lg),
            verticalArrangement = Arrangement.spacedBy(Nook.spacing.sm),
        ) {
            Text(
                text = stringResource(R.string.call_notepad_title),
                style = Nook.type.title,
                color = Nook.colors.textPrimary,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                text = stringResource(R.string.call_notepad_private),
                style = Nook.type.caption,
                color = Nook.colors.textSecondary,
            )
            NookMessageField(
                state = state,
                label = stringResource(R.string.call_notepad_hint),
                maxLength = CallNoteLimits.MAX_CHARS,
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                text = stringResource(R.string.call_notepad_count, state.text.length, CallNoteLimits.MAX_CHARS),
                style = Nook.type.caption,
                color = Nook.colors.textSecondary,
            )
            problem?.let { reason ->
                Text(
                    text = stringResource(reason),
                    style = Nook.type.caption,
                    color = Nook.colors.danger,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
            NookPrimaryButton(
                text = stringResource(R.string.call_notepad_save),
                enabled = loaded && !saving,
                onClick = {
                    val text = CallNoteText.normalise(state.text.toString())
                    when (CallNoteText.problem(text)) {
                        CallNoteProblem.TooLong -> problem = R.string.call_notepad_too_long
                        CallNoteProblem.Characters -> problem = R.string.call_notepad_characters
                        null -> {
                            saving = true
                            scope.launch {
                                val kept = actions.saveNote(text) is Outcome.Success
                                saving = false
                                if (kept) onClose() else problem = R.string.call_notepad_problem
                            }
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )
            NookQuietButton(
                text = stringResource(R.string.call_notepad_cancel),
                onClick = onClose,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
