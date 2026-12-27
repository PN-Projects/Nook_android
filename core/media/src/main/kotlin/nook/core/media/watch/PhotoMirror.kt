package nook.core.media.watch

import nook.core.protocol.watch.TogetherWire
import nook.core.protocol.watch.ViewAnswer
import nook.core.protocol.watch.ViewEnd
import nook.core.protocol.watch.ViewFrame
import nook.core.protocol.watch.ViewPhotos
import nook.core.protocol.watch.ViewReply
import nook.core.protocol.watch.WatchCodec
import nook.core.protocol.watch.WatchId
import nook.core.protocol.watch.WatchMessage

/**
 * What one phone shows of a photo set: photo [index], zoom in per mille (1,000 = fitted) and the pan as a fraction of
 * the furthest the picture may move at that zoom, per ten thousand. Independent of either screen's size.
 */
data class PhotoFrame(
    val index: Int = 0,
    val zoomPermille: Int = TogetherWire.MIN_ZOOM,
    val panX: Int = 0,
    val panY: Int = 0,
) {
    /** The same frame inside the wire's bounds and a set of [count] photos. */
    fun bounded(count: Int): PhotoFrame = PhotoFrame(
        index.coerceIn(0, (count - 1).coerceAtLeast(0)),
        zoomPermille.coerceIn(TogetherWire.MIN_ZOOM, TogetherWire.MAX_ZOOM),
        panX.coerceIn(-TogetherWire.MAX_PAN, TogetherWire.MAX_PAN),
        panY.coerceIn(-TogetherWire.MAX_PAN, TogetherWire.MAX_PAN),
    )
}

/** Why looking together ended, as the person sees it. */
enum class LookEnd { Left, PartnerLeft, Declined, NoAnswer, ConnectionLost, Broken }

sealed interface LookPhase {
    data object Idle : LookPhase

    /** This phone offered [count] photos; the partner has not answered. */
    data class Offering(val count: Int) : LookPhase

    /** The partner offered [photos]; this person has not answered. */
    class Invited(val photos: List<ByteArray>) : LookPhase {
        override fun toString(): String = "Invited(${photos.size})"
    }

    /** Both look at the set; [leading] for the phone that offered it. */
    data class Open(val leading: Boolean) : LookPhase

    data class Ended(val why: LookEnd) : LookPhase
}

/**
 * Looking at photos together (ADR-118): the leader's swipe and zoom mirrored on the partner's phone, with "Follow" or
 * "Look on my own" there. Independent of the transport and the screen: inputs are local actions, partner messages
 * (bit-34 watch types 14 to 17) and ticks with this phone's monotonic instant; outputs are messages to send. Pure and
 * deterministic, so it is tested without a network or a UI.
 *
 * Bounds: one set at a time of at most [TogetherWire.MAX_PHOTOS] photos (assembled from at most two pieces, in order);
 * the leader sends at most one frame per [FRAME_GAP_NANOS] (latest wins, so a pinch never queues frames); frames are
 * ordered by a u32 sequence number and a stale one is ignored. O(1) per event except the offer, O(n) in its photos.
 *
 * Which photos may enter is not decided here: the coordinator offers and shows only photos its vault holds as
 * ordinary media (never view-once, sender-protected or disappearing; INTIMATE_MEDIA_PROTECTION.md).
 */
@Suppress("TooManyFunctions")
class PhotoMirror(private val newId: () -> WatchId) {
    var phase: LookPhase = LookPhase.Idle
        private set

    /** The set being looked at (or offered), in the leader's order. */
    var photos: List<ByteArray> = emptyList()
        private set

    /** The partner follows ("Follow") or looks on their own; always true on the leading phone. */
    var following: Boolean = true
        private set

    /** The leader's last frame as this phone knows it. */
    var leaderFrame: PhotoFrame = PhotoFrame()
        private set

    /** This phone's own frame while it looks on its own. */
    var ownFrame: PhotoFrame = PhotoFrame()
        private set

    private var view: WatchId? = null
    private var leading = false
    private var seq = 0L
    private var lastSentAt = Long.MIN_VALUE
    private var unsent = false
    private var deadline = Long.MAX_VALUE
    private var lastHeard = 0L

    /** An offer arriving in pieces: its id, total and the ids so far. */
    private var assembling: Triple<WatchId, Int, MutableList<ByteArray>>? = null
    private var assemblingUntil = Long.MAX_VALUE

    /** What this phone shows now. */
    val shown: PhotoFrame
        get() = if (leading || following) leaderFrame else ownFrame

    val active: Boolean get() = phase is LookPhase.Offering || phase is LookPhase.Open

    // ---- Local actions --------------------------------------------------------------------------------------------

    /** Offers [ids] (1 to 30 attachment identifiers of 16 bytes) and will lead. Refused while another set is open. */
    fun offer(ids: List<ByteArray>, nowNanos: Long): List<WatchMessage> {
        if (active || ids.isEmpty() || ids.size > TogetherWire.MAX_PHOTOS) return emptyList()
        if (ids.any { it.size != TogetherWire.PHOTO_ID_SIZE }) return emptyList()
        reset()
        val id = newId()
        view = id
        leading = true
        photos = ids.map { it.copyOf() }
        phase = LookPhase.Offering(photos.size)
        deadline = nowNanos + ANSWER_TIMEOUT_NANOS
        return photos.chunked(TogetherWire.PHOTOS_PER_PIECE).mapIndexed { piece, chunk ->
            ViewPhotos(id, photos.size, piece * TogetherWire.PHOTOS_PER_PIECE, chunk)
        }
    }

    /** The person joins the partner's set: both look, this phone follows. */
    fun join(nowNanos: Long): List<WatchMessage> {
        if (phase !is LookPhase.Invited) return emptyList()
        val id = view ?: return emptyList()
        phase = LookPhase.Open(leading = false)
        following = true
        deadline = Long.MAX_VALUE
        lastHeard = nowNanos
        return listOf(ViewReply(id, ViewAnswer.Join))
    }

    fun notNow(): List<WatchMessage> {
        if (phase !is LookPhase.Invited) return emptyList()
        val id = view
        reset()
        return id?.let { listOf(ViewReply(it, ViewAnswer.NotNow)) }.orEmpty()
    }

    /**
     * This person swiped, zoomed or panned to [frame]. On the leading phone it is sent (at most one frame per
     * [FRAME_GAP_NANOS]; a later one replaces an unsent one). On the following phone a gesture means "Look on my own".
     */
    fun moved(frame: PhotoFrame, nowNanos: Long): List<WatchMessage> {
        if (phase !is LookPhase.Open && phase !is LookPhase.Offering) return emptyList()
        val bounded = frame.bounded(photos.size)
        if (!leading) {
            if (phase !is LookPhase.Open) return emptyList()
            following = false
            ownFrame = bounded
            return emptyList()
        }
        if (bounded == leaderFrame) return emptyList()
        leaderFrame = bounded
        unsent = true
        return flush(nowNanos)
    }

    /** "Follow" ([follow]) or "Look on my own": following snaps back to the leader's frame. */
    fun setFollowing(follow: Boolean) {
        if (leading || phase !is LookPhase.Open) return
        if (!follow) ownFrame = leaderFrame
        following = follow
    }

    /** The person closes the viewer: the partner's closes too. */
    fun leave(): List<WatchMessage> = end(LookEnd.Left)

    /** The person has seen how it ended: back to Idle. */
    fun dismiss() {
        if (phase is LookPhase.Ended) reset()
    }

    /** The session's link went away: looking together is live only, so it ends (an invitation just lapses). */
    fun linkLost() {
        when (phase) {
            is LookPhase.Invited -> reset()
            is LookPhase.Offering, is LookPhase.Open -> phase = LookPhase.Ended(LookEnd.ConnectionLost)
            else -> Unit
        }
        assembling = null
    }

    /** A partner message that made no sense here (malformed, or out of turn): the set ends as broken. */
    fun fail(): List<WatchMessage> = if (phase is LookPhase.Invited) notNow() else end(LookEnd.Broken)

    // ---- Ticks ----------------------------------------------------------------------------------------------------

    /** Called a few times a second while anything is open: unsent frames, heartbeats and deadlines. */
    fun tick(nowNanos: Long): List<WatchMessage> {
        if (nowNanos >= assemblingUntil) {
            assembling = null
            assemblingUntil = Long.MAX_VALUE
        }
        if (nowNanos >= deadline) {
            deadline = Long.MAX_VALUE
            return when (phase) {
                is LookPhase.Offering -> end(LookEnd.NoAnswer)
                is LookPhase.Invited -> notNow()
                else -> emptyList()
            }
        }
        val open = phase as? LookPhase.Open ?: return emptyList()
        if (!open.leading && nowNanos - lastHeard > SILENCE_NANOS) return end(LookEnd.ConnectionLost)
        if (open.leading && nowNanos - lastSentAt >= HEARTBEAT_NANOS) unsent = true
        return flush(nowNanos)
    }

    // ---- Partner messages -----------------------------------------------------------------------------------------

    /** A bit-34 viewing message from the partner. Anything else is not for this machine. */
    fun receive(message: WatchMessage, nowNanos: Long): List<WatchMessage> = when (message) {
        is ViewPhotos -> onPiece(message, nowNanos)
        is ViewReply -> onReply(message, nowNanos)
        is ViewFrame -> onFrame(message, nowNanos)
        is ViewEnd -> onEnd(message)
        else -> emptyList()
    }

    private fun onPiece(piece: ViewPhotos, nowNanos: Long): List<WatchMessage> {
        if (active) {
            // Both offered at once: the offer with the smaller id stands on both phones.
            val own = view
            val crossed = phase is LookPhase.Offering && own != null && compare(own, piece.view) > 0
            if (!crossed) {
                return if (piece.offset == 0) listOf(ViewReply(piece.view, ViewAnswer.NotNow)) else emptyList()
            }
            reset()
        }
        val current = assembling
        val ids = if (piece.offset == 0) {
            mutableListOf<ByteArray>().also {
                assembling = Triple(piece.view, piece.total, it)
                assemblingUntil = nowNanos + ASSEMBLY_NANOS
            }
        } else if (current != null && continues(current, piece)) {
            current.third
        } else {
            // A piece out of order or of another set: the set never completes, and lapses.
            assembling = null
            return emptyList()
        }
        ids += piece.ids
        if (ids.size < piece.total) return emptyList()
        assembling = null
        assemblingUntil = Long.MAX_VALUE
        reset()
        view = piece.view
        leading = false
        photos = ids.toList()
        phase = LookPhase.Invited(photos)
        deadline = nowNanos + ANSWER_TIMEOUT_NANOS
        return emptyList()
    }

    private fun onReply(reply: ViewReply, nowNanos: Long): List<WatchMessage> {
        if (phase !is LookPhase.Offering || reply.view != view) return emptyList()
        return when (reply.answer) {
            ViewAnswer.NotNow -> {
                phase = LookPhase.Ended(LookEnd.Declined)
                emptyList()
            }
            ViewAnswer.Join -> {
                phase = LookPhase.Open(leading = true)
                deadline = Long.MAX_VALUE
                lastHeard = nowNanos
                // The partner starts where this person already is.
                unsent = true
                flush(nowNanos, force = true)
            }
        }
    }

    private fun onFrame(frame: ViewFrame, nowNanos: Long): List<WatchMessage> {
        if (frame.view != view) return emptyList()
        val open = phase as? LookPhase.Open ?: return emptyList()
        // Only the leader sends frames, and only of photos in the set: anything else is a broken sender.
        if (open.leading || frame.index >= photos.size) return fail()
        lastHeard = nowNanos
        if (frame.seq <= seq) return emptyList()
        seq = frame.seq
        leaderFrame = PhotoFrame(frame.index, frame.zoomPermille, frame.panX, frame.panY)
        return emptyList()
    }

    private fun onEnd(end: ViewEnd): List<WatchMessage> {
        if (end.view != view) {
            if (assembling?.first == end.view) assembling = null
            return emptyList()
        }
        when (phase) {
            is LookPhase.Invited -> reset()
            is LookPhase.Offering, is LookPhase.Open -> phase = LookPhase.Ended(LookEnd.PartnerLeft)
            else -> Unit
        }
        return emptyList()
    }

    // ---- Internals ------------------------------------------------------------------------------------------------

    /** [piece] is the next one of the set being assembled: same set, same total, right where it stopped. */
    private fun continues(current: Triple<WatchId, Int, MutableList<ByteArray>>, piece: ViewPhotos): Boolean =
        current.first == piece.view && current.second == piece.total && current.third.size == piece.offset

    private fun flush(nowNanos: Long, force: Boolean = false): List<WatchMessage> {
        val id = view ?: return emptyList()
        if (!leading || phase !is LookPhase.Open || !unsent) return emptyList()
        if (!force && nowNanos - lastSentAt < FRAME_GAP_NANOS) return emptyList()
        unsent = false
        lastSentAt = nowNanos
        seq = (seq + 1).coerceAtMost(WatchCodec.MAX_SEQ)
        val frame = leaderFrame
        return listOf(ViewFrame(id, seq, frame.index, frame.zoomPermille, frame.panX, frame.panY))
    }

    private fun end(why: LookEnd): List<WatchMessage> {
        val id = view
        if (!active || id == null) return emptyList()
        phase = LookPhase.Ended(why)
        return listOf(ViewEnd(id))
    }

    private fun reset() {
        phase = LookPhase.Idle
        view = null
        leading = false
        photos = emptyList()
        following = true
        leaderFrame = PhotoFrame()
        ownFrame = PhotoFrame()
        seq = 0
        lastSentAt = Long.MIN_VALUE
        unsent = false
        deadline = Long.MAX_VALUE
    }

    override fun toString(): String = "PhotoMirror($phase, following=$following)"

    companion object {
        /** At most 15 frames a second leave the leader; the partner's inbound bucket allows 40. */
        const val FRAME_GAP_NANOS = 66_000_000L

        /** The leader repeats its frame this often while nothing moves, so the partner knows it is still there. */
        const val HEARTBEAT_NANOS = 2_000_000_000L

        /** A follower that hears nothing from the leader this long ends the set. */
        const val SILENCE_NANOS = 10_000_000_000L
        const val ANSWER_TIMEOUT_NANOS = 120_000_000_000L
        const val ASSEMBLY_NANOS = 10_000_000_000L
        private const val BYTE_MASK = 0xFF

        /** Unsigned byte order of two ids; decides which of two crossed offers stands. */
        private fun compare(a: WatchId, b: WatchId): Int {
            for (i in 0 until WatchId.SIZE) {
                val diff = (a.bytes[i].toInt() and BYTE_MASK) - (b.bytes[i].toInt() and BYTE_MASK)
                if (diff != 0) return diff
            }
            return 0
        }
    }
}
