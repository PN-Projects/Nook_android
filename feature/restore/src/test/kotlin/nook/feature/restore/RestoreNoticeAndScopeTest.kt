package nook.feature.restore

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import nook.core.history.RestoreStatus
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * The security delay's notice follows the engine, never the button (ADR-103 amendment, security review H2), and the
 * scope's dates are this phone's days (security review L2).
 */
class RestoreNoticeAndScopeTest {
    @Test
    fun `a cancel still to settle shows Cancelling while the delay runs or before storage was read`() {
        for (status in listOf(RestoreStatus.None, RestoreStatus.Waiting(START), RestoreStatus.Giving(0, 1))) {
            assertEquals(DelayNotice.Cancelling, noticeOf(status, known = false, cancelPending = true))
        }
        assertEquals(DelayNotice.Cancelling, noticeOf(RestoreStatus.Waiting(START), known = true, true))
        // A cancel on the new phone, or during a transfer, posts no notice.
        assertEquals(DelayNotice.Clear, noticeOf(RestoreStatus.Giving(0, 1), known = true, cancelPending = true))
        assertEquals(DelayNotice.Clear, noticeOf(RestoreStatus.Receiving(0, 1), known = true, cancelPending = true))
    }

    @Test
    fun `the notice leaves Waiting only once storage said so`() {
        assertEquals(DelayNotice.Starts(START), noticeOf(RestoreStatus.Waiting(START), known = true, false))
        // A process started while Nook is locked keeps the notice it finds, and its Cancel still works.
        assertEquals(DelayNotice.Keep, noticeOf(RestoreStatus.None, known = false, cancelPending = false))
        assertEquals(DelayNotice.Clear, noticeOf(RestoreStatus.None, known = true, cancelPending = false))
        assertEquals(DelayNotice.Clear, noticeOf(RestoreStatus.Giving(0, 1), known = true, cancelPending = false))
    }

    @Test
    fun `hidden notifications and a Private call hold the notice back, and it is posted once they allow it`() {
        val waiting = RestoreStatus.Waiting(START)
        assertEquals(DelayNotice.Clear, noticeOf(waiting, known = true, cancelPending = false, suppressed = true))
        assertEquals(DelayNotice.Clear, noticeOf(waiting, known = true, cancelPending = true, suppressed = true))
        assertEquals(DelayNotice.Clear, noticeOf(RestoreStatus.None, known = false, false, suppressed = true))
    }

    @OptIn(ExperimentalCoroutinesApi::class) // UnconfinedTestDispatcher
    @Test
    fun `the notice is decided again when the choice to hide or a Private call ends (security re-review L-6)`() =
        runTest {
            val status = MutableStateFlow<RestoreStatus>(RestoreStatus.Waiting(START))
            val hidden = MutableStateFlow(true)
            val quiet = MutableStateFlow(true)
            val seen = mutableListOf<DelayNotice>()
            val job = launch(UnconfinedTestDispatcher(testScheduler)) {
                noticeFlow(status, MutableStateFlow(true), MutableStateFlow(false), hidden, quiet).toList(seen)
            }
            hidden.value = false
            assertEquals(listOf(DelayNotice.Clear), seen)
            // The call ends while the delay still runs: the notice it held back is posted now.
            quiet.value = false
            assertEquals(listOf(DelayNotice.Clear, DelayNotice.Starts(START)), seen)
            // A Private call that starts takes it away, and its end posts it again.
            quiet.value = true
            quiet.value = false
            assertEquals(
                listOf(DelayNotice.Clear, DelayNotice.Starts(START), DelayNotice.Clear, DelayNotice.Starts(START)),
                seen,
            )
            job.cancel()
        }

    @Test
    fun `the chosen days are local days, west and east of UTC`() {
        for (zone in listOf(ZoneId.of("America/Los_Angeles"), ZoneId.of("Asia/Kolkata"), ZoneOffset.UTC)) {
            val first = LocalDate.of(2026, 3, 7)
            val last = LocalDate.of(2026, 3, 9)
            val (from, to) = localRange(utcMidnight(first), utcMidnight(last), zone)
            assertEquals(first.atStartOfDay(zone).toInstant().toEpochMilli(), from)
            assertEquals(last.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() - 1, to)
            // The evening before the first day is outside; the late evening of the last day is inside.
            assertEquals(true, from - 1 < first.atStartOfDay(zone).toInstant().toEpochMilli())
            val lateLast = last.atTime(23, 30).atZone(zone).toInstant().toEpochMilli()
            assertEquals(true, lateLast in from..to)
            // Shown again, the picker selects the same days.
            assertEquals(utcMidnight(first), pickerDay(from, zone))
            assertEquals(utcMidnight(last), pickerDay(to, zone))
        }
    }

    @Test
    fun `a reversed or single day selection is still one valid range`() {
        val zone = ZoneId.of("America/New_York")
        val day = utcMidnight(LocalDate.of(2026, 7, 1))
        val (from, to) = localRange(day, day, zone)
        assertEquals(DAY_MILLIS - 1, to - from)
        assertEquals(localRange(day, day + 2 * DAY_MILLIS, zone), localRange(day + 2 * DAY_MILLIS, day, zone))
    }

    private fun utcMidnight(date: LocalDate): Long = date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()

    private companion object {
        const val START = 1_767_225_600_000L
        const val DAY_MILLIS = 86_400_000L
    }
}
