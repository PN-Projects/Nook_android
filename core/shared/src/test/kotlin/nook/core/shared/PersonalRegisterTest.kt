package nook.core.shared

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.storage.db.RestoreKeys
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * One register per author (ADR-092): each phone sees its own value and the partner's apart, a withdrawal leaves
 * nothing of the value on the partner's phone, publishing is idempotent, and a crowded collection is bounded.
 */
class PersonalRegisterTest {
    // Owner-written, as every PersonalRegister collection is (ADR-103 amendment C).
    private val collection = collection(TestTypes.OWNED)

    private fun TestScope.pair(): Triple<Phone, Phone, TestWire> {
        val a = Phone("a", rank = 0, test = this, seed = SEED)
        val b = Phone("b", rank = 1, test = this, seed = SEED + 1)
        return Triple(a, b, TestWire(a, b))
    }

    private fun Phone.register() = PersonalRegister(engine, collection, TestTypes.ENTRY, StringCodec)

    @Test
    fun `each phone sees its own value and the partner's apart`() = runTest {
        val (a, b, wire) = pair()
        assertEquals(Outcome.Success(Unit), a.register().publish("zone of a"))
        assertEquals(Outcome.Success(Unit), b.register().publish("zone of b"))
        wire.connect()
        settle()
        val onA = a.register().view.first()
        val onB = b.register().view.first()
        assertEquals("zone of a", onA.mine)
        assertEquals("zone of b", onA.partner)
        assertEquals("zone of b", onB.mine)
        assertEquals("zone of a", onB.partner)
        assertFalse(onA.crowded)
        assertEquals(2, a.store.visible(collection.text).size)
    }

    @Test
    fun `a new value replaces the old one in the same item`() = runTest {
        val (a, b, wire) = pair()
        wire.connect()
        a.register().publish("first")
        settle()
        a.register().publish("second")
        settle()
        assertEquals("second", b.register().view.first().partner)
        assertEquals(1, b.store.visible(collection.text).size)
        assertEquals(1, a.store.visible(collection.text).size)
    }

    @Test
    fun `a withdrawal leaves nothing of the value on the partner's phone`() = runTest {
        val (a, b, wire) = pair()
        wire.connect()
        a.register().publish("Asia/Kolkata")
        settle()
        assertEquals("Asia/Kolkata", b.register().view.first().partner)
        assertEquals(Outcome.Success(Unit), a.register().publish(null))
        settle()
        assertNull(b.register().view.first().partner)
        assertNull(a.register().view.first().mine)
        val secret = "Asia/Kolkata".toByteArray()
        val items = b.store.allItems(collection.text)
        val ops = b.store.allOps(collection.text)
        assertTrue(items.none { it.value?.contentEquals(secret) == true })
        assertTrue(ops.none { it.value?.contentEquals(secret) == true })
    }

    @Test
    fun `under a restore hold a change withdraws the old value, and a withdrawal is taken (re-review M-1)`() =
        runTest {
            val (a, b, wire) = pair()
            wire.connect()
            a.register().publish("Asia/Kolkata 23:00-07:00")
            settle()
            wire.disconnect()
            a.store.transaction {
                it.putSetting(RestoreKeys.SHARED_HOLD, RestoreKeys.HOLD_SOURCE)
            }
            val released = a.register().writable.first()
            // The narrower value cannot be written while held, but the old one does not stay published.
            val changed = a.register().publish("Asia/Kolkata")
            assertEquals(ErrorCode.PEER_STATE_DIVERGED, (changed as Outcome.Failure).error.code)
            assertNull(a.register().view.first().mine)
            // A plain withdrawal is taken, and so is one with nothing left to withdraw.
            assertEquals(Outcome.Success(Unit), a.register().publish(null))
            // Released: the publisher is told, and the value it wants can be written again.
            a.store.transaction { it.deleteSetting(RestoreKeys.SHARED_HOLD) }
            a.engine.holdReleased()
            assertTrue(a.register().writable.first() > released)
            assertEquals(Outcome.Success(Unit), a.register().publish("Asia/Kolkata"))
            wire.connect()
            settle()
            assertEquals("Asia/Kolkata", b.register().view.first().partner)
            val old = "Asia/Kolkata 23:00-07:00".toByteArray()
            assertTrue(b.store.allItems(collection.text).none { it.value?.contentEquals(old) == true })
        }

    @Test
    fun `under the hold the outcome says whether the old value is still shared (security review L-E)`() = runTest {
        val (a, _, wire) = pair()
        wire.connect()
        a.register().publish("Asia/Kolkata 23:00-07:00")
        settle()
        wire.disconnect()
        fun Outcome<Unit>.code() = (this as? Outcome.Failure)?.error?.code
        // The requester of a restore takes no write at all (L-A): the old value is still shared, and the code says so.
        a.store.transaction {
            it.putSetting(RestoreKeys.SHARED_HOLD, RestoreKeys.HOLD_REQUESTER)
            it.putSetting(RestoreKeys.REQUESTER, "source")
        }
        assertEquals(ErrorCode.PEER_ILLEGAL_TRANSITION, a.register().publish("Asia/Kolkata").code())
        assertEquals(ErrorCode.PEER_ILLEGAL_TRANSITION, a.register().publish(null).code())
        assertEquals("Asia/Kolkata 23:00-07:00", a.register().view.first().mine)
        // On the source the old value is withdrawn instead: PEER_STATE_DIVERGED says nothing of it stays shared.
        a.store.transaction {
            it.deleteSetting(RestoreKeys.REQUESTER)
            it.putSetting(RestoreKeys.SHARED_HOLD, RestoreKeys.HOLD_SOURCE)
        }
        assertEquals(ErrorCode.PEER_STATE_DIVERGED, a.register().publish("Asia/Kolkata").code())
        assertNull(a.register().view.first().mine)
        // Nothing left to withdraw: the same code, and nothing written.
        assertEquals(ErrorCode.PEER_STATE_DIVERGED, a.register().publish("Asia/Kolkata").code())
    }

    @Test
    fun `a withdrawal made apart reaches the partner at the next session`() = runTest {
        val (a, b, wire) = pair()
        wire.connect()
        a.register().publish("Europe/London")
        settle()
        wire.disconnect()
        a.register().publish(null)
        settle()
        assertEquals("Europe/London", b.register().view.first().partner)
        wire.connect()
        settle()
        assertNull(b.register().view.first().partner)
    }

    @Test
    fun `publishing what is present writes nothing`() = runTest {
        val (a, _, _) = pair()
        a.register().publish("same")
        val ops = a.store.allOps(collection.text).size
        a.register().publish("same")
        a.register().publish("same")
        assertEquals(ops, a.store.allOps(collection.text).size)
        a.register().publish(null)
        val afterWithdraw = a.store.allOps(collection.text).size
        a.register().publish(null)
        assertEquals(afterWithdraw, a.store.allOps(collection.text).size)
    }

    @Test
    fun `a crowded collection takes no new item and reads at most the bound`() = runTest {
        val (a, b, wire) = pair()
        // A misbehaving partner build that writes many items of its own.
        val set = SharedSet(b.engine, collection, TestTypes.ENTRY, StringCodec)
        repeat(PersonalRegister.MAX_ITEMS) { set.put(b.engine.newItemId(), "stray $it") }
        wire.connect()
        settle()
        val view = a.register().view.first()
        assertTrue(view.crowded)
        assertEquals(
            ErrorCode.PLATFORM_RESOURCE_EXHAUSTED,
            (a.register().publish("mine") as Outcome.Failure).error.code,
        )
        // Withdrawing is always possible.
        assertEquals(Outcome.Success(Unit), a.register().publish(null))
    }

    @Test
    fun `an item without a value is neither person's and never carries or loses this phone's value`() = runTest {
        val (a, b, wire) = pair()
        // A partner build adds an item and never gives it a value: its value author reads as this phone's.
        val stray = b.engine.newItemId()
        assertEquals(Outcome.Success(Unit), b.engine.change(collection) { add(stray, TestTypes.ENTRY) })
        wire.connect()
        settle()
        assertNull(a.register().view.first().mine)
        assertEquals(Outcome.Success(Unit), a.register().publish("Asia/Kolkata"))
        settle()
        val mine = a.store.visible(collection.text).filter { it.item != stray.text }
        assertEquals("a new item of this phone's, not the partner's", 1, mine.size)
        assertEquals("Asia/Kolkata", b.register().view.first().partner)
        assertEquals(Outcome.Success(Unit), a.register().publish(null))
        settle()
        assertNull(b.register().view.first().partner)
        assertEquals(
            "the partner's item is not this phone's to remove",
            listOf(stray.text),
            a.store.visible(collection.text).map { it.item },
        )
    }

    private companion object {
        const val SEED = 92L
    }
}
