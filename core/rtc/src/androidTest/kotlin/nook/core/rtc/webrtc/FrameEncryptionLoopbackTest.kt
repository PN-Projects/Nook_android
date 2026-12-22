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
import nook.core.rtc.quality.AudioProfile
import nook.core.rtc.quality.QualityTarget
import nook.core.rtc.quality.StatsReader
import nook.core.rtc.quality.VideoCodec
import nook.core.rtc.quality.VideoStep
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
    private fun connect(
        video: Boolean = false,
        codecs: List<VideoCodec> = MediaOptions.DEFAULT_VIDEO_CODECS,
    ): Pair = runBlocking {
        val engineA = WebRtcEngine(context)
        val engineB = WebRtcEngine(context)
        val counter = FrameCounter()
        engineB.attachRemote(counter)
        val sideA = Side()
        val sideB = Side()
        val a = engineA.open(IceConfig(emptyList()), MediaOptions(video = video, videoCodecs = codecs), sideA).value()
        opened += a
        val b = engineB.open(IceConfig(emptyList()), MediaOptions(video = false, videoCodecs = codecs), sideB).value()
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

    /**
     * Security review M1 (ADR-063): AV1 and VP9 are preferred when both phones run them in hardware, so their frames
     * must decrypt under the right key and never render under another, like VP8. The emulator runs the software
     * encoders; the bitstream and the frame encryption are the same as with hardware ones.
     */
    private fun assertCodecEncrypts(codec: VideoCodec) {
        val ranked = listOf(codec) + MediaOptions.DEFAULT_VIDEO_CODECS.filter { it != codec }
        val right = connect(video = true, codecs = ranked)
        assumeTrue("this device has a camera", right.a.hasCamera)
        assumeTrue(
            "this build offers ${codec.mime}",
            MediaSdp.videoCodecs(right.answer).firstOrNull().equals(codec.mime.substringAfter('/'), ignoreCase = true),
        )
        right.a.setCameraEnabled(true)
        assertTrue(right.a.protectMedia(keys(sending = 1, receiving = 2)))
        assertTrue(right.b.protectMedia(keys(sending = 2, receiving = 1)))
        await("${codec.mime} frames decrypt and render") { right.videoAtB.get() > MIN_FRAMES }
        assertEquals(emptyList<Unit>(), right.sideA.failures + right.sideB.failures)
        val sent = runBlocking { right.a.qualityReport() }?.let { StatsReader().read(0, it).videoCodec }
        assertEquals("the call really sent ${codec.mime}", codec.mime.substringAfter('/').lowercase(), sent)
        closeAll()

        val wrong = connect(video = true, codecs = ranked)
        wrong.a.setCameraEnabled(true)
        assertTrue(wrong.a.protectMedia(keys(sending = 3, receiving = 2)))
        assertTrue(wrong.b.protectMedia(keys(sending = 2, receiving = 1)))
        Thread.sleep(OBSERVE_MS)
        assertEquals("no ${codec.mime} frame under another key is decoded", 0, wrong.videoAtB.get())
        assertFalse(wrong.sideB.partnerFrames.contains(true))
    }

    @Test
    fun vp9FramesEncryptEndToEnd() = assertCodecEncrypts(VideoCodec.Vp9)

    /**
     * AV1 frames never rendered under frame encryption here (security review M1), so AV1 is refused like H.264:
     * even a phone that ranks it first never offers it, and the description check refuses it.
     */
    @Test
    fun av1IsNeverNegotiated() {
        val pair = connect(video = true, codecs = listOf(VideoCodec.Av1) + MediaOptions.DEFAULT_VIDEO_CODECS)
        val offered = MediaSdp.videoCodecs(pair.answer).map { it.uppercase() }
        assertFalse("AV1 offered: $offered", offered.any { it.startsWith("AV1") })
        assertTrue(MediaSdp.encryptsCleanly(pair.answer))
    }

    /** Quality changes reconfigure the encoder and the camera; frames must keep decrypting through each one. */
    @Test
    fun qualityChangesKeepFramesAuthentic() = assertQualityCycle(MediaOptions.DEFAULT_VIDEO_CODECS)

    /** The same with VP9 first (security review R3): the codec chosen when both phones run it in hardware. */
    @Test
    fun qualityChangesKeepVp9FramesAuthentic() = assertQualityCycle(listOf(VideoCodec.Vp9, VideoCodec.Vp8))

    private fun assertQualityCycle(codecs: List<VideoCodec>) {
        val pair = connect(video = true, codecs = codecs)
        assumeTrue("this device has a camera", pair.a.hasCamera)
        pair.a.setCameraEnabled(true)
        assertTrue(pair.a.protectMedia(keys(sending = 1, receiving = 2)))
        assertTrue(pair.b.protectMedia(keys(sending = 2, receiving = 1)))
        await("video starts") { pair.videoAtB.get() > MIN_FRAMES }
        for (step in listOf(VideoStep.Paused, VideoStep.Tiny, VideoStep.Hd, VideoStep.Fhd, VideoStep.Sd)) {
            pair.a.applyQuality(QualityTarget(step, AudioProfile.SpeechStandard.maxBps))
            Thread.sleep(SETTLE_MS)
            val before = pair.videoAtB.get()
            if (step == VideoStep.Paused) {
                Thread.sleep(OBSERVE_MS)
                assertTrue("paused video sends (almost) nothing", pair.videoAtB.get() - before <= PAUSE_SLACK)
            } else {
                await("frames decrypt at $step") { pair.videoAtB.get() > before + MIN_FRAMES }
            }
        }
        assertEquals(emptyList<Unit>(), pair.sideA.failures + pair.sideB.failures)
        assertEquals(true, pair.sideB.partnerFrames.lastOrNull())
    }

    @Test
    fun descriptionsCarryTheMediaRules() {
        val pair = connect()
        for (sdp in listOf(pair.offer, pair.answer)) {
            assertTrue("constant-bitrate Opus", sdp.contains("cbr=1"))
            assertTrue("no silence suppression (ADR-063)", sdp.contains("usedtx=0") && !sdp.contains("usedtx=1"))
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
        const val SETTLE_MS = 1_500L
        const val PAUSE_SLACK = 5
    }
}
