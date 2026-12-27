package nook.feature.vault

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nook.core.common.error.ErrorCode
import nook.core.common.platform.DispatcherProvider
import nook.core.common.result.Outcome
import nook.core.media.VaultCursor
import nook.core.media.VaultEntry
import nook.core.media.VaultKind
import nook.core.media.VaultLibrary
import nook.core.media.VaultMedia
import java.io.IOException
import java.io.OutputStream
import javax.inject.Inject

/** Which items the grid shows: one kind, and sent, received or both. */
data class VaultFilter(val kind: VaultKind = VaultKind.Photos, val mine: Boolean? = null)

/** The grid as loaded so far; at most [VaultViewModel.MAX_LOADED] entries are held. */
class VaultGrid(val entries: List<VaultEntry> = emptyList(), val more: Boolean = false, val loading: Boolean = true)

/** The vault screen (UX_SPEC.md 3.7): browse, open, crypto-shred, export. */
@HiltViewModel
class VaultViewModel @Inject constructor(
    private val library: VaultLibrary,
    /** Decrypts vault files for the viewer, in memory only (FR-MEDIA-4). */
    val media: VaultMedia,
    private val dispatchers: DispatcherProvider,
) : ViewModel() {
    private val filterState = MutableStateFlow(VaultFilter())
    private val gridState = MutableStateFlow(VaultGrid())
    private val selectedState = MutableStateFlow<Set<String>>(emptySet())
    private val exportState = MutableStateFlow(false)
    private val problemState = MutableStateFlow<ErrorCode?>(null)
    private var next: VaultCursor? = VaultCursor.FIRST
    private var loadJob: Job? = null

    val filter: StateFlow<VaultFilter> = filterState.asStateFlow()
    val grid: StateFlow<VaultGrid> = gridState.asStateFlow()

    /** Attachment ids picked for a bulk delete (long press). */
    val selected: StateFlow<Set<String>> = selectedState.asStateFlow()
    val exportAllowed: StateFlow<Boolean> = exportState.asStateFlow()
    val problem: StateFlow<ErrorCode?> = problemState.asStateFlow()

    init {
        reload()
        viewModelScope.launch { exportState.value = library.exportAllowed() }
    }

    fun setFilter(filter: VaultFilter) {
        if (filter == filterState.value) return
        filterState.value = filter
        selectedState.value = emptySet()
        reload()
    }

    /** The grid's end came into view: the next page, unless one is loading or the cap is reached. */
    fun loadMore() {
        val from = next ?: return
        if (loadJob?.isActive == true || gridState.value.entries.size >= MAX_LOADED) return
        val filter = filterState.value
        loadJob = viewModelScope.launch {
            gridState.update { VaultGrid(it.entries, it.more, loading = true) }
            when (val page = library.page(filter.kind, filter.mine, from, PAGE)) {
                is Outcome.Failure -> {
                    problemState.value = page.error.code
                    gridState.update { VaultGrid(it.entries, more = false, loading = false) }
                }
                is Outcome.Success -> {
                    next = page.value.next
                    gridState.update {
                        val entries = (it.entries + page.value.entries).take(MAX_LOADED)
                        VaultGrid(entries, more = next != null && entries.size < MAX_LOADED, loading = false)
                    }
                }
            }
        }
    }

    fun toggleSelected(entry: VaultEntry) {
        val id = entry.ref.attachmentId
        selectedState.update { if (id in it) it - id else it + id }
    }

    fun clearSelection() {
        selectedState.value = emptySet()
    }

    /** Crypto-shreds the selected items one by one; the first failure is shown and the rest still go. */
    fun deleteSelected() {
        val ids = selectedState.value
        val doomed = gridState.value.entries.filter { it.ref.attachmentId in ids }
        selectedState.value = emptySet()
        deleteAll(doomed)
    }

    fun delete(entry: VaultEntry) = deleteAll(listOf(entry))

    private fun deleteAll(entries: List<VaultEntry>) {
        if (entries.isEmpty()) return
        viewModelScope.launch {
            val gone = HashSet<String>()
            for (entry in entries) {
                when (val deleted = library.delete(entry)) {
                    is Outcome.Success -> gone += entry.ref.attachmentId
                    is Outcome.Failure -> if (problemState.value == null) problemState.value = deleted.error.code
                }
            }
            gridState.update { grid ->
                VaultGrid(grid.entries.filterNot { it.ref.attachmentId in gone }, grid.more, grid.loading)
            }
        }
    }

    fun setExportAllowed(allowed: Boolean) {
        viewModelScope.launch {
            if (library.setExportAllowed(allowed) is Outcome.Success) exportState.value = allowed
        }
    }

    /**
     * Writes [entry] to the document the person created (after the warning and re-authentication). [open] gives
     * the target stream; [onFailed] removes a half-written document. True on success.
     */
    suspend fun export(entry: VaultEntry, open: () -> OutputStream?, onFailed: () -> Unit): Boolean {
        if (!exportState.value) return false
        val written = withContext(dispatchers.io) {
            try {
                // Everything but plain files leaves only in a format the stripper knows (security re-review L7).
                val strict = entry.kind != VaultKind.Files
                open()?.use { media.export(entry.ref, it, entry.byteSize, media = strict) }
            } catch (_: IOException) {
                null
            } catch (_: SecurityException) {
                null
            }
        }
        if (written !is Outcome.Success) {
            withContext(dispatchers.io) { onFailed() }
            problemState.value = (written as? Outcome.Failure)?.error?.code ?: ErrorCode.STORAGE_IO
            return false
        }
        library.markExported(entry)
        reload()
        return true
    }

    fun dismissProblem() {
        problemState.value = null
    }

    /** "Try again" after a failed load (ADR-122): the problem clears and the grid loads from the start. */
    fun retry() {
        problemState.value = null
        reload()
    }

    private fun reload() {
        loadJob?.cancel()
        loadJob = null
        next = VaultCursor.FIRST
        gridState.value = VaultGrid()
        loadMore()
    }

    companion object {
        const val PAGE = 60

        /** Entries held at once; the grid says when more exist than are loaded. */
        const val MAX_LOADED = 2_000
    }
}
