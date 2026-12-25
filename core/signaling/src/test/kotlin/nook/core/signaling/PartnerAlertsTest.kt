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
import nook.core.protocol.mailbox.SmallChatCodec
import nook.core.protocol.mailbox.SmallText
import nook.core.signaling.mailbox.PartnerAlerts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        textsAllowed: () -> Boolean = { true },
        result: () -> Outcome<Unit> = { Outcome.Success(Unit) },
    ) = PartnerAlerts(
        send = { message ->
            // A copy: the sender zeroes each part's chunk once it went.
            sent += (message as? MailboxMessage.SmallChat)
                ?.let { MailboxMessage.SmallChat(it.sentAt, it.id, it.part, it.parts, it.chunk) } ?: message
            result()
        },
        clock = SchedulerClock(this),
        scope = backgroundScope,
        textsAllowed = textsAllowed,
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

    // ---- ADR-086: short texts ------------------------------------------------------------------------------------

    private fun text(n: Int, body: String = "hello $n") = SmallText(ByteArray(16) { n.toByte() }, null, body)

    @Test
    fun `a short text goes as SmallChat to a partner that keeps texts`() = runTest {
        val sent = mutableListOf<MailboxMessage>()
        val alerts = alerts(sent, listening = null).also { it.listening(true, texts = true) }
        alerts.queued(text(1))
        runCurrent()
        val part = sent.single() as MailboxMessage.SmallChat
        assertEquals(1, part.parts)
        // The spell is alerted: a long message after it adds no Waiting.
        alerts.queued()
        runCurrent()
        assertEquals(1, sent.size)
    }

    @Test
    fun `a long text goes in order, part by part`() = runTest {
        val sent = mutableListOf<MailboxMessage>()
        val alerts = alerts(sent, listening = null).also { it.listening(true, texts = true) }
        alerts.queued(text(1, "x".repeat(400)))
        alerts.queued(text(2))
        runCurrent()
        val parts = sent.map { it as MailboxMessage.SmallChat }
        assertEquals(listOf(0, 1, 0), parts.map { it.part })
        assertEquals(listOf(1, 1, 2), parts.map { it.id[0].toInt() })
    }

    @Test
    fun `without the partner's texts bit, or too long, a text falls back to Waiting`() = runTest {
        val sent = mutableListOf<MailboxMessage>()
        val alerts = alerts(sent)
        alerts.queued(text(1))
        runCurrent()
        assertTrue(sent.single() is MailboxMessage.Waiting)
        val other = mutableListOf<MailboxMessage>()
        val keeping = alerts(other, listening = null).also { it.listening(true, texts = true) }
        keeping.queued(text(2, "x".repeat(SmallChatCodec.MAX_PAYLOAD)))
        runCurrent()
        assertTrue(other.single() is MailboxMessage.Waiting)
    }

    @Test
    fun `texts never go without alerts on`() = runTest {
        val sent = mutableListOf<MailboxMessage>()
        val alerts = alerts(sent, listening = null).also { it.listening(false, texts = true) }
        alerts.queued(text(1))
        runCurrent()
        assertTrue(sent.isEmpty())
    }

    @Test
    fun `the text rate is bounded and the rest share the Waiting policy`() = runTest {
        val sent = mutableListOf<MailboxMessage>()
        val alerts = alerts(sent, listening = null).also { it.listening(true, texts = true) }
        repeat(PartnerAlerts.TEXT_BURST + 5) { n ->
            alerts.queued(text(n))
            runCurrent()
        }
        assertEquals(PartnerAlerts.TEXT_BURST, sent.count { it is MailboxMessage.SmallChat })
        // The spell was already alerted by the texts: no Waiting is added.
        assertEquals(0, sent.count { it is MailboxMessage.Waiting })
        advanceTimeBy(60_000L / PartnerAlerts.TEXT_PER_MINUTE)
        alerts.queued(text(99))
        runCurrent()
        assertEquals(PartnerAlerts.TEXT_BURST + 1, sent.count { it is MailboxMessage.SmallChat })
    }

    @Test
    fun `a text that fails falls back to Waiting`() = runTest {
        val sent = mutableListOf<MailboxMessage>()
        val alerts = alerts(sent, listening = null, result = { failure(ErrorCode.SIGNALING_ALL_BROKERS_DOWN) })
            .also { it.listening(true, texts = true) }
        alerts.queued(text(1))
        runCurrent()
        // The partner is still told at once that something waits.
        assertTrue(sent[0] is MailboxMessage.SmallChat)
        assertTrue(sent[1] is MailboxMessage.Waiting)
        assertEquals(2, sent.size)
    }

    @Test
    fun `meeting drops queued texts`() = runTest {
        val sent = mutableListOf<MailboxMessage>()
        val alerts = alerts(sent, listening = null).also { it.listening(true, texts = true) }
        alerts.queued(text(1))
        alerts.queued(text(2))
        alerts.together()
        runCurrent()
        assertTrue(sent.isEmpty())
    }

    @Test
    fun `remembered texts follow alerts and a lock forgets them`() = runTest {
        val sent = mutableListOf<MailboxMessage>()
        val alerts = alerts(sent, listening = null).also { it.remembered(on = true, texts = true) }
        alerts.queued(text(1))
        runCurrent()
        assertTrue(sent.single() is MailboxMessage.SmallChat)
        alerts.forget()
        alerts.queued(text(2))
        runCurrent()
        assertEquals(1, sent.size)
    }

    @Test
    fun `without the sender's consent a text goes as Waiting only`() = runTest {
        val sent = mutableListOf<MailboxMessage>()
        val alerts = alerts(sent, listening = null, textsAllowed = { false }).also { it.listening(true, texts = true) }
        alerts.queued(text(1))
        runCurrent()
        assertTrue(sent.single() is MailboxMessage.Waiting)
    }

    @Test
    fun `consent is checked again before every part`() = runTest {
        val sent = mutableListOf<MailboxMessage>()
        var allowed = true
        val alerts = PartnerAlerts(
            send = { message ->
                sent += message
                allowed = false // turned off while the first part goes
                Outcome.Unit
            },
            clock = SchedulerClock(this),
            scope = backgroundScope,
            textsAllowed = { allowed },
        ).also { it.listening(true, texts = true) }
        alerts.queued(text(1, "x".repeat(400)))
        runCurrent()
        assertEquals(1, sent.count { it is MailboxMessage.SmallChat })
    }

    @Test
    fun `a withdrawn text is not sent, and a later one still is`() = runTest {
        val sent = mutableListOf<MailboxMessage>()
        val alerts = alerts(sent, listening = null).also { it.listening(true, texts = true) }
        alerts.queued(text(1))
        alerts.queued(text(2))
        alerts.queued(text(3))
        alerts.withdraw(text(1).id) // edited or deleted before it left
        alerts.withdraw(text(2).id)
        runCurrent()
        val ids = sent.filterIsInstance<MailboxMessage.SmallChat>().map { it.id[0].toInt() }
        assertEquals(listOf(3), ids)
    }

    @Test
    fun `withdrawing everything stops what waits`() = runTest {
        val sent = mutableListOf<MailboxMessage>()
        val alerts = alerts(sent, listening = null).also { it.listening(true, texts = true) }
        alerts.queued(text(1))
        alerts.queued(text(2))
        alerts.withdrawAll()
        runCurrent()
        // No text goes; what they were for still waits, so the partner is told as for any message (round 2, M3).
        assertTrue(sent.single() is MailboxMessage.Waiting)
    }

    @Test
    fun `an edited text that was withdrawn is still announced`() = runTest {
        val sent = mutableListOf<MailboxMessage>()
        val alerts = alerts(sent, listening = null).also { it.listening(true, texts = true) }
        alerts.queued(text(1))
        alerts.withdraw(text(1).id)
        runCurrent()
        assertTrue(sent.single() is MailboxMessage.Waiting)
    }

    @Test
    fun `alerts turned off while a text goes send nothing more`() = runTest {
        val sent = mutableListOf<MailboxMessage>()
        var alertsOn = true
        val alerts = PartnerAlerts(
            send = { message ->
                sent += message
                alertsOn = false // "Tell your partner when you write" turned off during part 0
                Outcome.Unit
            },
            clock = SchedulerClock(this),
            scope = backgroundScope,
            textsAllowed = { alertsOn },
            alertsAllowed = { alertsOn },
        ).also { it.listening(true, texts = true) }
        alerts.queued(text(1, "x".repeat(400)))
        runCurrent()
        assertEquals(1, sent.size)
        assertTrue(sent.single() is MailboxMessage.SmallChat)
        alerts.queued()
        runCurrent()
        assertEquals(1, sent.size)
    }

    @Test
    fun `the earlier flag is stamped as a text goes`() = runTest {
        val sent = mutableListOf<MailboxMessage>()
        var failFirst = true
        val alerts = alerts(sent, listening = null, result = {
            if (failFirst) {
                failFirst = false
                failure(ErrorCode.SIGNALING_ALL_BROKERS_DOWN)
            } else {
                Outcome.Unit
            }
        }).also { it.listening(true, texts = true) }
        alerts.queued(text(1))
        alerts.queued(text(2))
        runCurrent()
        val second = sent.filterIsInstance<MailboxMessage.SmallChat>().last()
        assertEquals(2, second.id[0].toInt())
        assertTrue((SmallChatCodec.join(second.id, listOf(second.chunk)) as Outcome.Success).value.earlierWaiting)
    }

    @Test
    fun `a day's parts are capped and the rest falls back to Waiting`() = runTest {
        val sent = mutableListOf<MailboxMessage>()
        val alerts = alerts(sent, listening = null).also { it.listening(true, texts = true) }
        val long = "x".repeat(SmallChatCodec.MAX_PAYLOAD - 1) // three parts each
        repeat(PartnerAlerts.TEXT_PARTS_PER_DAY / 3 + 2) { n ->
            alerts.queued(text(n, long))
            runCurrent()
            advanceTimeBy(60_000L)
        }
        assertEquals(PartnerAlerts.TEXT_PARTS_PER_DAY, sent.count { it is MailboxMessage.SmallChat })
        // Still the same UTC day: the next text is told as Waiting once the repeat interval allows.
        advanceTimeBy(PartnerAlerts.REPEAT_MILLIS)
        alerts.queued(text(200))
        runCurrent()
        assertEquals(PartnerAlerts.TEXT_PARTS_PER_DAY, sent.count { it is MailboxMessage.SmallChat })
        assertTrue(sent.last() is MailboxMessage.Waiting)
    }

    @Test
    fun `a text after one that did not go early says earlier messages wait`() = runTest {
        val sent = mutableListOf<MailboxMessage>()
        val alerts = alerts(sent, listening = null).also { it.listening(true, texts = true) }
        alerts.queued() // a photo: no early copy
        runCurrent()
        alerts.queued(text(1))
        runCurrent()
        val part = sent.filterIsInstance<MailboxMessage.SmallChat>().single()
        val text = (SmallChatCodec.join(part.id, listOf(part.chunk)) as Outcome.Success).value
        assertTrue(text.earlierWaiting)
        // A new spell starts clean.
        alerts.together()
        advanceTimeBy(PartnerAlerts.REPEAT_MILLIS)
        alerts.queued(text(2))
        runCurrent()
        val next = sent.filterIsInstance<MailboxMessage.SmallChat>().last()
        assertFalse((SmallChatCodec.join(next.id, listOf(next.chunk)) as Outcome.Success).value.earlierWaiting)
    }
}
