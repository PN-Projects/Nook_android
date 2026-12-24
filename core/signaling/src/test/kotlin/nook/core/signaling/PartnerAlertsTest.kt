package nook.core.signaling

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.platform.NookClock
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.mailbox.MailboxMessage
import nook.core.signaling.mailbox.PartnerAlerts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** ADR-083: one content-free alert per spell apart, at once, spaced, and only to a partner that listens. */
@OptIn(ExperimentalCoroutinesApi::class)
class PartnerAlertsTest {
    private class SchedulerClock(private val scope: TestScope) : NookClock {
        override fun nowEpochMillis(): Long = 1_700_000_000_000 + scope.testScheduler.currentTime
        override fun monotonicNanos(): Long = scope.testScheduler.currentTime * 1_000_000
        override fun bootElapsedMillis(): Long = scope.testScheduler.currentTime
    }

    private fun TestScope.alerts(
        sent: MutableList<MailboxMessage>,
        listening: Boolean? = true,
        result: () -> Outcome<Unit> = { Outcome.Success(Unit) },
    ) = PartnerAlerts(
        send = { message ->
            sent += message
            result()
        },
        clock = SchedulerClock(this),
        scope = backgroundScope,
    ).also { alerts -> listening?.let(alerts::listening) }

    @Test
    fun `the first message of a spell alerts at once`() = runTest {
        val sent = mutableListOf<MailboxMessage>()
        val alerts = alerts(sent)
        alerts.queued()
        runCurrent()
        assertEquals(1, sent.size)
        assertTrue(sent.single() is MailboxMessage.Waiting)
    }

    @Test
    fun `a burst of messages shares one alert`() = runTest {
        val sent = mutableListOf<MailboxMessage>()
        val alerts = alerts(sent)
        repeat(5) {
            alerts.queued()
            advanceTimeBy(500)
        }
        runCurrent()
        assertEquals(1, sent.size)
    }

    @Test
    fun `alerts within one spell are spaced by the repeat interval`() = runTest {
        val sent = mutableListOf<MailboxMessage>()
        val alerts = alerts(sent)
        alerts.queued()
        runCurrent()
        advanceTimeBy(PartnerAlerts.REPEAT_MILLIS - 1)
        alerts.queued()
        runCurrent()
        assertEquals(1, sent.size)
        advanceTimeBy(1)
        alerts.queued()
        runCurrent()
        assertEquals(2, sent.size)
    }

    @Test
    fun `meeting ends the spell but never resets the minimum gap`() = runTest {
        val sent = mutableListOf<MailboxMessage>()
        val alerts = alerts(sent)
        alerts.queued()
        runCurrent()
        alerts.together()
        // A link that forms and drops again: the new spell still waits the minimum gap.
        alerts.queued()
        runCurrent()
        assertEquals(1, sent.size)
        advanceTimeBy(PartnerAlerts.MIN_GAP_MILLIS)
        alerts.queued()
        runCurrent()
        assertEquals(2, sent.size)
    }

    @Test
    fun `no alert goes to a partner whose link is off or unknown`() = runTest {
        val sent = mutableListOf<MailboxMessage>()
        val unknown = alerts(sent, listening = null)
        unknown.queued()
        runCurrent()
        val off = alerts(sent, listening = false)
        off.queued()
        runCurrent()
        assertEquals(0, sent.size)
    }

    @Test
    fun `what the database remembers never overrides what a session told`() = runTest {
        val sent = mutableListOf<MailboxMessage>()
        val told = alerts(sent, listening = false)
        told.remembered(true)
        told.queued()
        runCurrent()
        assertEquals(0, sent.size)
        val remembered = alerts(sent, listening = null)
        remembered.remembered(true)
        remembered.queued()
        runCurrent()
        assertEquals(1, sent.size)
    }

    @Test
    fun `a failed or throwing send lets a later message try again after the minimum gap`() = runTest {
        val sent = mutableListOf<MailboxMessage>()
        var mode = 0
        val alerts = alerts(sent) {
            when (mode) {
                0 -> failure(ErrorCode.SIGNALING_ALL_BROKERS_DOWN)
                1 -> error("broken")
                else -> Outcome.Success(Unit)
            }
        }
        alerts.queued()
        runCurrent()
        // A failing broker never brings two attempts closer than the minimum gap.
        alerts.queued()
        runCurrent()
        assertEquals(1, sent.size)
        mode = 1
        advanceTimeBy(PartnerAlerts.MIN_GAP_MILLIS)
        alerts.queued()
        runCurrent()
        mode = 2
        advanceTimeBy(PartnerAlerts.MIN_GAP_MILLIS)
        alerts.queued()
        runCurrent()
        assertEquals(3, sent.size)
        // The success counts for the spell: the next alert waits the repeat interval.
        advanceTimeBy(PartnerAlerts.MIN_GAP_MILLIS)
        alerts.queued()
        runCurrent()
        assertEquals(3, sent.size)
    }

    @Test
    fun `a locked storage forgets the partner until the database is read again`() = runTest {
        val sent = mutableListOf<MailboxMessage>()
        val alerts = alerts(sent)
        alerts.forget()
        alerts.queued()
        runCurrent()
        assertEquals(0, sent.size)
        alerts.remembered(true)
        alerts.queued()
        runCurrent()
        assertEquals(1, sent.size)
    }

    @Test
    fun `an alert that meeting let go still counts for the minimum gap only`() = runTest {
        val sent = mutableListOf<MailboxMessage>()
        val alerts = alerts(sent)
        alerts.queued()
        alerts.together()
        runCurrent()
        assertEquals(0, sent.size)
        advanceTimeBy(PartnerAlerts.MIN_GAP_MILLIS)
        alerts.queued()
        runCurrent()
        assertEquals(1, sent.size)
    }
}
