package nook.feature.stickers

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import nook.core.common.result.Outcome
import nook.core.stickers.StickerHash
import nook.core.stickers.StickerLibrary
import nook.core.stickers.builtin.BuiltInPacks
import nook.core.stickers.builtin.BuiltInState
import nook.core.stickers.ui.StickerCache
import nook.core.storage.db.PackRow
import nook.core.storage.db.StickerRow
import javax.inject.Inject

/** A tab of the tray: the two automatic rows, then each pack (FR-STK-5). */
sealed interface TrayTab {
    data object Recents : TrayTab

    data object Favorites : TrayTab

    data class Pack(val id: String) : TrayTab
}

/**
 * The sticker tray's state (FR-STK-5, FR-STK-9): lists come from the library, page-bounded (at most 60 per row, a
 * pack's at most 120), and refresh when the library changes. Locked packs, and every sticker only they hold, stay
 * out of every list and of search until [unlock]; [relock] forgets the unlock and empties the decrypted cache.
 */
@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
@HiltViewModel
class StickerTrayViewModel @Inject constructor(
    private val library: StickerLibrary,
    val cache: StickerCache,
    builtIns: BuiltInPacks,
) : ViewModel() {
    private val tabState = MutableStateFlow<TrayTab>(TrayTab.Recents)
    val tab: StateFlow<TrayTab> = tabState.asStateFlow()
    private val queryState = MutableStateFlow("")
    val query: StateFlow<String> = queryState.asStateFlow()

    val unlocked: StateFlow<Boolean> = library.unlocked
    val builtIn: StateFlow<BuiltInState> = builtIns.state

    val packs: StateFlow<List<PackRow>> = combine(library.changes, library.unlocked) { _, _ -> Unit }
        .mapLatest { (library.packs() as? Outcome.Success)?.value.orEmpty() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_MILLIS), emptyList())

    val stickers: StateFlow<List<StickerRow>> =
        combine(
            tabState,
            queryState.debounce(SEARCH_DEBOUNCE_MILLIS),
            library.changes,
            library.unlocked
        ) { tab, q, _, _ ->
            tab to q.trim()
        }.mapLatest { (tab, q) -> load(tab, q) }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_MILLIS), emptyList())

    init {
        builtIns.ensure()
    }

    fun select(tab: TrayTab) {
        tabState.value = tab
    }

    fun search(query: String) {
        queryState.value = query.take(MAX_QUERY)
    }

    /** Call only after the person authenticated (the screen asks first, FR-STK-9). */
    fun unlock() = library.unlock()

    fun relock() {
        library.relock()
        cache.clear()
        if (tabState.value is TrayTab.Pack && packs.value.none { it.id == (tabState.value as TrayTab.Pack).id }) {
            tabState.value = TrayTab.Recents
        }
    }

    fun setFavorite(hash: StickerHash, favorite: Boolean) {
        viewModelScope.launch { library.setFavorite(hash, favorite) }
    }

    fun removeFromPack(packId: String, hash: StickerHash) {
        viewModelScope.launch { library.removeFromPack(packId, hash) }
    }

    private suspend fun load(tab: TrayTab, query: String): List<StickerRow> {
        val result = when {
            query.isNotEmpty() -> library.search(query)
            tab == TrayTab.Recents -> library.recents()
            tab == TrayTab.Favorites -> library.favorites()
            tab is TrayTab.Pack -> library.members(tab.id)
            else -> return emptyList()
        }
        return (result as? Outcome.Success)?.value.orEmpty()
    }

    private companion object {
        const val STOP_MILLIS = 5_000L
        const val SEARCH_DEBOUNCE_MILLIS = 150L
        const val MAX_QUERY = 32
    }
}
