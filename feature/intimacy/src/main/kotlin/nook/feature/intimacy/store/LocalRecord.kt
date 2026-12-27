package nook.feature.intimacy.store

import nook.feature.intimacy.crypto.MutualMatch
import nook.feature.intimacy.wire.ByteReader
import nook.feature.intimacy.wire.ByteWriter
import nook.feature.intimacy.wire.HeatLevel

/** One answer on the boundaries map. Never leaves this phone (ADR-109 item 6). */
internal enum class Answer(val code: Int) {
    Unset(0),
    Yes(1),
    Maybe(2),
    No(3),
    ;

    val inSet: Boolean get() = this == Yes || this == Maybe

    companion object {
        fun of(code: Int): Answer? = entries.firstOrNull { it.code == code }
    }
}

/** This phone's current boundaries run: its secret scalar and the round-1 values it published. */
internal class BoundaryRun(val runId: ByteArray, val scalar: ByteArray, val round1: List<ByteArray>) {
    override fun toString(): String = "BoundaryRun(redacted)"
}

/**
 * The partner's run this phone answered, pinned at first sight (commit-reveal style): a later value with the same run
 * identifier but other round-1 bytes, or another reply to the same run of this phone, marks it [void] (tampering).
 */
internal class PartnerPin(
    val runId: ByteArray,
    val round1Hash: ByteArray,
    /** This phone's run the reply below answers; null until a reply was seen. */
    val replyFor: ByteArray?,
    val replyHash: ByteArray?,
    val void: Boolean,
) {
    override fun toString(): String = "PartnerPin(redacted)"
}

/**
 * Everything Intimacy Mode keeps on this phone alone, sealed under the Intimacy key in its own file (ADR-109 item 2):
 * the X25519 private half of the pair key, the heat level, the boundaries answers and run, and which notes were opened.
 * Not a database: no other module has a DAO, a query or a path to it.
 */
internal class LocalRecord(
    val agreementPrivate: ByteArray,
    val heat: HeatLevel,
    val answers: List<Answer>,
    val run: BoundaryRun?,
    val pin: PartnerPin?,
    /** Partner notes this person opened, oldest first, at most [MAX_OPENED]. */
    val opened: List<ByteArray>,
) {
    init {
        require(answers.size == TOPICS) { "Invariant: answer count" }
        require(opened.size <= MAX_OPENED) { "Invariant: opened count" }
    }

    fun copy(
        heat: HeatLevel = this.heat,
        answers: List<Answer> = this.answers,
        run: BoundaryRun? = this.run,
        pin: PartnerPin? = this.pin,
        opened: List<ByteArray> = this.opened,
    ): LocalRecord = LocalRecord(agreementPrivate, heat, answers, run, pin, opened)

    /** Wipes the arrays this record owns; best effort on the JVM (SecretBytes rules). */
    fun wipe() {
        agreementPrivate.fill(0)
        run?.scalar?.fill(0)
    }

    override fun toString(): String = "LocalRecord(redacted)"

    companion object {
        const val TOPICS = MutualMatch.MAX_TOPICS
        const val MAX_OPENED = 64
        const val KEY_SIZE = 32
        const val ID_SIZE = 16
        const val HASH_SIZE = 32

        fun fresh(agreementPrivate: ByteArray): LocalRecord =
            LocalRecord(agreementPrivate, HeatLevel.Romantic, List(TOPICS) { Answer.Unset }, null, null, emptyList())
    }
}

/**
 * The record's bytes (version 1, big-endian, nothing may follow). Total: [decode] gives null for anything it cannot
 * read, never an exception. Bounded: at most [MAX_SIZE] bytes. O(n).
 */
internal object LocalRecordCodec {
    const val MAX_SIZE = 8 * 1024
    private const val VERSION = 1

    fun encode(record: LocalRecord): ByteArray = ByteWriter().apply {
        u8(VERSION)
        bytes(record.agreementPrivate)
        u8(record.heat.code)
        record.answers.forEach { u8(it.code) }
        val run = record.run
        u8(if (run == null) 0 else 1)
        if (run != null) {
            bytes(run.runId)
            bytes(run.scalar)
            u8(run.round1.size)
            run.round1.forEach { bytes(it) }
        }
        val pin = record.pin
        u8(if (pin == null) 0 else 1)
        if (pin != null) {
            bytes(pin.runId)
            bytes(pin.round1Hash)
            val reply = pin.replyFor
            val replyHash = pin.replyHash
            u8(if (reply != null && replyHash != null) 1 else 0)
            if (reply != null && replyHash != null) {
                bytes(reply)
                bytes(replyHash)
            }
            u8(if (pin.void) 1 else 0)
        }
        u8(record.opened.size)
        record.opened.forEach { bytes(it) }
    }.toByteArray()

    @Suppress("ReturnCount") // A total parser: each bound is its own refusal.
    fun decode(bytes: ByteArray): LocalRecord? {
        if (bytes.size > MAX_SIZE) return null
        val reader = ByteReader(bytes)
        if (reader.u8() != VERSION) return null
        val key = reader.bytes(LocalRecord.KEY_SIZE) ?: return null
        val heat = reader.u8()?.let(HeatLevel::of) ?: return null
        val answers = List(LocalRecord.TOPICS) { reader.u8()?.let(Answer::of) ?: return null }
        val run = when (reader.u8()) {
            0 -> null
            1 -> readRun(reader) ?: return null
            else -> return null
        }
        val pin = when (reader.u8()) {
            0 -> null
            1 -> readPin(reader) ?: return null
            else -> return null
        }
        val count = reader.u8() ?: return null
        if (count > LocalRecord.MAX_OPENED) return null
        val opened = List(count) { reader.bytes(LocalRecord.ID_SIZE) ?: return null }
        if (!reader.atEnd) return null
        return LocalRecord(key, heat, answers, run, pin, opened)
    }

    private fun readRun(reader: ByteReader): BoundaryRun? {
        val runId = reader.bytes(LocalRecord.ID_SIZE) ?: return null
        val scalar = reader.bytes(LocalRecord.KEY_SIZE) ?: return null
        val count = reader.u8() ?: return null
        if (count != LocalRecord.TOPICS) return null
        val round1 = List(count) { reader.bytes(MutualMatch.VALUE_SIZE) ?: return null }
        return BoundaryRun(runId, scalar, round1)
    }

    private fun readPin(reader: ByteReader): PartnerPin? {
        val runId = reader.bytes(LocalRecord.ID_SIZE) ?: return null
        val hash = reader.bytes(LocalRecord.HASH_SIZE) ?: return null
        var replyFor: ByteArray? = null
        var replyHash: ByteArray? = null
        when (reader.u8()) {
            0 -> Unit
            1 -> {
                replyFor = reader.bytes(LocalRecord.ID_SIZE) ?: return null
                replyHash = reader.bytes(LocalRecord.HASH_SIZE) ?: return null
            }
            else -> return null
        }
        val void = when (reader.u8()) {
            0 -> false
            1 -> true
            else -> return null
        }
        return PartnerPin(runId, hash, replyFor, replyHash, void)
    }
}
