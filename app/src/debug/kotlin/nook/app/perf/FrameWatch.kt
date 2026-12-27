package nook.app.perf

import android.app.Activity
import androidx.metrics.performance.JankStats
import nook.core.common.log.LogEvent
import nook.core.common.log.LogField
import nook.core.common.log.LogTag
import nook.core.common.log.NookLogger
import nook.core.common.log.debug

/**
 * Debug builds only (ADR-111): JankStats watches every frame of the activity's window and a summary of frame counts
 * reaches logcat through the redacting NookLogger every 600 frames. No UI state is attached to frames, so nothing
 * about what was on screen is recorded. The release source set has a no-op with the same shape.
 */
internal object FrameWatch {
    private val TAG = LogTag.of("Frames")
    private val SUMMARY = LogEvent.of("frames.summary")

    /** Starts watching [activity]'s window; closing stops it. Call on the main thread. */
    fun attach(activity: Activity, logger: NookLogger): AutoCloseable {
        val tally = FrameTally()
        val stats = JankStats.createAndTrack(activity.window) { frame ->
            tally.record(frame.frameDurationUiNanos, frame.isJank)?.let { summary ->
                logger.debug(TAG, SUMMARY) {
                    listOf(
                        LogField.Number("frames", summary.frames.toLong()),
                        LogField.Number("janky", summary.janky.toLong()),
                        LogField.Number("worstMs", summary.worstMillis),
                    )
                }
            }
        }
        return AutoCloseable { stats.isTrackingEnabled = false }
    }
}
