package nook.core.rtc.webrtc

import android.Manifest
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import nook.core.common.result.Outcome
import nook.core.crypto.SecretBytes
import nook.core.protocol.session.SessionChannel
import nook.core.protocol.signaling.IceCandidate
import nook.core.rtc.IceConfig
import nook.core.rtc.MediaOptions
import nook.core.rtc.RtcConnection
import nook.core.rtc.RtcEvents
import nook.core.rtc.TransportState
import nook.core.rtc.session.MediaKeys
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.webrtc.VideoFrame
import org.webrtc.VideoSink
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * ADR-062 against the real native library: two Nook connections in one process, connected over host candidates.
 * Checks what the security and protocol reviews of M4Q could only infer from the library's source: matching frame
 * keys decrypt in both directions; a partner under other keys, or one that never installs keys, is never accepted;
 * and the descriptions really carry constant-bitrate Opus, no H.264 video and encrypted header extensions.
 */
@RunWith(AndroidJUnit4::class)
class FrameEncryptionLoopbackTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val opened = ArrayList<RtcConnection>()

    @Before
    fun grantMicrophone() {
        // Audio frames are only produced while the microphone records; the test APK declares the permission.
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        automation.grantRuntimePermission(context.packageName, Manifest.permission.RECORD_AUDIO)
        automation.grantRuntimePermission(context.packageName, Manifest.permission.CAMERA)
    }

    @After
    fun closeAll() {
        opened.forEach { it.close() }
    }

    private class Side : RtcEvents {
        private val lock = Any()
        private val outgoing = ArrayList<IceCandidate>()
        private var peer: RtcConnection? = null
        val partnerFrames = CopyOnWriteArrayList<Boolean>()
        val failures = CopyOnWriteArrayList<Unit>()

        @Volatile var connected = false

        /** Candidates are held until the partner has both descriptions, then delivered in order. */
        fun deliverTo(partner: RtcConnection) {
            val held = synchronized(lock) {
                peer = partner
                ArrayList(outgoing).also { outgoing.clear() }
            }
            held.forEach(partner::addRemoteCandidate)
        }

        override fun onLocalCandidate(candidate: IceCandidate) {
            val target = synchronized(lock) { peer ?: null.also { outgoing += candidate } }
            target?.addRemoteCandidate(candidate)
        }

        override fun onGatheringComplete() = Unit

        override fun onTransportState(state: TransportState) {
            if (state == TransportState.Connected) connected = true
        }

        override fun onChannelOpen(channel: SessionChannel) = Unit

        override fun onChannelClosed(channel: SessionChannel) = Unit

        override fun onChannelMessage(channel: SessionChannel, bytes: ByteArray) = Unit

        override fun onMediaProtectionFailed() {
            failures += Unit
        }

        override fun onPartnerFrames(authentic: Boolean) {
            partnerFrames += authentic
        }
    }

    private class Pair(
        val a: RtcConnection,
        val b: RtcConnection,
        val sideA: Side,
        val sideB: Side,
        val offer: String,
        val answer: String,
        val videoAtB: AtomicInteger,
    )

    /** Decoded frames only reach a sink after authenticated decryption: a count proves video decrypts end to end. */
    private class FrameCounter(val count: AtomicInteger = AtomicInteger()) : VideoSink {
        override fun onFrame(frame: VideoFrame) {
            count.incrementAndGet()
        }
    }

    /** A sends video when [video] (and the device has a camera); each phone has its own engine and renderers. */
    private fun connect(video: Boolean = false): Pair = runBlocking {
        val engineA = WebRtcEngine(context)
        val engineB = WebRtcEngine(context)
        val counter = FrameCounter()
        engineB.attachRemote(counter)
        val sideA = Side()
        val sideB = Side()
        val a = engineA.open(IceConfig(emptyList()), MediaOptions(video = video), sideA).value()
        opened += a
        val b = engineB.open(IceConfig(emptyList()), MediaOptions(video = false), sideB).value()
        opened += b
        val offer = a.createOffer(iceRestart = false).value()
        b.setRemoteDescription(isOffer = true, sdp = offer).value()
        val answer = b.createAnswer().value()
        a.setRemoteDescription(isOffer = false, sdp = answer).value()
        sideA.deliverTo(b)
        sideB.deliverTo(a)
        await("transport connects") { sideA.connected && sideB.connected }
        // As the session does after mutual key confirmation: microphone on, partner's media played.
        listOf(a, b).forEach { connection ->
            connection.setMicrophoneEnabled(true)
            connection.setReceiving(true)
        }
        Pair(a, b, sideA, sideB, offer, answer, counter.count)
    }

    private fun <T> Outcome<T>.value(): T = (this as? Outcome.Success)?.value ?: throw AssertionError("$this")

    private fun key(fill: Int) = SecretBytes.copyOf(ByteArray(32) { (fill + it).toByte() })

    private fun keys(sending: Int, receiving: Int) = MediaKeys(key(sending), key(receiving))

    private fun await(what: String, timeoutMs: Long = TIMEOUT_MS, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (!condition()) {
            if (System.nanoTime() > deadline) throw AssertionError("timed out: $what")
            Thread.sleep(POLL_MS)
        }
    }

    @Test
    fun matchingKeysDecryptInBothDirections() {
        val pair = connect()
        assertTrue(pair.a.protectMedia(keys(sending = 1, receiving = 2)))
        assertTrue(pair.b.protectMedia(keys(sending = 2, receiving = 1)))
        await("A's frames decrypt at B") { pair.sideB.partnerFrames.lastOrNull() == true }
        await("B's frames decrypt at A") { pair.sideA.partnerFrames.lastOrNull() == true }
        assertEquals(emptyList<Unit>(), pair.sideA.failures + pair.sideB.failures)
        assertFalse("a second key set is refused", pair.a.protectMedia(keys(sending = 1, receiving = 2)))
    }

    @Test
    fun framesUnderAnotherKeyAreNeverAccepted() {
        val pair = connect()
        assertTrue(pair.a.protectMedia(keys(sending = 1, receiving = 2)))
        assertTrue(pair.b.protectMedia(keys(sending = 3, receiving = 1))) // B encrypts under a key A doesn't have.
        await("A's frames still decrypt at B") { pair.sideB.partnerFrames.lastOrNull() == true }
        Thread.sleep(OBSERVE_MS)
        assertFalse("never authentic", pair.sideA.partnerFrames.contains(true))
        // Observed on this library build: A's receiver was already failing under the placeholder keys and keeps
        // failing, so its state never changes and no callback fires. The session's "never verified" deadline
        // (SessionTimeouts.mediaVerify) is what ends such a call; nothing may wait for a failure callback.
    }

    @Test
    fun aPartnerThatNeverInstallsKeysIsNeverAccepted() {
        // B keeps its random placeholder keys: whatever the library does with an unkeyed cryptor, A never accepts
        // B's frames, and B (not keyed) reports nothing at all.
        val pair = connect()
        assertTrue(pair.a.protectMedia(keys(sending = 1, receiving = 2)))
        Thread.sleep(OBSERVE_MS)
        assertFalse(pair.sideA.partnerFrames.contains(true))
        assertEquals(emptyList<Boolean>(), pair.sideB.partnerFrames)
    }

    @Test
    fun videoFramesDecryptAndPlayOnlyUnderTheRightKey() {
        val pair = connect(video = true)
        assumeTrue("this device has a camera", pair.a.hasCamera)
        pair.a.setCameraEnabled(true)
        assertTrue(pair.a.protectMedia(keys(sending = 1, receiving = 2)))
        assertTrue(pair.b.protectMedia(keys(sending = 2, receiving = 1)))
        await("A's camera frames decrypt and render at B") { pair.videoAtB.get() > MIN_FRAMES }
        assertEquals(emptyList<Unit>(), pair.sideA.failures + pair.sideB.failures)
    }

    @Test
    fun videoUnderAnotherKeyNeverRenders() {
        val pair = connect(video = true)
        assumeTrue("this device has a camera", pair.a.hasCamera)
        pair.a.setCameraEnabled(true)
        assertTrue(pair.a.protectMedia(keys(sending = 3, receiving = 2))) // A encrypts under a key B doesn't have.
        assertTrue(pair.b.protectMedia(keys(sending = 2, receiving = 1)))
        Thread.sleep(OBSERVE_MS)
        assertEquals("no frame under another key is ever decoded", 0, pair.videoAtB.get())
        assertFalse(pair.sideB.partnerFrames.contains(true))
    }

    @Test
    fun descriptionsCarryTheMediaRules() {
        val pair = connect()
        for (sdp in listOf(pair.offer, pair.answer)) {
            assertTrue("constant-bitrate Opus", sdp.contains("cbr=1"))
            assertTrue("no H.264 video", MediaSdp.encryptsCleanly(sdp))
            assertTrue("a video section is still negotiated", MediaSdp.videoCodecs(sdp).isNotEmpty())
            assertNotNull(
                "RTP header extensions are negotiated encrypted (RFC 6904)",
                sdp.lineSequence().firstOrNull { it.contains("urn:ietf:params:rtp-hdrext:encrypt") },
            )
        }
    }

    private companion object {
        const val TIMEOUT_MS = 20_000L
        const val OBSERVE_MS = 4_000L
        const val POLL_MS = 50L
        const val MIN_FRAMES = 10
    }
}
