package nook.core.rtc.quality

import nook.core.rtc.PathKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class QualityRingTest {
    @Test
    fun keepsTheLastSamplesOldestFirst() {
        val ring = QualityRing(capacity = 3)
        assertNull(ring.latest())
        (1L..5L).forEach { ring.add(QualitySample(atMillis = it)) }
        assertEquals(listOf(3L, 4L, 5L), ring.snapshot().map { it.atMillis })
        assertEquals(5L, ring.latest()?.atMillis)
        assertEquals(3, ring.size)
        ring.clear()
        assertEquals(emptyList<QualitySample>(), ring.snapshot())
    }

    @Test
    fun capacityIsBounded() {
        assertThrows(IllegalArgumentException::class.java) { QualityRing(0) }
        assertThrows(IllegalArgumentException::class.java) { QualityRing(QualityRing.MAX_CAPACITY + 1) }
    }
}

class CodecRankingTest {
    private val all = VideoCodec.entries.toSet()
    private val hardware = CodecSupport(hardwareEncode = true, hardwareDecode = true)
    private val decodeOnly = CodecSupport(hardwareEncode = false, hardwareDecode = true)

    @Test
    fun theBestCodecBothRunInHardwareComesFirst() {
        val both = mapOf(VideoCodec.Av1 to hardware, VideoCodec.Vp9 to hardware)
        // AV1 failed the frame-encryption loopback test: never offered, even when both phones run it in hardware.
        assertEquals(listOf(VideoCodec.Vp9, VideoCodec.Vp8), CodecRanking.rank(all, both, both))
        val vp8 = mapOf(VideoCodec.Vp9 to decodeOnly)
        assertEquals(listOf(VideoCodec.Vp8, VideoCodec.Vp9), CodecRanking.rank(all, both, vp8))
    }

    @Test
    fun anUnknownPartnerGetsVp8First() {
        val local = mapOf(VideoCodec.Av1 to hardware, VideoCodec.Vp9 to hardware)
        assertEquals(listOf(VideoCodec.Vp8, VideoCodec.Vp9), CodecRanking.rank(all, local, null))
    }

    @Test
    fun onlyAvailableCodecsAndNeverH264() {
        assertEquals(listOf(VideoCodec.Vp8), CodecRanking.rank(setOf(VideoCodec.Vp8), emptyMap(), null))
        assertNull(VideoCodec.ofMime("video/H264"))
        assertNull(VideoCodec.ofName("h264"))
        assertEquals(VideoCodec.Vp9, VideoCodec.ofMime("VIDEO/vp9"))
        assertEquals(VideoCodec.Av1, VideoCodec.ofName("av1"))
    }

    @Test
    fun hardwareSupportRoundTripsThroughCapabilityBitsAndOldVersionsMeanSoftware() {
        val local = mapOf(VideoCodec.Av1 to decodeOnly, VideoCodec.Vp9 to hardware, VideoCodec.Vp8 to hardware)
        val features = CodecFeatures.encode(local)
        assertEquals(CodecFeatures.VP9_HARDWARE, features)
        val partner = CodecFeatures.decode(features or (1L shl 31)) // An unknown later bit is ignored.
        assertEquals(listOf(VideoCodec.Vp9, VideoCodec.Vp8), CodecRanking.rank(all, local, partner))
        val unknown = CodecFeatures.decode(0)
        assertEquals(listOf(VideoCodec.Vp8, VideoCodec.Vp9), CodecRanking.rank(all, local, unknown))
    }
}

class StatsReaderTest {
    private fun report(vararg entries: Pair<String, StatEntry>) = mapOf(*entries)

    private fun entry(type: String, vararg members: Pair<String, Any?>) = StatEntry(type, mapOf(*members))

    private fun call(bytesSent: Long, packetsLost: Long, packetsReceived: Long, concealed: Long, samples: Long) =
        report(
            "T" to entry("transport", "selectedCandidatePairId" to "P"),
            "P" to entry(
                "candidate-pair",
                "currentRoundTripTime" to 0.08,
                "availableOutgoingBitrate" to 2_500_000.0,
                "localCandidateId" to "L",
                "remoteCandidateId" to "R",
            ),
            "L" to entry("local-candidate", "candidateType" to "srflx", "address" to "203.0.113.7"),
            "R" to entry("remote-candidate", "candidateType" to "relay", "address" to "198.51.100.9"),
            "VO" to entry(
                "outbound-rtp",
                "kind" to "video",
                "bytesSent" to bytesSent,
                "frameWidth" to 1280L,
                "frameHeight" to 720L,
                "framesPerSecond" to 30.0,
                "qualityLimitationReason" to "bandwidth",
                "codecId" to "C1",
            ),
            "AI" to entry(
                "inbound-rtp",
                "kind" to "audio",
                "packetsLost" to packetsLost,
                "packetsReceived" to packetsReceived,
                "jitter" to 0.012,
                "concealedSamples" to concealed,
                "totalSamplesReceived" to samples,
                "codecId" to "C2",
            ),
            "RI" to entry("remote-inbound-rtp", "fractionLost" to 0.03, "roundTripTime" to 0.09),
            "C1" to entry("codec", "mimeType" to "video/VP8"),
            "C2" to entry("codec", "mimeType" to "audio/opus"),
        )

    @Test
    fun readsRatesFromTwoReports() {
        val reader = StatsReader()
        val first = reader.read(1_000, call(bytesSent = 0, packetsLost = 0, packetsReceived = 0, 0, 0))
        assertNull(first.sentBps) // No rate from a single report.
        assertEquals(80, first.roundTripMs)
        assertEquals(2_500_000, first.availableOutgoingBps)
        val second = reader.read(2_000, call(bytesSent = 250_000, packetsLost = 5, packetsReceived = 95, 480, 48_000))
        assertEquals(2_000_000, second.sentBps)
        assertEquals(0.05, second.incomingLoss!!, 1e-9)
        assertEquals(0.01, second.concealmentRatio!!, 1e-9)
        assertEquals(0.03, second.outgoingLoss!!, 1e-9)
        assertEquals(12, second.jitterMs)
        assertEquals(1280, second.sentWidth)
        assertEquals("bandwidth", second.limitation)
        assertEquals("vp8", second.videoCodec)
        assertEquals("opus", second.audioCodec)
        assertEquals(PathKind.Relayed, second.path)
    }

    @Test
    fun countersThatGoBackwardsGiveNoRate() {
        val reader = StatsReader()
        reader.read(1_000, call(bytesSent = 500_000, packetsLost = 9, packetsReceived = 90, 0, 0))
        val after = reader.read(2_000, call(bytesSent = 100, packetsLost = 0, packetsReceived = 10, 0, 0))
        assertNull(after.sentBps)
        assertNull(after.incomingLoss)
    }

    @Test
    fun anyReportIsReadWithoutThrowing() {
        val random = Random(SEED)
        val types = listOf("transport", "candidate-pair", "outbound-rtp", "inbound-rtp", "remote-inbound-rtp", "codec")
        val keys = listOf(
            "kind", "bytesSent", "packetsLost", "fractionLost", "currentRoundTripTime", "codecId", "mimeType",
            "selectedCandidatePairId", "localCandidateId", "candidateType", "framesEncoded", "totalEncodeTime",
        )
        val values = listOf<Any?>(
            null, "video", "audio", "P", "C", -1L, Double.NaN, Double.POSITIVE_INFINITY, 1e300, 0, Long.MAX_VALUE,
            listOf(1), "video/H264",
        )
        val reader = StatsReader()
        repeat(RUNS) { index ->
            val report = (0 until random.nextInt(8)).associate { id ->
                val members = (0 until random.nextInt(6)).associate { keys.random(random) to values.random(random) }
                listOf("P", "C", "T$id").random(random) to StatEntry(types.random(random), members)
            }
            val sample = reader.read(index * 1_000L, report)
            sample.sentBps?.let { assert(it >= 0) }
            sample.outgoingLoss?.let { assert(it in 0.0..1.0) }
            sample.incomingLoss?.let { assert(it in 0.0..1.0) }
            sample.concealmentRatio?.let { assert(it >= 0.0) }
        }
    }

    private companion object {
        const val SEED = 7
        const val RUNS = 5_000
    }

    /** Security review L6, protocol review L5: allow-listed members, opaque identifiers, the path kept first. */
    @Test
    fun sanitizingHidesNativeIdentifiersAndKeepsWhatIsNeeded() {
        val native = LinkedHashMap<String, StatEntry>()
        repeat(300) { native["RTCCertificate_$it"] = entry("certificate", "fingerprint" to "secret$it") }
        native["RTCIceCandidatePair_abc"] = entry(
            "candidate-pair",
            "availableOutgoingBitrate" to 2_000_000.0,
            "localCandidateId" to "RTCIceCandidate_local",
            "remoteCandidateId" to "RTCIceCandidate_remote",
        )
        native["RTCIceCandidate_local"] = entry("local-candidate", "candidateType" to "host", "address" to "10.0.0.2")
        native["RTCIceCandidate_remote"] = entry("remote-candidate", "candidateType" to "relay", "port" to 3478)
        native["RTCTransport_0"] = entry("transport", "selectedCandidatePairId" to "RTCIceCandidatePair_abc")
        val clean = StatsReader.sanitize(native, limit = 8)
        assertEquals(8, clean.size)
        assertTrue(clean.keys.all { it.matches(Regex("s\\d+")) })
        val text = clean.toString()
        listOf("RTCIce", "secret", "10.0.0.2", "3478", "fingerprint", "address").forEach {
            assertFalse(it, text.contains(it))
        }
        val sample = StatsReader().read(1_000, clean)
        assertEquals(2_000_000, sample.availableOutgoingBps)
        assertEquals(PathKind.Relayed, sample.path)
        assertTrue(StatsReader.sanitize(native, limit = 0).isEmpty())
    }

    /** Protocol review L11: negative loss counters (duplicated packets) count as zero; the loss stays known. */
    @Test
    fun negativeLossCountersCountAsZero() {
        val reader = StatsReader()
        fun inbound(received: Double) = report(
            "A" to entry("inbound-rtp", "packetsLost" to -3, "packetsReceived" to received),
            "B" to entry("inbound-rtp", "packetsLost" to -1, "packetsReceived" to received),
        )
        reader.read(1_000, inbound(1_000.0))
        assertEquals(0.0, reader.read(2_000, inbound(1_100.0)).incomingLoss!!, 0.0)
    }
}

class ConnectionTestTest {
    private fun samples(mbps: Double?, rtt: Int?, loss: Double?, count: Int = 10) = (1..count).map {
        QualitySample(
            atMillis = it * 1_000L,
            availableOutgoingBps = mbps?.let { value -> (value * 1_000_000).toInt() },
            roundTripMs = rtt,
            outgoingLoss = loss,
            incomingLoss = loss?.div(2),
        )
    }

    @Test
    fun verdictsFollowTheTargets() {
        assertEquals(Verdict.Excellent, ConnectionTest.judge(samples(6.0, 60, 0.0)).verdict)
        assertEquals(VideoPreset.MaxQuality, ConnectionTest.judge(samples(6.0, 60, 0.0)).preset)
        assertEquals(Verdict.Good, ConnectionTest.judge(samples(2.0, 60, 0.0)).verdict)
        assertEquals(Verdict.Good, ConnectionTest.judge(samples(6.0, 200, 0.0)).verdict)
        assertEquals(Verdict.Fair, ConnectionTest.judge(samples(1.0, 60, 0.0)).verdict)
        assertEquals(Verdict.Poor, ConnectionTest.judge(samples(0.3, 60, 0.0)).verdict)
        val lossy = ConnectionTest.judge(samples(6.0, 60, 0.2))
        assertEquals(Verdict.Poor, lossy.verdict)
        assertEquals(VideoPreset.DataSaver, lossy.preset)
        assertEquals(AudioProfile.DataSaver, lossy.audio)
    }

    @Test
    fun tooFewSamplesAreUnknownAndTheWindowIsTenSeconds() {
        assertEquals(Verdict.Unknown, ConnectionTest.judge(samples(6.0, 60, 0.0, count = 4)).verdict)
        assertEquals(Verdict.Unknown, ConnectionTest.judge(samples(null, null, null)).verdict)
        assertEquals(Verdict.Unknown, ConnectionTest.judge(emptyList()).verdict)
        val all = samples(6.0, 60, 0.0, count = 30)
        assertEquals((6..15).map { it * 1_000L }, ConnectionTest.window(all, 5_000).map { it.atMillis })
    }

    /** Protocol review M4: an unknown round trip or loss is never judged good. */
    @Test
    fun anUnknownMeasureIsNeverExcellent() {
        assertEquals(Verdict.Unknown, ConnectionTest.judge(samples(6.0, null, 0.0)).verdict)
        assertEquals(Verdict.Unknown, ConnectionTest.judge(samples(6.0, 60, null)).verdict)
    }

    /** Protocol review M4: a link that is only far away keeps clear speech; fewer bits would not shorten it. */
    @Test
    fun aFarLinkKeepsClearSpeech() {
        val far = ConnectionTest.judge(samples(6.0, 900, 0.0))
        assertEquals(Verdict.Poor, far.verdict)
        assertEquals(AudioProfile.SpeechStandard, far.audio)
        assertEquals(AudioProfile.DataSaver, ConnectionTest.judge(samples(0.3, 60, 0.0)).audio)
    }

    @Test
    fun mediansIgnoreASingleSpike() {
        val spiky = samples(6.0, 60, 0.0).toMutableList()
        spiky[3] = spiky[3].copy(roundTripMs = 5_000, availableOutgoingBps = 10_000)
        val report = ConnectionTest.judge(spiky)
        assertEquals(Verdict.Excellent, report.verdict)
        assertEquals(60, report.roundTripMs)
    }
}
