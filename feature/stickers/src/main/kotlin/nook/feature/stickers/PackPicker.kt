package nook.feature.stickers

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import nook.core.common.result.Outcome
import nook.core.designsystem.component.NookConfirmDialog
import nook.core.designsystem.component.NookDialog
import nook.core.designsystem.component.NookPrimaryButton
import nook.core.designsystem.component.NookQuietButton
import nook.core.designsystem.component.NookTextField
import nook.core.designsystem.theme.Nook
import nook.core.stickers.AddResult
import nook.core.stickers.StickerHash
import nook.core.stickers.StickerLibrary
import nook.core.stickers.StickerLimits
import nook.core.storage.db.PackOrigin
import nook.core.storage.db.PackRow
import javax.inject.Inject

/** What saving into a pack did, for the picker's message. */
sealed interface PickResult {
    data object Saved : PickResult

    data object AlreadyInPack : PickResult

    data object PackFull : PickResult

    data object ReadOnly : PickResult

    data object Failed : PickResult

    /** A sensitive sticker into a pack that is not locked: asked first (STICKERS.md section 5 rule 2). */
    data class Confirm(val packId: String) : PickResult
}

/** Save to pack (FR-STK-4, FR-STK-7): the person's own packs, the last used one preselected, or a new one. */
@HiltViewModel
class PackPickerViewModel @Inject constructor(private val library: StickerLibrary) : ViewModel() {
    private val packsState = MutableStateFlow<List<PackRow>>(emptyList())
    val packs: StateFlow<List<PackRow>> = packsState.asStateFlow()
    private val chosenState = MutableStateFlow<String?>(null)
    val chosen: StateFlow<String?> = chosenState.asStateFlow()
    private val resultState = MutableStateFlow<PickResult?>(null)
    val result: StateFlow<PickResult?> = resultState.asStateFlow()

    fun open() {
        resultState.value = null
        viewModelScope.launch {
            val own = (library.packs() as? Outcome.Success)?.value.orEmpty().filter { it.origin != PackOrigin.BuiltIn }
            packsState.value = own
            val last = (library.lastUsedPack() as? Outcome.Success)?.value
            chosenState.value = own.firstOrNull { it.id == last }?.id ?: own.firstOrNull()?.id
        }
    }

    fun choose(packId: String) {
        chosenState.value = packId
    }

    fun save(hash: StickerHash, confirmed: Boolean = false) {
        val packId = chosenState.value ?: return
        viewModelScope.launch { resultState.value = add(packId, hash, confirmed) }
    }

    fun createAndSave(hash: StickerHash, name: String) {
        viewModelScope.launch {
            when (val created = library.createPack(name)) {
                is Outcome.Failure -> resultState.value = PickResult.Failed
                is Outcome.Success -> {
                    chosenState.value = created.value
                    resultState.value = add(created.value, hash, confirmed = false)
                }
            }
        }
    }

    fun dismissResult() {
        resultState.value = null
    }

    private suspend fun add(packId: String, hash: StickerHash, confirmed: Boolean): PickResult =
        when (val added = library.addToPack(packId, hash, confirmed)) {
            is Outcome.Failure -> PickResult.Failed
            is Outcome.Success -> when (added.value) {
                AddResult.Added -> PickResult.Saved.also { library.rememberPack(packId) }
                AddResult.AlreadyInPack -> PickResult.AlreadyInPack
                AddResult.PackFull -> PickResult.PackFull
                AddResult.ReadOnly -> PickResult.ReadOnly
                AddResult.NeedsConfirmation -> PickResult.Confirm(packId)
            }
        }
}

/** The picker as a dialog over the host screen, inheriting its capture protection. */
@Composable
fun PackPicker(viewModel: PackPickerViewModel, hash: StickerHash, onDone: () -> Unit) {
    LaunchedEffect(hash) { viewModel.open() }
    val packs by viewModel.packs.collectAsStateWithLifecycle()
    val chosen by viewModel.chosen.collectAsStateWithLifecycle()
    val result by viewModel.result.collectAsStateWithLifecycle()
    var creating by remember { mutableStateOf(false) }
    val name = rememberTextFieldState()
    // "Saved" stays a moment so the person sees where the sticker went, then the picker closes.
    LaunchedEffect(result) {
        if (result == PickResult.Saved) {
            delay(SAVED_PAUSE_MILLIS)
            onDone()
        }
    }
    NookDialog(
        onDismissRequest = onDone,
        properties = DialogProperties(usePlatformDefaultWidth = false, securePolicy = SecureFlagPolicy.Inherit),
    ) {
        Box(Modifier.fillMaxSize().padding(Nook.spacing.md), contentAlignment = Alignment.Center) {
            Column(
                Modifier.fillMaxWidth().background(
                    Nook.colors.surfaceRaised,
                    Nook.shapes.card
                ).padding(Nook.spacing.md),
                verticalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
            ) {
                Text(
                    stringResource(R.string.stickers_save_to_pack),
                    style = Nook.type.title,
                    color = Nook.colors.textPrimary
                )
                NookQuietButton(stringResource(R.string.stickers_new_pack), { creating = !creating })
                if (creating) {
                    NookTextField(name, stringResource(R.string.stickers_pack_name), StickerLimits.MAX_PACK_NAME_CHARS)
                }
                LazyColumn(Modifier.heightIn(max = LIST_HEIGHT)) {
                    items(packs, key = { it.id }) { pack ->
                        Row(
                            Modifier.fillMaxWidth().clickable { viewModel.choose(pack.id) },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(
                                selected = !creating && chosen == pack.id,
                                onClick = { viewModel.choose(pack.id) }
                            )
                            Text(pack.name, style = Nook.type.body, color = Nook.colors.textPrimary)
                        }
                    }
                }
                resultMessage(result)?.let {
                    val color = if (result == PickResult.Saved) Nook.colors.textSecondary else Nook.colors.warning
                    Text(stringResource(it), style = Nook.type.caption, color = color)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
                    NookPrimaryButton(stringResource(R.string.stickers_save), {
                        val typed = name.text.toString().trim()
                        if (creating && typed.isNotEmpty()) {
                            viewModel.createAndSave(hash, typed)
                        } else {
                            viewModel.save(hash)
                        }
                    })
                    NookQuietButton(stringResource(R.string.stickers_cancel), onDone)
                }
            }
        }
    }
    (result as? PickResult.Confirm)?.let {
        NookConfirmDialog(
            title = stringResource(R.string.stickers_sensitive_confirm_title),
            body = stringResource(R.string.stickers_sensitive_confirm),
            confirmText = stringResource(R.string.stickers_put_anyway),
            dismissText = stringResource(R.string.stickers_cancel),
            onConfirm = { viewModel.save(hash, confirmed = true) },
            onDismiss = viewModel::dismissResult,
        )
    }
}

private fun resultMessage(result: PickResult?): Int? = when (result) {
    PickResult.AlreadyInPack -> R.string.stickers_already_in_pack
    PickResult.PackFull -> R.string.stickers_pack_full
    PickResult.ReadOnly -> R.string.stickers_read_only
    PickResult.Failed -> R.string.stickers_failed
    PickResult.Saved -> R.string.stickers_saved
    else -> null
}

private val LIST_HEIGHT = 280.dp
private const val SAVED_PAUSE_MILLIS = 1200L
