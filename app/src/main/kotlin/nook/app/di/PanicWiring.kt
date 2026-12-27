package nook.app.di

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import nook.core.stickers.ui.StickerCache
import nook.feature.call.CallCoordinator
import nook.feature.intimacy.IntimacySpace
import nook.feature.lock.BeforeStorageCloses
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

    /**
     * Intimacy Mode locks in the first stage (INTIMACY_MODE.md section 4: "panic lock locks the section first",
     * ADR-109 item 9): its keys close synchronously in the Cover stage, before the Media and Memory stages and before
     * the app lock hides content. Within the stage its order relative to the call's cover is not defined (a set).
     */
    @Provides
    @IntoSet
    fun lockIntimacy(space: IntimacySpace): PanicParticipant = participant(PanicStage.Cover, space::lockNow)

    /**
     * Every app lock that closes storage (Cover, the timeout, panic, an explicit lock, the end of a delivery hold)
     * gives Intimacy Mode its last write after content is hidden and before storage refuses writes: the section locks
     * and a running, proposed or partner-paused activity is paused for the partner (ADR-109 item 5). The app lock
     * waits for it at most BEFORE_CLOSE_MILLIS and closes storage regardless.
     */
    @Provides
    @IntoSet
    fun pauseIntimacyBeforeClose(space: IntimacySpace): BeforeStorageCloses =
        BeforeStorageCloses { space.pauseBeforeStorageCloses() }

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
