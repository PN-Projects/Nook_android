package nook.feature.intimacy

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.crypto.DomainLabel
import nook.core.testing.SeededRandomSource
import nook.feature.intimacy.crypto.PairSeal
import nook.feature.intimacy.store.Answer
import nook.feature.intimacy.wire.HeatLevel
import nook.feature.intimacy.wire.IntimacyWire
import nook.feature.intimacy.wire.Session
import nook.feature.intimacy.wire.Stance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Intimacy Mode between two phones over the shared collections engine (ADR-109, INTIMACY_MODE.md section 6): nothing
 * is written or shown while it is off; nothing opens until both have joined; turning it off shreds the key and ends
 * access on both phones; Pause and Stop reach the partner within a second, never queued behind another action; the
 * boundaries map reveals exactly the mutual set; tampering is detected; no content ever reaches the shared tables in
 * the clear. The security review's regressions are here too: clearing more than one engine change holds, a shred no
 * other action can delay, a pause the app lock could not send, an unlock that finishes after leaving, consent bound
 * to the exact session, a map that follows edited answers and one pair seal for concurrent first uses. And the
 * re-review's: the lock's pause sent while content is hidden and storage open, retried on failure, a waiting proposal
 * paused on lock, a map withdrawn on an edit and shared again only by a tap, and a stuck stance step that times out.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class IntimacySpaceTest {
    @get:Rule
    val folder = TemporaryFolder()

    private fun TestScope.phones(): Triple<IntimacyPhone, IntimacyPhone, IntimacyLink> {
        val a = IntimacyPhone(0, this, SEED, File(folder.root, "a"))
        val b = IntimacyPhone(1, this, SEED + 100, File(folder.root, "b"))
        val link = IntimacyLink(a, b).also { it.connect() }
        settle()
        return Triple(a, b, link)
    }

    /** Both phones on, both shared: the space is open together. */
    private suspend fun TestScope.together(): Triple<IntimacyPhone, IntimacyPhone, IntimacyLink> {
        val (a, b, link) = phones()
        turnOn(a)
        turnOn(b)
        assertOk(a.space.share())
        settle()
        assertOk(b.space.share())
        settle()
        assertEquals(Link.Together, a.view.link)
        assertEquals(Link.Together, b.view.link)
        return Triple(a, b, link)
    }

    @Test
    fun `with the mode off nothing is written, shown or stored`() = runTest {
        val (a, b) = phones()
        assertEquals(SpaceState.Off(invited = false), a.space.state.value)
        assertEquals(0, a.opCount() + b.opCount())
        assertEquals(0, a.vault.residue() + b.vault.residue())
        // Turning it on shares nothing either: no invitation is sent until the person chooses to.
        turnOn(b)
        settle()
        assertEquals(0, a.opCount() + b.opCount())
        assertEquals(SpaceState.Off(invited = false), a.space.state.value)
        assertEquals(0, a.wrapper.wrapCount)
    }

    @Test
    fun `nothing opens until both have joined`() = runTest {
        val (a, b) = phones()
        turnOn(a)
        assertOk(a.space.share())
        settle()
        // B is off: it sees only the gentle invitation, and writes nothing in return.
        assertEquals(SpaceState.Off(invited = true), b.space.state.value)
        val before = b.store.row(IntimacyCollections.keys.text)?.ownCounter ?: 0L
        assertEquals(0L, before)
        assertEquals(Link.Waiting, a.view.link)
        assertEquals(ErrorCode.PEER_ILLEGAL_TRANSITION, a.space.notes.sendText("hello").code())
        // B turns it on: still nothing opens until B joins.
        turnOn(b)
        settle()
        assertEquals(Link.Invited, b.view.link)
        assertEquals(ErrorCode.PEER_ILLEGAL_TRANSITION, b.space.activities.propose(HeatLevel.Romantic).code())
        assertOk(b.space.share())
        settle()
        assertEquals(Link.Together, a.view.link)
        assertOk(a.space.notes.sendText("Meet me by the window"))
        settle()
        val note = b.view.notes.single()
        // A partner's note opens only when this person chooses.
        assertFalse(note.opened)
        assertEquals("", note.text)
        assertOk(b.space.notes.open(note.id))
        settle()
        assertEquals("Meet me by the window", b.view.notes.single().text)
    }

    @Test
    fun `turning off shreds the key and ends shared access on both phones`() = runTest {
        val (a, b) = together()
        assertOk(a.space.notes.sendText("for you"))
        assertOk(b.space.notes.sendSpark(2))
        settle()
        assertEquals(2, b.view.notes.size)
        val wrapped = File(folder.root, "a/${nook.feature.intimacy.store.IntimacyVault.KEY_FILE}").readBytes()
        assertOk(a.space.disable())
        settle()
        assertEquals(SpaceState.Off(invited = true), a.space.state.value)
        assertEquals(0, a.vault.residue())
        assertTrue(a.wrapper.unwrap(wrapped, DomainLabel.WrapIntimacyKey.associatedData()) is Outcome.Failure)
        // B can no longer derive the pair key: nothing shared opens, and the shared items are gone on both phones.
        assertEquals(Link.Waiting, b.view.link)
        assertTrue(b.view.notes.isEmpty())
        for (c in IntimacyCollections.content) {
            assertEquals(0, a.visible(c))
            assertEquals(0, b.visible(c))
        }
        assertEquals(ErrorCode.PEER_ILLEGAL_TRANSITION, b.space.notes.sendText("still there?").code())
    }

    @Test
    fun `pause and stop reach the partner within a second`() = runTest {
        val (a, b) = together()
        assertOk(a.space.activities.propose(HeatLevel.Flirty))
        settle(1.seconds)
        assertEquals(Phase.Proposed(byMe = false), b.phase)
        // Nothing of the activity shows before both joined.
        assertEquals(ErrorCode.PEER_ILLEGAL_TRANSITION, b.space.activities.next().code())
        assertOk(b.space.activities.join())
        settle(1.seconds)
        assertEquals(Phase.Running, a.phase)
        assertOk(a.space.activities.next())
        settle(1.seconds)
        assertEquals(1, b.view.activity.position)

        assertOk(a.space.activities.pause())
        settle(1.seconds)
        assertEquals(Phase.Paused(byMe = false, byPartner = true), b.phase)
        // No residual activity: no card moves while paused, and only the one who paused resumes their pause.
        assertEquals(ErrorCode.PEER_ILLEGAL_TRANSITION, b.space.activities.next().code())
        assertEquals(ErrorCode.PEER_ILLEGAL_TRANSITION, b.space.activities.resume().code())
        assertOk(a.space.activities.resume())
        settle(1.seconds)
        assertEquals(Phase.Running, b.phase)

        assertOk(b.space.activities.stop())
        settle(1.seconds)
        assertEquals(Phase.Ended(byMe = false), a.phase)
        assertEquals(ErrorCode.PEER_ILLEGAL_TRANSITION, a.space.activities.next().code())
    }

    @Test
    fun `a decline ends the proposal gently for both`() = runTest {
        val (a, b) = together()
        assertOk(a.space.activities.propose(HeatLevel.Romantic))
        settle(1.seconds)
        assertOk(b.space.activities.decline())
        settle(1.seconds)
        assertEquals(Phase.Ended(byMe = false), a.phase)
        assertEquals(Phase.Ended(byMe = true), b.phase)
    }

    @Test
    fun `locking closes every key and pauses a running activity for the partner`() = runTest {
        val (a, b) = together()
        assertOk(a.space.activities.propose(HeatLevel.Romantic))
        settle(1.seconds)
        assertOk(b.space.activities.join())
        settle(1.seconds)
        assertEquals(Phase.Running, a.phase)
        a.space.lockNow()
        assertFalse(a.space.isOpen)
        settle(1.seconds)
        assertEquals(SpaceState.Locked, a.space.state.value)
        assertFalse(a.space.isOpen)
        assertEquals(Phase.Paused(byMe = false, byPartner = true), b.phase)
        assertEquals(ErrorCode.STORAGE_LOCKED, a.space.notes.sendText("hi").code())
        // Unlocking (after the fresh prompt) opens it again.
        assertOk(a.space.unlock())
        settle()
        assertEquals(Phase.Paused(byMe = true, byPartner = false), a.phase)
    }

    @Test
    fun `the app lock locks the section`() = runTest {
        val (a) = together()
        a.shown.value = false
        settle(1.seconds)
        assertEquals(SpaceState.Locked, a.space.state.value)
        a.shown.value = true
        settle(1.seconds)
        assertEquals(SpaceState.Locked, a.space.state.value)
    }

    @Test
    fun `the agreed heat level is the gentler of the two`() = runTest {
        val (a, b) = together()
        assertOk(a.space.activities.setHeat(HeatLevel.Spicy))
        assertOk(b.space.activities.setHeat(HeatLevel.Flirty))
        settle()
        assertEquals(HeatLevel.Flirty, a.view.agreed)
        assertEquals(HeatLevel.Flirty, b.view.agreed)
        // A proposal above the agreed level is capped.
        assertOk(a.space.activities.propose(HeatLevel.Spicy))
        settle(1.seconds)
        assertEquals(HeatLevel.Flirty, b.view.activity.session?.level)
    }

    @Test
    fun `the boundaries map reveals exactly the mutual set to both`() = runTest {
        val (a, b) = together()
        answer(a, yes = setOf(0, 1, 2, 5), maybe = setOf(7), no = setOf(3, 4))
        answer(b, yes = setOf(1, 3), maybe = setOf(2, 7, 9), no = setOf(0, 5))
        assertOk(a.space.boundaries.share())
        settle()
        assertEquals(BoundaryStatus.Waiting, a.view.boundaries)
        assertOk(b.space.boundaries.share())
        settle()
        val expected = listOf(2, 3, 8) // topic identifiers of indices 1, 2 and 7
        assertEquals(expected, (a.view.boundaries as BoundaryStatus.Ready).mutual)
        assertEquals(expected, (b.view.boundaries as BoundaryStatus.Ready).mutual)
    }

    @Test
    fun `only the mutual set is shown, and answers never change the shape of what is sent`() = runTest {
        val (a, b) = together()
        answer(a, yes = setOf(0), maybe = emptySet(), no = setOf(1, 2, 3))
        answer(b, yes = setOf(0, 1, 2, 3), maybe = emptySet(), no = emptySet())
        assertOk(a.space.boundaries.share())
        assertOk(b.space.boundaries.share())
        settle()
        // B said yes to everything; it sees only what A also said yes or maybe to. (It can infer that A did not say
        // yes to the rest: inherent in any mutual match, and what the copy says.)
        assertEquals(listOf(1), (b.view.boundaries as BoundaryStatus.Ready).mutual)
        // A's register has the same size whatever A answered: nothing about the answers is in its shape.
        val sizes = a.store.visible(IntimacyCollections.boundaries.text).mapNotNull { it.value?.size }.toSet()
        assertEquals(1, sizes.size)
    }

    @Test
    fun `nothing of the content reaches the shared tables in the clear`() = runTest {
        val (a, b) = together()
        val secret = "Meet me by the window at nine"
        assertOk(a.space.notes.sendText(secret))
        assertOk(a.space.activities.propose(HeatLevel.Sensual))
        settle()
        val needle = secret.toByteArray()
        for (phone in listOf(a, b)) {
            assertFalse(phone.sharedBytes().any { it.containsRun(needle) })
        }
    }

    @Test
    fun `an off phone withdraws what it once shared`() = runTest {
        val (a, b) = together()
        assertOk(a.space.notes.sendText("one"))
        settle()
        // The tier is gone (a restored phone, or a disable cut short): the space that starts next converges to off.
        assertTrue(a.vault.shred().isSuccess)
        val restarted = IntimacySpace(
            a.engine,
            a.vault,
            a.shown,
            a.storageOpen,
            SeededRandomSource(SEED),
            backgroundScope,
            StandardTestDispatcher(testScheduler),
            mediaPort = a.media,
        ).also { it.start() }
        settle()
        assertEquals(SpaceState.Off(invited = true), restarted.state.value)
        assertEquals(null, restarted.core.keys.view.first().mine)
        assertEquals(0, b.visible(IntimacyCollections.notes))
        assertEquals(Link.Waiting, b.view.link)
    }

    @Test
    fun `stop sharing empties a collection larger than one engine change`() = runTest {
        val (a, b) = together()
        // More items than one change may write (64): an honest pair gets there with notes and replies from both.
        for (phone in listOf(a, b)) {
            repeat(3) {
                assertOk(
                    phone.engine.change(IntimacyCollections.notes) {
                        repeat(30) {
                            val id = phone.engine.newItemId()
                            add(id, IntimacyCollections.ITEM_NOTE)
                            setValue(id, ByteArray(40) { 1 })
                        }
                    },
                )
            }
        }
        settle()
        assertEquals(180, b.visible(IntimacyCollections.notes))
        assertOk(a.space.leave())
        settle()
        assertEquals(0, a.visible(IntimacyCollections.notes))
        assertEquals(0, b.visible(IntimacyCollections.notes))
        assertEquals(Link.Invited, a.view.link)
    }

    @Test
    fun `turning off shreds at once, even while another action holds the space`() = runTest {
        val (a, b) = together()
        assertOk(a.space.notes.sendText("for you"))
        settle()
        val gate = CompletableDeferred<Unit>()
        backgroundScope.launch { a.space.core.action { gate.await().let { Outcome.Unit } } }
        runCurrent()
        val off = backgroundScope.async { a.space.disable() }
        runCurrent()
        // The tier is gone before anything shared is touched, and nothing waited for the other action.
        assertEquals(0, a.vault.residue())
        assertFalse(a.space.isOpen)
        gate.complete(Unit)
        settle()
        assertOk(off.await())
        for (c in IntimacyCollections.content) {
            assertEquals(0, a.visible(c))
            assertEquals(0, b.visible(c))
        }
    }

    @Test
    fun `pause is never queued behind another action`() = runTest {
        val (a, b) = running()
        val gate = CompletableDeferred<Unit>()
        backgroundScope.launch { a.space.core.action { gate.await().let { Outcome.Unit } } }
        runCurrent()
        assertOk(a.space.activities.pause())
        settle(1.seconds)
        assertEquals(Phase.Paused(byMe = false, byPartner = true), b.phase)
        assertOk(a.space.activities.stop())
        settle(1.seconds)
        assertEquals(Phase.Ended(byMe = false), b.phase)
        gate.complete(Unit)
    }

    @Test
    fun `a pause the app lock could not send reaches the partner once storage opens`() = runTest {
        val (a, b) = running()
        // The panic lock hides content and closes storage at once: the lock's pause cannot be written now.
        a.store.locked = true
        a.storageOpen.value = false
        a.shown.value = false
        settle(1.seconds)
        assertEquals(SpaceState.Locked, a.space.state.value)
        assertTrue(a.space.core.pendingPause.value != null)
        assertEquals(Phase.Running, b.phase)
        // Storage opens again; content is still hidden (the app lock's own prompt has not passed yet).
        a.store.locked = false
        a.storageOpen.value = true
        settle(1.seconds)
        assertEquals(Phase.Paused(byMe = false, byPartner = true), b.phase)
        assertEquals(null, a.space.core.pendingPause.value)
    }

    @Test
    fun `an unlock that finishes after the section was left stays locked`() = runTest {
        val (a) = together()
        a.space.lockNow()
        val gate = CompletableDeferred<Unit>()
        backgroundScope.launch { a.space.core.action { gate.await().let { Outcome.Unit } } }
        runCurrent()
        // The prompt passed and the unlock waits; meanwhile the person leaves the page.
        val unlocking = backgroundScope.async { a.space.unlock() }
        runCurrent()
        a.space.lockNow()
        gate.complete(Unit)
        runCurrent()
        assertEquals(ErrorCode.STORAGE_LOCKED, unlocking.await().code())
        assertFalse(a.space.isOpen)
        assertEquals(SpaceState.Locked, a.space.state.value)
        // A fresh unlock opens it as usual.
        assertOk(a.space.unlock())
        assertTrue(a.space.isOpen)
    }

    @Test
    fun `a session rewritten at a higher level needs a new join`() = runTest {
        val (a, b) = running()
        // B's build rewrites the running session under the same id at Spicy and joins that.
        val ub = (b.space.core.mode.value as Mode.Open).unlocked
        val seal = requireNotNull(ub.sealFor((a.space.core.mode.value as Mode.Open).unlocked.publicKey))
        val session = requireNotNull(b.view.activity.session)
        val raised = Session(session.id, session.kind, HeatLevel.Spicy, session.seed)
        val bytes = requireNotNull(
            b.space.core.sealValue(seal, IntimacyCollections.ACTIVITY, IntimacyCollections.ITEM_SESSION) {
                IntimacyWire.encodeSession(raised)
            },
        )
        assertOk(b.engine.change(IntimacyCollections.activity) { setValue(IntimacyCollections.sessionItem, bytes) })
        assertOk(b.space.core.writeStance { Stance(HeatLevel.Spicy, raised.tag, Stance.JOINED) })
        settle(1.seconds)
        // A's join was for the Romantic session: nothing runs until A joins this one, and A sees the offer first.
        assertEquals(Phase.Proposed(byMe = false), a.phase)
        assertEquals(HeatLevel.Romantic, a.view.agreed)
    }

    @Test
    fun `editing an answer after sharing withdraws the map until it is shared again by a tap`() = runTest {
        val (a, b) = together()
        answer(a, yes = setOf(0, 1, 2), maybe = emptySet(), no = emptySet())
        answer(b, yes = setOf(0, 1, 2), maybe = emptySet(), no = emptySet())
        assertOk(a.space.boundaries.share())
        assertOk(b.space.boundaries.share())
        settle()
        assertEquals(listOf(1, 2, 3), (a.view.boundaries as BoundaryStatus.Ready).mutual)
        // A change that counts withdraws A's map at once and publishes no new run (re-review L2): B cannot watch
        // matches appear and vanish while A tries answers.
        assertOk(a.space.boundaries.setAnswer(1, Answer.No))
        settle()
        assertEquals(BoundaryStatus.NotShared, a.view.boundaries)
        assertEquals(BoundaryStatus.Waiting, b.view.boundaries)
        assertEquals(null, a.space.core.shares.view.first().mine)
        assertEquals(null, b.space.core.shares.view.first().partner)
        // Trying answers back and forth sends nothing either.
        val trying = a.opCount()
        assertOk(a.space.boundaries.setAnswer(1, Answer.Yes))
        assertOk(a.space.boundaries.setAnswer(1, Answer.No))
        settle()
        assertEquals(trying, a.opCount())
        assertEquals(BoundaryStatus.Waiting, b.view.boundaries)
        // A taps "Share my map": the edited map is shared and answered.
        assertOk(a.space.boundaries.share())
        settle()
        assertEquals(listOf(1, 3), (a.view.boundaries as BoundaryStatus.Ready).mutual)
        assertEquals(listOf(1, 3), (b.view.boundaries as BoundaryStatus.Ready).mutual)
        // Answers that do not change what counts send nothing new.
        val before = a.opCount()
        assertOk(a.space.boundaries.setAnswer(0, Answer.Maybe))
        settle()
        assertEquals(before, a.opCount())
        assertEquals(listOf(1, 3), (b.view.boundaries as BoundaryStatus.Ready).mutual)
    }

    @Test
    fun `the lock's pause reaches the partner while the app lock hides content and storage stays open`() = runTest {
        val (a, b) = running()
        // Cover, an app-lock timeout or a held lock: content is hidden, storage is still open (re-review M).
        a.shown.value = false
        settle(1.seconds)
        assertEquals(SpaceState.Locked, a.space.state.value)
        assertEquals(Phase.Paused(byMe = false, byPartner = true), b.phase)
        assertEquals(null, a.space.core.pendingPause.value)
        assertEquals(ErrorCode.PEER_ILLEGAL_TRANSITION, b.space.activities.next().code())
    }

    @Test
    fun `a failed lock pause is retried while storage stays open`() = runTest {
        val (a, b) = running()
        // The first writes fail (storage is busy closing a held lock) while it still reports open.
        a.store.locked = true
        a.shown.value = false
        settle(1.seconds)
        assertTrue(a.space.core.pendingPause.value != null)
        a.store.locked = false
        // Content stays hidden throughout: the retry alone sends it, within the back-off cap.
        settle((SpaceCore.FLUSH_MAX_MILLIS + 1_000L).milliseconds)
        assertEquals(Phase.Paused(byMe = false, byPartner = true), b.phase)
        assertEquals(null, a.space.core.pendingPause.value)
    }

    @Test
    fun `locking while a proposal waits pauses it for the partner`() = runTest {
        val (a, b) = together()
        assertOk(a.space.activities.propose(HeatLevel.Romantic))
        settle(1.seconds)
        assertEquals(Phase.Proposed(byMe = false), b.phase)
        // The proposer leaves before the partner joins (re-review L4).
        a.space.lockNow()
        settle(1.seconds)
        assertOk(b.space.activities.join())
        settle(1.seconds)
        // The partner joins into a paused activity, never a running one with the proposer gone.
        assertEquals(Phase.Paused(byMe = false, byPartner = true), b.phase)
        assertEquals(ErrorCode.PEER_ILLEGAL_TRANSITION, b.space.activities.next().code())
        // Back in, the proposer resumes their own pause.
        assertOk(a.space.unlock())
        settle(1.seconds)
        assertEquals(Phase.Paused(byMe = true, byPartner = false), a.phase)
        assertOk(a.space.activities.resume())
        settle(1.seconds)
        assertEquals(Phase.Running, b.phase)
    }

    @Test
    fun `locking while only the partner paused keeps it paused for them`() = runTest {
        val (a, b) = running()
        assertOk(b.space.activities.pause())
        settle(1.seconds)
        a.space.lockNow()
        settle(1.seconds)
        // B resumes their own pause; A's lock pause keeps it from running while A is gone.
        assertOk(b.space.activities.resume())
        settle(1.seconds)
        assertEquals(Phase.Paused(byMe = false, byPartner = true), b.phase)
    }

    @Test
    fun `a stuck stance step times out and never holds back a pause`() = runTest {
        val (a, b) = running()
        val gate = CompletableDeferred<Unit>()
        // A stance step whose engine read never returns holds the consent lock (re-review L3).
        val stuck = backgroundScope.async { a.space.core.stanceStep { gate.await().let { Outcome.Unit } } }
        runCurrent()
        val pause = backgroundScope.async { a.space.activities.pause() }
        settle((SpaceCore.STANCE_MILLIS + 1_000L).milliseconds)
        assertEquals(ErrorCode.STORAGE_TIMEOUT, stuck.await().code())
        assertOk(pause.await())
        assertEquals(Phase.Paused(byMe = false, byPartner = true), b.phase)
        gate.complete(Unit)
    }

    @Test
    fun `a lock without a delivery hold pauses the partner before storage refuses writes`() = runTest {
        val (a, b) = running()
        // Content hidden and storage closing in the same step, with no time between: the rule that sends a pending
        // pause whenever storage is open never gets a chance (re-review M, second pass).
        a.shown.value = false
        a.storageOpen.value = false
        // The app lock's bounded hook between hiding and closing (AppLockController.beforeStorageCloses) ...
        a.space.pauseBeforeStorageCloses()
        // ... and then storage refuses every write.
        a.store.locked = true
        settle(1.seconds)
        assertFalse(a.space.isOpen)
        assertEquals(Phase.Paused(byMe = false, byPartner = true), b.phase)
        assertEquals(null, a.space.core.pendingPause.value)
    }

    @Test
    fun `a resume in flight when the section locks leaves the activity paused for the partner`() = runTest {
        val (a, b) = running()
        assertOk(a.space.activities.pause())
        settle(1.seconds)
        assertEquals(Phase.Paused(byMe = false, byPartner = true), b.phase)
        // The section locks while the resume is being written: past its closed check, before the write lands.
        a.beforeNextTransaction = { a.space.lockNow() }
        assertOk(a.space.activities.resume())
        settle(1.seconds)
        assertFalse(a.space.isOpen)
        assertEquals(Phase.Paused(byMe = false, byPartner = true), b.phase)
        assertEquals(null, a.space.core.pendingPause.value)
    }

    @Test
    fun `a map withdrawal that failed is retried`() = runTest {
        val (a, b) = together()
        answer(a, yes = setOf(0, 1), maybe = emptySet(), no = emptySet())
        answer(b, yes = setOf(0, 1), maybe = emptySet(), no = emptySet())
        assertOk(a.space.boundaries.share())
        assertOk(b.space.boundaries.share())
        settle()
        assertEquals(listOf(1, 2), (b.view.boundaries as BoundaryStatus.Ready).mutual)
        // The withdrawal's write fails once: storage refuses it.
        a.store.locked = true
        assertEquals(ErrorCode.STORAGE_LOCKED, a.space.boundaries.setAnswer(1, Answer.No).code())
        settle(1.seconds)
        assertEquals(BoundaryStatus.NotShared, a.view.boundaries)
        assertTrue(a.space.core.shares.view.first().mine != null)
        // Storage takes writes again: the map is withdrawn on its own, within the back-off.
        a.store.locked = false
        settle()
        assertEquals(null, a.space.core.shares.view.first().mine)
        assertEquals(BoundaryStatus.Waiting, b.view.boundaries)
    }

    @Test
    fun `concurrent first uses of the pair seal share one open seal`() = runTest {
        val (a, b) = together()
        val mine = (a.space.core.mode.value as Mode.Open).unlocked.publicKey
        val partner = (b.space.core.mode.value as Mode.Open).unlocked.publicKey
        val fresh = Unlocked((a.vault.open() as Outcome.Success).value, mine)
        val threads = 8
        val start = CountDownLatch(1)
        val seals = arrayOfNulls<PairSeal>(threads)
        val workers = List(threads) { i ->
            Thread {
                start.await()
                seals[i] = fresh.sealFor(partner)
            }.also { it.start() }
        }
        start.countDown()
        workers.forEach { it.join() }
        // Every caller holds the same seal, and it still seals: none was closed under another caller.
        assertTrue(seals.all { it != null && it === seals[0] })
        val sealed = requireNotNull(seals[0]).seal(1, 1, byteArrayOf(1), SeededRandomSource(1))
        assertTrue(sealed.isSuccess)
        fresh.close()
    }

    /** Both together, with question cards running (A proposed at Romantic, B joined). */
    private suspend fun TestScope.running(): Triple<IntimacyPhone, IntimacyPhone, IntimacyLink> {
        val (a, b, link) = together()
        assertOk(a.space.activities.propose(HeatLevel.Romantic))
        settle(1.seconds)
        assertOk(b.space.activities.join())
        settle(1.seconds)
        assertEquals(Phase.Running, a.phase)
        assertEquals(Phase.Running, b.phase)
        return Triple(a, b, link)
    }

    private suspend fun answer(phone: IntimacyPhone, yes: Set<Int>, maybe: Set<Int>, no: Set<Int>) {
        yes.forEach { assertOk(phone.space.boundaries.setAnswer(it, Answer.Yes)) }
        maybe.forEach { assertOk(phone.space.boundaries.setAnswer(it, Answer.Maybe)) }
        no.forEach { assertOk(phone.space.boundaries.setAnswer(it, Answer.No)) }
    }

    /** Turns the mode on and enters it (the fresh prompt is the UI's; the fake wrapper needs none). */
    private suspend fun turnOn(phone: IntimacyPhone) {
        assertOk(phone.space.enable())
        // Turned on from Settings, the section stays locked until it is entered.
        assertFalse(phone.space.isOpen)
        assertOk(phone.space.unlock())
    }

    private fun assertOk(outcome: Outcome<*>) {
        assertTrue("expected success, got ${(outcome as? Outcome.Failure)?.error?.code}", outcome.isSuccess)
    }

    private fun Outcome<*>.code(): ErrorCode? = (this as? Outcome.Failure)?.error?.code

    private fun ByteArray.containsRun(needle: ByteArray): Boolean {
        if (needle.size > size) return false
        for (i in 0..size - needle.size) if (needle.indices.all { this[i + it] == needle[it] }) return true
        return false
    }

    private companion object {
        const val SEED = 109L
    }
}
