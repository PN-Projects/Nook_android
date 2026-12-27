package nook.core.media.watch

import nook.core.protocol.watch.ListenStep
import nook.core.protocol.watch.ListenTrack
import nook.core.protocol.watch.TogetherWire
import nook.core.protocol.watch.WatchId

/**
 * The leader's side of Listen together (ADR-118): an ordered playlist of at most [TogetherWire.MAX_TRACKS] picked files
 * under one random [set] id. Each track is played as its own watch session (Sync or Stream mode, ADR-075 and
 * ADR-076); this only decides which track comes next. Pure and deterministic: O(1) per step, O(n) memory for n tracks.
 *
 * A track the partner cannot play (no matching copy in Sync mode) is skipped forwards; after [count] skips in a row
 * without one track playing, the playlist stops, so a partner with none of the files never loops the leader.
 */
class ListenPlaylist<T>(tracks: List<T>, val set: WatchId) {
    val tracks: List<T> = tracks.toList()

    init {
        require(this.tracks.size in 1..TogetherWire.MAX_TRACKS) { "Invariant: 1 to 50 tracks" }
    }

    val count: Int get() = tracks.size

    /** The track playing or about to: 0-based. */
    var index: Int = 0
        private set

    private var skippedInARow = 0

    val current: T get() = tracks[index]

    /** The wire form of the current track. */
    fun track(): ListenTrack = ListenTrack(set, index, count)

    /**
     * Where [step] goes from the current track: the next or previous index, or null past either end. A previous step
     * more than [RESTART_MILLIS] into a track restarts it instead (as every music player does): [Move.Restart].
     */
    fun step(step: ListenStep, positionMillis: Long): Move = when (step) {
        ListenStep.Next -> if (index + 1 < count) moveTo(index + 1) else Move.End
        ListenStep.Previous -> when {
            positionMillis > RESTART_MILLIS -> Move.Restart
            index > 0 -> moveTo(index - 1)
            else -> Move.Restart
        }
    }

    /** The current track finished on its own: the next one, or the end of the playlist. */
    fun finished(): Move {
        skippedInARow = 0
        return step(ListenStep.Next, 0)
    }

    /** The partner had no copy of the current track: skip forwards, at most [count] times in a row. */
    fun unplayable(): Move {
        skippedInARow++
        if (skippedInARow >= count) return Move.End
        return if (index + 1 < count) moveTo(index + 1) else Move.End
    }

    /** The current track started playing on both phones. */
    fun playing() {
        skippedInARow = 0
    }

    private fun moveTo(next: Int): Move {
        index = next
        return Move.Track(next)
    }

    override fun toString(): String = "ListenPlaylist(count=$count, index=$index)"

    sealed interface Move {
        data class Track(val index: Int) : Move

        /** Back to the start of the current track (a seek, no new session). */
        data object Restart : Move

        /** Nothing left: the playlist is over. */
        data object End : Move
    }

    companion object {
        const val RESTART_MILLIS = 3_000L
    }
}

/**
 * The partner's side of Listen together (ADR-118): once this person joined a playlist, the leader's later tracks of
 * the same [set] are taken without asking again. In Stream mode every track plays from the leader's phone; in Sync
 * mode a track plays only when one of [copies] (this person's own files, at most [TogetherWire.MAX_TRACKS], matched by
 * size and fingerprint) is the same file. Lookups are O(n) over at most 50 copies.
 */
class ListenFollow<T>(val set: WatchId, val stream: Boolean, copies: List<Pair<WatchFile, T>>) {
    private val copies: List<Pair<WatchFile, T>> = copies.take(TogetherWire.MAX_TRACKS)

    /** What to do with an invitation for [file]. */
    fun decide(file: WatchFile): Decision<T> {
        val track = file.listen ?: return Decision.Ask()
        if (track.set != set) return Decision.Ask()
        if (file.stream != stream) return Decision.Ask()
        if (stream) return Decision.Stream()
        val copy = copies.firstOrNull { it.first.matches(file.size, file.fingerprint) }
            ?: return Decision.NoCopy()
        return Decision.Copy(copy.second)
    }

    override fun toString(): String = "ListenFollow(stream=$stream, copies=${copies.size})"

    sealed interface Decision<T> {
        /** Not part of the joined playlist: the person is asked, as for any invitation. */
        class Ask<T> : Decision<T>

        /** Join from the leader's phone at once. */
        class Stream<T> : Decision<T>

        /** Join with this person's own matching copy at once. */
        class Copy<T>(val copy: T) : Decision<T>

        /** In the joined playlist, but no copy matches: declined as a different file, and the leader skips it. */
        class NoCopy<T> : Decision<T>
    }
}
