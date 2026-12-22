package nook.feature.call

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import nook.core.common.result.Outcome
import nook.core.designsystem.component.NookQuietButton
import nook.core.designsystem.component.NookSecretTextField
import nook.core.designsystem.component.NookTextField
import nook.core.designsystem.theme.Nook
import nook.core.rtc.TurnServer
import nook.core.rtc.TurnUri
import java.text.DateFormat
import java.util.Date
import javax.inject.Inject

/** The Connection section's state. The TURN credential is never read back into the screen. */
data class ConnectionUi(
    val loaded: Boolean = false,
    val turnAddress: String = "",
    val turnUsername: String = "",
    val turnSaved: Boolean = false,
    val relayOnly: Boolean = false,
    val problem: TurnProblem? = null,
    val saveFailed: Boolean = false,
    val saved: Boolean = false,
)

@HiltViewModel
class ConnectionViewModel @Inject constructor(
    private val store: ConnectionSettingsStore,
    private val coordinator: CallCoordinator,
) : ViewModel() {
    private val state = MutableStateFlow(ConnectionUi())
    val ui: StateFlow<ConnectionUi> = state.asStateFlow()
    val diagnostics: StateFlow<CallDiagnostics> = coordinator.diagnostics

    init {
        viewModelScope.launch { reload() }
    }

    private suspend fun reload() {
        val settings = (store.load() as? Outcome.Success)?.value ?: ConnectionSettings()
        state.value = ConnectionUi(
            loaded = true,
            turnAddress = settings.turn?.uri?.toUrl().orEmpty(),
            turnUsername = settings.turn?.username.orEmpty(),
            turnSaved = settings.turn != null,
            relayOnly = settings.relayOnly,
        )
        coordinator.refreshDiagnostics()
    }

    fun saveTurn(address: String, username: String, credential: String) {
        viewModelScope.launch {
            when (val saved = store.saveTurn(address, username, credential)) {
                is Outcome.Failure -> state.value = state.value.copy(saveFailed = true, saved = false)
                is Outcome.Success -> if (saved.value != null) {
                    state.value = state.value.copy(problem = saved.value, saveFailed = false, saved = false)
                } else {
                    reload()
                    state.value = state.value.copy(saved = true)
                }
            }
        }
    }

    fun removeTurn() {
        viewModelScope.launch {
            store.clearTurn()
            reload()
        }
    }

    fun setRelayOnly(on: Boolean) {
        viewModelScope.launch {
            store.setRelayOnly(on)
            reload()
        }
    }

    fun refreshDiagnostics() {
        viewModelScope.launch { coordinator.refreshDiagnostics() }
    }
}

/**
 * Settings → Connection (UX_SPEC.md 3.8): an optional TURN server, relay-only mode and diagnostics. The copy states
 * exactly what relay-only hides and from whom (SECURITY_AND_THREAT_MODEL.md section 13: precise claims only).
 */
@Composable
fun ConnectionSection(viewModel: ConnectionViewModel) {
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    val diagnostics by viewModel.diagnostics.collectAsStateWithLifecycle()
    val address = remember { TextFieldState() }
    val username = remember { TextFieldState() }
    val credential = remember { TextFieldState() }
    LaunchedEffect(ui.loaded, ui.turnAddress, ui.turnUsername) {
        address.setTextAndPlaceCursorAtEnd(ui.turnAddress)
        username.setTextAndPlaceCursorAtEnd(ui.turnUsername)
        credential.clearText()
    }
    Card {
        Heading(stringResource(R.string.connection_section))
        Secondary(stringResource(R.string.connection_stun_note))
        Spacer(Modifier.height(Nook.spacing.md))
        Text(stringResource(R.string.connection_turn_title), style = Nook.type.label, color = Nook.colors.textPrimary)
        Spacer(Modifier.height(Nook.spacing.xs))
        NookTextField(address, stringResource(R.string.connection_turn_address), TurnUri.MAX_LENGTH)
        NookTextField(
            username,
            stringResource(R.string.connection_turn_username),
            TurnServer.MAX_FIELD_LENGTH,
            keyboardType = KeyboardType.Ascii,
        )
        NookSecretTextField(
            credential,
            stringResource(
                if (ui.turnSaved) R.string.connection_turn_credential_again else R.string.connection_turn_credential,
            ),
            TurnServer.MAX_FIELD_LENGTH,
        )
        Problem(ui)
        Spacer(Modifier.height(Nook.spacing.xs))
        Row(horizontalArrangement = Arrangement.spacedBy(Nook.spacing.sm)) {
            NookQuietButton(
                text = stringResource(R.string.connection_turn_save),
                onClick = {
                    viewModel.saveTurn(address.text.toString(), username.text.toString(), credential.text.toString())
                },
            )
            if (ui.turnSaved) {
                NookQuietButton(text = stringResource(R.string.connection_turn_remove), onClick = viewModel::removeTurn)
            }
        }
        Spacer(Modifier.height(Nook.spacing.md))
        RelayOnly(ui, viewModel::setRelayOnly)
        Spacer(Modifier.height(Nook.spacing.lg))
        Diagnostics(diagnostics, onRefresh = viewModel::refreshDiagnostics)
    }
}

@Composable
private fun Problem(ui: ConnectionUi) {
    val text = when {
        ui.problem == TurnProblem.Address -> stringResource(R.string.connection_turn_bad_address)
        ui.problem == TurnProblem.Insecure -> stringResource(R.string.connection_turn_insecure)
        ui.problem == TurnProblem.Username -> stringResource(R.string.connection_turn_bad_username)
        ui.problem == TurnProblem.Credential -> stringResource(R.string.connection_turn_bad_credential)
        ui.saveFailed -> stringResource(R.string.connection_turn_save_failed)
        ui.saved -> stringResource(R.string.connection_turn_saved)
        else -> return
    }
    Spacer(Modifier.height(Nook.spacing.xs))
    Text(
        text = text,
        style = Nook.type.caption,
        color = if (ui.saved && ui.problem == null) Nook.colors.success else Nook.colors.warning,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
}

@Composable
private fun RelayOnly(ui: ConnectionUi, onChange: (Boolean) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .toggleable(value = ui.relayOnly, enabled = ui.turnSaved, role = Role.Switch, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Nook.spacing.sm),
    ) {
        Text(
            text = stringResource(R.string.connection_relay_only),
            style = Nook.type.body,
            color = Nook.colors.textPrimary,
            modifier = Modifier.weight(1f),
        )
        // The row is the toggle (one focus stop for TalkBack); the switch only shows the value.
        Switch(checked = ui.relayOnly, onCheckedChange = null, enabled = ui.turnSaved)
    }
    Secondary(
        stringResource(if (ui.turnSaved) R.string.connection_relay_only_note else R.string.connection_relay_needs_turn),
    )
}

@Composable
private fun Diagnostics(diagnostics: CallDiagnostics, onRefresh: () -> Unit) {
    Text(stringResource(R.string.connection_diagnostics), style = Nook.type.label, color = Nook.colors.textPrimary)
    Spacer(Modifier.height(Nook.spacing.xs))
    Secondary(
        stringResource(
            if (diagnostics.listening) R.string.connection_listening_on else R.string.connection_listening_off,
        ),
    )
    Secondary(
        stringResource(R.string.connection_brokers, diagnostics.brokersConnected, diagnostics.brokersTotal),
    )
    val stats = diagnostics.signaling
    Secondary(
        stringResource(R.string.connection_signals, stats.accepted, stats.rejected.values.sum(), stats.securityEvents),
    )
    val format = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT) }
    diagnostics.recentCalls.take(RECENT_SHOWN).forEach { call ->
        val minutes = (call.durationMillis ?: 0L) / MILLIS_PER_MINUTE
        Secondary(
            stringResource(
                R.string.connection_call_row,
                format.format(Date(call.startedAtMillis)),
                minutes,
                call.path.orEmpty(),
                call.endCode ?: 0,
            ),
        )
    }
    Spacer(Modifier.height(Nook.spacing.xs))
    NookQuietButton(text = stringResource(R.string.connection_refresh), onClick = onRefresh)
}

@Composable
private fun Card(content: @Composable () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .background(Nook.colors.surface, Nook.shapes.card)
            .padding(Nook.spacing.md),
    ) { content() }
}

@Composable
private fun Heading(text: String) {
    Text(
        text = text,
        style = Nook.type.title,
        color = Nook.colors.textPrimary,
        modifier = Modifier.semantics { heading() },
    )
    Spacer(Modifier.height(Nook.spacing.xs))
}

@Composable
private fun Secondary(text: String) {
    Text(text, style = Nook.type.caption, color = Nook.colors.textSecondary)
}

private const val RECENT_SHOWN = 5
private const val MILLIS_PER_MINUTE = 60_000L
