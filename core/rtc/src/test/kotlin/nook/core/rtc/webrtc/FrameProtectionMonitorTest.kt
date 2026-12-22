package nook.core.rtc.webrtc

import nook.core.rtc.webrtc.FrameProtectionMonitor.Direction.Receiving
import nook.core.rtc.webrtc.FrameProtectionMonitor.Direction.Sending
import nook.core.rtc.webrtc.FrameProtectionMonitor.Signal
import org.junit.Assert.assertEquals
import org.junit.Test

class FrameProtectionMonitorTest {
    private val failures = ArrayList<Unit>()
    private val partner = ArrayList<Boolean>()
    private val monitor = FrameProtectionMonitor(onFailure = { failures += Unit }, onPartnerFrames = { partner += it })

    @Test
    fun nothingCountsBeforeTheSessionKeysAreIn() {
        // Placeholder keys: the partner's frames are expected to fail until both phones install the session's keys.
        monitor.observe(0, Receiving, Signal.AuthenticationFailed)
        monitor.observe(1, Sending, Signal.EncryptionFailed)
        monitor.observe(0, Receiving, Signal.Ok)
        assertEquals(emptyList<Boolean>(), partner)
        assertEquals(0, failures.size)
    }

    @Test
    fun partnerChangesAreReportedOnceEach() {
        monitor.keyed()
        monitor.observe(0, Receiving, Signal.Ok)
        monitor.observe(0, Receiving, Signal.Ok)
        monitor.observe(0, Receiving, Signal.AuthenticationFailed)
        monitor.observe(0, Receiving, Signal.MissingKey)
        monitor.observe(0, Receiving, Signal.Ok)
        assertEquals(listOf(true, false, true), partner)
    }

    @Test
    fun aGoodStreamNeverMasksAFailingOne() {
        monitor.keyed()
        monitor.observe(1, Receiving, Signal.AuthenticationFailed) // Video tampered.
        monitor.observe(0, Receiving, Signal.Ok) // Audio fine, reported after.
        assertEquals(listOf(false), partner)
        monitor.observe(1, Receiving, Signal.Ok)
        assertEquals(listOf(false, true), partner)
    }

    @Test
    fun placeholderFailuresFromBeforeTheKeysAreForgotten() {
        monitor.observe(1, Receiving, Signal.AuthenticationFailed)
        monitor.keyed()
        monitor.observe(0, Receiving, Signal.Ok)
        assertEquals(listOf(true), partner)
    }

    @Test
    fun internalErrorsAreNotAuthenticationResults() {
        monitor.keyed()
        monitor.observe(0, Receiving, Signal.Ok)
        monitor.observe(0, Receiving, Signal.Other)
        monitor.observe(1, Sending, Signal.Other)
        assertEquals(listOf(true), partner)
        assertEquals(0, failures.size)
    }

    @Test
    fun anEncryptionFailureIsReportedOnce() {
        monitor.keyed()
        repeat(3) { monitor.observe(1, Sending, Signal.EncryptionFailed) }
        assertEquals(1, failures.size)
        monitor.observe(1, Sending, Signal.Ok)
        assertEquals(emptyList<Boolean>(), partner)
    }

    @Test
    fun nothingIsReportedAfterCloseOrFromAnUnknownSlot() {
        monitor.keyed()
        monitor.observe(-1, Receiving, Signal.Ok)
        monitor.observe(FrameProtectionMonitor.MAX_STREAMS, Receiving, Signal.Ok)
        monitor.close()
        monitor.observe(0, Receiving, Signal.Ok)
        monitor.observe(1, Sending, Signal.EncryptionFailed)
        assertEquals(emptyList<Boolean>(), partner)
        assertEquals(0, failures.size)
    }
}
