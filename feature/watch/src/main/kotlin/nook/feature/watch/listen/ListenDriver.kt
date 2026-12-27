package nook.feature.watch.listen

import nook.core.media.watch.ListenFollow
import nook.core.media.watch.ListenPlaylist
import nook.core.media.watch.WatchEnd
import nook.core.media.watch.WatchFile
import nook.core.media.watch.WatchRole
import nook.core.protocol.watch.ListenSkip
import nook.core.protocol.watch.ListenStep
import nook.core.protocol.watch.ListenTrack
import nook.core.protocol.watch.TogetherWire
import nook.core.protocol.watch.WatchId

/** What the watch coordinator does for Listen together, in order. [T] is the coordinator's picked file. */
sealed interface ListenAction<out T> {
    /** Offer [file] as [track] (after letting an ended session go). */
    data class Propose<T>(val file: T, val stream: Boolean, val track: ListenTrack) : ListenAction<T>

    /** End the current track's session as finished, for both phones, before the next one is offered. */
    data object Finish : ListenAction<Nothing>

    /** Back to the start of the current track. */
    data object Restart : ListenAction<Nothing>

    /** Join the invitation with this person's own copy [file]. */
    data class AcceptCopy<T>(val file: T) : ListenAction<T>

    /** Join the invitation from the leader's phone (Stream mode). */
    data object AcceptStream : ListenAction<Nothing>

    /** The invitation is for a track this person has no copy of: declined as a different file, so the leader skips. */
    data object NoCopy : ListenAction<Nothing>

    /** Send [message] to the partner. */
    data class Send(val message: ListenSkip) : ListenAction<Nothing>
}

/**
 * Listen together on top of Watch Together (ADR-118): the leader's [ListenPlaylist] and the partner's [ListenFollow],
 * turned into actions for the watch coordinator, which plays each track as one ordinary watch session (Sync mode or
 * Stream mode, ADR-075 and ADR-076). Independent of Android, the player and the transport; [file] maps the
 * coordinator's picked file to what the session offers. Every step is O(1) except matching a copy (O(n), n ≤ 50).
 *
 * Bounds: one playlist of at most 50 tracks, at most 50 copies on the partner's side, a partner's skip request at most
 * once a [SKIP_GAP_NANOS], and a partner waiting for the next track for at most [NEXT_TRACK_WAIT_NANOS].
 */
class ListenDriver<T>(private val file: (T) -> WatchFile) {
    private var playlist: ListenPlaylist<T>? = null
    private var follow: ListenFollow<T>? = null

    /** The session whose end was already handled here (a skip ends it on purpose): never handled twice. */
    private var handled: WatchId? = null
    private var lastSkipAt = Long.MIN_VALUE
    private var waitUntil = Long.MAX_VALUE

    /** The leader's choice for the whole playlist: Stream mode (from this phone) or Sync mode (each its own copy). */
    private var streamed = false

    /** A playlist is running on this phone, as its leader or as the partner who joined it. */
    val active: Boolean get() = playlist != null || follow != null

    val leading: Boolean get() = playlist != null

    /** [file] is a track of the running playlist (its set); false outside one, and for a film. O(1). */
    fun owns(file: WatchFile?): Boolean {
        val track = file?.listen ?: return false
        val set = playlist?.set ?: follow?.set ?: return false
        return track.set == set
    }

    /** 1-based track number and the playlist's length, for "2 of 12"; null outside a playlist. */
    fun position(current: WatchFile?): Pair<Int, Int>? {
        val track = current?.listen ?: return null
        return track.index + 1 to track.count
    }

    /** This person starts listening to [tracks] (1 to 50) under the new [set]. */
    fun start(tracks: List<T>, stream: Boolean, set: WatchId): List<ListenAction<T>> {
        if (tracks.isEmpty()) return emptyList()
        val list = ListenPlaylist(tracks.take(TogetherWire.MAX_TRACKS), set)
        playlist = list
        follow = null
        handled = null
        streamed = stream
        return listOf(propose(list))
    }

    /** This person joins the partner's playlist invitation [invited], with their own [copies] in Sync mode. */
    fun join(invited: WatchFile, copies: List<T>): List<ListenAction<T>> {
        val track = invited.listen ?: return emptyList()
        playlist = null
        follow = ListenFollow(track.set, invited.stream, copies.map { file(it) to it })
        waitUntil = Long.MAX_VALUE
        return onInvited(invited)
    }

    /** The partner's next track [invited] arrived: taken at once when it belongs to the joined playlist. */
    fun onInvited(invited: WatchFile): List<ListenAction<T>> {
        val joined = follow ?: return emptyList()
        waitUntil = Long.MAX_VALUE
        return when (val decision = joined.decide(invited)) {
            is ListenFollow.Decision.Copy -> listOf(ListenAction.AcceptCopy(decision.copy))
            is ListenFollow.Decision.Stream -> listOf(ListenAction.AcceptStream)
            is ListenFollow.Decision.NoCopy -> listOf(ListenAction.NoCopy)
            is ListenFollow.Decision.Ask -> {
                // Another playlist or a film: this one is over; the person answers the new invitation themselves.
                follow = null
                emptyList()
            }
        }
    }

    /** The current track's session [id] ended, as [why]. */
    fun onEnded(id: WatchId?, why: WatchEnd, nowNanos: Long): List<ListenAction<T>> {
        if (id == null || id == handled) return emptyList()
        handled = id
        val list = playlist
        if (list != null) {
            val move = when (why) {
                WatchEnd.Finished -> list.finished()
                // The partner has no copy of this one: the next.
                WatchEnd.DifferentFile -> list.unplayable()
                else -> ListenPlaylist.Move.End
            }
            return next(list, move)
        }
        if (follow != null) {
            when (why) {
                // Waiting for the leader's next track; a track it could not play here comes back as a skip.
                WatchEnd.Finished, WatchEnd.DifferentFile -> waitUntil = nowNanos + NEXT_TRACK_WAIT_NANOS
                else -> stop()
            }
        }
        return emptyList()
    }

    /** The current track started playing on both phones. */
    fun onPlaying() {
        playlist?.playing()
    }

    /**
     * This person pressed next or previous during session [id] at [positionMillis]: the leader moves; the partner asks
     * the leader.
     */
    fun step(step: ListenStep, id: WatchId?, positionMillis: Long, role: WatchRole): List<ListenAction<T>> {
        val list = playlist
        if (list != null && role == WatchRole.Leader) return move(list, step, id, positionMillis)
        if (follow != null && id != null) return listOf(ListenAction.Send(ListenSkip(id, step)))
        return emptyList()
    }

    /** The partner asked for a step in session [current]: obeyed by the leader, at most once a [SKIP_GAP_NANOS]. */
    fun onSkip(skip: ListenSkip, current: WatchId?, positionMillis: Long, nowNanos: Long): List<ListenAction<T>> {
        val list = playlist ?: return emptyList()
        if (current == null || skip.id != current) return emptyList()
        if (lastSkipAt != Long.MIN_VALUE && nowNanos - lastSkipAt < SKIP_GAP_NANOS) return emptyList()
        lastSkipAt = nowNanos
        return move(list, skip.step, current, positionMillis)
    }

    /** A partner who waited too long for the next track leaves the playlist. */
    fun tick(nowNanos: Long) {
        if (follow != null && nowNanos >= waitUntil) stop()
    }

    /** The playlist ends here (this person left, or the session ended for good). */
    fun stop() {
        playlist = null
        follow = null
        handled = null
        waitUntil = Long.MAX_VALUE
    }

    private fun move(list: ListenPlaylist<T>, step: ListenStep, id: WatchId?, positionMillis: Long) =
        when (list.step(step, positionMillis)) {
            is ListenPlaylist.Move.Track -> {
                // The current session ends on purpose: its end is not handled again.
                handled = id
                listOf(ListenAction.Finish, propose(list))
            }
            ListenPlaylist.Move.Restart -> listOf(ListenAction.Restart)
            ListenPlaylist.Move.End -> emptyList()
        }

    private fun next(list: ListenPlaylist<T>, move: ListenPlaylist.Move): List<ListenAction<T>> = when (move) {
        is ListenPlaylist.Move.Track -> listOf(propose(list))
        ListenPlaylist.Move.Restart -> emptyList()
        ListenPlaylist.Move.End -> {
            stop()
            emptyList()
        }
    }

    private fun propose(list: ListenPlaylist<T>): ListenAction<T> =
        ListenAction.Propose(list.current, streamed, list.track())

    override fun toString(): String = "ListenDriver(leading=$leading, active=$active)"

    companion object {
        const val SKIP_GAP_NANOS = 1_000_000_000L
        const val NEXT_TRACK_WAIT_NANOS = 30_000_000_000L
    }
}
