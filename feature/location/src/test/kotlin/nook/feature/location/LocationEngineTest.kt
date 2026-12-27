package nook.feature.location

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nook.core.common.result.Outcome
import nook.core.location.BatteryState
import nook.core.location.CoarseLevel
import nook.core.location.GeoMath
import nook.core.location.GeoPoint
import nook.core.location.SamplingPolicy
import nook.core.location.SourceEvent
import nook.core.protocol.location.LocationMessage
import nook.core.protocol.location.ShareMode
import nook.core.protocol.location.SharePrecision
import nook.core.protocol.location.StopReason
import nook.core.rtc.LocationInbound
import nook.core.storage.db.SystemLines
import nook.core.storage.location.LocationKeys
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Live location end to end between two phones over a fake location channel (ADR-106; LOCATION_SHARING.md section 13
 * acceptance tests 1, 2, 3, 5, 7 and 8), plus the opt-in switches and the Caps bit 31 gate.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LocationEngineTest {
    private val phones = mutableListOf<Phone>()

    private fun TestScope.phone(
        seed: Long,
        rows: MemoryRows = MemoryRows(),
        ledger: MemoryLedger = MemoryLedger(),
    ): Phone = Phone(this, seed, rows, ledger).also { phones += it }

    /** Every phone's engine runs until the test ends; then all of them stop, so nothing outlives the test. */
    private fun test(body: suspend TestScope.() -> Unit) = runTest {
        try {
            body()
        } finally {
            phones.forEach { it.job.cancel() }
        }
    }

    private suspend fun TestScope.sharing(
        precision: SharePrecision = SharePrecision.Exact,
        length: Long = HOUR,
    ): Pair<Phone, Phone> {
        val a = phone(seed = 1)
        val b = phone(seed = 2)
        connect(a, b)
        runCurrent()
        assertNull(a.engine.startShare(length, precision))
        runCurrent()
        a.fix(PARIS)
        advanceTimeBy(SECOND)
        runCurrent()
        return a to b
    }

    @Test
    fun aOneHourShareEndsOnTimeOnBothPhonesAndNothingIsSentAfterwards() = test {
        val start = testScheduler.currentTime
        val (a, b) = sharing()
        assertTrue(a.updatesSent().isNotEmpty())
        assertTrue(b.state.partner is PartnerView.Sharing)
        // Fresh fixes keep coming until just before the end.
        while (testScheduler.currentTime + FIVE_MINUTES < start + HOUR) {
            advanceTimeBy(FIVE_MINUTES)
            a.fix(PARIS)
        }
        advanceTimeBy(start + HOUR - testScheduler.currentTime)
        assertNotNull("still running a moment before its end", a.state.own)
        runCurrent()

        assertNull("ended exactly at its end", a.state.own)
        assertEquals(listOf(StopReason.Expired), a.stopsSent().map { it.reason })
        assertEquals(PartnerView.Ended(StopReason.Expired, byMe = false), b.state.partner)
        assertFalse(a.rows.values.containsKey(LocationKeys.OWN_SHARE))
        val sent = a.transport.attempts
        a.fix(PARIS)
        advanceTimeBy(10 * MINUTE)
        assertEquals("no traffic after the end", sent, a.transport.attempts)
        assertEquals("sampling stopped", 0, a.source.active)
        assertTrue(SystemLines.LOCATION_ENDED in a.lines.codes)
        assertTrue(SystemLines.LOCATION_PARTNER_ENDED in b.lines.codes)
    }

    @Test
    fun theReceiverWipesAtItsOwnDeadlineEvenWhenTheStopNeverArrives() = test {
        val start = testScheduler.currentTime
        val (a, b) = sharing(length = 15 * MINUTE)
        a.transport.deliver = false
        advanceTimeBy(start + 15 * MINUTE - testScheduler.currentTime + SECOND)
        runCurrent()
        assertEquals(PartnerView.Ended(StopReason.Expired, byMe = false), b.state.partner)
        assertNull(a.state.own)
    }

    @Test
    fun anInterruptedShareResumedByThePersonContinuesAboveItsReservedSequences() = test {
        val rows = MemoryRows()
        val ledger = MemoryLedger()
        val first = phone(seed = 1, rows = rows, ledger = ledger)
        val b = phone(seed = 2)
        connect(first, b)
        runCurrent()
        assertNull(first.engine.startShare(HOUR, SharePrecision.Exact))
        runCurrent()
        first.fix(PARIS)
        advanceTimeBy(20 * SECOND)
        val before = first.updatesSent().last()
        first.job.cancel() // The process dies: memory is gone, the encrypted row and the ledger stay.
        runCurrent()

        val second = phone(seed = 3, rows = rows, ledger = ledger)
        connect(second, b)
        runCurrent()
        // Never resumed by itself (re-review M-B): offered, and nothing is read until the person taps Resume.
        assertNull(second.state.own)
        val interrupted = second.state.interrupted
        assertNotNull(interrupted)
        assertTrue(interrupted!!.endsAtMillis > second.clock.nowEpochMillis())
        assertEquals(0, second.source.active)
        assertNull(second.engine.resumeInterrupted())
        runCurrent()
        assertNotNull(second.state.own)
        assertNull(second.state.interrupted)
        second.fix(PARIS)
        advanceTimeBy(10 * SECOND)
        val after = second.updatesSent().first()
        assertEquals(before.share, after.share)
        assertTrue("never reuses a sequence the partner saw", after.sequence > before.sequence)
        val seen = (b.state.partner as PartnerView.Sharing).share
        assertEquals(after.share, seen.id)
        assertTrue(seen.sequence >= after.sequence)
    }

    @Test
    fun aShareThatEndedWhileNookWasNotRunningEndsOnRestoreAndOwesItsStop() = test {
        val rows = MemoryRows()
        val ledger = MemoryLedger()
        val first = phone(seed = 1, rows = rows, ledger = ledger)
        val b = phone(seed = 2)
        connect(first, b)
        runCurrent()
        assertNull(first.engine.startShare(15 * MINUTE, SharePrecision.Exact))
        runCurrent()
        val id = rows.values.getValue(LocationKeys.OWN_SHARE)
        first.job.cancel()
        advanceTimeBy(20 * MINUTE)

        val second = phone(seed = 3, rows = rows, ledger = ledger)
        runCurrent()
        assertNull(second.state.own)
        assertFalse(rows.values.containsKey(LocationKeys.OWN_SHARE))
        assertTrue(SystemLines.LOCATION_ENDED in second.lines.codes)
        connect(second, b)
        runCurrent()
        val stop = second.stopsSent().single()
        assertEquals(StopReason.Expired, stop.reason)
        assertTrue(id.contains(stop.share.hex()))
    }

    @Test
    fun aRevokedPermissionEndsTheShareCleanly() = test {
        val (a, b) = sharing()
        a.source.emit(SourceEvent.Denied)
        runCurrent()
        assertNull(a.state.own)
        assertEquals(StopReason.Unavailable, a.stopsSent().single().reason)
        assertEquals(PartnerView.Ended(StopReason.Unavailable, byMe = false), b.state.partner)
    }

    @Test
    fun approximateAndCityNeverCarryTheExactPoint() = test {
        val levels = listOf(
            SharePrecision.Approximate to CoarseLevel.Approximate.accuracyMeters.toDouble(),
            SharePrecision.City to CoarseLevel.City.accuracyMeters.toDouble(),
        )
        for ((precision, bound) in levels) {
            val a = phone(seed = 7)
            val b = phone(seed = 8)
            connect(a, b)
            runCurrent()
            assertNull(a.engine.startShare(HOUR, precision))
            runCurrent()
            val random = java.util.Random(precision.ordinal.toLong())
            repeat(POINTS) { i ->
                // Far apart, so each fix starts the smoothing afresh and the exact point is the fix itself.
                val exact = GeoPoint.of(40.0 + i + random.nextDouble(), -3.0 + i + random.nextDouble())
                a.fix(exact)
                advanceTimeBy(SamplingPolicy.CITY_FLOOR_MILLIS + SECOND)
                val sent = a.updatesSent().last()
                val shared = GeoPoint(sent.latitudeE7, sent.longitudeE7)
                assertEquals(precision, sent.precision)
                assertNotEquals("$precision exposed the exact point", exact, shared)
                assertTrue(GeoMath.distanceMeters(exact, shared) <= bound)
                assertTrue("claims no better accuracy than its cell", sent.accuracyMeters >= bound - 1)
                assertEquals("a coarse update never tells when the fix was taken", 0L, sent.ageMillis)
            }
            a.job.cancel()
            b.job.cancel()
        }
    }

    @Test
    fun replayedOldAndEndedUpdatesAreIgnored() = test {
        val (a, b) = sharing()
        advanceTimeBy(20 * SECOND)
        val newest = (b.state.partner as PartnerView.Sharing).share.sequence
        b.transport.locationInbound.emit(LocationInbound(1, a.transport.raw.first(), 0))
        runCurrent()
        assertEquals(newest, (b.state.partner as PartnerView.Sharing).share.sequence)

        a.engine.stop()
        runCurrent()
        assertEquals(PartnerView.Ended(StopReason.Stopped, byMe = false), b.state.partner)
        val lastUpdate = a.transport.raw[a.transport.sent.indexOfLast { it is LocationMessage.Update }]
        b.transport.locationInbound.emit(LocationInbound(1, lastUpdate, 0))
        runCurrent()
        assertTrue("an ended share is never revived", b.state.partner is PartnerView.Ended)
    }

    @Test
    fun noCoordinateReachesALogALineARowOrTheStateText() = test {
        val (a, b) = sharing(SharePrecision.Exact)
        advanceTimeBy(30 * SECOND)
        val whileSharing = listOf(a.state.toString(), b.state.toString(), b.state.partner.toString())
        b.engine.stopViewing()
        runCurrent()
        val digits = listOf(PARIS.latitudeE7.toString(), PARIS.longitudeE7.toString(), "48.85", "2.349")
        for (phone in listOf(a, b)) {
            phone.logs.entries.forEach { entry ->
                assertTrue(entry.endsWith(" []"))
                digits.forEach { assertFalse(entry.contains(it)) }
            }
            assertTrue(phone.lines.codes.all { it.startsWith("location.") })
            phone.rows.values.values.forEach { value -> digits.forEach { assertFalse(value.contains(it)) } }
            digits.forEach { assertFalse(phone.state.toString().contains(it)) }
        }
        whileSharing.forEach { text -> digits.forEach { assertFalse(text.contains(it)) } }
        // The notification is built from OwnView only, which has no field that could hold a position.
        val fields = OwnView::class.java.declaredFields.map { it.type }
        assertFalse(fields.any { it == GeoPoint::class.java || it == Double::class.javaPrimitiveType })
    }

    @Test
    fun lowBatterySlowsSamplingAndTellsBothPhones() = test {
        val a = phone(seed = 1)
        val b = phone(seed = 2)
        a.battery.state = BatteryState(percent = 10, charging = false)
        connect(a, b)
        runCurrent()
        assertNull(a.engine.startShare(HOUR, SharePrecision.Exact))
        runCurrent()
        a.fix(PARIS, speed = 10f)
        advanceTimeBy(30 * SECOND)
        assertTrue(a.updatesSent().all { it.lowBattery })
        assertTrue(a.state.own!!.lowBattery)
        assertTrue((b.state.partner as PartnerView.Sharing).share.lowBattery)
        assertTrue(a.source.intervals.last() >= SamplingPolicy.LOW_BATTERY_FLOOR_MILLIS)

        a.battery.state = BatteryState(percent = 10, charging = true)
        a.fix(PARIS, speed = 10f)
        advanceTimeBy(30 * SECOND)
        assertFalse(a.state.own!!.lowBattery)
        assertFalse(a.updatesSent().last().lowBattery)
    }

    @Test
    fun anOlderPartnerWithoutBit31NeverReceivesALocationMessage() = test {
        val a = phone(seed = 1)
        val b = phone(seed = 2)
        connect(a, b, bFeatures = 0L)
        runCurrent()
        assertEquals(LocationProblem.NotConnected, a.engine.shareOnce(SharePrecision.Exact))
        assertEquals(LocationProblem.NotConnected, a.engine.request(HOUR, SharePrecision.Exact))
        assertNull(a.engine.startShare(HOUR, SharePrecision.Exact))
        runCurrent()
        a.fix(PARIS)
        advanceTimeBy(MINUTE)
        a.engine.stop()
        runCurrent()
        assertEquals("not one attempt on the location channel", 0, a.transport.attempts)
        assertFalse(a.state.reachable)
        assertEquals(0, a.source.active)
    }

    @Test
    fun withoutTheIndicatorNothingIsReadOrSent() = test {
        val a = phone(seed = 1)
        val b = phone(seed = 2)
        a.presence.allowed = false
        connect(a, b)
        runCurrent()
        assertEquals(LocationProblem.Service, a.engine.startShare(HOUR, SharePrecision.Exact))
        runCurrent()
        a.fix(PARIS)
        advanceTimeBy(MINUTE)
        assertEquals(0, a.source.active)
        assertEquals(0, a.transport.attempts)

        a.presence.allowed = true
        a.presence.show()
        runCurrent()
        assertEquals(1, a.source.active)
        a.presence.hide()
        runCurrent()
        assertEquals("the indicator went, so sampling stopped", 0, a.source.active)
    }

    @Test
    fun pauseRefusesNewSharesAndEndsTheRunningOne() = test {
        val (a, b) = sharing()
        assertTrue(a.settings.setPaused(true) is Outcome.Success)
        runCurrent()
        assertNull(a.state.own)
        assertEquals(StopReason.Unavailable, a.stopsSent().single().reason)
        assertTrue(b.state.partner is PartnerView.Ended)
        val attempts = a.transport.attempts
        assertEquals(LocationProblem.Paused, a.engine.startShare(HOUR, SharePrecision.Exact))
        assertEquals(LocationProblem.Paused, a.engine.shareOnce(SharePrecision.Exact))
        runCurrent()
        assertEquals(attempts, a.transport.attempts)
    }

    @Test
    fun pauseAllSharingAlsoEndsTheShare() = test {
        val (a, _) = sharing()
        a.sharingPaused.value = true
        runCurrent()
        assertNull(a.state.own)
    }

    @Test
    fun aRequestIsAnsweredByThePersonWithTheirOwnChoices() = test {
        val a = phone(seed = 1)
        val b = phone(seed = 2)
        connect(a, b)
        runCurrent()
        assertNull(b.engine.request(4 * HOUR, SharePrecision.Exact))
        runCurrent()
        assertEquals(AskState.Waiting, b.state.asking)
        val incoming = a.state.incoming
        assertNotNull(incoming)
        assertEquals(4 * HOUR, incoming!!.durationMillis)
        assertNull("a request alone never starts a share", a.state.own)

        assertNull(a.engine.answer(true, HOUR, SharePrecision.City))
        runCurrent()
        assertEquals(SharePrecision.City, a.state.own!!.precision)
        assertNull(a.state.incoming)
        assertNull(b.state.asking)
        assertTrue(SystemLines.LOCATION_PARTNER_ASKED in a.lines.codes)
        assertTrue(SystemLines.LOCATION_ASKED in b.lines.codes)
    }

    @Test
    fun neverAcceptDeclinesWithoutAsking() = test {
        val a = phone(seed = 1)
        val b = phone(seed = 2)
        connect(a, b)
        runCurrent()
        a.settings.setNeverAccept(true)
        assertNull(b.engine.request(HOUR, SharePrecision.Exact))
        runCurrent()
        assertNull(a.state.incoming)
        assertNull(a.state.own)
        assertEquals(AskState.Declined, b.state.asking)
    }

    @Test
    fun stopSeeingWipesHereAndEndsTheSharersShare() = test {
        val (a, b) = sharing()
        b.engine.stopViewing()
        runCurrent()
        assertEquals(PartnerView.Ended(StopReason.Stopped, byMe = true), b.state.partner)
        assertNull(a.state.own)
    }

    @Test
    fun aSilentSharerShowsAsTurnedOffAfterOneMissedWindow() = test {
        val (a, b) = sharing()
        a.transport.deliver = false
        val window = (b.state.partner as PartnerView.Sharing).share.windowMillis
        advanceTimeBy(window + PartnerShareTracker.GRACE_MILLIS + 2 * SECOND)
        assertTrue((b.state.partner as PartnerView.Sharing).silent)
    }

    @Test
    fun unpairingEndsEverything() = test {
        val (a, b) = sharing()
        b.paired.value = false
        a.paired.value = false
        runCurrent()
        assertNull(a.state.own)
        assertNull(b.state.partner)
    }

    @Test
    fun aSnapshotIsNeverSentDuringALiveShare() = test {
        val (a, b) = sharing()
        val attempts = a.transport.attempts
        assertEquals(LocationProblem.AlreadySharing, a.engine.shareOnce(SharePrecision.Exact))
        assertEquals(attempts, a.transport.attempts)
        assertTrue(b.state.partner is PartnerView.Sharing)
    }

    @Test
    fun aSnapshotReachesThePartnerOnceAndIsKeptForAnHour() = test {
        val a = phone(seed = 1)
        val b = phone(seed = 2)
        connect(a, b)
        runCurrent()
        val result = async { a.engine.shareOnce(SharePrecision.Approximate) }
        runCurrent()
        a.fix(PARIS, accuracy = 10)
        runCurrent()
        assertNull(result.await())
        val seen = (b.state.partner as PartnerView.Sharing).share
        assertEquals(ShareMode.Once, seen.mode)
        assertNotEquals(PARIS, seen.point)
        assertTrue(SystemLines.LOCATION_SENT_ONCE in a.lines.codes)
        assertTrue(SystemLines.LOCATION_PARTNER_ONCE in b.lines.codes)
        assertEquals(0, a.source.active)
        advanceTimeBy(ShareLimits.ONCE_VISIBLE_MILLIS + SECOND)
        assertEquals(PartnerView.Ended(StopReason.Expired, byMe = false), b.state.partner)
    }

    @Test
    fun extendNeverPassesSevenDaysFromTheStart() = test {
        val (a, _) = sharing(length = 7 * 24 * HOUR - HOUR / 2)
        assertNull(a.engine.extend(HOUR))
        val own = a.state.own!!
        assertEquals(own.startedAtMillis + ShareLimits.MAX_SHARE_MILLIS, own.endsAtMillis)
        assertFalse(own.canExtend)
        assertEquals(LocationProblem.Busy, a.engine.extend(HOUR))
    }

    private companion object {
        const val SECOND = 1_000L
        const val MINUTE = 60 * SECOND
        const val FIVE_MINUTES = 5 * MINUTE
        const val HOUR = 60 * MINUTE
        const val POINTS = 6
    }
}
