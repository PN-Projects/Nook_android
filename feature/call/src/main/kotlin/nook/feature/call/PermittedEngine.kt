package nook.feature.call

import nook.core.common.result.Outcome
import nook.core.rtc.IceConfig
import nook.core.rtc.MediaOptions
import nook.core.rtc.RtcConnection
import nook.core.rtc.RtcEngine
import nook.core.rtc.RtcEvents
import nook.core.rtc.quality.CodecSupport
import nook.core.rtc.quality.VideoCodec

/**
 * Opens calls with only the media Android lets Nook capture: without the camera permission the call still sends
 * audio and receives the partner's video (least privilege: the camera is never requested by the engine itself).
 */
class PermittedEngine(private val delegate: RtcEngine, private val cameraAllowed: () -> Boolean) : RtcEngine {
    override fun open(config: IceConfig, media: MediaOptions, events: RtcEvents): Outcome<RtcConnection> =
        delegate.open(config, media.copy(video = media.video && cameraAllowed()), events)

    override fun videoCodecSupport(): Map<VideoCodec, CodecSupport> = delegate.videoCodecSupport()
}
