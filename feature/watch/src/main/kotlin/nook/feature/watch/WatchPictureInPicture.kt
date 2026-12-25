package nook.feature.watch

import nook.core.media.watch.WatchPhase
import kotlin.math.roundToInt

/*
 * What the app's picture-in-picture host reads about Watch Together (ADR-097). feature:watch never imports another
 * feature; the app joins this with the call and the lock.
 */

/** A film is open in the player and running, paused, counting down or waiting: a PiP window can carry it. */
val WatchUi.filmForPictureInPicture: Boolean
    get() = playerOpen && when (phase) {
        is WatchPhase.Countdown, WatchPhase.Playing, WatchPhase.Paused, is WatchPhase.Waiting -> true
        else -> false
    }

/**
 * The session plays or counts down to play, as [WatchCoordinator.togglePlay] judges it: the window then offers Pause,
 * otherwise Play. Each action is explicit ([WatchCoordinator.play], [WatchCoordinator.pause]), so a press made
 * against a phase that changed meanwhile never does the opposite of its label.
 */
val WatchUi.playingForPictureInPicture: Boolean
    get() = phase == WatchPhase.Playing || phase is WatchPhase.Countdown

/**
 * The film's picture as shown, its pixel ratio applied; null without a player or before the first frame is decoded.
 * Main thread (the player lives there). O(1).
 */
fun WatchCoordinator.pictureSize(): Pair<Int, Int>? {
    val size = currentPlayer?.exo?.videoSize ?: return null
    return displayedSize(size.width, size.height, size.pixelWidthHeightRatio)
}

/** [width] by [height] stored pixels shown at [pixelRatio]; null when nothing is known. Total, O(1). */
internal fun displayedSize(width: Int, height: Int, pixelRatio: Float): Pair<Int, Int>? {
    if (width <= 0 || height <= 0) return null
    val ratio = if (pixelRatio.isFinite() && pixelRatio > 0f) pixelRatio else 1f
    val shown = (width * ratio).roundToInt().coerceAtLeast(1)
    return shown to height
}
