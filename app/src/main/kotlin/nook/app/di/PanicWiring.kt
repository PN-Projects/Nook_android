package nook.app.di

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import nook.core.stickers.ui.StickerCache
import nook.feature.call.CallCoordinator
import nook.feature.lock.PanicParticipant
import nook.feature.lock.PanicStage
import nook.feature.watch.WatchCoordinator

/**
 * What a panic lock does in the other features (ADR-098 item 2). feature:lock never imports them, so the app joins
 * them here. Each step is idempotent and fast; the panic catches a failing one and locks anyway.
 */
@Module
@InstallIn(SingletonComponent::class)
object PanicWiring {
    /** First: a running call's camera goes black and its microphone mutes, as the call's own Cover does (FR-CALL-4). */
    @Provides
    @IntoSet
    fun coverCall(calls: CallCoordinator): PanicParticipant = participant(PanicStage.Cover) { calls.setCovered(true) }

    /** A film pauses (for both phones, as any pause does). Recordings stop when the lock hides content. */
    @Provides
    @IntoSet
    fun pauseFilm(watch: WatchCoordinator): PanicParticipant = participant(PanicStage.Media, watch::pauseForPanic)

    /**
     * Decrypted stickers leave memory. Not wiped in place here: an animation may still draw from them for the frame
     * before the lock hides it; the lock's own clear wipes them a moment later.
     */
    @Provides
    @IntoSet
    fun dropStickers(stickers: StickerCache): PanicParticipant = participant(PanicStage.Memory) { stickers.clear() }

    private fun participant(stage: PanicStage, action: () -> Unit): PanicParticipant = object : PanicParticipant {
        override val stage = stage

        override fun onPanic() = action()
    }
}
