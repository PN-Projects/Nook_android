package nook.core.stickers.builtin

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import nook.core.common.platform.DispatcherProvider
import nook.core.common.result.Outcome
import nook.core.stickers.StickerLibrary
import nook.core.stickers.convert.StickerConverter
import nook.core.stickers.edit.TextFont
import nook.core.stickers.render.StickerFonts
import nook.core.storage.db.PackOrigin
import nook.core.storage.db.StickerSource
import javax.inject.Inject
import javax.inject.Singleton

/** How far the starter packs are: not yet, installing (stickers done of all), or ready. */
sealed interface BuiltInState {
    data object Idle : BuiltInState

    data class Installing(val done: Int, val total: Int) : BuiltInState

    data object Ready : BuiltInState
}

/**
 * Puts the starter packs (FR-STK-10) into the library on this phone, once per [BuiltInCatalog.VERSION]: each
 * drawing goes through the same converter and the same vault as any sticker, so nothing about built-ins is a special
 * case after this. Idempotent and resumable: a sticker already saved or already in its pack is simply skipped, so a
 * lock or a crash part-way loses nothing. A pack the person deleted is not put back for the same version.
 *
 * Runs on its own scope (leaving the tray does not stop it); one run at a time; O(stickers x frames) once.
 */
@Singleton
class BuiltInPacks @Inject constructor(
    private val library: StickerLibrary,
    private val converter: StickerConverter,
    private val fonts: StickerFonts,
    dispatchers: DispatcherProvider,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.default)
    private var job: Job? = null
    private val stateFlow = MutableStateFlow<BuiltInState>(BuiltInState.Idle)
    val state: StateFlow<BuiltInState> = stateFlow.asStateFlow()

    /** Starts the install if this version is not on the phone yet and none is running. */
    @Synchronized
    fun ensure() {
        if (job?.isActive == true || stateFlow.value == BuiltInState.Ready) return
        job = scope.launch { install() }
    }

    private suspend fun install() {
        val installed = (library.builtInVersion() as? Outcome.Success)?.value
        if (installed == BuiltInCatalog.VERSION) {
            stateFlow.value = BuiltInState.Ready
            return
        }
        val packs = BuiltInCatalog.packs
        val total = packs.sumOf { it.stickers.size }
        var done = 0
        stateFlow.value = BuiltInState.Installing(done, total)
        val existing = (library.packs() as? Outcome.Success)?.value ?: return idle()
        for (pack in packs) {
            val id = existing.firstOrNull { it.origin == PackOrigin.BuiltIn && it.name == pack.name }?.id
                ?: (library.createPack(pack.name, PackOrigin.BuiltIn) as? Outcome.Success)?.value
                ?: return idle()
            for (sticker in pack.stickers) {
                if (!installOne(id, sticker)) return idle()
                stateFlow.value = BuiltInState.Installing(++done, total)
            }
        }
        if (library.markBuiltIn(BuiltInCatalog.VERSION) is Outcome.Success) {
            stateFlow.value = BuiltInState.Ready
        } else {
            idle()
        }
    }

    private suspend fun installOne(packId: String, sticker: BuiltInSticker): Boolean {
        val hand = fonts.typeface(TextFont.Hand)
        val sans = fonts.typeface(TextFont.Sans)
        val converted = converter.drawn(sticker.frames, sticker.frameMillis) { canvas, side, phase ->
            sticker.draw(Ink(canvas, side, hand, sans), phase)
        }
        // A drawing the converter cannot fit is left out (the set stays usable); storage trouble stops the run.
        val made = (converted as? Outcome.Success)?.value ?: return true
        val saved = library.save(made.bytes, StickerSource.BuiltIn, sticker.tags, sensitive = false, made.thumbnail)
        made.bytes.fill(0)
        val hash = (saved as? Outcome.Success)?.value?.hash ?: return false
        return library.addBuiltIn(packId, hash) is Outcome.Success
    }

    private fun idle() {
        // Locked or out of room: tried again the next time the tray opens.
        stateFlow.value = BuiltInState.Idle
    }
}
