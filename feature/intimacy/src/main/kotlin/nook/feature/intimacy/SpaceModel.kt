package nook.feature.intimacy

import nook.core.crypto.SecretBytes
import nook.core.protocol.chat.MessageId
import nook.core.shared.CollectionItem
import nook.feature.intimacy.crypto.MutualMatch
import nook.feature.intimacy.crypto.PairSeal
import nook.feature.intimacy.store.Answer
import nook.feature.intimacy.store.LocalRecord
import nook.feature.intimacy.wire.BoundaryShare
import nook.feature.intimacy.wire.HeatLevel
import nook.feature.intimacy.wire.IntimacyWire
import nook.feature.intimacy.wire.Note
import nook.feature.intimacy.wire.NoteKind
import nook.feature.intimacy.wire.Plan
import nook.feature.intimacy.wire.Position
import nook.feature.intimacy.wire.ReplyAnswer
import nook.feature.intimacy.wire.Session
import nook.feature.intimacy.wire.Stance
import java.security.MessageDigest

/** What Intimacy Mode shows. Never printed: [toString] is redacted on every type that carries content. */
sealed interface SpaceState {
    /** The mode is off on this phone; [invited] when the partner has sent the gentle invitation card. */
    data class Off(val invited: Boolean) : SpaceState

    /** On, and locked: the Intimacy key is not in memory and nothing inside can be read. */
    data object Locked : SpaceState

    /** On and unlocked. */
    class Open internal constructor(internal val view: OpenView) : SpaceState {
        override fun toString(): String = "Open(redacted)"
    }
}

/** Where the two phones stand on sharing the space (INTIMACY_MODE.md section 2, mutual enablement). */
internal enum class Link {
    /** Nothing shared from either side. */
    NotShared,

    /** The partner invited this person, who has not joined yet. */
    Invited,

    /** This person shared; the partner has not joined. */
    Waiting,

    /** Both shared: the pair key exists and shared content opens. */
    Together,
}

/** The current activity as both stances describe it (ADR-109 item 5). */
internal sealed interface Phase {
    data object Idle : Phase

    /** Proposed by one and not yet joined by the other. */
    data class Proposed(val byMe: Boolean) : Phase

    data object Running : Phase

    /** Paused by either or both: nothing of the activity shows until the one who paused resumes. */
    data class Paused(val byMe: Boolean, val byPartner: Boolean) : Phase

    /** Stopped (or declined) by either: final for this session. */
    data class Ended(val byMe: Boolean) : Phase
}

internal class ActivityView(val session: Session?, val phase: Phase, val position: Int) {
    override fun toString(): String = "ActivityView(redacted)"

    companion object {
        val NONE = ActivityView(null, Phase.Idle, 0)
    }
}

/** One spark, note or invitation. [text] is empty for a partner note this person has not opened yet. */
internal class NoteView(
    val id: MessageId,
    val mine: Boolean,
    private val note: Note,
    val opened: Boolean,
    val myReply: ReplyAnswer?,
    val partnerReply: ReplyAnswer?,
) {
    val kind: NoteKind get() = note.kind
    val line: Int get() = note.line
    val plan: Plan? get() = note.plan
    val text: String get() = if (opened) note.text else ""

    override fun toString(): String = "NoteView(redacted)"
}

/** The boundaries exchange as this phone sees it (ADR-109 item 6). */
internal sealed interface BoundaryStatus {
    /** This person has not shared their map. */
    data object NotShared : BoundaryStatus

    /** Shared; waiting for the partner's map or reply. */
    data object Waiting : BoundaryStatus

    /** The mutual set: topic identifiers both marked Yes or Maybe. */
    class Ready(val mutual: List<Int>) : BoundaryStatus {
        override fun toString(): String = "Ready(redacted)"
    }

    /** The partner's values changed within one run: shown as nothing, with a calm "could not verify". */
    data object CouldNotVerify : BoundaryStatus
}

internal class OpenView(
    val link: Link,
    val heat: HeatLevel,
    val agreed: HeatLevel,
    val activity: ActivityView,
    val notes: List<NoteView>,
    val boundaries: BoundaryStatus,
    val answers: List<Answer>,
) {
    override fun toString(): String = "OpenView(redacted)"
}

/** What the content collections hold once opened with the pair key. Pure; built per emission. */
internal class Content(
    val session: Session?,
    val position: Position?,
    val myStance: Stance?,
    val partnerStance: Stance?,
    val myBoundaries: BoundaryShare?,
    val partnerBoundaries: BoundaryShare?,
    val notes: List<Pair<CollectionItem, Note>>,
    val replies: List<Pair<CollectionItem, nook.feature.intimacy.wire.Reply>>,
) {
    override fun toString(): String = "Content(redacted)"

    companion object {
        val EMPTY = Content(null, null, null, null, null, null, emptyList(), emptyList())
    }
}

/**
 * Pure rules of the space: opening values, the activity phase and the views. Every function is total and runs in
 * O(n) for n items (n bounded by the reads: at most a few registers, and [NOTE_READ] notes).
 */
internal object SpaceModel {
    /** Notes and replies read at most, newest first. */
    const val NOTE_READ = 160

    /** Notes shown at most. */
    const val NOTES_SHOWN = 64

    /** This phone's own notes kept at most; the oldest is removed by the write that passes it. */
    const val MY_NOTES = 32

    /** Opens every content collection's items under [seal]. A value that does not open or parse is skipped. */
    fun open(
        seal: PairSeal,
        activity: List<CollectionItem>,
        stances: List<CollectionItem>,
        boundaries: List<CollectionItem>,
        notes: List<CollectionItem>,
    ): Content {
        fun opened(type: Int, item: CollectionItem): ByteArray? {
            val value = item.value ?: return null
            return (seal.open(type, item.type, value, item.valueByPartner) as? nook.core.common.result.Outcome.Success)
                ?.value
        }
        val sessionItem = activity.firstOrNull { it.id == IntimacyCollections.sessionItem }
        val session = sessionItem?.let { opened(IntimacyCollections.ACTIVITY, it) }?.let(IntimacyWire::decodeSession)
        val position = activity.firstOrNull { it.id == IntimacyCollections.positionItem }
            ?.let { opened(IntimacyCollections.ACTIVITY, it) }?.let(IntimacyWire::decodePosition)
        val (myStance, partnerStance) = personal(stances) { opened(IntimacyCollections.STANCE, it) }
            .let { (mine, theirs) -> mine?.let(IntimacyWire::decodeStance) to theirs?.let(IntimacyWire::decodeStance) }
        val (myShare, partnerShare) = personal(boundaries) { opened(IntimacyCollections.BOUNDARIES, it) }
            .let { (mine, theirs) ->
                mine?.let(IntimacyWire::decodeBoundaries) to theirs?.let(IntimacyWire::decodeBoundaries)
            }
        val noteList = notes.filter { it.type == IntimacyCollections.ITEM_NOTE }.mapNotNull { item ->
            opened(IntimacyCollections.NOTES, item)?.let(IntimacyWire::decodeNote)?.let { item to it }
        }
        val replyList = notes.filter { it.type == IntimacyCollections.ITEM_REPLY }.mapNotNull { item ->
            opened(IntimacyCollections.NOTES, item)?.let(IntimacyWire::decodeReply)?.let { item to it }
        }
        return Content(session, position, myStance, partnerStance, myShare, partnerShare, noteList, replyList)
    }

    /**
     * Each person's value of an owner-written register: the newest identifier per author wins, the same choice on
     * every read (as core:shared PersonalRegister does).
     */
    private fun personal(
        items: List<CollectionItem>,
        open: (CollectionItem) -> ByteArray?,
    ): Pair<ByteArray?, ByteArray?> {
        val mine = items.filter { !it.valueByPartner && it.value != null }.maxByOrNull { it.id }
        val theirs = items.filter { it.valueByPartner }.maxByOrNull { it.id }
        return mine?.let(open) to theirs?.let(open)
    }

    /**
     * The phase of [session] from both stances (ADR-109 item 5). A stance counts only when it names this exact session
     * ([Session.tag]: id, kind, level and seed), so a session rewritten under the same id needs both to join again.
     */
    fun phase(session: Session?, mine: Stance?, partner: Stance?): Phase {
        if (session == null) return Phase.Idle
        val tag = session.tag
        val me = mine?.takeIf { it.about(tag) }
        val them = partner?.takeIf { it.about(tag) }
        val myStop = me?.stopped == true
        val myJoin = me?.joined == true
        val theirJoin = them?.joined == true
        val myPause = me?.paused == true
        val theirPause = them?.paused == true
        return when {
            myStop || them?.stopped == true -> Phase.Ended(byMe = myStop)
            !myJoin && !theirJoin -> Phase.Idle
            !myJoin || !theirJoin -> Phase.Proposed(byMe = myJoin)
            myPause || theirPause -> Phase.Paused(byMe = myPause, byPartner = theirPause)
            else -> Phase.Running
        }
    }

    fun activity(content: Content): ActivityView {
        val session = content.session ?: return ActivityView.NONE
        val phase = phase(session, content.myStance, content.partnerStance)
        val position = content.position?.takeIf { it.session.contentEquals(session.id) }?.index ?: 0
        return ActivityView(session, phase, position)
    }

    /** Notes newest first, at most [NOTES_SHOWN]; a partner note's text shows only once opened here. */
    fun notes(content: Content, record: LocalRecord): List<NoteView> {
        val opened = record.opened.map { MessageId.fromBytes(it) }.toSet()
        val mineReplies = HashMap<MessageId, ReplyAnswer>()
        val theirReplies = HashMap<MessageId, ReplyAnswer>()
        for ((item, reply) in content.replies.sortedBy { it.first.id }) {
            val target = MessageId.fromBytes(reply.invitation) ?: continue
            if (item.valueByPartner) theirReplies[target] = reply.answer else mineReplies[target] = reply.answer
        }
        return content.notes.sortedByDescending { it.first.id }.take(NOTES_SHOWN).map { (item, note) ->
            val mine = !item.valueByPartner
            val isOpen = mine || note.kind == NoteKind.Spark || item.id in opened
            NoteView(
                id = item.id,
                mine = mine,
                note = note,
                opened = isOpen,
                myReply = mineReplies[item.id],
                partnerReply = theirReplies[item.id],
            )
        }
    }

    /**
     * The boundaries status. Ready only when the partner's run is the pinned one (not void), the partner's reply
     * answers this phone's current run, and both values are complete; the comparison is [MutualMatch.matches]. A topic
     * this person no longer marks Yes or Maybe is left out at once, before the new run settles.
     */
    fun boundaries(content: Content, record: LocalRecord, topics: IntArray): BoundaryStatus {
        val run = record.run ?: return BoundaryStatus.NotShared
        val pin = record.pin
        val partner = content.partnerBoundaries
        val mine = content.myBoundaries
        return when {
            pin?.void == true -> BoundaryStatus.CouldNotVerify
            partner == null || pin == null || mine == null -> BoundaryStatus.Waiting
            !partner.runId.contentEquals(pin.runId) || !mine.runId.contentEquals(run.runId) -> BoundaryStatus.Waiting
            else -> {
                val theirReply = partner.reply?.takeIf { it.forRun.contentEquals(run.runId) }
                val myReply = mine.reply?.takeIf { it.forRun.contentEquals(pin.runId) }
                if (theirReply == null || myReply == null) {
                    BoundaryStatus.Waiting
                } else {
                    val match = MutualMatch.matches(myReply.values, theirReply.values)
                    // A topic this phone sent as a random point can match only with negligible probability.
                    val mutual = topics.indices
                        .filter { match[it] && record.answers.getOrNull(it)?.inSet == true }
                        .map { topics[it] }
                    BoundaryStatus.Ready(mutual)
                }
            }
        }
    }

    /** SHA-256 of a run's round-1 values, for the pin. */
    fun hashValues(values: List<ByteArray>): ByteArray =
        MessageDigest.getInstance("SHA-256").apply { values.forEach { update(it) } }.digest()

    /** The private half as a [SecretBytes] copy the caller closes. */
    fun secret(bytes: ByteArray): SecretBytes = SecretBytes.copyOf(bytes)
}
