package nook.feature.location

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nook.core.common.result.Outcome
import nook.core.location.GeoPoint
import nook.core.location.SourceAccess
import nook.core.protocol.location.LocationCodec
import nook.core.protocol.location.LocationId
import nook.core.protocol.location.LocationMessage
import nook.core.protocol.location.ShareMode
import nook.core.protocol.location.SharePrecision
import nook.core.protocol.location.StopReason
import nook.core.protocol.shared.ProtocolFeatures
import nook.core.rtc.ChatLink
import nook.core.rtc.LocationInbound
import nook.core.rtc.MailboxLocationInbound
import nook.core.storage.location.LocationKeys
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Live location, part 2 between two phones (ADR-117): the mailbox path with its retained update (acceptance test 4),
 * the Caps bit 33 gate, the person's switch, the receiver's rules, shares longer than a day with their daily
 * confirmation, and Find each other's consent and ending.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LocationPartTwoTest {
    private val phones = mutableListOf<Phone>()

    private fun TestScope.phone(
        seed: Long,
        rows: MemoryRows = MemoryRows(),
        ledger: MemoryLedger = MemoryLedger(),
    ): Phone = Phone(this, seed, rows, ledger).also { phones += it }

    private fun test(body: suspend TestScope.() -> Unit) = runTest {
        try {
            body()
        } finally {
            phones.forEach { it.job.cancel() }
        }
    }

    /** Two phones that met in a session where both announced [features], then lost it. */
    private suspend fun TestScope.apart(
        features: Long = PART_TWO,
        mailboxOn: Boolean = true,
    ): Pair<Phone, Phone> {
        val a = phone(seed = 1)
        val b = phone(seed = 2)
        a.mailbox.peer = b.mailbox
        b.mailbox.peer = a.mailbox
        runCurrent()
        assertTrue(a.settings.setMailbox(mailboxOn) is Outcome.Success)
        connect(a, b, aFeatures = features, bFeatures = features)
        runCurrent()
        disconnect(a, b)
        runCurrent()
        return a to b
    }

    private suspend fun TestScope.shareApart(
        a: Phone,
        precision: SharePrecision = SharePrecision.City,
        length: Long = HOUR,
    ) {
        assertNull(a.engine.startShare(length, precision))
        runCurrent()
        a.fix(PARIS)
        advanceTimeBy(SECOND)
        runCurrent()
    }

    // ---- The mailbox path --------------------------------------------------------------------------------------

    @Test
    fun acceptanceTest4LastSeenThroughTheRetainedUpdateAndClearedAtTheEnd() = test {
        val (a, b) = apart()
        a.mailbox.deliver = false // B's Nook is closed and its link is not listening yet.
        shareApart(a)
        assertEquals(1, a.mailbox.updates.size)
        assertTrue("nothing on the live path", a.transport.sent.isEmpty())
        assertTrue("the update is retained", a.mailbox.retained != null)
        assertTrue(a.state.own!!.viaMailbox)
        // Four minutes later B opens Nook: its link is handed the retained update.
        advanceTimeBy(4 * MINUTE)
        a.mailbox.handRetainedTo(b.mailbox)
        runCurrent()
        val seen = b.state.partner as PartnerView.Sharing
        assertTrue(seen.share.viaMailbox)
        assertEquals(Freshness.Minutes(4), LocationDisplay.freshness(seen.ageMillis))
        assertEquals("the City cell, never the exact point", SharePrecision.City, seen.share.precision)
        // Stop: the retained update is cleared and the Stop goes through the mailbox too.
        a.mailbox.deliver = true
        a.engine.stop()
        runCurrent()
        assertNull("retained data cleared at share end", a.mailbox.retained)
        assertTrue(a.mailbox.clears >= 1)
        assertEquals(listOf(StopReason.Stopped), a.mailbox.stops.map { it.reason })
        assertEquals(PartnerView.Ended(StopReason.Stopped, byMe = false), b.state.partner)
    }

    @Test
    fun theRetainedUpdateIsClearedWhenTheShareExpires() = test {
        val (a, b) = apart()
        val start = testScheduler.currentTime
        shareApart(a, length = 15 * MINUTE)
        assertTrue(a.mailbox.retained != null)
        assertTrue("kept by brokers no longer than the share", a.mailbox.retainSeconds.all { it <= 15 * 60 })
        advanceTimeBy(start + 15 * MINUTE - testScheduler.currentTime + SECOND)
        runCurrent()
        assertNull(a.state.own)
        assertNull("cleared at expiry", a.mailbox.retained)
        assertEquals(PartnerView.Ended(StopReason.Expired, byMe = false), b.state.partner)
    }

    @Test
    fun aClearThatFailsIsTriedAgainUntilABrokerTakesIt() = test {
        val (a, _) = apart()
        shareApart(a)
        a.mailbox.clearWorks = false
        a.engine.stop()
        runCurrent()
        assertTrue(a.mailbox.retained != null)
        a.mailbox.clearWorks = true
        advanceTimeBy(MINUTE)
        runCurrent()
        assertNull(a.mailbox.retained)
    }

    @Test
    fun aPartnerWithoutBit33IsNeverSentAMailboxLocation() = test {
        val (a, _) = apart(features = ProtocolFeatures.LOCATION or ProtocolFeatures.ALERTS)
        shareApart(a)
        advanceTimeBy(30 * MINUTE)
        assertTrue(a.mailbox.updates.isEmpty())
        assertTrue(a.mailbox.stops.isEmpty())
        assertFalse(a.state.own!!.viaMailbox)
        a.engine.stop()
        runCurrent()
        assertEquals("nothing was retained, nothing to clear", 0, a.mailbox.clears)
    }

    @Test
    fun aPartnerWhoseCompanionLinkWasOffIsNotSentEither() = test {
        val (a, _) = apart(features = ProtocolFeatures.LOCATION or ProtocolFeatures.LOCATION_MAILBOX)
        shareApart(a)
        advanceTimeBy(30 * MINUTE)
        assertTrue(a.mailbox.updates.isEmpty())
    }

    @Test
    fun withTheSwitchOffNothingGoesThroughTheMailbox() = test {
        val (a, _) = apart(mailboxOn = false)
        shareApart(a)
        advanceTimeBy(30 * MINUTE)
        assertTrue("rule 11: off means not transmitted", a.mailbox.updates.isEmpty())
        // Turned on mid-share it starts; turned off again it stops at once and the retained update goes.
        a.settings.setMailbox(true)
        runCurrent()
        a.fix(PARIS)
        advanceTimeBy(6 * MINUTE)
        assertTrue(a.mailbox.updates.isNotEmpty())
        val sent = a.mailbox.updates.size
        a.settings.setMailbox(false)
        runCurrent()
        a.fix(PARIS)
        advanceTimeBy(30 * MINUTE)
        assertEquals(sent, a.mailbox.updates.size)
        assertNull(a.mailbox.retained)
    }

    @Test
    fun aLockedPhoneSendsNothingAndTheMailboxRateIsLow() = test {
        val (a, _) = apart()
        a.mailbox.locked = true
        shareApart(a, precision = SharePrecision.Approximate)
        advanceTimeBy(10 * MINUTE)
        assertTrue(a.mailbox.updates.isEmpty())
        a.mailbox.locked = false
        repeat(10) {
            a.fix(PARIS)
            advanceTimeBy(MINUTE)
        }
        // Approximate: one fixed mailbox interval of 3 minutes, whatever the motion.
        val count = a.mailbox.updates.size
        assertTrue("about one every 3 minutes: $count", count in 3..5)
        assertTrue(a.mailbox.updates.all { it.windowSeconds == 180 && it.precision == SharePrecision.Approximate })
        assertTrue("one padded size", a.mailbox.sizes.all { it == LocationCodec.PADDED_SIZE })
    }

    @Test
    fun aLockedPhoneSendsNothingThroughTheMailboxEvenWhenItsKeyWouldUnseal() = test {
        val (a, _) = apart()
        // Android 8: the sending key does not need an unlocked device, so the vault would still unseal.
        a.deviceLocked = true
        shareApart(a)
        repeat(10) {
            a.fix(PARIS)
            advanceTimeBy(MINUTE)
        }
        assertTrue("only while this phone is unlocked", a.mailbox.updates.isEmpty())
        a.deviceLocked = false
        repeat(10) {
            a.fix(PARIS)
            advanceTimeBy(MINUTE)
        }
        assertTrue(a.mailbox.updates.isNotEmpty())
        a.deviceLocked = true
        a.engine.stop()
        runCurrent()
        assertTrue("not the Stop either while locked", a.mailbox.stops.isEmpty())
        assertNull("the clear still goes: it only removes", a.mailbox.retained)
    }

    @Test
    fun aSessionWhoseLocationChannelClosedPausesTheShareAndNeverUsesTheMailbox() = test {
        val (a, b) = apart()
        connect(a, b, epoch = 2, aFeatures = PART_TWO, bFeatures = PART_TWO)
        runCurrent()
        assertNull(a.engine.startShare(HOUR, SharePrecision.City))
        runCurrent()
        // The partner misused the channel (ADR-106): location waits for the next session, it is never rerouted.
        a.transport.locationClosed.value = 2
        runCurrent()
        repeat(10) {
            a.fix(PARIS)
            advanceTimeBy(MINUTE)
        }
        assertTrue("nothing through the public brokers while connected", a.mailbox.updates.isEmpty())
        assertFalse(a.state.own!!.viaMailbox)
        // A new session whose Caps have not arrived yet: paused too.
        a.transport.locationClosed.value = null
        a.transport.partnerFeatures.value = null
        a.transport.link.value = ChatLink(3, offerer = true, partnerMinor = 0, call = false)
        runCurrent()
        repeat(5) {
            a.fix(PARIS)
            advanceTimeBy(MINUTE)
        }
        assertTrue(a.mailbox.updates.isEmpty())
        a.engine.stop()
        runCurrent()
        assertTrue("no mailbox Stop while a session is up", a.mailbox.stops.isEmpty())
    }

    @Test
    fun theStopReplacesTheRetainedUpdateSoALaggingBrokerNeverShowsAStalePosition() = test {
        val (a, b) = apart()
        a.mailbox.deliver = false
        shareApart(a)
        // The clear fails (a broker is down): what is retained now is the Stop, never the last position.
        a.mailbox.clearWorks = false
        a.engine.stop()
        runCurrent()
        val (_, kept) = a.mailbox.retained!!
        assertTrue((LocationCodec.decode(kept) as Outcome.Success).value is LocationMessage.Stop)
        assertTrue("kept no longer than the update it replaces", a.mailbox.stopRetainSeconds.single() <= HOUR / SECOND)
        a.mailbox.handRetainedTo(b.mailbox)
        runCurrent()
        assertFalse("a later listener is never shown the share as running", b.state.partner is PartnerView.Sharing)
        a.mailbox.clearWorks = true
        advanceTimeBy(MINUTE)
        runCurrent()
        assertNull(a.mailbox.retained)
    }

    @Test
    fun theSessionTakesOverFromTheMailboxAndSequencesKeepRising() = test {
        val (a, b) = apart(features = PART_TWO)
        shareApart(a, precision = SharePrecision.Exact)
        val mailboxed = a.mailbox.updates.last().sequence
        connect(a, b, aFeatures = PART_TWO, bFeatures = PART_TWO)
        runCurrent()
        a.fix(PARIS)
        advanceTimeBy(10 * SECOND)
        val live = a.updatesSent()
        assertTrue(live.isNotEmpty())
        assertTrue(live.first().sequence > mailboxed)
        val seen = b.state.partner as PartnerView.Sharing
        assertFalse("a live update replaces the mailbox one", seen.share.viaMailbox)
    }

    @Test
    fun theReceiverDropsPastExpiryOlderAndEndedUpdates() = test {
        val (_, b) = apart()
        val share = id(7)
        val now = b.clock.nowEpochMillis()
        // Sent 20 minutes ago with 15 minutes left: past its end on arrival.
        b.mailbox.inbound.tryEmit(inbound(update(share, 1, remaining = 15 * MINUTE), sentAt = now - 20 * MINUTE))
        runCurrent()
        assertNull(b.state.partner)
        b.mailbox.inbound.tryEmit(inbound(update(share, 5, remaining = HOUR), sentAt = now))
        runCurrent()
        assertEquals(5L, (b.state.partner as PartnerView.Sharing).share.sequence)
        advanceTimeBy(SECOND)
        b.mailbox.inbound.tryEmit(inbound(update(share, 4, remaining = HOUR), sentAt = now))
        runCurrent()
        assertEquals("an older sequence is dropped", 5L, (b.state.partner as PartnerView.Sharing).share.sequence)
        b.engine.stopViewing()
        runCurrent()
        advanceTimeBy(SECOND)
        b.mailbox.inbound.tryEmit(inbound(update(share, 9, remaining = HOUR), sentAt = b.clock.nowEpochMillis()))
        runCurrent()
        assertTrue("a share this phone stopped seeing is never revived", b.state.partner is PartnerView.Ended)
    }

    @Test
    fun mailboxUpdatesFromAPartnerThatNeverAnnouncedBit33AreRefused() = test {
        val (_, b) = apart(features = ProtocolFeatures.LOCATION or ProtocolFeatures.ALERTS)
        b.mailbox.inbound.tryEmit(inbound(update(id(3), 1, remaining = HOUR), sentAt = b.clock.nowEpochMillis()))
        runCurrent()
        assertNull(b.state.partner)
    }

    @Test
    fun mailboxUpdatesThatArriveWhileLockedWaitForTheUnlock() = test {
        val rows = MemoryRows()
        val first = phone(seed = 4, rows = rows)
        val other = phone(seed = 5)
        connect(first, other, aFeatures = PART_TWO, bFeatures = PART_TWO)
        runCurrent()
        assertEquals(PartnerReach.Listens.stored, rows.values[LocationKeys.PARTNER_MAILBOX])
        first.job.cancel()
        // A new process started by the Companion Link: storage locked, the pairing not known yet.
        rows.locked = true
        val b = phone(seed = 6, rows = rows)
        b.unlocked.value = false
        b.paired.value = null
        runCurrent()
        b.mailbox.inbound.tryEmit(inbound(update(id(8), 1, remaining = HOUR), sentAt = b.clock.nowEpochMillis()))
        runCurrent()
        assertNull("nothing shown before the pairing is known", b.state.partner)
        advanceTimeBy(2 * MINUTE)
        rows.locked = false
        b.unlocked.value = true
        b.paired.value = true
        runCurrent()
        val seen = b.state.partner as PartnerView.Sharing
        assertEquals(Freshness.Minutes(2), LocationDisplay.freshness(seen.ageMillis))
    }

    // ---- Shares longer than a day --------------------------------------------------------------------------------

    @Test
    fun aLongShareEndsWhenItsDailyConfirmationIsMissed() = test {
        val a = phone(seed = 1)
        val b = phone(seed = 2)
        connect(a, b)
        runCurrent()
        val start = testScheduler.currentTime
        assertNull(a.engine.startShare(3 * DAY, SharePrecision.Approximate))
        runCurrent()
        a.fix(PARIS)
        advanceTimeBy(SECOND)
        assertTrue("never tells the partner more than a day", a.updatesSent().all { it.remainingMillis <= DAY })
        assertFalse(a.state.own!!.confirmDue)
        assertNotNull(a.state.own!!.confirmByMillis)
        advanceTimeBy(start + 12 * HOUR - testScheduler.currentTime + SECOND)
        assertTrue("the 12-hour reminder asks for the tap", a.state.own!!.confirmDue)
        advanceTimeBy(start + DAY - testScheduler.currentTime + SECOND)
        runCurrent()
        assertNull("not confirmed: ended", a.state.own)
        assertEquals(LocationProblem.NotConfirmed, a.state.notice)
        assertEquals(StopReason.Expired, a.stopsSent().last().reason)
        assertEquals(PartnerView.Ended(StopReason.Expired, byMe = false), b.state.partner)
    }

    @Test
    fun aConfirmationKeepsALongShareGoingAndNeedsTheVisibleNotification() = test {
        val a = phone(seed = 1)
        runCurrent()
        val start = testScheduler.currentTime
        assertNull(a.engine.startShare(3 * DAY, SharePrecision.City))
        runCurrent()
        advanceTimeBy(13 * HOUR)
        // The notification was swiped away and cannot come back: the tap is refused.
        a.presence.dismissed = true
        a.presence.repostWorks = false
        assertEquals(LocationProblem.Notifications, a.engine.confirmShare())
        a.presence.dismissed = false
        // Confirming adds a day of sharing: never from a locked phone's lock screen, never past Nook's own lock.
        a.deviceLocked = true
        assertEquals(LocationProblem.StorageLocked, a.engine.confirmShare())
        a.deviceLocked = false
        a.unlocked.value = false
        runCurrent()
        assertEquals(LocationProblem.StorageLocked, a.engine.confirmShare())
        assertTrue("still asking", a.state.own!!.confirmDue)
        a.unlocked.value = true
        runCurrent()
        assertNull(a.engine.confirmShare())
        assertFalse(a.state.own!!.confirmDue)
        advanceTimeBy(start + DAY + HOUR - testScheduler.currentTime)
        assertNotNull("confirmed at 13 hours: runs past the first day", a.state.own)
        advanceTimeBy(start + 13 * HOUR + DAY - testScheduler.currentTime + SECOND)
        runCurrent()
        assertNull("the next confirmation was missed", a.state.own)
        assertEquals(LocationProblem.NotConfirmed, a.state.notice)
    }

    @Test
    fun theConfirmationDeadlineSurvivesARestartThroughTheLedger() = test {
        val rows = MemoryRows()
        val ledger = MemoryLedger()
        val first = phone(seed = 1, rows = rows, ledger = ledger)
        runCurrent()
        val start = testScheduler.currentTime
        assertNull(first.engine.startShare(3 * DAY, SharePrecision.City))
        runCurrent()
        assertTrue(ledger.state.live!!.confirmBoot <= first.clock.bootElapsedMillis() + DAY)
        advanceTimeBy(20 * HOUR)
        first.job.cancel()
        runCurrent()
        val second = phone(seed = 3, rows = rows, ledger = ledger)
        runCurrent()
        assertNotNull(second.state.interrupted)
        assertNull("resuming is not a confirmation", second.engine.resumeInterrupted())
        runCurrent()
        assertTrue(second.state.own!!.confirmDue)
        advanceTimeBy(start + DAY - testScheduler.currentTime + SECOND)
        runCurrent()
        assertNull(second.state.own)
        assertEquals(LocationProblem.NotConfirmed, second.state.notice)
    }

    @Test
    fun aShareExtendedPastADayNeedsTheConfirmationToo() = test {
        val a = phone(seed = 1)
        runCurrent()
        val start = testScheduler.currentTime
        assertNull(a.engine.startShare(20 * HOUR, SharePrecision.City))
        runCurrent()
        assertNull(a.state.own!!.confirmByMillis)
        assertNull(a.engine.extend(2 * DAY))
        assertNotNull(a.state.own!!.confirmByMillis)
        advanceTimeBy(start + DAY - testScheduler.currentTime + SECOND)
        runCurrent()
        assertNull(a.state.own)
    }

    // ---- Find each other ------------------------------------------------------------------------------------------

    private suspend fun TestScope.connected(): Pair<Phone, Phone> {
        val a = phone(seed = 1)
        val b = phone(seed = 2)
        connect(a, b, aFeatures = PART_TWO, bFeatures = PART_TWO)
        runCurrent()
        return a to b
    }

    @Test
    fun findEachOtherNeedsConsentFromBoth() = test {
        val (a, b) = connected()
        assertNull(a.engine.inviteFind())
        runCurrent()
        assertEquals(FindView.Stage.Asking, a.state.find?.stage)
        assertEquals(FindView.Stage.Asked, b.state.find?.stage)
        // Nothing is shared or read on either phone before the partner agrees.
        advanceTimeBy(30 * SECOND)
        assertNull(a.state.own)
        assertNull(b.state.own)
        assertEquals(0, a.source.active + b.source.active)
        assertTrue(a.updatesSent().isEmpty() && b.updatesSent().isEmpty())
        assertNull(b.engine.answerFind(accept = true))
        runCurrent()
        assertEquals(ShareMode.Find, a.state.own?.mode)
        assertEquals(ShareMode.Find, b.state.own?.mode)
        a.fix(PARIS)
        b.fix(NEARBY)
        advanceTimeBy(3 * SECOND)
        assertTrue(a.updatesSent().all { it.mode == ShareMode.Find && it.precision == SharePrecision.Exact })
        assertTrue(a.updatesSent().all { it.remainingMillis <= ShareLimits.FIND_MILLIS })
        val guide = a.state.find!!
        assertEquals(FindView.Stage.Active, guide.stage)
        assertNotNull(guide.distanceMeters)
        assertNotNull(guide.bearingDegrees)
    }

    @Test
    fun aDeclinedOrUnansweredInvitationSharesNothing() = test {
        val (a, b) = connected()
        assertNull(a.engine.inviteFind())
        runCurrent()
        assertNull(b.engine.answerFind(accept = false))
        runCurrent()
        assertEquals(FindView.Stage.Declined, a.state.find?.stage)
        assertNull(a.state.own)
        a.engine.dismissFind()
        assertNull(a.engine.inviteFind())
        runCurrent()
        advanceTimeBy(ShareLimits.FIND_INVITE_LIFETIME_MILLIS + 2 * SECOND)
        assertNull("lapsed", a.state.find)
        assertNull(b.state.find)
        assertNull(a.state.own)
    }

    @Test
    fun eitherStopEndsFindEachOtherForBoth() = test {
        val (a, b) = connected()
        a.engine.inviteFind()
        runCurrent()
        b.engine.answerFind(accept = true)
        runCurrent()
        a.fix(PARIS)
        b.fix(NEARBY)
        advanceTimeBy(2 * SECOND)
        b.engine.stopFind()
        runCurrent()
        assertNull(b.state.own)
        assertNull("the partner's Stop ends it here too", a.state.own)
        assertNull(a.state.find)
        assertFalse(a.state.partner is PartnerView.Sharing)
        assertFalse(b.state.partner is PartnerView.Sharing)
        assertEquals(0, a.source.active + b.source.active)
    }

    @Test
    fun findEachOtherEndsForBothWhenTheConnectionDropsOrTimeRunsOut() = test {
        val (a, b) = connected()
        a.engine.inviteFind()
        runCurrent()
        b.engine.answerFind(accept = true)
        runCurrent()
        disconnect(a, b)
        runCurrent()
        assertNull(a.state.own)
        assertNull(b.state.own)
        val (c, d) = connected()
        c.engine.inviteFind()
        runCurrent()
        d.engine.answerFind(accept = true)
        runCurrent()
        advanceTimeBy(ShareLimits.FIND_MILLIS + 2 * SECOND)
        runCurrent()
        assertNull(c.state.own)
        assertNull(d.state.own)
    }

    @Test
    fun aFindUpdateWithoutAgreementIsRefusedAndAPartnerWithoutBit33CannotBeAsked() = test {
        val (_, b) = connected()
        val find = update(id(5), 1, remaining = 10 * MINUTE)
            .copy(mode = ShareMode.Find, precision = SharePrecision.Exact)
        val payload = (LocationCodec.encode(find) as Outcome.Success).value
        b.transport.locationInbound.tryEmit(LocationInbound(1, payload, 0))
        runCurrent()
        assertNull("no agreement, no Find share", b.state.partner)

        val c = phone(seed = 7)
        val d = phone(seed = 8)
        connect(c, d)
        runCurrent()
        assertEquals(LocationProblem.FindUnavailable, c.engine.inviteFind())
        // A Find invitation from a partner that did not announce bit 33 turns location off for the session.
        val invite = LocationMessage.FindInvite(id(9), 10 * MINUTE)
        d.transport.locationInbound.tryEmit(
            LocationInbound(1, (LocationCodec.encode(invite) as Outcome.Success).value, 0),
        )
        runCurrent()
        assertNull(d.state.find)
        d.transport.locationInbound.tryEmit(LocationInbound(1, payloadOf(update(id(10), 1, HOUR)), 0))
        runCurrent()
        assertNull("location is off for this session", d.state.partner)
    }

    @Test
    fun findNeedsPreciseLocation() = test {
        val (a, _) = connected()
        a.source.accessNow = SourceAccess.ApproximateOnly
        assertEquals(LocationProblem.FindUnavailable, a.engine.inviteFind())
    }

    private fun id(n: Int): LocationId = LocationId.of(ByteArray(LocationId.SIZE) { (n + it + 1).toByte() })!!

    private fun update(share: LocationId, sequence: Long, remaining: Long) = LocationMessage.Update(
        share = share,
        sequence = sequence,
        mode = ShareMode.Live,
        precision = SharePrecision.City,
        remainingMillis = remaining,
        ageMillis = 0,
        windowSeconds = 300,
        latitudeE7 = 488_000_000,
        longitudeE7 = 23_000_000,
        accuracyMeters = 15_839,
        lowBattery = false,
    )

    private fun payloadOf(message: LocationMessage): ByteArray =
        (LocationCodec.encode(message) as Outcome.Success).value

    private fun inbound(message: LocationMessage, sentAt: Long) = MailboxLocationInbound(sentAt, payloadOf(message))

    private companion object {
        const val SECOND = 1_000L
        const val MINUTE = 60 * SECOND
        const val HOUR = 60 * MINUTE
        const val DAY = 24 * HOUR
        const val PART_TWO =
            ProtocolFeatures.LOCATION or ProtocolFeatures.LOCATION_MAILBOX or ProtocolFeatures.ALERTS
        val NEARBY: GeoPoint = GeoPoint.of(48.853_500, 2.350_500)
    }
}
