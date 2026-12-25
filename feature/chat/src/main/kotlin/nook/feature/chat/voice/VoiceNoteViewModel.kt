package nook.feature.chat.voice

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import nook.core.common.platform.DispatcherProvider
import nook.core.common.result.Outcome
import nook.core.media.VaultMedia
import nook.core.media.VaultRef
import nook.core.media.voice.VaultVoiceTracks
import nook.core.media.voice.VoiceWaveform
import nook.core.media.voice.VoiceWaveforms
import nook.core.storage.StorageSession
import javax.inject.Inject

/**
 * The conversation's voice notes (ADR-091): the one player and the waveform cache. Both are dropped the moment
 * content may no longer be shown (lock, cover, a delivery hold's lock screen) and when the screen goes, so neither
 * audio nor bars stay in memory behind the lock (INTIMATE_MEDIA_PROTECTION.md row 7).
 */
@HiltViewModel
class VoiceNoteViewModel @Inject constructor(
    @ApplicationContext context: Context,
    media: VaultMedia,
    dispatchers: DispatcherProvider,
    session: StorageSession,
) : ViewModel() {
    private val waveforms = VoiceWaveforms(media, dispatchers)
    private val player = VoicePlaybackCoordinator(VaultVoiceTracks(context, media, dispatchers), viewModelScope)

    val playback: StateFlow<VoicePlaybackState> = player.state

    /** False behind the lock or cover: the composer stops (and shreds) a recording then. */
    val contentShown: StateFlow<Boolean> = session.contentShown

    init {
        viewModelScope.launch {
            session.contentShown.filter { !it }.collect {
                player.release()
                waveforms.clear()
            }
        }
    }

    /** Bars already decoded for [ref], without waiting. */
    fun cachedWaveform(ref: VaultRef): VoiceWaveform? = waveforms.cached(ref)

    /** Bars for [ref]; null when the note does not decode (the bubble then draws a flat line). */
    suspend fun waveform(ref: VaultRef): VoiceWaveform? = (waveforms.waveform(ref) as? Outcome.Success)?.value

    fun toggle(id: String, ref: VaultRef) = player.toggle(id, ref)

    fun seek(id: String, ref: VaultRef, fraction: Float) = player.seek(id, ref, fraction)

    fun cycleSpeed() = player.cycleSpeed()

    /** The screen left, a call started, a recording began: whatever plays pauses. */
    fun pause() = player.pause()

    /** Frees whatever is loaded (the app went to the background, the conversation left the screen). */
    fun release() = player.release()

    /** Note [id] was deleted, disappeared or shredded: if it is the one loaded, it stops and is freed at once. */
    fun releaseIf(id: String) = player.releaseIf(id)

    override fun onCleared() {
        player.release()
        waveforms.clear()
    }
}
