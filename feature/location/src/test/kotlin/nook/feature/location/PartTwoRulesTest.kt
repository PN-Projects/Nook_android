package nook.feature.location

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.error.NookError
import nook.core.common.result.Outcome
import nook.core.protocol.location.LocationId
import nook.core.protocol.location.LocationMessage
import nook.core.protocol.location.ShareMode
import nook.core.protocol.location.SharePrecision
import nook.core.protocol.location.StopReason
import nook.core.protocol.shared.ProtocolFeatures
import nook.core.rtc.LocationMailbox
import nook.core.rtc.MailboxLocationInbound
import nook.core.rtc.RetainedClear
import nook.core.testing.FakeClock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The pure rules of part 2 (ADR-117): the partner's reach, Find each other's stages, the mailbox route, the ledger. */
@OptIn(ExperimentalCoroutinesApi::class)
class PartTwoRulesTest {
    private fun id(n: Int): LocationId = LocationId.of(ByteArray(LocationId.SIZE) { (n + it + 1).toByte() })!!

    @Test
    fun partnerReachFollowsTheAnnouncedBitsAndParsesTotally() {
        val location = ProtocolFeatures.LOCATION
        val part2 = ProtocolFeatures.LOCATION_MAILBOX
        assertEquals(PartnerReach.None, PartnerReach.of(0))
        assertEquals(PartnerReach.None, PartnerReach.of(location or ProtocolFeatures.ALERTS))
        val noLocation = part2 or ProtocolFeatures.ALERTS
        assertEquals("bit 33 without 31 is nothing", PartnerReach.None, PartnerReach.of(noLocation))
        assertEquals(PartnerReach.Speaks, PartnerReach.of(location or part2))
        assertEquals(PartnerReach.Listens, PartnerReach.of(location or part2 or ProtocolFeatures.ALERTS))
        PartnerReach.entries.forEach { assertEquals(it, PartnerReach.parse(it.stored)) }
        listOf(null, "", "3", "Listens", "22").forEach { assertEquals(PartnerReach.None, PartnerReach.parse(it)) }
        assertFalse(PartnerReach.None.accepts)
        assertTrue(PartnerReach.Speaks.accepts && PartnerReach.Listens.accepts)
    }

    @Test
    fun findStartsOnlyWithBothConsentsAndTakesOnlyThePartnersFindShare() {
        val rules = FindRules()
        assertFalse("no agreement: nothing taken", rules.acceptsUpdate(id(1)))
        rules.asking(id(9), nowMillis = 0)
        assertFalse("asking alone is not agreement", rules.acceptsUpdate(id(1)))
        assertFalse("an answer to another invitation", rules.answered(id(8), accepted = true, partnerShare = id(1)))
        assertTrue(rules.answered(id(9), accepted = true, partnerShare = id(1)))
        assertTrue(rules.active)
        assertTrue(rules.acceptsUpdate(id(1)))
        assertFalse("another share of the partner is refused", rules.acceptsUpdate(id(2)))
        assertTrue(rules.end() is FindStage.Active)
        assertNull(rules.end())

        // The other side: asked, then agreed; the partner's share is learned from its first update.
        assertTrue(rules.asked(id(7), ShareLimits.FIND_MILLIS, nowMillis = 0))
        assertFalse("one at a time", rules.asked(id(6), ShareLimits.FIND_MILLIS, nowMillis = 0))
        assertFalse(rules.acceptsUpdate(id(3)))
        assertFalse(rules.agreed(id(6)))
        assertTrue(rules.agreed(id(7)))
        assertTrue(rules.acceptsUpdate(id(3)))
        assertEquals(id(3), rules.partnerShare)
        assertFalse(rules.acceptsUpdate(id(4)))
    }

    @Test
    fun aDeclineEndsAndInvitationsLapse() {
        val rules = FindRules()
        rules.asking(id(1), nowMillis = 0)
        assertTrue(rules.answered(id(1), accepted = false, partnerShare = null))
        assertNull(rules.stage)
        rules.asking(id(2), nowMillis = 0)
        assertFalse(rules.lapse(ShareLimits.FIND_INVITE_LIFETIME_MILLIS))
        assertTrue(rules.lapse(ShareLimits.FIND_INVITE_LIFETIME_MILLIS + 1))
        assertTrue(rules.asked(id(3), ShareLimits.FIND_MILLIS, nowMillis = 10))
        assertTrue(rules.lapse(ShareLimits.FIND_INVITE_LIFETIME_MILLIS + 11))
        rules.asking(id(4), nowMillis = 0)
        rules.answered(id(4), accepted = true, partnerShare = id(5))
        assertFalse("a running Find never lapses here: its shares end by their own time", rules.lapse(Long.MAX_VALUE))
    }

    @Test
    fun warmerAndColderNeedARealChange() {
        assertEquals(FindTrend.Steady, FindGuide.trend(null, 100.0))
        assertEquals(FindTrend.Steady, FindGuide.trend(100.0, 97.0))
        assertEquals(FindTrend.Warmer, FindGuide.trend(100.0, 94.0))
        assertEquals(FindTrend.Colder, FindGuide.trend(100.0, 106.0))
        assertEquals(0.0, FindGuide.distance(PARIS, PARIS), 0.0)
    }

    /** A port that records calls and fails while [failing]; [kept] is what it handed `keep` last. */
    private class Port : LocationMailbox {
        override val inbound = kotlinx.coroutines.flow.MutableSharedFlow<MailboxLocationInbound>()
        var failing = false
        var published = 0
        var clears = 0
        var retain = 0L
        var stopRetain = 0L
        var owed = listOf<RetainedClear>()

        /** Topics the next send clears before it goes (a new day or generation), as the mailbox does. */
        var retires = setOf<String>()
        var refuseStop: ErrorCode? = null
        val plainStops = mutableListOf<Long?>()

        override suspend fun publishUpdate(
            payload: ByteArray,
            sentAtMillis: Long,
            retainSeconds: Long,
            keep: suspend (List<RetainedClear>) -> Boolean,
        ): Outcome<Unit> {
            retain = retainSeconds
            val planned = owed.filter { it.topic != TOPIC } +
                RetainedClear(TOPIC, setOf("broker-1"), retainSeconds * 1_000, lenient = false)
            if (!keep(planned)) return Outcome.Failure(NookError(ErrorCode.STORAGE_IO))
            owed = planned.filter { it.topic !in retires }
            return result().also { if (it is Outcome.Success) published++ }
        }

        override suspend fun publishStop(
            payload: ByteArray,
            sentAtMillis: Long,
            retainSeconds: Long?,
            keep: suspend (List<RetainedClear>) -> Boolean,
        ): Outcome<Unit> {
            if (retainSeconds == null) {
                plainStops += retainSeconds
                return Outcome.Success(Unit)
            }
            stopRetain = retainSeconds
            refuseStop?.let { return Outcome.Failure(NookError(it)) }
            return result()
        }

        override suspend fun clearRetained(): Outcome<Unit> {
            clears++
            return result()
        }

        override fun owedClears(): List<RetainedClear> = owed

        override fun oweClears(clears: List<RetainedClear>) {
            owed = clears
        }

        private fun result(): Outcome<Unit> =
            if (failing) Outcome.Failure(NookError(ErrorCode.SIGNALING_ALL_BROKERS_DOWN)) else Outcome.Success(Unit)
    }

    /** A journal that records what the route kept, refusing while [refuse]. */
    private class Journal : ClearJournal {
        var refuse = false
        val planned = mutableListOf<List<RetainedClear>>()
        val settled = mutableListOf<List<RetainedClear>>()

        override suspend fun planned(clears: List<RetainedClear>): Boolean {
            planned += clears
            return !refuse
        }

        override suspend fun settled(clears: List<RetainedClear>) {
            settled += clears
        }
    }

    private fun update(remaining: Long, share: LocationId = id(1)) = LocationMessage.Update(
        share = share,
        sequence = 1,
        mode = ShareMode.Live,
        precision = SharePrecision.City,
        remainingMillis = remaining,
        ageMillis = 0,
        windowSeconds = 300,
        latitudeE7 = 1,
        longitudeE7 = 1,
        accuracyMeters = 15_839,
        lowBattery = false,
    )

    @Test
    fun theRouteCountsEachUtcDayRetainsNoLongerThanTheShareAndOwesTheClear() = runTest {
        val clock = FakeClock()
        val port = Port()
        val route = MailboxRoute(port, clock)
        assertFalse(route.owed())
        assertTrue(route.publish(update(remaining = 90_500), route.open(id(1))))
        assertEquals("rounded up, never longer than the share", 91L, port.retain)
        assertEquals(1, route.sentToday())
        assertFalse("nothing to clear while the share runs", route.owed())
        port.failing = true
        assertFalse("the end owes the clear of what was published", route.end())
        assertTrue(route.owed())
        assertFalse("not due again before its backoff", route.clearIfOwed())
        assertEquals(1, port.clears)
        clock.advanceMillis(DAY)
        assertEquals("a new UTC day starts again", 0, route.sentToday())
        port.failing = false
        assertTrue(route.clearIfOwed())
        assertFalse(route.owed())
        assertTrue("nothing owed: nothing sent", route.clearIfOwed(now = true))
        assertTrue("nothing published since: nothing to clear", route.end())
        assertEquals(2, port.clears)
    }

    @Test
    fun theStopIsRetainedAsLongAsTheUpdateItReplacesAndOwesItsClear() = runTest {
        val clock = FakeClock()
        val port = Port()
        val route = MailboxRoute(port, clock)
        assertTrue(route.publish(update(remaining = 600_000), route.open(id(1))))
        clock.advanceMillis(100_000)
        assertTrue(route.end(LocationMessage.Stop(id(1), StopReason.Stopped)))
        assertEquals("the update's time left on its broker", 500L, port.stopRetain)
        assertEquals("the retained Stop is cleared too", 1, port.clears)
        // A new process that published nothing: an earlier one's update may be kept up to a day.
        val fresh = MailboxRoute(port, clock)
        assertTrue(fresh.end(LocationMessage.Stop(id(2), StopReason.Stopped)))
        assertEquals(24L * 60 * 60, port.stopRetain)
        assertEquals(2, port.clears)
    }

    @Test
    fun aClearIsGivenUpOnlyAfterEveryRetainedUpdateExpiredOnItsBroker() = runTest {
        val clock = FakeClock()
        val port = Port().apply { failing = true }
        val route = MailboxRoute(port, clock)
        route.owe()
        clock.advanceMillis(DAY)
        assertFalse(route.clearIfOwed(now = true))
        clock.advanceMillis(2 * HOUR)
        assertTrue(route.clearIfOwed(now = true))
        assertFalse(route.owed())
        assertTrue("without a port nothing is ever owed", MailboxRoute(null, clock).clearIfOwed())
    }

    /** Security re-review L2: an update whose ticket was taken before the end is refused. */
    @Test
    fun anUpdateTakenBeforeTheEndNeverGoesAfterIt() = runTest {
        val clock = FakeClock()
        val port = Port()
        val route = MailboxRoute(port, clock)
        val early = route.open(id(1))
        assertFalse("another share's update is refused", route.publish(update(60_000, share = id(2)), early))
        assertTrue(route.end())
        assertFalse("taken before the end: refused", route.publish(update(remaining = 60_000), early))
        assertEquals(0, port.published)
        assertFalse("nothing was published, nothing owed", route.owed())
        assertTrue("a ticket taken after the end is good", route.publish(update(60_000), route.open(id(1))))
        assertEquals(1, port.published)
    }

    /** N2: a send whose mailbox cleared topics it no longer uses tells the ledger what is owed now. */
    @Test
    fun aSendThatRetiredTopicsSettlesTheLedger() = runTest {
        val port = Port()
        val journal = Journal()
        val route = MailboxRoute(port, FakeClock(), journal)
        port.owed = listOf(RetainedClear("y".repeat(32), setOf("broker-1"), 50_000, lenient = false))
        assertTrue(route.publish(update(60_000), route.open(id(1))))
        assertTrue("nothing retired: no settle", journal.settled.isEmpty())
        port.retires = setOf("y".repeat(32))
        assertTrue(route.publish(update(60_000), route.open(id(1))))
        assertEquals("only what is owed now", listOf(TOPIC), journal.settled.single().map { it.topic })
    }

    /** N4: a Stop whose retained copy the mailbox refused (ledger or room) still goes once, not retained. */
    @Test
    fun aStopRefusedRetentionGoesOncePlain() = runTest {
        val port = Port()
        val route = MailboxRoute(port, FakeClock())
        port.refuseStop = ErrorCode.STORAGE_IO
        route.end(LocationMessage.Stop(id(1), StopReason.Stopped))
        assertEquals(listOf<Long?>(null), port.plainStops)
        port.refuseStop = ErrorCode.PLATFORM_RESOURCE_EXHAUSTED
        route.end(LocationMessage.Stop(id(1), StopReason.Stopped))
        assertEquals(2, port.plainStops.size)
        port.refuseStop = ErrorCode.SIGNALING_ALL_BROKERS_DOWN
        route.end(LocationMessage.Stop(id(1), StopReason.Stopped))
        assertEquals("brokers down is not a refusal to retain", 2, port.plainStops.size)
    }

    /** Security re-review M1: what may be retained is kept before it goes, and a refusal to keep it stops the send. */
    @Test
    fun aRetainedSendGoesOnlyOnceTheLedgerKeptItsClearAndWhatIsLeftIsKeptAfterAClear() = runTest {
        val clock = FakeClock()
        val port = Port()
        val journal = Journal()
        val route = MailboxRoute(port, clock, journal)
        assertTrue(route.publish(update(60_000), route.open(id(1))))
        assertEquals(listOf(TOPIC), journal.planned.single().map { it.topic })
        journal.refuse = true
        assertFalse("not kept: not sent", route.publish(update(60_000), route.open(id(1))))
        assertEquals(1, port.published)
        port.failing = true
        port.owed = listOf(RetainedClear(TOPIC, setOf("broker-2"), 50_000, lenient = false))
        assertFalse(route.end())
        assertEquals("what is still owed after the clear goes to the ledger", port.owed, journal.settled.last())
        port.failing = false
        port.owed = emptyList()
        clock.advanceMillis(RETRY)
        assertTrue(route.clearIfOwed())
        assertEquals(emptyList<RetainedClear>(), journal.settled.last())
    }

    @Test
    fun theLedgerKeepsTheConfirmationDeadlineAndStillReadsVersions3And2() {
        val live = LiveEntry(id(1), 256, bootDeadline = 9_000, bootWritten = 10, confirmBoot = 5_000, confirmWall = 77)
        val state = LedgerState(live = live)
        val text = LedgerCodec.encode(state)
        assertTrue(text.startsWith("v4|"))
        assertEquals(state, LedgerCodec.decode(text))
        assertEquals(state, LedgerCodec.decode("v3|${id(1).hex()},256,9000,10,5000,77||"))
        val old = LedgerCodec.decode("v2|${id(1).hex()},256,9000,10||")!!
        assertEquals(9_000L, old.live!!.confirmBoot)
        assertEquals(LiveEntry.NO_CONFIRM, old.live.confirmWall)
        assertNull("v3 needs all six fields", LedgerCodec.decode("v3|${id(1).hex()},256,9000,10||"))
        assertNull("v2 has exactly four", LedgerCodec.decode("v2|${id(1).hex()},256,9000,10,1,2||"))
        assertNull(LedgerCodec.decode("v3|${id(1).hex()},256,9000,10,-1,2||"))
        assertNull("v3 has four parts", LedgerCodec.decode("v3|-||||"))
        assertNull("v4 has six", LedgerCodec.decode("v4|-||"))
    }

    @Test
    fun owedClearsAndEndedSharesRoundTripBoundedAndValidated() {
        val clear = OwedClear(TOPIC, setOf("broker-2", "broker-1"), 1_000, 2_000, 10, lenient = false, "0f9e")
        val state = LedgerState(clears = listOf(clear), ended = listOf(EndedShare(id(3), 1_700_000_000_000)))
        assertEquals(state, LedgerCodec.decode(LedgerCodec.encode(state)))
        assertFalse("no topic in the text form", state.toString().contains(TOPIC))
        val bad = listOf(
            "v4|-|||${"a".repeat(31)}:broker-1::1:2:3:0|",
            "v4|-|||${TOPIC.replace('a', '1')}:broker-1::1:2:3:0|",
            "v4|-|||$TOPIC:::1:2:3:0|",
            "v4|-|||$TOPIC:broker 1::1:2:3:0|",
            "v4|-|||$TOPIC:broker-1::1:2:-3:0|",
            "v4|-|||$TOPIC:broker-1::1:2:${1L shl 53}:0|",
            "v4|-|||$TOPIC:broker-1::1:2:3:2|",
            "v4|-|||$TOPIC:broker-1:XY:1:2:3:0|",
            "v4|-|||$TOPIC:broker-1:1:2:3:0|",
            "v4|-||||${id(3).hex()}:x",
            "v4|-||||${LocationId.ZERO.hex()}:1",
        )
        bad.forEach { assertNull(it, LedgerCodec.decode(it)) }
        var many = LedgerState()
        repeat(LedgerState.MAX_CLEARS + 3) { n -> many = many.clearing(clear.copy(topic = topic(n))) }
        repeat(LedgerState.MAX_ENDED + 3) { n -> many = many.ending(id(n), 1_000L + n) }
        assertEquals(LedgerState.MAX_CLEARS, many.clears.size)
        assertEquals(LedgerState.MAX_ENDED, many.ended.size)
        assertTrue(many.hasEnded(id(LedgerState.MAX_ENDED + 2)) && !many.hasEnded(id(0)))
        val full = many.copy(
            live = LiveEntry(id(1), 256, 9_000, 10, 5_000, 77),
            owed = (0 until LedgerState.MAX_OWED).map { n -> OwedStop(stopOf(n), 9) },
            refused = (0 until LedgerState.MAX_REFUSED).map { id(it) },
        )
        assertTrue("the largest ledger fits", LedgerCodec.encode(full).length <= LedgerCodec.MAX_TEXT)
        assertEquals(full, LedgerCodec.decode(LedgerCodec.encode(full)))
        // Ended shares past the keep time go as new ones are added.
        val aged = LedgerState().ending(id(1), 0).ending(id(2), LedgerState.ENDED_KEEP_MILLIS)
        assertEquals(listOf(id(2)), aged.ended.map { it.id })
    }

    /** Security re-review L1 and M1: the ledger never gives a clear up early, and is bounded across reboots. */
    @Test
    fun anOwedClearIsMeasuredOnTheBootClockAndBoundedAcrossAReboot() {
        val wall = 1_700_000_000_000L
        val boot = 4 * HOUR
        val entry = OwedClear(TOPIC, setOf("broker-1"), wall + HOUR, boot + HOUR, bootWritten = boot, lenient = false)
        assertEquals("same boot", HOUR, ClearLedger.left(entry, wall, boot))
        val ahead = ClearLedger.left(entry, wall + 2 * DAY, boot)
        assertEquals("the wall clock moved two days on: the boot clock", HOUR, ahead)
        val behind = ClearLedger.left(entry, wall - 3 * DAY, boot)
        assertEquals("moved back: kept longer, never past the cap", ClearLedger.CAP_MILLIS, behind)
        assertEquals("a reboot: the wall clock", HOUR, ClearLedger.left(entry, wall, HOUR))
        assertTrue("a reboot past its end: given up", ClearLedger.left(entry, wall + 2 * HOUR, HOUR) <= 0)
        assertEquals(0L, ClearLedger.left(entry, wall + HOUR, boot + HOUR))
        val gone = entry.copy(topic = topic(9), untilWall = wall, untilBoot = boot)
        val port = ClearLedger.toPort(listOf(entry, gone), wall, boot)
        assertEquals("expired entries are not owed again", listOf(TOPIC), port.map { it.topic })

        val planned = listOf(RetainedClear(TOPIC, setOf("broker-1"), HOUR - 2 * RETRY, lenient = false))
        assertNull("already kept: no write", ClearLedger.planned(listOf(entry), planned, wall, boot))
        val wider = listOf(RetainedClear(TOPIC, setOf("broker-1", "broker-2"), HOUR / 2, lenient = false))
        val grown = ClearLedger.planned(listOf(entry), wider, wall, boot)!!.single()
        assertEquals(setOf("broker-1", "broker-2"), grown.brokers)
        assertEquals("never shortened", HOUR, ClearLedger.left(grown, wall, boot))
        val left = listOf(wider.single().copy(brokers = setOf("broker-2")))
        val settled = ClearLedger.settled(listOf(grown), left, wall, boot)!!
        assertEquals(setOf("broker-2"), settled.single().brokers)
        assertEquals(emptyList<OwedClear>(), ClearLedger.settled(settled, emptyList(), wall, boot))
        assertNull(ClearLedger.settled(emptyList(), emptyList(), wall, boot))

        // N2: the mailbox's list replaces the ledger's (a topic it no longer owes goes, never merged), and a list
        // longer than the ledger keeps is never truncated: nothing is written.
        val stale = entry.copy(topic = topic(4))
        val replaced = ClearLedger.planned(listOf(stale, entry), planned, wall, boot)!!
        assertEquals(listOf(TOPIC), replaced.map { it.topic })
        val many = (0..LedgerState.MAX_CLEARS).map { n -> RetainedClear(topic(n), setOf("broker-1"), HOUR, false) }
        assertNull("too many: left as it is", ClearLedger.settled(listOf(entry), many, wall, boot))
        // N3: the broker list a clear was kept under goes with it.
        val listed = planned.map { it.copy(brokerSet = "ab12") }
        assertEquals("ab12", ClearLedger.planned(listOf(entry), listed, wall, boot)!!.single().brokerSet)
        val back = ClearLedger.toPort(listOf(entry.copy(brokerSet = "ab12")), wall, boot)
        assertEquals(listOf("ab12"), back.map { it.brokerSet })
    }

    private fun stopOf(n: Int) = LocationMessage.Stop(id(n), StopReason.Stopped)

    private fun topic(n: Int): String = "b".repeat(31) + "abcdefghijklmnopqrstuvwxyz234567"[n % 32]

    private companion object {
        val TOPIC = "a".repeat(32)
        const val HOUR = 60L * 60 * 1_000
        const val DAY = 24 * HOUR
        const val RETRY = 6_000L
    }
}
