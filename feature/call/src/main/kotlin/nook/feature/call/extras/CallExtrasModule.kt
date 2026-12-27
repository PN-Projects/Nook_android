package nook.feature.call.extras

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import nook.core.common.log.LogEvent
import nook.core.common.log.LogTag
import nook.core.common.log.NookLogger
import nook.core.common.log.debug
import nook.core.common.platform.DispatcherProvider
import nook.core.common.platform.NookClock
import nook.core.common.platform.SecureRandomSource
import nook.core.rtc.OverlayTransport
import nook.core.rtc.overlay.OverlayRefusal
import nook.core.rtc.webrtc.LocalStillSource
import nook.core.rtc.webrtc.WebRtcEngine
import nook.core.stickers.OverlayStickerSource
import nook.core.stickers.OverlayStickers
import nook.feature.call.CallCoordinator
import nook.feature.call.mode.CallModes
import javax.inject.Singleton

/**
 * The call extras (ADR-119). [SnapshotOutbox] is bound by the app, over the chat's attachment path, because
 * feature:call never imports feature:chat. LiveReactions (CallModule) hands overlay types 3 and 4 to the [CallExtras]
 * provided here.
 */
@Module
@InstallIn(SingletonComponent::class)
object CallExtrasModule {
    /** This phone's own camera frames only: the engine's local sink (ADR-119). */
    @Provides
    fun localStills(engine: WebRtcEngine): LocalStillSource = engine

    @Provides
    fun overlayStickers(stickers: OverlayStickers): OverlayStickerSource = stickers

    /**
     * The overlay's one refusal record (ADR-119 item 3): LiveReactions writes it for a malformed payload of any type,
     * and the call extras read the same one, so no refusal path can leave the extras on.
     */
    @Provides
    @Singleton
    fun overlayRefusal(): OverlayRefusal = OverlayRefusal()

    /** Faults are dropped quietly, with no details (CLAUDE.md rule 2). */
    @Provides
    @Singleton
    @Suppress("LongParameterList") // Dagger provider: each argument is one injected dependency.
    fun callExtras(
        overlay: OverlayTransport,
        refusal: OverlayRefusal,
        coordinator: CallCoordinator,
        modes: CallModes,
        stills: LocalStillSource,
        outbox: SnapshotOutbox,
        stickers: OverlayStickerSource,
        clock: NookClock,
        random: SecureRandomSource,
        dispatchers: DispatcherProvider,
        logger: NookLogger,
    ): CallExtras {
        val scope = CoroutineScope(
            SupervisorJob() + dispatchers.default + CoroutineExceptionHandler { _, _ -> logger.debug(TAG, FAULT) },
        )
        val gate = combine(coordinator.view, modes.state) { view, mode -> CallExtrasGate.of(view, mode.active) }
            .stateIn(scope, SharingStarted.Eagerly, CallExtrasGate())
        return CallExtras(overlay, refusal, gate, stills, outbox, stickers, clock, random, scope)
    }

    private val TAG = LogTag.of("CallExtras")
    private val FAULT = LogEvent.of("call.extrasFault")
}
