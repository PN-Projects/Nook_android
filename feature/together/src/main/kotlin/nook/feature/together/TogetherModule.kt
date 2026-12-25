package nook.feature.together

import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import nook.core.common.log.LogEvent
import nook.core.common.log.LogTag
import nook.core.common.log.NookLogger
import nook.core.common.log.debug
import nook.core.common.platform.DispatcherProvider
import nook.core.common.platform.NookClock
import nook.core.common.platform.SecureRandomSource
import nook.core.protocol.together.PulsePattern
import nook.core.shared.TogetherSyncPort
import nook.core.storage.StorageSession
import nook.core.storage.partner.PartnerStatus
import nook.core.storage.partner.PartnerTrust
import nook.core.storage.sharing.SharedItem
import nook.core.storage.sharing.SharingSettings
import javax.inject.Singleton

/**
 * The neutral notice for a pulse or a question that arrived while Nook is not in front (COUPLE_FEATURES.md section 1
 * rule 5): never a name, never what it was. The app binds it to the chat's neutral notification, because features
 * never import each other (ARCHITECTURE.md section 3).
 */
fun interface TogetherAwayNotice {
    fun post()
}

/**
 * Whether a call between the two phones is connected now (ADR-093: "call me when you're free" clears when a call
 * starts). The app binds it to the call feature's state, because features never import each other.
 */
fun interface TogetherCalls {
    fun connected(): Flow<Boolean>
}

/** Plays a pulse's soft haptic from the fixed table ([PulseWaveforms]); silent when the ringer is silent. */
internal class PulseVibrator(private val context: Context) {
    fun play(pattern: PulsePattern) {
        val audio = context.getSystemService(AudioManager::class.java)
        if (audio?.ringerMode == AudioManager.RINGER_MODE_SILENT) return
        val device = vibrator() ?: return
        if (!device.hasVibrator()) return
        val wave = PulseWaveforms.of(pattern)
        val effect = if (device.hasAmplitudeControl()) {
            VibrationEffect.createWaveform(wave.timings, wave.amplitudes, NO_REPEAT)
        } else {
            VibrationEffect.createWaveform(wave.timings, NO_REPEAT)
        }
        device.vibrate(effect)
    }

    private fun vibrator(): Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        context.getSystemService(VibratorManager::class.java)?.defaultVibrator
    } else {
        context.getSystemService(Vibrator::class.java)
    }

    private companion object {
        const val NO_REPEAT = -1
    }
}

/** Wires the Together engine (ADR-087) and hands it to the chat as its ratchet port. */
@Module
@InstallIn(SingletonComponent::class)
object TogetherModule {
    @Provides
    @Singleton
    // Every argument is a distinct collaborator of the engine.
    @Suppress("LongParameterList")
    fun togetherEngine(
        @ApplicationContext context: Context,
        session: StorageSession,
        sharing: SharingSettings,
        trust: PartnerTrust,
        notice: TogetherAwayNotice,
        calls: TogetherCalls,
        random: SecureRandomSource,
        clock: NookClock,
        dispatchers: DispatcherProvider,
        logger: NookLogger,
    ): TogetherEngine {
        val scope = CoroutineScope(
            SupervisorJob() + dispatchers.default + CoroutineExceptionHandler { _, _ -> logger.debug(TAG, FAULT) },
        )
        val vibrator = PulseVibrator(context)
        val effects = object : TogetherEffects {
            override fun haptic(pattern: PulsePattern) = vibrator.play(pattern)

            override fun away() = notice.post()
        }
        return TogetherEngine(
            store = RoomTogetherStore(session, dispatchers),
            random = random,
            clock = clock,
            scope = scope,
            unlocked = session.isUnlocked,
            // The partner the state belongs to; a change (unpairing, a new partner, a restore swap) reads it again.
            // Unknown only means locked, which the unlocked flow already covers.
            pairing = trust.status
                .filter { it !is PartnerStatus.Unknown }
                .map { (it as? PartnerStatus.Paired)?.identityHash },
            // Read on every answer: off means the answer never says "Free to talk" (CLAUDE.md rule 11).
            presenceShared = { sharing.shared(SharedItem.Presence).value },
            foreground = {
                ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            },
            effects = effects,
            logger = logger,
            callConnected = calls.connected(),
        ).also { it.start() }
    }

    @Provides
    fun togetherPort(engine: TogetherEngine): TogetherSyncPort = engine

    private val TAG = LogTag.of("Together")
    private val FAULT = LogEvent.of("together.fault")
}
