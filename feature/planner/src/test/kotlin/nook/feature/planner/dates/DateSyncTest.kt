package nook.feature.planner.dates

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.protocol.chat.MessageId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import kotlin.random.Random

/**
 * Dates between two phones over core:shared (ADR-110): the accept-or-propose flow, "the accepted time wins" over a
 * concurrent proposal, orphan proposals, the bound, rule 11 on the wire, and convergence over random interleavings of
 * offline edits with duplicated and reordered messages.
 */
class DateSyncTest {
    private fun TestScope.phones(seed: Long): Triple<PlanPhone, PlanPhone, PlanWire> {
        val a = PlanPhone(rank = 0, test = this, seed = seed)
        val b = PlanPhone(rank = 1, test = this, seed = seed + 1)
        return Triple(a, b, PlanWire(a, b, Random(seed)))
    }

    private fun date(title: String = "Movie night", start: Long = T0, weekly: Boolean = false, zone: ZoneId? = null) =
        (PlanDate.of(title, DateKind.MovieNight, start, weekly, DateReminder.QuarterHour, zone) as DateCheck.Valid).date

    private suspend fun PlanPhone.add(value: PlanDate): MessageId =
        (dates.add(dates.newId(), value) as Outcome.Success).value

    private suspend fun PlanPhone.entry(id: MessageId): DateEntry = listing().entries.single { it.id == id }

    @Test
    fun `a new date waits for the partner, who accepts it, and both see it planned`() = runTest {
        val (a, b, wire) = phones(SEED)
        wire.connect()
        val id = a.add(date())
        settlePlans()
        assertEquals(DateStatus.Waiting, a.entry(id).status)
        assertEquals(DateStatus.NeedsAnswer, b.entry(id).status)
        assertTrue(b.dates.accept(id, b.entry(id).date, T0, null).isSuccess)
        settlePlans()
        for (phone in listOf(a, b)) {
            assertEquals(DateStatus.Planned, phone.entry(id).status)
            assertEquals(T0, phone.entry(id).date.startMillis)
        }
        assertEquals(a.shownDates(), b.shownDates())
        assertTrue(wire.aborts.isEmpty())
    }

    @Test
    fun `a proposal is one register op and accepting it moves the date for both`() = runTest {
        val (a, b, wire) = phones(SEED)
        wire.connect()
        val id = a.add(date())
        settlePlans()
        val dateOps = { phone: PlanPhone ->
            phone.store.allOps(DateCollections.dates.text).count { it.item == id.text }
        }
        val before = dateOps(a)
        assertTrue(b.dates.propose(id, b.entry(id).date, T0 + HOUR).isSuccess)
        settlePlans()
        // Only the proposal register is written: the date itself is not rewritten.
        assertEquals(before, dateOps(a))
        val proposal = DateCollections.proposalIdOf(id).text
        assertTrue(a.store.allOps(DateCollections.dates.text).any { it.item == proposal })
        assertEquals(DateStatus.PartnerProposed(T0 + HOUR), a.entry(id).status)
        assertEquals(DateStatus.Proposed(T0 + HOUR), b.entry(id).status)
        assertTrue(a.dates.accept(id, a.entry(id).date, T0 + HOUR, null).isSuccess)
        settlePlans()
        for (phone in listOf(a, b)) {
            assertEquals(DateStatus.Planned, phone.entry(id).status)
            assertEquals(T0 + HOUR, phone.entry(id).date.startMillis)
        }
        assertEquals(a.shownDates(), b.shownDates())
    }

    @Test
    fun `an acceptance concurrent with a new proposal wins on both phones`() = runTest {
        val (a, b, wire) = phones(SEED)
        wire.connect()
        val id = a.add(date())
        settlePlans()
        assertTrue(b.dates.propose(id, b.entry(id).date, T0 + HOUR).isSuccess)
        settlePlans()
        wire.disconnect()
        // Apart: A accepts B's proposal while B changes its mind and proposes yet another time.
        assertTrue(a.dates.accept(id, a.entry(id).date, T0 + HOUR, null).isSuccess)
        assertTrue(b.dates.propose(id, b.entry(id).date, T0 + 2 * HOUR).isSuccess)
        wire.connect()
        settlePlans()
        for (phone in listOf(a, b)) {
            assertEquals(DateStatus.Planned, phone.entry(id).status)
            assertEquals(T0 + HOUR, phone.entry(id).date.startMillis)
        }
        assertEquals(a.shownDates(), b.shownDates())
    }

    @Test
    fun `a proposal concurrent with the deletion is swept as an orphan`() = runTest {
        val (a, b, wire) = phones(SEED)
        wire.connect()
        val id = a.add(date())
        settlePlans()
        wire.disconnect()
        assertTrue(a.dates.remove(id).isSuccess)
        assertTrue(b.dates.propose(id, b.entry(id).date, T0 + HOUR).isSuccess)
        wire.connect()
        settlePlans()
        assertTrue(a.listing().entries.isEmpty())
        assertEquals(listOf(DateCollections.proposalIdOf(id)), a.listing().orphans)
        assertTrue(a.dates.sweep().isSuccess)
        settlePlans()
        assertTrue(a.listing().orphans.isEmpty())
        assertTrue(b.listing().orphans.isEmpty())
    }

    @Test
    fun `an edit that moves the time starts a new round that waits again, a rename does not`() = runTest {
        val (a, b, wire) = phones(SEED)
        wire.connect()
        val id = a.add(date())
        settlePlans()
        assertTrue(b.dates.accept(id, b.entry(id).date, T0, null).isSuccess)
        settlePlans()
        val zone = ZoneId.of("Europe/London")
        val planned = a.entry(id).date
        val renamed = DateDraft.from(planned, T0, zone).toDate("Film night", zone, false, planned) as DateCheck.Valid
        assertTrue(a.dates.update(id, renamed.date).isSuccess)
        settlePlans()
        assertEquals(DateStatus.Planned, b.entry(id).status)
        val current = a.entry(id).date
        val moved = DateDraft.from(current, T0, zone).let { it.at(T0 + DAY, zone) }
            .toDate("Film night", zone, false, current) as DateCheck.Valid
        assertEquals(current.round + 1, moved.date.round)
        assertTrue(a.dates.update(id, moved.date).isSuccess)
        settlePlans()
        assertEquals(DateStatus.NeedsAnswer, b.entry(id).status)
        assertEquals(DateStatus.Waiting, a.entry(id).status)
    }

    @Test
    fun `rule 11 - with local time not shared no zone leaves the phone, even for a weekly date`() = runTest {
        val (a, b, wire) = phones(SEED)
        wire.connect()
        val zone = ZoneId.of("Asia/Kolkata")
        val draft = DateDraft(DateKind.SleepCall, epochDay = 20_000, minuteOfDay = 22 * 60, weekly = true)
        val off = draft.toDate("Sleep call", zone, zoneSharingAllowed = false, existing = null) as DateCheck.Valid
        assertNull(off.date.zone)
        val id = a.add(off.date)
        settlePlans()
        assertNull(b.entry(id).date.zone)
        val zoneBytes = zone.id.toByteArray(Charsets.US_ASCII)
        assertFalse(wire.delivered.any { it.contains(zoneBytes) })
        // A one-off date never carries a zone, whatever the setting.
        val once = draft.copy(weekly = false).toDate("Call", zone, zoneSharingAllowed = true, existing = null)
        assertNull((once as DateCheck.Valid).date.zone)
        // Shared: the weekly date carries the zone the partner already sees in Two Skies.
        val on = draft.toDate("Sleep call", zone, zoneSharingAllowed = true, existing = null) as DateCheck.Valid
        a.add(on.date)
        settlePlans()
        assertTrue(wire.delivered.any { it.contains(zoneBytes) })
        // An edit by someone who does not share drops a stored zone.
        val edited = draft.toDate("Sleep call", zone, zoneSharingAllowed = false, existing = on.date) as DateCheck.Valid
        assertNull(edited.date.zone)
    }

    @Test
    fun `rule 11 - accepting or moving a date with local time not shared never sends the stored zone`() = runTest {
        val (a, b, wire) = phones(SEED)
        wire.connect()
        val zone = ZoneId.of("Asia/Kolkata")
        val zoneBytes = zone.id.toByteArray(Charsets.US_ASCII)
        val draft = DateDraft(DateKind.SleepCall, epochDay = 20_000, minuteOfDay = 22 * 60, weekly = true)
        // Saved while A shared local time: the weekly date carries A's zone.
        val on = draft.toDate("Sleep call", zone, zoneSharingAllowed = true, existing = null) as DateCheck.Valid
        val id = a.add(on.date)
        settlePlans()
        assertEquals(zone, b.entry(id).date.zone)
        // A turns sharing off. B proposes another time; A accepts it, then moves it: no write carries the zone.
        val mark = wire.delivered.size
        assertTrue(b.dates.propose(id, b.entry(id).date, on.date.startMillis + HOUR).isSuccess)
        settlePlans()
        assertTrue(a.dates.accept(id, a.entry(id).date, on.date.startMillis + HOUR, anchor = null).isSuccess)
        settlePlans()
        assertNull(b.entry(id).date.zone)
        assertEquals(DateStatus.Planned, b.entry(id).status)
        assertTrue(a.dates.update(id, a.entry(id).date.movedTo(on.date.startMillis + DAY, anchor = null)).isSuccess)
        settlePlans()
        assertNull(b.entry(id).date.zone)
        assertFalse(wire.delivered.drop(mark).any { it.contains(zoneBytes) })
        // Sharing on again: an accept carries the accepting phone's zone; a one-off date never does.
        assertTrue(b.dates.accept(id, b.entry(id).date, b.entry(id).date.startMillis, anchor = zone).isSuccess)
        settlePlans()
        assertEquals(zone, a.entry(id).date.zone)
        val once = a.add(date(start = T0))
        assertTrue(a.dates.accept(once, a.entry(once).date, T0, anchor = zone).isSuccess)
        assertNull(a.entry(once).date.zone)
    }

    @Test
    fun `accept and delete remove only a proposal at the proposal identifier, never a date placed there`() = runTest {
        val (a, b, wire) = phones(SEED)
        wire.connect()
        val id = a.add(date())
        // A misbehaving partner build adds a date whose identifier is the first date's proposal identifier.
        val planted = DateCollections.proposalIdOf(id)
        val written = b.engine.change(DateCollections.dates) {
            add(planted, DateCollections.ITEM_DATE)
            setValue(planted, DateCodec.encode(date(title = "Other")))
        }
        assertTrue(written.isSuccess)
        settlePlans()
        assertTrue(a.listing().entries.any { it.id == planted })
        assertTrue(a.dates.accept(id, a.entry(id).date, T0, null).isSuccess)
        settlePlans()
        assertTrue(a.listing().entries.any { it.id == planted })
        assertTrue(a.dates.remove(id).isSuccess)
        settlePlans()
        assertEquals(listOf(planted), a.listing().entries.map { it.id })
        assertEquals(listOf(planted), b.listing().entries.map { it.id })
    }

    @Test
    fun `this phone refuses its own add at the bound`() = runTest {
        val (a, _, _) = phones(SEED)
        repeat(DateLimits.MAX_DATES) { a.add(date(start = T0 + it * HOUR)) }
        val refused = a.dates.add(a.dates.newId(), date())
        assertEquals(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED, (refused as Outcome.Failure).error.code)
        assertFalse(a.listing().canAdd)
    }

    @Test
    fun `random offline edits on both phones always converge`() = runTest {
        repeat(ROUNDS) { round ->
            val seed = SEED + round
            val random = Random(seed)
            val (a, b, wire) = phones(seed)
            repeat(PARTITIONS) {
                wire.connect(duplicate = random.nextInt(0, 4), reorder = random.nextInt(0, 4))
                settlePlans()
                wire.disconnect()
                repeat(random.nextInt(1, STEPS)) {
                    val phone = if (random.nextBoolean()) a else b
                    act(phone, random)
                }
            }
            wire.connect()
            settlePlans()
            assertEquals("round $round", a.shownDates(), b.shownDates())
            assertTrue("round $round", wire.aborts.isEmpty())
            // Applying the same state again changes nothing (idempotent replays).
            wire.connect(duplicate = 1)
            settlePlans()
            assertEquals("round $round replay", a.shownDates(), b.shownDates())
        }
    }

    private suspend fun act(phone: PlanPhone, random: Random) {
        val entries = phone.listing().entries
        val pick = entries.randomOrNull(random)
        when (if (pick == null) 0 else random.nextInt(5)) {
            0 -> phone.add(date(title = "Date ${random.nextInt(100)}", start = T0 + random.nextInt(48) * HOUR))
            1 -> pick?.let { phone.dates.update(it.id, it.date.movedTo(T0 + random.nextInt(48) * HOUR, null)) }
            2 -> pick?.let { phone.dates.propose(it.id, it.date, T0 + random.nextInt(48) * HOUR) }
            3 -> pick?.let {
                val at = (it.status as? DateStatus.PartnerProposed)?.startMillis ?: it.date.startMillis
                phone.dates.accept(it.id, it.date, at, null)
            }
            else -> pick?.let { phone.dates.remove(it.id) }
        }
    }

    private fun ByteArray.contains(needle: ByteArray): Boolean =
        (0..size - needle.size).any { start -> needle.indices.all { this[start + it] == needle[it] } }

    private companion object {
        const val SEED = 110L
        const val ROUNDS = 12
        const val PARTITIONS = 4
        const val STEPS = 8
        const val HOUR = 3_600_000L
        const val DAY = 24 * HOUR
        val T0: Long = Instant.parse("2027-01-10T18:00:00Z").toEpochMilli()
    }
}
