package nook.feature.play.daily

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * The daily question between two phones over the shared collections engine (FR-LD-11, ADR-095): nothing is sent
 * before someone answers, the first answer does not leak before the partner commits (every payload inspected), both
 * answers appear verified after the exchange, a changed reveal is caught, the day window holds across the widest
 * time-zone gap, and old days are removed from both phones.
 */
class DailyQuestionsTest {
    private fun TestScope.phones(
        startMillis: Long = NOON_UTC,
        zoneA: ZoneId = ZoneId.of("Asia/Kolkata"),
        zoneB: ZoneId = ZoneId.of("Europe/London"),
    ): Triple<PlayPhone, PlayPhone, PlayWire> {
        val a = PlayPhone(rank = 0, test = this, seed = SEED, startMillis = startMillis, zone = zoneA)
        val b = PlayPhone(rank = 1, test = this, seed = SEED + 1, startMillis = startMillis, zone = zoneB)
        return Triple(a, b, PlayWire(a, b))
    }

    private suspend fun TestScope.exchange(a: PlayPhone, b: PlayPhone) {
        repeat(ROUNDS) {
            settle()
            assertTrue(a.daily.refresh().isSuccess)
            assertTrue(b.daily.refresh().isSuccess)
        }
        settle()
    }

    private fun Outcome<*>.code(): ErrorCode? = (this as? Outcome.Failure)?.error?.code

    private fun PlayPhone.dailyValues(): List<DailyValue> =
        store.allOps(DailyCollection.id.text).mapNotNull { op -> op.value?.let(DailyCodec::decode) }

    @Test
    fun `nothing is shared until someone answers`() = runTest {
        val (a, b, wire) = phones()
        wire.connect()
        exchange(a, b)
        assertTrue(a.store.allOps(DailyCollection.id.text).isEmpty())
        assertTrue(b.store.allOps(DailyCollection.id.text).isEmpty())
        // Both phones show the same question for the same date, chosen without talking.
        val today = a.today()
        assertEquals(today, b.today())
        assertEquals(ShippedDeck.deck.questionFor(PlayPhone.PAIR_SEED, today).id, a.view(today).question)
        assertEquals(a.view(today).question, b.view(today).question)
        assertEquals(Stage.Unanswered, a.view(today).stage)
    }

    @Test
    fun `the first answer does not leak before the partner commits`() = runTest {
        val (a, b, wire) = phones()
        wire.connect()
        val today = a.today()
        assertTrue(a.daily.answer(today, ANSWER_A).isSuccess)
        exchange(a, b)
        val opening = a.local.records.single()
        // Everything either phone transmitted before B committed: no answer bytes, no nonce, only a commitment.
        val beforeB = wire.sent.toList()
        assertTrue(beforeB.isNotEmpty())
        assertFalse(beforeB.any { it.contains(ANSWER_A.toByteArray(Charsets.UTF_8)) })
        assertFalse(beforeB.any { it.contains(opening.nonce) })
        assertTrue(a.dailyValues().all { it is DailyValue.Commit })
        assertTrue(b.dailyValues().single() is DailyValue.Commit)
        assertEquals(Stage.Waiting, a.view(today).stage)
        assertEquals(Stage.Unanswered, b.view(today).stage)
        assertEquals(Theirs.Answered, b.view(today).theirs)

        assertTrue(b.daily.answer(today, ANSWER_B).isSuccess)
        exchange(a, b)
        assertEquals(Theirs.Revealed(ANSWER_B, a.view(today).question), a.view(today).theirs)
        assertEquals(Theirs.Revealed(ANSWER_A, b.view(today).question), b.view(today).theirs)
        assertEquals(Stage.Ready, a.view(today).stage)
        // Positive control: the inspection does see answers once they are revealed.
        assertTrue(wire.sent.drop(beforeB.size).any { it.contains(ANSWER_A.toByteArray(Charsets.UTF_8)) })
        // The reveal stays behind the tap on each phone, separately.
        assertTrue(a.daily.open(today).isSuccess)
        assertEquals(Stage.Open, a.view(today).stage)
        assertEquals(Stage.Ready, b.view(today).stage)
        assertTrue(wire.aborts.isEmpty())
    }

    @Test
    fun `answers made apart are exchanged at the next session`() = runTest {
        val (a, b, wire) = phones()
        val today = a.today()
        assertTrue(a.daily.answer(today, ANSWER_A).isSuccess)
        assertTrue(b.daily.answer(today, ANSWER_B).isSuccess)
        exchange(a, b)
        assertEquals(Stage.Waiting, a.view(today).stage)
        wire.connect()
        exchange(a, b)
        assertEquals(Theirs.Revealed(ANSWER_B, a.view(today).question), a.view(today).theirs)
        assertEquals(Theirs.Revealed(ANSWER_A, b.view(today).question), b.view(today).theirs)
    }

    @Test
    fun `a reveal changed after the commitment was pinned is never shown`() = runTest {
        val (a, b, wire) = phones()
        wire.connect()
        val today = a.today()
        assertTrue(a.daily.answer(today, ANSWER_A).isSuccess)
        exchange(a, b)
        assertTrue(b.daily.answer(today, ANSWER_B).isSuccess)
        exchange(a, b)
        assertTrue(a.view(today).theirs is Theirs.Revealed)
        // B's phone rewrites its reveal with another answer under the same commitment.
        val record = b.local.records.single()
        val commitment = DailyLedger.commitmentOf(record)
        val forged = DailyValue.Reveal(today, record.question, commitment, record.nonce, "Changed")
        assertTrue(b.engine.change(DailyCollection.id) { setValue(record.item, DailyCodec.encode(forged)) }.isSuccess)
        exchange(a, b)
        assertEquals(Theirs.Unverified, a.view(today).theirs)
        assertTrue(a.daily.open(today).isSuccess)
        assertEquals(Stage.Open, a.view(today).stage)
        assertEquals(Mine.Answered(ANSWER_A), a.view(today).mine)
    }

    @Test
    fun `an answer is final and only today and yesterday are open`() = runTest {
        val (a, _, _) = phones()
        val today = a.today()
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, a.daily.answer(today, "   ").code())
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, a.daily.answer(today - 2, ANSWER_A).code())
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, a.daily.answer(today + 1, ANSWER_A).code())
        assertTrue(a.daily.answer(today, ANSWER_A).isSuccess)
        assertEquals(ErrorCode.STORAGE_CONSTRAINT_VIOLATION, a.daily.answer(today, "Another").code())
        assertTrue(a.daily.answer(today - 1, "Late but here").isSuccess)
    }

    @Test
    fun `partners a date apart can still answer the same question`() = runTest {
        // 10:30 UTC: already Dec 26 in Kiritimati (UTC+14), still Dec 24 at UTC-12. Later both reach a shared window.
        val start = ZonedDateTime.parse("2026-12-25T10:30:00Z").toInstant().toEpochMilli()
        val (a, b, wire) = phones(start, ZoneId.of("Pacific/Kiritimati"), ZoneId.of("Etc/GMT+12"))
        wire.connect()
        assertEquals(2, a.today() - b.today())
        a.clock.millis += 4 * HOUR
        b.clock.millis += 4 * HOUR
        assertEquals(1, a.today() - b.today())
        val target = b.today()
        assertTrue(b.daily.answer(target, ANSWER_B).isSuccess)
        // For A it is yesterday: still open, and the same question.
        assertTrue(a.daily.answer(target, ANSWER_A).isSuccess)
        exchange(a, b)
        assertEquals(a.view(target).question, b.view(target).question)
        assertEquals(Theirs.Revealed(ANSWER_B, a.view(target).question), a.view(target).theirs)
        assertEquals(Theirs.Revealed(ANSWER_A, b.view(target).question), b.view(target).theirs)
    }

    @Test
    fun `days older than sixty are removed from both phones`() = runTest {
        val (a, b, wire) = phones()
        wire.connect()
        val today = a.today()
        assertTrue(a.daily.answer(today, ANSWER_A).isSuccess)
        assertTrue(b.daily.answer(today, ANSWER_B).isSuccess)
        exchange(a, b)
        a.clock.millis += (DailyCalendar.KEEP_DAYS + 1) * DAY
        b.clock.millis += (DailyCalendar.KEEP_DAYS + 1) * DAY
        exchange(a, b)
        assertTrue(a.store.visible(DailyCollection.id.text).isEmpty())
        assertTrue(b.store.visible(DailyCollection.id.text).isEmpty())
        assertTrue(a.local.records.isEmpty() && b.local.records.isEmpty())
        assertTrue(a.board().days.none { it.view.day == today })
    }

    private companion object {
        const val SEED = 95L
        const val ROUNDS = 3
        const val HOUR = 3_600_000L
        const val DAY = 24 * HOUR

        /** 2026-12-25T12:00:00Z. */
        const val NOON_UTC = 1_798_200_000_000L
        const val ANSWER_A = "Pancakes at dawn, then a long walk"
        const val ANSWER_B = "Breakfast in bed and a film"
    }
}
