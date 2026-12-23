package nook.core.ratchet

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.crypto.DomainLabel
import nook.core.crypto.SecretBytes
import nook.core.crypto.primitive.Ed25519
import nook.core.crypto.primitive.XChaCha20Poly1305
import nook.core.crypto.session.SessionKeySchedule
import nook.core.protocol.mailbox.MailboxCodec
import nook.core.protocol.mailbox.MailboxFrame
import nook.core.protocol.mailbox.MailboxHeader
import nook.core.protocol.mailbox.MailboxMessage
import nook.core.testing.SeededRandomSource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * The mailbox ratchet (ADR-067; SECURITY_AND_THREAT_MODEL.md section 12): known answers from an independent script,
 * any delivery order within the skip window, bounded fast-forward, replays, forgeries that change nothing, per-day tags
 * and topics, day rollover and clock expiry with forward secrecy, punctured seeds, generations (including a partner
 * that missed the newest), expiry of skipped keys, and the stored state.
 */
class MailboxRatchetTest {
    private val seed = SecretBytes.copyOf(seq(0x40))
    private var now = DAY * MILLIS_PER_DAY + HOUR

    private inner class Phone(initiator: Boolean, generation: Long = GENERATION, randomSeed: Long = 1) {
        val ratchet = MailboxRatchet(SeededRandomSource(randomSeed))
        var state = MailboxState.empty()

        init {
            reseed(generation, initiator)
        }

        fun reseed(generation: Long, initiator: Boolean, from: SecretBytes = seed) {
            assertTrue(ratchet.seedSend(state, generation, from, initiator, now) is Outcome.Success)
            assertTrue(ratchet.seedReceive(state, generation, from, initiator, now) is Outcome.Success)
        }

        /** Every frame of one message, newest generation first. */
        fun sendAll(message: MailboxMessage = MailboxMessage.Nudge(now)): List<SealedFrame> =
            ratchet.seal(state, MailboxCodec.encodeMessage(message), now).value()

        fun send(message: MailboxMessage = MailboxMessage.Nudge(now)): MailboxFrame = sendAll(message).first().frame

        fun open(frame: MailboxFrame, budget: Boolean = true): Outcome<ByteArray> =
            ratchet.open(state, frame, now) { budget }

        /** Process death: the state goes through the store's codec. */
        fun restart() {
            val bytes = MailboxStateCodec.encode(state)
            state.close()
            state = MailboxStateCodec.decode(bytes).value()
        }
    }

    /**
     * Frozen values computed independently by tools/vectors/mailbox_m5b.py (a separate HKDF, no Nook code): the seed,
     * the generation, the direction's topic and tag keys, the day's tag and topic, the day tree, the day's chain and
     * its first two message keys, and that sealing uses them.
     */
    @Test
    fun `derivations match the independent script`() {
        val master = SecretBytes.copyOf(seq(0x10))
        assertEquals(
            "1fad81ce3bfa8f7977b4d1a2d9d239c66390346affb3301421866a7919a8f339",
            SessionKeySchedule.mailboxSeed(master, seq(0x90)).value().use { it.read { b -> b.toHex() } },
        )
        assertEquals(-2_511_506_411_359_715_338L, SessionKeySchedule.mailboxGeneration(seq(0x90)))
        val root = derive(seq(0x40), DomainLabel.MailboxDirectionInitiator.associatedData())!!
        assertEquals("51644f820d1e518f60fa11ce4d555ed6712d67b7efdbd78a3a8784254f7fc5f9", root.toHex())
        val topicKey = derive(root, DomainLabel.MailboxTopicKey.associatedData())!!
        assertEquals("04d363e23c27744e259a48e1082c09b2bf77bc03dc6ad4e2b3f8a1d2a0f5a634", topicKey.toHex())
        val tagKey = derive(root, DomainLabel.MailboxTagKey.associatedData())!!
        assertEquals("97b397e42182d3ef8611a8ba0587db94194726859d41589ce12bab812215a0b5", tagKey.toHex())
        val signKey = derive(root, DomainLabel.MailboxSignKey.associatedData())!!
        assertEquals(SIGN_KEY, signKey.toHex())
        val daySeed = DaySeeds.root(root).seedOf(DAY)!!
        assertEquals("9e83d990097ff6c7ecb3eaf4f7fca5fa54e237378b26cd445b7b5695c0a29c26", daySeed.toHex())
        val chain = derive(daySeed, DomainLabel.MailboxChain.associatedData())!!
        assertEquals("f63e89fb5087b563bb5fa8dafaa826d5f571a78341ca15928ffe5cee1c888f7d", chain.toHex())
        val key0 = "859eba777736057313798b13c719cbe268d4e2cfc17f20e0acfcedd3c43acd76"
        val key1 = "990059f744da253712def194e73adb8f8855155f3d410c6a5d7f6d937de47015"
        val alice = Phone(initiator = true)
        listOf(key0, key1).forEachIndexed { index, key ->
            val sealed = alice.sendAll().single()
            assertEquals(MailboxHeader(TAG.fromHex(), DAY, index.toLong()), sealed.frame.header)
            assertEquals(TOPIC, sealed.topic.toHex())
            val ad = DomainLabel.MailboxFrame.associatedData(sealed.frame.header.encode())
            val plain = XChaCha20Poly1305.open(SecretBytes.copyOf(key.fromHex()), sealed.frame.sealed, ad)
            assertTrue("message $index uses its frozen key", plain is Outcome.Success)
        }
    }

    @Test
    fun `both directions deliver and decode`() {
        val (alice, bob) = pair()
        val nonce = ByteArray(16) { 7 }
        val hello = MailboxMessage.Hello(now, nonce)
        assertEquals(hello, MailboxCodec.decodeMessage(bob.open(alice.send(hello)).value()).value())
        val nudge = MailboxMessage.Nudge(now)
        assertEquals(nudge, MailboxCodec.decodeMessage(alice.open(bob.send(nudge)).value()).value())
        // Directions have separate tag keys: a phone does not even find a generation for its own frame.
        assertEquals(ErrorCode.CRYPTO_RATCHET_NO_SESSION, alice.open(alice.send()).code())
    }

    /** Property: any order, with duplicates, opens every frame exactly once and refuses each repeat. */
    @Test
    fun `any order within the window opens each frame exactly once`() {
        repeat(PROPERTY_RUNS) { run ->
            val random = Random(run)
            val (alice, bob) = pair()
            val frames = List(random.nextInt(1, MAX_BURST)) { alice.send() }
            val deliveries = (frames + frames.filter { random.nextInt(4) == 0 }).shuffled(random)
            val opened = HashSet<Long>()
            deliveries.forEach { frame ->
                if (random.nextInt(5) == 0) bob.restart()
                val outcome = bob.open(frame)
                if (opened.add(frame.header.index)) {
                    assertTrue("run $run index ${frame.header.index}", outcome is Outcome.Success)
                } else {
                    assertEquals("run $run replay", ErrorCode.CRYPTO_RATCHET_DUPLICATE, outcome.code())
                }
            }
            assertEquals(frames.size, opened.size)
        }
    }

    @Test
    fun `a large gap fast-forwards only within the budget and keeps only the last window of keys`() {
        val (alice, bob) = pair()
        val skip = MailboxRatchet.MAX_SKIP.toInt()
        val frames = List(skip + 10) { alice.send() }
        val before = MailboxStateCodec.encode(bob.state)
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, bob.open(frames.last(), budget = false).code())
        assertArrayEquals("a refusal changes nothing", before, MailboxStateCodec.encode(bob.state))
        assertTrue(bob.open(frames.last()) is Outcome.Success)
        // The indices just before the frame kept their keys; the earliest ones were crossed without keeping them.
        assertTrue(bob.open(frames[frames.size - 2]) is Outcome.Success)
        assertTrue(bob.open(frames[frames.size - 1 - skip]) is Outcome.Success)
        assertEquals(ErrorCode.CRYPTO_RATCHET_DUPLICATE, bob.open(frames.first()).code())
        // Past the hard cap nothing is crossed at all.
        val far = List(MailboxRatchet.MAX_FAST_FORWARD.toInt() + 2) { alice.send() }.last()
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, bob.open(far).code())
    }

    @Test
    fun `forged and tampered frames change nothing`() {
        val (alice, bob) = pair()
        val frame = alice.send()
        val header = frame.header
        val before = MailboxStateCodec.encode(bob.state)
        val signature = frame.signature
        val tampered = MailboxFrame(header, frame.sealed.copyOf().also { it[30] = (it[30] + 1).toByte() }, signature)
        assertEquals(ErrorCode.CRYPTO_AUTHENTICATION_FAILED, bob.open(tampered).code())
        val moved = MailboxFrame(MailboxHeader(header.tag, header.day, 5), frame.sealed, signature)
        assertEquals(ErrorCode.CRYPTO_AUTHENTICATION_FAILED, bob.open(moved).code())
        val resigned = MailboxFrame(header, frame.sealed, signature.copyOf().also { it[0] = (it[0] + 1).toByte() })
        assertEquals(ErrorCode.CRYPTO_AUTHENTICATION_FAILED, bob.open(resigned).code())
        val noTag = MailboxHeader(ByteArray(MailboxCodec.TAG_SIZE), header.day, 0)
        val otherTag = MailboxFrame(noTag, frame.sealed, signature)
        assertEquals(ErrorCode.CRYPTO_RATCHET_NO_SESSION, bob.open(otherTag).code())
        // A tag names its day: the same tag on another day names nothing.
        val otherDay = MailboxFrame(MailboxHeader(header.tag, header.day + 1, 0), frame.sealed, signature)
        assertEquals(ErrorCode.CRYPTO_RATCHET_NO_SESSION, bob.open(otherDay).code())
        assertArrayEquals(before, MailboxStateCodec.encode(bob.state))
        assertTrue(bob.open(frame) is Outcome.Success)
    }

    /**
     * The receiving tier keeps only the sender's public key (ADR-067): a thief of the receiving record derives every
     * message key and tag the record allows, yet a frame it seals without the sender's signing seed is refused.
     */
    @Test
    fun `the receiving record verifies but cannot sign`() {
        val (alice, bob) = pair()
        val receive = bob.state.receive.single()
        assertEquals(SIGN_PUBLIC, receive.keys.signKey.toHex())
        assertEquals(SIGN_KEY, alice.state.send.single().keys.signKey.toHex())
        assertFalse(MailboxStateCodec.encode(bob.state).toHex().contains(SIGN_KEY))
        // Forge as the thief would: a genuine header and message key for the next index, signed with a key of its own.
        val genuine = alice.send()
        val thiefKey = SecretBytes.copyOf(seq(0x70))
        val signed = DomainLabel.MailboxSignature.associatedData(genuine.header.encode() + genuine.sealed)
        val forged = MailboxFrame(genuine.header, genuine.sealed, Ed25519.sign(thiefKey, signed).value())
        val before = MailboxStateCodec.encode(bob.state)
        assertEquals(ErrorCode.CRYPTO_AUTHENTICATION_FAILED, bob.open(forged).code())
        assertArrayEquals(before, MailboxStateCodec.encode(bob.state))
        assertTrue(bob.open(genuine) is Outcome.Success)
    }

    /** Security review round 3 L-2: even seeded on day 0 (a clock at or before 1970), no record keeps the root. */
    @Test
    fun `no stored state keeps the direction root, even seeded on day 0`() {
        now = HOUR
        val (alice, bob) = pair()
        val root = derive(seq(0x40), DomainLabel.MailboxDirectionInitiator.associatedData())!!.toHex()
        listOf(alice, bob).forEach { phone ->
            assertTrue(phone.state.send.all { chain -> chain.seeds.nodes.none { node -> node.depth == 0 } })
            assertTrue(phone.state.receive.all { chain -> chain.seeds.nodes.none { node -> node.depth == 0 } })
            assertFalse(MailboxStateCodec.encode(phone.state).toHex().contains(root))
        }
        assertTrue(bob.open(alice.send()) is Outcome.Success)
    }

    /** The topics a sender connects to early are exactly those it then publishes on, across a day change. */
    @Test
    fun `send topics predict the sealed frames' topics`() {
        val (alice, _) = pair()
        alice.reseed(GENERATION + 1, initiator = true, from = SecretBytes.copyOf(seq(0x50)))
        repeat(2) {
            val predicted = alice.ratchet.sendTopics(alice.state, now).map { it.toHex() }
            assertEquals(predicted, alice.sendAll().map { it.topic.toHex() })
            now += MILLIS_PER_DAY
        }
    }

    @Test
    fun `a sender two days ahead is refused`() {
        val (alice, bob) = pair()
        now += 2 * MILLIS_PER_DAY
        val ahead = alice.send()
        now -= 2 * MILLIS_PER_DAY
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, bob.open(ahead).code())
    }

    @Test
    fun `tags and topics differ by day, direction and generation`() {
        val (alice, bob) = pair()
        val today = alice.sendAll().single()
        assertArrayEquals(today.frame.header.tag, alice.sendAll().single().frame.header.tag)
        now += MILLIS_PER_DAY
        val tomorrow = alice.sendAll().single()
        assertFalse(today.frame.header.tag.contentEquals(tomorrow.frame.header.tag))
        assertFalse(today.topic.contentEquals(tomorrow.topic))
        val back = bob.sendAll().single()
        assertFalse(back.topic.contentEquals(tomorrow.topic))
        // The receiver listens exactly where the sender publishes.
        assertArrayEquals(tomorrow.topic, bob.ratchet.receiveTopics(bob.state, DAY + 1).single())
        val next = SecretBytes.copyOf(seq(0x50))
        alice.reseed(GENERATION + 1, initiator = true, from = next)
        val both = alice.sendAll()
        assertEquals(2, both.size)
        assertNotEquals(both[0].topic.toHex(), both[1].topic.toHex())
        assertFalse(both[0].frame.header.tag.contentEquals(both[1].frame.header.tag))
    }

    @Test
    fun `days roll over by frames and by the clock, and older days are gone`() {
        val (alice, bob) = pair()
        val today = alice.send()
        now += MILLIS_PER_DAY
        val tomorrow = alice.send()
        assertEquals(DAY + 1, tomorrow.header.day)
        assertEquals(0L, tomorrow.header.index)
        assertTrue(bob.open(tomorrow) is Outcome.Success)
        assertTrue("yesterday's late frame still opens", bob.open(today) is Outcome.Success)
        val late = alice.send()
        // No frame arrives for two days: the clock alone moves the floor.
        now += 2 * MILLIS_PER_DAY
        assertTrue(bob.ratchet.expire(bob.state, now))
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, bob.open(late).code())
        assertTrue(bob.state.receive.single().days.isEmpty())
        assertNull(bob.state.receive.single().seeds.seedOf(DAY + 1))
    }

    @Test
    fun `stolen state derives neither today's seed nor a consumed key`() {
        val (alice, bob) = pair()
        val frames = List(3) { alice.send() }
        frames.forEach { frame -> bob.open(frame).value() }
        // Both phones punctured today's seed once its chain started.
        assertNull(alice.state.send.single().seeds.seedOf(DAY))
        assertNull(bob.state.receive.single().seeds.seedOf(DAY))
        // The kept chain is past every consumed index, and a reload forgets nothing more nor less.
        bob.restart()
        frames.forEach { frame -> assertEquals(ErrorCode.CRYPTO_RATCHET_DUPLICATE, bob.open(frame).code()) }
        assertEquals(3L, bob.state.receive.single().days.single().next)
        // Tomorrow is still derivable for both.
        assertTrue(bob.state.receive.single().seeds.seedOf(DAY + 1) != null)
    }

    @Test
    fun `a sender's clock stepping back keeps its later day`() {
        val (alice, bob) = pair()
        now += MILLIS_PER_DAY
        assertEquals(DAY + 1, alice.send().header.day)
        now -= MILLIS_PER_DAY
        val frame = alice.send()
        assertEquals(DAY + 1, frame.header.day)
        assertEquals(1L, frame.header.index)
        assertTrue("one day ahead of the receiver is accepted", bob.open(frame) is Outcome.Success)
    }

    /** Forward secrecy per day: after the floor moves or a day is punctured, no kept node derives a forgotten day. */
    @Test
    fun `the day tree forgets earlier and punctured days and stays small`() {
        val random = Random(SEED_TREE)
        repeat(PROPERTY_RUNS) {
            val root = random.nextBytes(32)
            val full = DaySeeds.root(root)
            val seeds = DaySeeds.root(root)
            var floor = 0L
            val punctured = HashSet<Long>()
            repeat(TREE_STEPS) {
                floor += random.nextLong(0, if (random.nextBoolean()) 3 else 1_000_000)
                floor = floor.coerceAtMost(MailboxCodec.MAX_DAY - 3)
                assertTrue(seeds.advanceTo(floor))
                punctured.removeAll { day -> day < floor }
                // The receiving window: at most three punctured days at or above the floor.
                val day = floor + random.nextLong(0, 3)
                assertTrue(seeds.puncture(day))
                punctured += day
                assertTrue(seeds.nodes.size <= DaySeeds.MAX_NODES)
                assertNull(seeds.seedOf(floor - 1))
                punctured.forEach { gone -> assertNull("punctured $gone", seeds.seedOf(gone)) }
                (floor..floor + 3).filter { kept -> kept !in punctured }
                    .forEach { kept -> assertArrayEquals(full.seedOf(kept), seeds.seedOf(kept)) }
                val far = floor + random.nextLong(4, 100_000)
                if (far <= MailboxCodec.MAX_DAY) assertArrayEquals(full.seedOf(far), seeds.seedOf(far))
                assertFalse(
                    "a node still covers a forgotten day",
                    seeds.nodes.any { node ->
                        node.depth < DaySeeds.DAY_BITS && node.firstDay() < floor ||
                            punctured.any { gone -> node.covers(gone) }
                    },
                )
            }
        }
    }

    @Test
    fun `a partner that missed the newest session still receives under the one before`() {
        val (alice, bob) = pair()
        val next = SecretBytes.copyOf(seq(0x50))
        alice.reseed(GENERATION + 1, initiator = true, from = next)
        // Bob never confirmed the newer session.
        val frames = alice.sendAll(MailboxMessage.Hello(now, ByteArray(16) { 3 }))
        assertEquals(2, frames.size)
        assertEquals(ErrorCode.CRYPTO_RATCHET_NO_SESSION, bob.open(frames[0].frame).code())
        assertTrue(bob.open(frames[1].frame) is Outcome.Success)
        // Once Bob has it too, the newest opens and closes the older generation: its copy is never readable again.
        bob.reseed(GENERATION + 1, initiator = false, from = next)
        val again = alice.sendAll()
        assertTrue(bob.open(again[0].frame) is Outcome.Success)
        assertEquals(listOf(GENERATION + 1), bob.state.receiveGenerations)
        assertEquals(ErrorCode.CRYPTO_RATCHET_NO_SESSION, bob.open(again[1].frame).code())
    }

    @Test
    fun `generations keep the previous session's frames open until the newest is used, older ones never`() {
        val (alice, bob) = pair()
        val first = alice.send()
        val second = SecretBytes.copyOf(seq(0x50))
        alice.reseed(GENERATION + 1, initiator = true, from = second)
        bob.reseed(GENERATION + 1, initiator = false, from = second)
        // Before anything arrives under the newest, the previous generation still opens.
        assertTrue(bob.open(first) is Outcome.Success)
        val newer = alice.send()
        assertEquals(0L, newer.header.index)
        val old = alice.sendAll().last().frame
        assertTrue(bob.open(old) is Outcome.Success)
        assertTrue(bob.open(newer) is Outcome.Success)
        // The newest was used: a stale frame of the previous generation is no longer readable.
        assertEquals(ErrorCode.CRYPTO_RATCHET_NO_SESSION, bob.open(alice.sendAll().last().frame).code())
        val third = SecretBytes.copyOf(seq(0x60))
        bob.reseed(GENERATION + 2, initiator = false, from = third)
        assertEquals(ErrorCode.CRYPTO_RATCHET_NO_SESSION, bob.open(old).code())
        assertEquals(MailboxRatchet.MAX_GENERATIONS, bob.state.send.size)
        // The same session reported twice does not restart the chain.
        alice.reseed(GENERATION + 1, initiator = true, from = second)
        assertEquals(3L, alice.send().header.index)
    }

    @Test
    fun `skipped keys expire and then read as replays`() {
        val (alice, bob) = pair()
        val first = alice.send()
        val second = alice.send()
        assertTrue(bob.open(alice.send()) is Outcome.Success)
        now += MailboxRatchet.SKIPPED_TTL_MILLIS - 1
        assertTrue(bob.open(second) is Outcome.Success)
        now += 1
        assertEquals(ErrorCode.CRYPTO_RATCHET_DUPLICATE, bob.open(first).code())
    }

    @Test
    fun `nothing works before a session seeds the ratchet`() {
        val ratchet = MailboxRatchet(SeededRandomSource())
        val state = MailboxState.empty()
        assertFalse(state.sending)
        assertFalse(state.receiving)
        val plain = MailboxCodec.encodeMessage(MailboxMessage.Nudge(now))
        assertEquals(ErrorCode.CRYPTO_RATCHET_NO_SESSION, ratchet.seal(state, plain, now).code())
        val (alice, _) = pair()
        assertEquals(ErrorCode.CRYPTO_RATCHET_NO_SESSION, ratchet.open(state, alice.send(), now).code())
        assertTrue(ratchet.receiveTopics(state, DAY).isEmpty())
    }

    @Test
    fun `stored state round trips and corrupt blobs are typed refusals`() {
        val (alice, bob) = pair()
        val frames = List(5) { alice.send() }
        bob.open(frames[3]).value()
        val bytes = MailboxStateCodec.encode(bob.state)
        assertTrue(bytes.size <= MailboxStateCodec.MAX_SIZE)
        val restored = MailboxStateCodec.decode(bytes).value()
        assertArrayEquals(bytes, MailboxStateCodec.encode(restored))
        val empty = MailboxStateCodec.encode(MailboxState.empty())
        assertArrayEquals(empty, MailboxStateCodec.encode(MailboxStateCodec.decode(empty).value()))
        for (cut in 0 until bytes.size) {
            assertEquals("prefix $cut", ErrorCode.STORAGE_CORRUPT, MailboxStateCodec.decode(bytes.copyOf(cut)).code())
        }
        assertEquals(ErrorCode.STORAGE_CORRUPT, MailboxStateCodec.decode(bytes + 0).code())
        val oversize = ByteArray(MailboxStateCodec.MAX_SIZE + 1)
        assertEquals(ErrorCode.STORAGE_CORRUPT, MailboxStateCodec.decode(oversize).code())
        val random = Random(SEED_TREE)
        repeat(MUTATIONS) {
            val mutated = bytes.copyOf().also { it[random.nextInt(it.size)] = random.nextInt().toByte() }
            val outcome = MailboxStateCodec.decode(mutated)
            if (outcome is Outcome.Failure) assertEquals(ErrorCode.STORAGE_CORRUPT, outcome.error.code)
        }
    }

    @Test
    fun `the largest state fits the stated bound`() {
        val (alice, bob) = pair()
        // Fill the skipped cache over several days and both generations.
        repeat(2) { generation ->
            if (generation == 1) {
                val next = SecretBytes.copyOf(seq(0x70))
                alice.reseed(GENERATION + 1, initiator = true, from = next)
                bob.reseed(GENERATION + 1, initiator = false, from = next)
            }
            repeat(MailboxRatchet.MAX_SKIPPED / MailboxRatchet.MAX_SKIP.toInt() + 1) {
                val frames = List(MailboxRatchet.MAX_SKIP.toInt() + 1) { alice.send() }
                bob.open(frames.last()).value()
            }
        }
        assertEquals(MailboxRatchet.MAX_SKIPPED, bob.state.receive.first().skipped.size)
        assertTrue(MailboxStateCodec.encode(bob.state).size <= MailboxStateCodec.MAX_SIZE)
    }

    private fun pair(): Pair<Phone, Phone> = Phone(initiator = true, randomSeed = 1) to
        Phone(initiator = false, randomSeed = 2)

    private fun DaySeeds.Node.firstDay(): Long = prefix shl (DaySeeds.DAY_BITS - depth)

    private fun <T> Outcome<T>.value(): T = (this as Outcome.Success).value

    private fun Outcome<*>.code(): ErrorCode? = (this as? Outcome.Failure)?.error?.code

    private companion object {
        const val DAY = 20_445L
        const val GENERATION = 42L
        const val TAG = "72ef74cee6dffda5"
        const val TOPIC = "e78406831968f47d11b313f83e493ff38f902224"
        const val SIGN_KEY = "2d4ae79a2778edde83662232e5e8b1e8ae92bc1bf953b66f441f0d6ba6a1e708"
        const val SIGN_PUBLIC = "e15c6c3705b92e66d44654b8c5cf5bfe14bd12af88ce7099cd34690269486833"
        const val MILLIS_PER_DAY = 24L * 60 * 60 * 1000
        const val HOUR = 60L * 60 * 1000
        const val PROPERTY_RUNS = 60
        const val MAX_BURST = 60
        const val TREE_STEPS = 40
        const val SEED_TREE = 7
        const val MUTATIONS = 2_000

        fun seq(base: Int): ByteArray = ByteArray(32) { (base + it).toByte() }

        fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xFF) }

        fun String.fromHex(): ByteArray = ByteArray(length / 2) { substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }
}
