package nook.feature.intimacy.wire

import nook.core.protocol.shared.SharedCodec
import nook.feature.intimacy.crypto.MutualMatch
import nook.feature.intimacy.crypto.PairSeal
import nook.feature.intimacy.store.Answer
import nook.feature.intimacy.store.BoundaryRun
import nook.feature.intimacy.store.LocalRecord
import nook.feature.intimacy.store.LocalRecordCodec
import nook.feature.intimacy.store.PartnerPin
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * The feature's value codecs and its local record (PROTOCOL.md section 12.5, ADR-109): seeded round trips, golden
 * shapes, size bounds that fit one shared value after sealing, and fuzzing that never throws.
 */
class IntimacyWireTest {
    private val random = Random(109)

    private fun id(): ByteArray = random.nextBytes(IntimacyWire.ID_SIZE)

    private fun values(): List<ByteArray> = List(MutualMatch.MAX_TOPICS) { random.nextBytes(MutualMatch.VALUE_SIZE) }

    @Test
    fun `values round trip`() {
        repeat(RUNS) {
            val key = random.nextBytes(32).also { it[0] = 1 }
            assertArrayEquals(key, IntimacyWire.decodeKey(IntimacyWire.encodeKey(key)))

            val session = Session(id(), ActivityKind.QuestionCards, HeatLevel.entries.random(random), id())
            val s = requireNotNull(IntimacyWire.decodeSession(IntimacyWire.encodeSession(session)))
            assertArrayEquals(session.id, s.id)
            assertEquals(session.level, s.level)
            assertArrayEquals(session.seed, s.seed)

            val position = Position(id(), random.nextInt(0, Position.MAX_INDEX + 1))
            assertEquals(position.index, IntimacyWire.decodePosition(IntimacyWire.encodePosition(position))?.index)

            val stance = Stance(HeatLevel.entries.random(random), id(), random.nextInt(0, Stance.KNOWN_FLAGS + 1))
            val st = IntimacyWire.decodeStance(IntimacyWire.encodeStance(stance))
            assertEquals(stance.flags, st?.flags)
            assertEquals(stance.heat, st?.heat)

            val share = BoundaryShare(id(), values(), if (random.nextBoolean()) BoundaryReply(id(), values()) else null)
            val sh = IntimacyWire.decodeBoundaries(IntimacyWire.encodeBoundaries(share))
            assertArrayEquals(share.runId, sh?.runId)
            assertEquals(share.reply == null, sh?.reply == null)

            val reply = Reply(id(), ReplyAnswer.entries.random(random))
            assertEquals(reply.answer, IntimacyWire.decodeReply(IntimacyWire.encodeReply(reply))?.answer)
        }
    }

    @Test
    fun `notes round trip and keep their rules`() {
        val note = Note(NoteKind.Note, 0, null, "Can't wait for tonight 🌙\nSee you soon")
        assertEquals(note.text, IntimacyWire.decodeNote(IntimacyWire.encodeNote(note))?.text)
        val spark = Note(NoteKind.Spark, 3, null, "")
        assertEquals(3, IntimacyWire.decodeNote(IntimacyWire.encodeNote(spark))?.line)
        val invitation = Note(NoteKind.Invitation, 0, Plan.Weekend, "")
        assertEquals(Plan.Weekend, IntimacyWire.decodeNote(IntimacyWire.encodeNote(invitation))?.plan)
        // Invalid notes are refused by the receiver even if a partner build writes them.
        assertNull(IntimacyWire.decodeNote(IntimacyWire.encodeNote(Note(NoteKind.Spark, 0, null, ""))))
        assertNull(IntimacyWire.decodeNote(IntimacyWire.encodeNote(Note(NoteKind.Note, 0, null, " padded"))))
        assertNull(IntimacyWire.decodeNote(IntimacyWire.encodeNote(Note(NoteKind.Note, 0, null, "a\u202Eb"))))
        assertNull(IntimacyWire.decodeNote(IntimacyWire.encodeNote(Note(NoteKind.Note, 0, null, "x".repeat(281)))))
        assertFalse(IntimacyWire.validText("a\tb"))
        assertTrue(IntimacyWire.validText("x".repeat(280)))
    }

    @Test
    fun `every sealed value fits one shared value`() {
        val largest = IntimacyWire.encodeBoundaries(BoundaryShare(id(), values(), BoundaryReply(id(), values())))
        assertTrue(largest.size + PairSeal.OVERHEAD <= SharedCodec.MAX_VALUE)
        val note = IntimacyWire.encodeNote(Note(NoteKind.Note, 0, null, "😀".repeat(140)))
        assertTrue(note.size + PairSeal.OVERHEAD <= SharedCodec.MAX_VALUE)
    }

    @Test
    fun `sparks, notes and replies seal to one size`() {
        // Security review: the sealed size must not tell a spark from a note or a reply, nor a note's length.
        val values = listOf(
            IntimacyWire.encodeNote(Note(NoteKind.Spark, 3, null, "")),
            IntimacyWire.encodeNote(Note(NoteKind.Note, 0, null, "hi")),
            IntimacyWire.encodeNote(Note(NoteKind.Note, 0, null, "😀".repeat(280))),
            IntimacyWire.encodeNote(Note(NoteKind.Invitation, 0, Plan.Tonight, "")),
            IntimacyWire.encodeReply(Reply(id(), ReplyAnswer.AnotherTime)),
        )
        assertTrue(values.all { it.size == IntimacyWire.NOTES_PLAIN_SIZE })
        // Non-zero padding, or any other length, is refused.
        val spark = values.first()
        assertNull(IntimacyWire.decodeNote(spark.copyOf().also { it[it.size - 1] = 1 }))
        assertNull(IntimacyWire.decodeNote(spark.copyOf(spark.size - 1)))
        val reply = values.last()
        assertNull(IntimacyWire.decodeReply(reply.copyOf().also { it[100] = 1 }))
        assertEquals(ReplyAnswer.AnotherTime, IntimacyWire.decodeReply(reply)?.answer)
        assertEquals(3, IntimacyWire.decodeNote(spark)?.line)
    }

    @Test
    fun `decoders are total over random and truncated bytes`() {
        val samples = listOf(
            IntimacyWire.encodeKey(ByteArray(32) { 1 }),
            IntimacyWire.encodeSession(Session(id(), ActivityKind.QuestionCards, HeatLevel.Spicy, id())),
            IntimacyWire.encodePosition(Position(id(), 3)),
            IntimacyWire.encodeStance(Stance(HeatLevel.Flirty, id(), Stance.JOINED)),
            IntimacyWire.encodeBoundaries(BoundaryShare(id(), values(), BoundaryReply(id(), values()))),
            IntimacyWire.encodeNote(Note(NoteKind.Note, 0, null, "hello")),
            IntimacyWire.encodeReply(Reply(id(), ReplyAnswer.Yes)),
        )
        repeat(FUZZ) {
            val bytes = if (random.nextBoolean()) {
                random.nextBytes(random.nextInt(0, 1800))
            } else {
                val base = samples.random(random)
                val cut = base.copyOf(random.nextInt(0, base.size + 2))
                if (cut.isNotEmpty()) cut[random.nextInt(cut.size)] = random.nextInt().toByte()
                cut
            }
            IntimacyWire.decodeKey(bytes)
            IntimacyWire.decodeSession(bytes)
            IntimacyWire.decodePosition(bytes)
            IntimacyWire.decodeStance(bytes)
            IntimacyWire.decodeBoundaries(bytes)
            IntimacyWire.decodeNote(bytes)
            IntimacyWire.decodeReply(bytes)
            LocalRecordCodec.decode(bytes)
        }
        // Trailing bytes are refused.
        assertNull(IntimacyWire.decodeReply(samples.last() + 0))
        assertNull(IntimacyWire.decodeKey(ByteArray(33)))
    }

    @Test
    fun `the local record round trips`() {
        repeat(RUNS) {
            val record = LocalRecord(
                agreementPrivate = random.nextBytes(32),
                heat = HeatLevel.entries.random(random),
                answers = List(LocalRecord.TOPICS) { Answer.entries.random(random) },
                run = if (random.nextBoolean()) BoundaryRun(id(), random.nextBytes(32), values()) else null,
                pin = if (random.nextBoolean()) {
                    PartnerPin(id(), random.nextBytes(32), id(), random.nextBytes(32), random.nextBoolean())
                } else {
                    null
                },
                opened = List(random.nextInt(0, LocalRecord.MAX_OPENED + 1)) { id() },
            )
            val bytes = LocalRecordCodec.encode(record)
            assertTrue(bytes.size <= LocalRecordCodec.MAX_SIZE)
            val back = requireNotNull(LocalRecordCodec.decode(bytes))
            assertArrayEquals(bytes, LocalRecordCodec.encode(back))
            assertNull(LocalRecordCodec.decode(bytes + 0))
        }
    }

    private companion object {
        const val RUNS = 50
        const val FUZZ = 3000
    }
}
