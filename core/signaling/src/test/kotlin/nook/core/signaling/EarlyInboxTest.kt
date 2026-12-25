package nook.core.signaling

import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.platform.NookClock
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.crypto.SecretBytes
import nook.core.protocol.mailbox.SmallChatCodec
import nook.core.protocol.mailbox.SmallText
import nook.core.signaling.mailbox.EarlyInbox
import nook.core.signaling.mailbox.EarlyResult
import nook.core.signaling.mailbox.EarlyText
import nook.core.signaling.mailbox.MailboxVault
import nook.core.signaling.mailbox.SmallChatAssembler
import nook.core.testing.SeededRandomSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** ADR-086: joining SmallChat parts, keeping messages sealed, bound to the pairing and bounded, and shredding them. */
@OptIn(ExperimentalCoroutinesApi::class)
class EarlyInboxTest {
    private class MemoryVault : MailboxVault {
        var blob: ByteArray? = null
        var failLoads = false
        var wipes = 0

        override suspend fun load(): Outcome<SecretBytes?> =
            if (failLoads) failure(ErrorCode.STORAGE_LOCKED) else Outcome.Success(blob?.let(SecretBytes::copyOf))

        override suspend fun save(record: SecretBytes): Outcome<Unit> {
            blob = record.read { it.copyOf() }
            return Outcome.Unit
        }

        override suspend fun wipe(): Outcome<Unit> {
            blob = null
            wipes++
            return Outcome.Unit
        }
    }

    private class SchedulerClock(private val scope: TestScope) : NookClock {
        override fun nowEpochMillis(): Long = 1_700_000_000_000 + scope.testScheduler.currentTime
        override fun monotonicNanos(): Long = scope.testScheduler.currentTime * 1_000_000
        override fun bootElapsedMillis(): Long = scope.testScheduler.currentTime
    }

    private fun id(n: Int) = ByteArray(16) { (n + it).toByte() }

    private fun parts(n: Int, body: String, sentAt: Long = 7) =
        SmallChatCodec.split(SmallText(id(n), null, body), sentAt)!!

    @Test
    fun `parts join in any order, once`() {
        val assembler = SmallChatAssembler()
        val parts = parts(1, "x".repeat(500))
        assertEquals(3, parts.size)
        assertNull(assembler.accept(parts[2], 0))
        assertNull(assembler.accept(parts[2], 0)) // a repeat changes nothing
        assertNull(assembler.accept(parts[0], 0))
        val joined = assembler.accept(parts[1], 0)
        assertEquals("x".repeat(500), joined?.text?.body)
        assertEquals(7L, joined?.sentAt)
        // Complete: a late repeat starts a new partial message and completes nothing.
        assertNull(assembler.accept(parts[0], 0))
    }

    @Test
    fun `a single part is a message at once`() {
        val joined = SmallChatAssembler().accept(parts(1, "hi").single(), 0)
        assertEquals("hi", joined?.text?.body)
    }

    @Test
    fun `a part count that disagrees drops the message`() {
        val assembler = SmallChatAssembler()
        val three = parts(1, "x".repeat(500))
        val two = parts(1, "y".repeat(300))
        assertNull(assembler.accept(three[0], 0))
        assertNull(assembler.accept(two[1], 0)) // disagrees: dropped
        assertNull(assembler.accept(three[1], 0))
        assertNull(assembler.accept(three[2], 0)) // part 0 was dropped with the message
    }

    @Test
    fun `partial messages expire and the oldest is evicted when full`() {
        val assembler = SmallChatAssembler(capacity = 2, ttlMillis = 1_000)
        val a = parts(1, "a".repeat(300))
        val b = parts(2, "b".repeat(300))
        val c = parts(3, "c".repeat(300))
        assertNull(assembler.accept(a[0], 0))
        assertNull(assembler.accept(b[0], 10))
        assertNull(assembler.accept(c[0], 20)) // evicts a
        assertNull(assembler.accept(a[1], 30)) // a starts again, evicting b
        assertNotNull(assembler.accept(c[1], 40))
        assertNull(assembler.accept(b[1], 50)) // b was evicted
        val d = parts(4, "d".repeat(300))
        assertNull(assembler.accept(d[0], 100))
        assertNull(assembler.accept(d[1], 1_101)) // d's first part expired
    }

    private class Made(scope: TestScope, on: Boolean = true) {
        val box = MemoryVault()
        val keys = MemoryVault()
        val enabled = MutableStateFlow(on)
        val inbox = EarlyInbox(box, keys, enabled, SchedulerClock(scope), SeededRandomSource(), scope.backgroundScope)
    }

    private val pairing = EarlyInbox.bindingOf(ByteArray(32) { 3 }, 1_000)
    private val otherPairing = EarlyInbox.bindingOf(ByteArray(32) { 4 }, 1_000)

    private suspend fun EarlyInbox.taken(binding: ByteArray = pairing) = (take(binding) as Outcome.Success).value

    @Test
    fun `nothing is kept before the keys are made`() = runTest {
        val made = Made(this)
        runCurrent()
        assertEquals(EarlyResult.NotKept, made.inbox.accept(parts(1, "hello").single()))
        assertNull(made.box.blob)
    }

    @Test
    fun `a kept message is sealed, kept once and read back`() = runTest {
        val made = Made(this)
        runCurrent()
        assertTrue(made.inbox.prepare(pairing) is Outcome.Success)
        assertEquals(EarlyResult.Partial, made.inbox.accept(parts(1, "x".repeat(300))[0]))
        assertEquals(EarlyResult.Kept, made.inbox.accept(parts(2, "hello").single()))
        assertEquals(EarlyResult.Duplicate, made.inbox.accept(parts(2, "hello").single()))
        assertEquals(1L, made.inbox.changed.value)
        // Write-only: the box holds neither the text nor the id (security review M2).
        val box = made.box.blob!!
        assertFalse(String(box, Charsets.ISO_8859_1).contains("hello"))
        assertFalse(box.toList().windowed(16).any { it == id(2).toList() })
        assertEquals(listOf("hello"), made.inbox.taken().map { it.text.body })
    }

    @Test
    fun `a box of another pairing is shredded, never read`() = runTest {
        val made = Made(this)
        runCurrent()
        made.inbox.prepare(pairing)
        made.inbox.accept(parts(1, "for the old partner").single())
        assertEquals(emptyList<EarlyText>(), made.inbox.taken(otherPairing))
        assertNull(made.box.blob)
        assertNull(made.keys.blob)
        // Prepared again for the new pairing, it keeps again.
        made.inbox.prepare(otherPairing)
        assertEquals(EarlyResult.Kept, made.inbox.accept(parts(2, "new").single()))
    }

    @Test
    fun `preparing again for the same pairing keeps what is kept`() = runTest {
        val made = Made(this)
        runCurrent()
        made.inbox.prepare(pairing)
        made.inbox.accept(parts(1, "one").single())
        made.inbox.prepare(pairing)
        assertEquals(listOf("one"), made.inbox.taken().map { it.text.body })
    }

    @Test
    fun `a full inbox refuses the newest`() = runTest {
        val made = Made(this)
        runCurrent()
        made.inbox.prepare(pairing)
        repeat(EarlyInbox.MAX_MESSAGES) { n ->
            assertEquals(EarlyResult.Kept, made.inbox.accept(parts(n, "m$n").single()))
        }
        assertEquals(EarlyResult.NotKept, made.inbox.accept(parts(EarlyInbox.MAX_MESSAGES, "one more").single()))
        assertEquals(EarlyInbox.MAX_MESSAGES, made.inbox.taken().size)
        assertTrue(made.box.blob!!.size <= EarlyInbox.MAX_BOX)
    }

    @Test
    fun `removing what was taken keeps the rest and rotates the keys when empty`() = runTest {
        val made = Made(this)
        runCurrent()
        made.inbox.prepare(pairing)
        made.inbox.accept(parts(1, "one").single())
        val taken = made.inbox.taken()
        made.inbox.accept(parts(2, "two").single()) // arrives while the chat moves the first in
        made.inbox.remove(taken)
        assertEquals(listOf("two"), made.inbox.taken().map { it.text.body })
        val oldKeys = made.keys.blob!!.copyOf()
        val half = parts(3, "x".repeat(300))
        assertEquals(EarlyResult.Partial, made.inbox.accept(half[0])) // a message on its way while rotating
        made.inbox.remove(made.inbox.taken())
        // Fresh keys for the same pairing at once (round 2, H2): the next spell apart is kept too.
        assertEquals(0, EarlyInbox.parsedEntries(made.box.blob!!))
        assertFalse(oldKeys.contentEquals(made.keys.blob!!))
        assertEquals(EarlyResult.Kept, made.inbox.accept(half[1]))
        assertEquals(EarlyResult.Kept, made.inbox.accept(parts(4, "later").single()))
        assertEquals(listOf("x".repeat(300), "later"), made.inbox.taken().map { it.text.body })
    }

    @Test
    fun `while off, a message counts once, not once per part`() = runTest {
        val made = Made(this, on = false)
        runCurrent()
        val three = parts(1, "x".repeat(500))
        assertEquals(EarlyResult.Partial, made.inbox.accept(three[0]))
        assertEquals(EarlyResult.Partial, made.inbox.accept(three[1]))
        assertEquals(EarlyResult.NotKept, made.inbox.accept(three[2]))
        assertNull(made.box.blob)
    }

    @Test
    fun `switched off, nothing is kept and what was kept is shredded`() = runTest {
        val made = Made(this)
        runCurrent()
        made.inbox.prepare(pairing)
        made.inbox.accept(parts(1, "one").single())
        made.enabled.value = false
        runCurrent()
        assertNull(made.box.blob)
        assertNull(made.keys.blob)
        assertEquals(EarlyResult.NotKept, made.inbox.accept(parts(2, "two").single()))
        made.inbox.prepare(pairing) // does nothing while off
        assertNull(made.keys.blob)
    }

    @Test
    fun `keys that cannot be read now return a temporary failure`() = runTest {
        val made = Made(this)
        runCurrent()
        made.inbox.prepare(pairing)
        made.inbox.accept(parts(1, "one").single())
        made.keys.failLoads = true // the device is locked
        assertTrue(made.inbox.take(pairing) is Outcome.Failure)
        made.keys.failLoads = false
        assertEquals(listOf("one"), made.inbox.taken().map { it.text.body })
    }

    @Test
    fun `a box that cannot be read now keeps nothing new`() = runTest {
        val made = Made(this)
        runCurrent()
        made.inbox.prepare(pairing)
        made.box.failLoads = true
        assertEquals(EarlyResult.NotKept, made.inbox.accept(parts(1, "one").single()))
    }

    @Test
    fun `corrupt records are shredded and read as empty`() = runTest {
        val made = Made(this)
        runCurrent()
        made.inbox.prepare(pairing)
        made.box.blob = byteArrayOf(2, 5, 0)
        assertEquals(emptyList<EarlyText>(), made.inbox.taken())
        assertNull(made.box.blob)
        assertNull(made.keys.blob)
    }

    @Test
    fun `a tampered entry is dropped, never misread`() = runTest {
        val made = Made(this)
        runCurrent()
        made.inbox.prepare(pairing)
        made.inbox.accept(parts(1, "one").single())
        made.inbox.accept(parts(2, "two").single())
        val box = made.box.blob!!
        box[box.size - 1] = (box[box.size - 1].toInt() xor 1).toByte() // the last entry's AEAD tag
        assertEquals(listOf("one"), made.inbox.taken().map { it.text.body })
        // Dropped from the box, so taking the rest empties it and the keys rotate (round 2, L4).
        assertEquals(1, EarlyInbox.parsedEntries(made.box.blob!!))
        made.inbox.remove(made.inbox.taken())
        assertEquals(0, EarlyInbox.parsedEntries(made.box.blob!!))
    }

    @Test
    fun `the box parser is total`() = runTest {
        val made = Made(this)
        runCurrent()
        made.inbox.prepare(pairing)
        repeat(3) { n -> made.inbox.accept(parts(n, "m$n").single()) }
        val record = made.box.blob!!
        assertEquals(3, EarlyInbox.parsedEntries(record))
        checkAll(PropTestConfig(iterations = 2_000), Arb.long()) { seed ->
            val random = kotlin.random.Random(seed)
            val mutated = record.copyOf().also { bytes ->
                repeat(random.nextInt(1, 4)) { bytes[random.nextInt(bytes.size)] = random.nextInt().toByte() }
            }
            val cut = mutated.copyOf(random.nextInt(0, mutated.size + 1))
            // Any input yields a count or null, never an exception.
            EarlyInbox.parsedEntries(cut)
            EarlyInbox.parsedEntries(random.nextBytes(random.nextInt(0, 2_000)))
        }
    }
}
