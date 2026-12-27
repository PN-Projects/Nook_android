package nook.feature.intimacy.wire

import nook.core.crypto.ConstantTime
import nook.core.crypto.primitive.Sha256
import nook.core.games.DeckFormat
import nook.feature.intimacy.crypto.MutualMatch

/**
 * Heat levels (INTIMACY_MODE.md section 3.2), chosen by each person; an activity uses the lower of the two. Built-in
 * content stops at [Spicy] and stays non-graphic. [category] is the deck column of the level.
 */
internal enum class HeatLevel(val code: Int, val category: String) {
    Romantic(1, "romantic"),
    Flirty(2, "flirty"),
    Sensual(3, "sensual"),
    Spicy(4, "spicy"),
    ;

    companion object {
        fun of(code: Int): HeatLevel? = entries.firstOrNull { it.code == code }

        fun ofCategory(category: String): HeatLevel? = entries.firstOrNull { it.category == category }

        /** The level both agreed to: the lower of the two choices (the partner's unknown means the gentlest). */
        fun agreed(mine: HeatLevel, partner: HeatLevel?): HeatLevel =
            if (partner == null) Romantic else entries[minOf(mine.ordinal, partner.ordinal)]
    }
}

/**
 * The feature's shared values (PROTOCOL.md section 12.5, types 0x0601 to 0x0605). Big-endian, version 1, nothing may
 * follow. Every decoder is total: any bytes give a value or null (skipped, never shown), never an exception. Values of
 * 0x0602 to 0x0605 travel sealed ([nook.feature.intimacy.crypto.PairSeal]); these are their plaintexts.
 */
internal object IntimacyWire {
    const val VERSION = 1
    const val ID_SIZE = 16
    const val KEY_SIZE = 32
    const val SEED_SIZE = 16

    /** Text of a note or invitation: 1 to [MAX_TEXT_CHARS] characters, at most [MAX_LINES] lines. */
    const val MAX_TEXT_CHARS = 280
    const val MAX_TEXT_BYTES = MAX_TEXT_CHARS * 4
    const val MAX_LINES = 10

    /**
     * Every 0x0605 plaintext (spark, note, invitation or reply) is zero-padded to this size before sealing, the largest
     * note (header and 1,120 text bytes), so the sealed size tells nothing about its kind or length (security review).
     */
    const val NOTES_PLAIN_SIZE = 6 + MAX_TEXT_BYTES

    // ---- 0x0601: the public key of this phone's Intimacy tier, in the clear (it is the invitation).

    fun encodeKey(publicKey: ByteArray): ByteArray {
        require(publicKey.size == KEY_SIZE) { "Invariant: key size" }
        return byteArrayOf(VERSION.toByte()) + publicKey
    }

    fun decodeKey(bytes: ByteArray): ByteArray? {
        if (bytes.size != 1 + KEY_SIZE || bytes[0].toInt() != VERSION) return null
        val key = bytes.copyOfRange(1, bytes.size)
        return key.takeUnless { ConstantTime.isAllZero(it) }
    }

    // ---- 0x0602 item 1: the current activity.

    fun encodeSession(session: Session): ByteArray = ByteWriter().apply {
        u8(VERSION)
        bytes(session.id)
        u8(session.kind.code)
        u8(session.level.code)
        bytes(session.seed)
    }.toByteArray()

    fun decodeSession(bytes: ByteArray): Session? {
        val reader = ByteReader(bytes)
        if (reader.u8() != VERSION) return null
        val id = reader.bytes(ID_SIZE) ?: return null
        val kind = reader.u8()?.let(ActivityKind::of) ?: return null
        val level = reader.u8()?.let(HeatLevel::of) ?: return null
        val seed = reader.bytes(SEED_SIZE) ?: return null
        return if (reader.atEnd) Session(id, kind, level, seed) else null
    }

    // ---- 0x0602 item 2: the card position of the current activity.

    fun encodePosition(position: Position): ByteArray = ByteWriter().apply {
        u8(VERSION)
        bytes(position.session)
        u16(position.index)
    }.toByteArray()

    fun decodePosition(bytes: ByteArray): Position? {
        val reader = ByteReader(bytes)
        if (reader.u8() != VERSION) return null
        val session = reader.bytes(ID_SIZE) ?: return null
        val index = reader.u16() ?: return null
        return if (reader.atEnd) Position(session, index) else null
    }

    // ---- 0x0603: one person's heat level and stance.

    fun encodeStance(stance: Stance): ByteArray = ByteWriter().apply {
        u8(VERSION)
        u8(stance.heat.code)
        bytes(stance.session)
        u8(stance.flags)
    }.toByteArray()

    fun decodeStance(bytes: ByteArray): Stance? {
        val reader = ByteReader(bytes)
        if (reader.u8() != VERSION) return null
        val heat = reader.u8()?.let(HeatLevel::of) ?: return null
        val session = reader.bytes(ID_SIZE) ?: return null
        val flags = reader.u8() ?: return null
        if (flags and Stance.KNOWN_FLAGS.inv() != 0 || !reader.atEnd) return null
        return Stance(heat, session, flags)
    }

    // ---- 0x0604: one person's boundaries exchange.

    fun encodeBoundaries(share: BoundaryShare): ByteArray = ByteWriter().apply {
        u8(VERSION)
        bytes(share.runId)
        u8(share.round1.size)
        share.round1.forEach { bytes(it) }
        val reply = share.reply
        u8(if (reply == null) 0 else 1)
        if (reply != null) {
            bytes(reply.forRun)
            u8(reply.values.size)
            reply.values.forEach { bytes(it) }
        }
    }.toByteArray()

    @Suppress("ReturnCount") // A total parser: each bound is its own refusal.
    fun decodeBoundaries(bytes: ByteArray): BoundaryShare? {
        val reader = ByteReader(bytes)
        if (reader.u8() != VERSION) return null
        val runId = reader.bytes(ID_SIZE) ?: return null
        val round1 = readValues(reader) ?: return null
        val reply = when (reader.u8()) {
            0 -> null
            1 -> {
                val forRun = reader.bytes(ID_SIZE) ?: return null
                BoundaryReply(forRun, readValues(reader) ?: return null)
            }
            else -> return null
        }
        return if (reader.atEnd) BoundaryShare(runId, round1, reply) else null
    }

    private fun readValues(reader: ByteReader): List<ByteArray>? {
        val count = reader.u8() ?: return null
        if (count != MutualMatch.MAX_TOPICS) return null
        return List(count) { reader.bytes(MutualMatch.VALUE_SIZE) ?: return null }
    }

    // ---- 0x0605 item 1: a spark, a note or an invitation.

    fun encodeNote(note: Note): ByteArray {
        val text = note.text.toByteArray(Charsets.UTF_8)
        return padded(
            ByteWriter().apply {
                u8(VERSION)
                u8(note.kind.code)
                u8(note.line)
                u8(note.plan?.code ?: 0)
                u16(text.size)
                bytes(text)
            }.toByteArray(),
        )
    }

    @Suppress("ReturnCount") // A total parser: each bound is its own refusal.
    fun decodeNote(bytes: ByteArray): Note? {
        val reader = unpadded(bytes) ?: return null
        if (reader.u8() != VERSION) return null
        val kind = reader.u8()?.let(NoteKind::of) ?: return null
        val line = reader.u8() ?: return null
        val planCode = reader.u8() ?: return null
        val length = reader.u16() ?: return null
        if (length > MAX_TEXT_BYTES) return null
        val raw = reader.bytes(length) ?: return null
        if (!reader.restIsZero()) return null
        val text = Utf8.strict(raw) ?: return null
        val plan = if (planCode == 0) null else Plan.of(planCode) ?: return null
        val note = Note(kind, line, plan, text)
        return note.takeIf { it.isValid() }
    }

    // ---- 0x0605 item 2: a reply to an invitation.

    fun encodeReply(reply: Reply): ByteArray = padded(
        ByteWriter().apply {
            u8(VERSION)
            bytes(reply.invitation)
            u8(reply.answer.code)
        }.toByteArray(),
    )

    fun decodeReply(bytes: ByteArray): Reply? {
        val reader = unpadded(bytes) ?: return null
        if (reader.u8() != VERSION) return null
        val invitation = reader.bytes(ID_SIZE) ?: return null
        val answer = reader.u8()?.let(ReplyAnswer::of) ?: return null
        return if (reader.restIsZero()) Reply(invitation, answer) else null
    }

    /** [plain] followed by zeros up to [NOTES_PLAIN_SIZE]; [plain] is zeroed (it may hold note text). O(size). */
    private fun padded(plain: ByteArray): ByteArray {
        check(plain.size <= NOTES_PLAIN_SIZE) { "Invariant: a note fits its padded size" }
        return plain.copyOf(NOTES_PLAIN_SIZE).also { plain.fill(0) }
    }

    /**
     * A reader over a padded 0x0605 plaintext, or null unless [bytes] is exactly [NOTES_PLAIN_SIZE] long. The decoder
     * reads the content, then demands that everything after it is zero ([ByteReader.restIsZero]). O(1).
     */
    private fun unpadded(bytes: ByteArray): ByteReader? =
        if (bytes.size == NOTES_PLAIN_SIZE) ByteReader(bytes) else null

    /** Note and invitation text rules: trimmed, 1 to 280 characters, at most 10 lines, no unsafe characters. */
    fun validText(text: String): Boolean {
        if (text.isEmpty() || text.trim() != text) return false
        if (text.codePointCount(0, text.length) > MAX_TEXT_CHARS) return false
        if (text.count { it == '\n' } >= MAX_LINES) return false
        if (text.toByteArray(Charsets.UTF_8).size > MAX_TEXT_BYTES) return false
        return safeCodePoints(text)
    }

    /** Line breaks allowed; no other control, direction override, isolate or separator, and no lone surrogate. */
    private fun safeCodePoints(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= text.length || !Character.isLowSurrogate(text[i + 1])) return false
                i += 2
                continue
            }
            if (Character.isLowSurrogate(c) || (c != '\n' && DeckFormat.forbidden(c.code))) return false
            i++
        }
        return true
    }
}

/**
 * What a shared activity is: the bundled question cards (part 1), an Intimacy call (part 2, ADR-121 item 1) or the
 * couple's own cards (part 2, ADR-121 item 3). A phone that does not know a kind reads no session (fail closed).
 */
internal enum class ActivityKind(val code: Int) {
    QuestionCards(1),
    Call(2),
    OurCards(3),
    ;

    /** Whether the activity shows cards (a card position moves only for these). */
    val showsCards: Boolean get() = this != Call

    companion object {
        fun of(code: Int): ActivityKind? = entries.firstOrNull { it.code == code }
    }
}

/** The current activity: who proposed it is the person whose stance first joined it. */
internal class Session(id: ByteArray, val kind: ActivityKind, val level: HeatLevel, seed: ByteArray) {
    val id: ByteArray = id.copyOf()
    val seed: ByteArray = seed.copyOf()

    init {
        require(id.size == IntimacyWire.ID_SIZE && seed.size == IntimacyWire.SEED_SIZE) { "Invariant: sizes" }
    }

    private val tagBytes: ByteArray = Sha256.digest(IntimacyWire.encodeSession(this)).copyOf(IntimacyWire.ID_SIZE)

    /**
     * What a [Stance] names (security review): the first 16 bytes of SHA-256 over this session's whole plaintext (id,
     * kind, level, seed). Consent binds to this exact session: one rewritten under the same id (a higher level, say)
     * has another tag, so no earlier join counts for it and each person must join again. O(1).
     */
    val tag: ByteArray get() = tagBytes.copyOf()

    override fun toString(): String = "Session(redacted)"
}

/** Which card of the session's order is showing. */
internal class Position(session: ByteArray, val index: Int) {
    val session: ByteArray = session.copyOf()

    init {
        require(session.size == IntimacyWire.ID_SIZE && index in 0..MAX_INDEX) { "Invariant: position" }
    }

    override fun toString(): String = "Position(redacted)"

    companion object {
        const val MAX_INDEX = 0xFFFF
    }
}

/**
 * One person's heat level and their stance in the session whose [Session.tag] is [session] (all zeros: none). The tag,
 * not the bare id, so a join counts only for the exact session (its level included) the person saw.
 */
internal class Stance(val heat: HeatLevel, session: ByteArray, val flags: Int) {
    val session: ByteArray = session.copyOf()

    init {
        require(session.size == IntimacyWire.ID_SIZE && flags and KNOWN_FLAGS.inv() == 0) { "Invariant: stance" }
    }

    val joined: Boolean get() = flags and JOINED != 0
    val paused: Boolean get() = flags and PAUSED != 0
    val stopped: Boolean get() = flags and STOPPED != 0

    fun about(id: ByteArray): Boolean = session.contentEquals(id)

    override fun toString(): String = "Stance(redacted)"

    companion object {
        const val JOINED = 1
        const val PAUSED = 2
        const val STOPPED = 4
        const val KNOWN_FLAGS = JOINED or PAUSED or STOPPED
        val NONE = ByteArray(IntimacyWire.ID_SIZE)
    }
}

/** This phone's reply in the boundaries exchange: its round 2 over the partner's run [forRun]. */
internal class BoundaryReply(forRun: ByteArray, values: List<ByteArray>) {
    val forRun: ByteArray = forRun.copyOf()
    val values: List<ByteArray> = values.map { it.copyOf() }

    override fun toString(): String = "BoundaryReply(redacted)"
}

/** One person's boundaries register: their run's round 1 and, once they answered the partner's run, round 2. */
internal class BoundaryShare(runId: ByteArray, round1: List<ByteArray>, val reply: BoundaryReply?) {
    val runId: ByteArray = runId.copyOf()
    val round1: List<ByteArray> = round1.map { it.copyOf() }

    override fun toString(): String = "BoundaryShare(redacted)"
}

internal enum class NoteKind(val code: Int) {
    Spark(1),
    Note(2),
    Invitation(3),
    ;

    companion object {
        fun of(code: Int): NoteKind? = entries.firstOrNull { it.code == code }
    }
}

/** When an invitation is for, in words both phones read in their own day (no zone is ever sent). */
internal enum class Plan(val code: Int) {
    Tonight(1),
    Tomorrow(2),
    Weekend(3),
    ;

    companion object {
        fun of(code: Int): Plan? = entries.firstOrNull { it.code == code }
    }
}

/**
 * A spark (a bundled line, [line] 1 to [SPARK_LINES], no text), a note (text) or an invitation (a [plan] and optional
 * text). Small and bounded: at most 1,126 bytes before sealing.
 */
internal class Note(val kind: NoteKind, val line: Int, val plan: Plan?, val text: String) {
    fun isValid(): Boolean = when (kind) {
        NoteKind.Spark -> line in 1..SPARK_LINES && plan == null && text.isEmpty()
        NoteKind.Note -> line == 0 && plan == null && IntimacyWire.validText(text)
        NoteKind.Invitation -> line == 0 && plan != null && (text.isEmpty() || IntimacyWire.validText(text))
    }

    override fun toString(): String = "Note(redacted)"

    companion object {
        /** Bundled spark lines (string resources, in order). */
        const val SPARK_LINES = 8
    }
}

internal enum class ReplyAnswer(val code: Int) {
    Yes(1),
    NotTonight(2),
    AnotherTime(3),
    ;

    companion object {
        fun of(code: Int): ReplyAnswer? = entries.firstOrNull { it.code == code }
    }
}

/** A reply to the invitation [invitation] (its item identifier). One per person per invitation. */
internal class Reply(invitation: ByteArray, val answer: ReplyAnswer) {
    val invitation: ByteArray = invitation.copyOf()

    override fun toString(): String = "Reply(redacted)"
}

/** Strict UTF-8: malformed input gives null rather than replacement characters. */
internal object Utf8 {
    fun strict(bytes: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
            .decode(java.nio.ByteBuffer.wrap(bytes))
            .toString()
    } catch (_: java.nio.charset.CharacterCodingException) {
        null
    }
}
