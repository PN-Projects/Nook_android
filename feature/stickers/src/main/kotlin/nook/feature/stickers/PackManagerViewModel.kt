package nook.feature.stickers

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import nook.core.common.result.Outcome
import nook.core.stickers.StickerHash
import nook.core.stickers.StickerLibrary
import nook.core.stickers.StickerUsage
import nook.core.stickers.ui.StickerCache
import nook.core.storage.db.PackRow
import nook.core.storage.db.StickerRow
import javax.inject.Inject

/**
 * Pack management (FR-STK-6): create, rename, cover, reorder, lock, move and copy (multi-select), merge, duplicate,
 * and delete with ten seconds of undo. Every action is one library call; lists reload from the library's change
 * signal, so the screen never holds a stale copy it could write back.
 */
// One function per action on the pack screen (FR-STK-6 lists them); each is a single library call.
@Suppress("TooManyFunctions")
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class PackManagerViewModel @Inject constructor(
    private val library: StickerLibrary,
    val cache: StickerCache,
) : ViewModel() {
    private val openState = MutableStateFlow<String?>(null)
    val open: StateFlow<String?> = openState.asStateFlow()
    private val selectionState = MutableStateFlow<Set<StickerHash>>(emptySet())
    val selection: StateFlow<Set<StickerHash>> = selectionState.asStateFlow()
    private val deletedState = MutableStateFlow<String?>(null)
    val deleted: StateFlow<String?> = deletedState.asStateFlow()
    private val failedState = MutableStateFlow(false)
    val failed: StateFlow<Boolean> = failedState.asStateFlow()

    val unlocked: StateFlow<Boolean> = library.unlocked

    val packs: StateFlow<List<PackRow>> = combine(library.changes, library.unlocked) { _, _ -> Unit }
        .mapLatest { (library.packs() as? Outcome.Success)?.value.orEmpty() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_MILLIS), emptyList())

    val members: StateFlow<List<StickerRow>> = combine(openState, library.changes, library.unlocked) { id, _, _ -> id }
        .mapLatest { id -> id?.let { (library.members(it) as? Outcome.Success)?.value }.orEmpty() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_MILLIS), emptyList())

    val usage: StateFlow<StickerUsage?> = library.changes
        .mapLatest { (library.usage() as? Outcome.Success)?.value }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_MILLIS), null)

    fun openPack(id: String?) {
        openState.value = id
        selectionState.value = emptySet()
    }

    fun toggle(hash: StickerHash) {
        selectionState.value = selectionState.value.let { if (hash in it) it - hash else it + hash }
    }

    fun create(name: String) = run { library.createPack(name) }

    fun rename(id: String, name: String) = run { library.renamePack(id, name) }

    fun setLocked(id: String, locked: Boolean) = run { library.setLocked(id, locked) }

    /** One place up or down among the packs ([delta] is -1 or 1). */
    fun move(id: String, delta: Int) {
        val list = packs.value
        val index = list.indexOfFirst { it.id == id }
        val target = index + delta
        if (index < 0 || target !in list.indices) return
        val (before, after) = if (delta < 0) {
            list.getOrNull(target - 1)?.id to list[target].id
        } else {
            list[target].id to list.getOrNull(target + 1)?.id
        }
        run { library.movePack(id, before, after) }
    }

    fun duplicate(id: String, name: String) = run { library.duplicatePack(id, name) }

    fun merge(sourceId: String, targetId: String) {
        run { library.mergePacks(sourceId, targetId) }
        openState.value = targetId
    }

    fun delete(id: String) {
        library.deletePackLater(id)
        deletedState.value = id
        if (openState.value == id) openState.value = null
    }

    fun undoDelete() {
        deletedState.value?.let(library::undoDelete)
        deletedState.value = null
    }

    fun forgetDeleted() {
        deletedState.value = null
    }

    fun setCover(id: String, hash: StickerHash) = run { library.setCover(id, hash) }

    /** The selected sticker one place earlier or later in its pack. */
    fun moveSticker(id: String, hash: StickerHash, delta: Int) {
        val list = members.value.map { StickerHash(it.hash) }
        val index = list.indexOf(hash)
        val target = index + delta
        if (index < 0 || target !in list.indices) return
        val (before, after) = if (delta < 0) {
            list.getOrNull(target - 1) to list[target]
        } else {
            list[target] to list.getOrNull(target + 1)
        }
        run { library.moveInPack(id, hash, before, after) }
    }

    fun removeSelected(id: String) = selected { hashes -> hashes.forEach { library.removeFromPack(id, it) } }

    fun copySelected(targetId: String) = selected { library.copyToPack(targetId, it) }

    fun moveSelected(sourceId: String, targetId: String) = selected { library.moveToPack(sourceId, targetId, it) }

    /** Crypto-shreds the selected stickers from every pack (STICKERS.md section 5 rule 8). */
    fun deleteSelected() = selected { hashes -> hashes.forEach { library.delete(it) } }

    fun unlock() = library.unlock()

    /** Leaving the app forgets the unlock and empties the decrypted cache. */
    fun relock() {
        library.relock()
        cache.clear()
    }

    fun dismissFailure() {
        failedState.value = false
    }

    private fun selected(block: suspend (List<StickerHash>) -> Any) {
        val hashes = selectionState.value.toList()
        if (hashes.isEmpty()) return
        selectionState.value = emptySet()
        viewModelScope.launch { block(hashes) }
    }

    private fun run(block: suspend () -> Outcome<*>) {
        viewModelScope.launch { if (block() is Outcome.Failure) failedState.value = true }
    }

    private companion object {
        const val STOP_MILLIS = 5_000L
    }
}
