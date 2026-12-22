package nook.core.rtc.webrtc

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build

/**
 * The call's audio route (UX_SPEC.md section 3.4, "speaker route"): communication mode while the call lasts,
 * speakerphone or earpiece, and the previous mode restored at the end. Uses the communication-device API on
 * Android 12 and newer, the speakerphone flag before. Idempotent: ending a call that never started does nothing.
 */
internal class AudioRoute(context: Context) {
    private val manager = context.getSystemService(AudioManager::class.java)
    private var previousMode: Int? = null

    fun startCall() {
        val audio = manager ?: return
        if (previousMode != null) return
        previousMode = audio.mode
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
    }

    fun setSpeakerphone(enabled: Boolean) {
        val audio = manager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (enabled) {
                audio.availableCommunicationDevices
                    .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                    ?.let(audio::setCommunicationDevice)
            } else {
                // Back to the platform's choice: a connected headset first, otherwise the earpiece.
                audio.clearCommunicationDevice()
            }
        } else {
            @Suppress("DEPRECATION") // The only API before Android 12.
            audio.isSpeakerphoneOn = enabled
        }
    }

    fun endCall() {
        val audio = manager ?: return
        val mode = previousMode ?: return
        previousMode = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audio.clearCommunicationDevice()
        } else {
            @Suppress("DEPRECATION")
            audio.isSpeakerphoneOn = false
        }
        audio.mode = mode
    }
}
