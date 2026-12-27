package nook.feature.intimacy

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.crypto.primitive.Sha256
import nook.feature.intimacy.gallery.GalleryState
import nook.feature.intimacy.gallery.PhotoClean
import nook.feature.intimacy.wire.ActivityKind
import nook.feature.intimacy.wire.Chunk
import nook.feature.intimacy.wire.CustomCard
import nook.feature.intimacy.wire.GalleryWire
import nook.feature.intimacy.wire.HeatLevel
import nook.feature.intimacy.wire.IntimacyWire
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import javax.imageio.ImageIO
import kotlin.random.Random
import kotlin.time.Duration.Companion.seconds

/**
 * Intimacy Mode part 2 between two phones (ADR-121, INTIMACY_MODE.md section 6 test 7): the Call Mode consent bar
 * pauses both cameras within a second, starts the call only once both joined and Stop ends it on both; custom cards
 * are sealed (no card text in either phone's shared tables) and imported decks arrive whole; a gallery photo travels
 * sealed, arrives stripped of metadata under the receiver's own key, leaves the shared tables once stored, and never
 * lands outside the tier's own directory or in the clear anywhere.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class IntimacyPart2Test {
    @get:Rule
    val folder = TemporaryFolder()

    private suspend fun TestScope.together(): Triple<IntimacyPhone, IntimacyPhone, IntimacyLink> {
        val a = IntimacyPhone(0, this, SEED, File(folder.root, "a"))
        val b = IntimacyPhone(1, this, SEED + 100, File(folder.root, "b"))
        val link = IntimacyLink(a, b).also { it.connect() }
        settle()
        for (phone in listOf(a, b)) {
            assertOk(phone.space.enable())
            assertOk(phone.space.unlock())
        }
        assertOk(a.space.share())
        settle()
        assertOk(b.space.share())
        settle()
        assertEquals(Link.Together, a.view.link)
        return Triple(a, b, link)
    }

    // ---- (1) Intimacy Call Mode.

    @Test
    fun `the call starts only when both joined, and the consent bar's pause turns both cameras off within a second`() =
        runTest {
            val (a, b) = together()
            a.space.call.choose(nook.feature.intimacy.call.CallChoice(cameraOn = true, lightsLow = true))
            b.space.call.choose(nook.feature.intimacy.call.CallChoice(cameraOn = true, lightsLow = false))
            assertOk(a.space.activities.propose(HeatLevel.Romantic, ActivityKind.Call))
            settle(1.seconds)
            // Proposed: no call on either phone, but already kept out of the call history.
            assertEquals(0, a.call.starts + b.call.starts)
            assertTrue(a.call.unrecorded > 0 && b.call.unrecorded > 0)
            assertOk(b.space.activities.join())
            settle(1.seconds)
            assertEquals(1, a.call.starts)
            assertEquals(1, b.call.starts)
            assertTrue(a.call.cameraOn && b.call.cameraOn)
            assertEquals(true, a.call.lightsLow)
            assertEquals(false, b.call.lightsLow)

            // Pause on one phone: both cameras off, both pictures veiled, within one second.
            assertOk(b.space.activities.pause())
            settle(1.seconds)
            assertTrue(a.call.veiled && b.call.veiled)
            assertFalse(a.call.cameraOn || b.call.cameraOn)
            assertEquals(Phase.Paused(byMe = false, byPartner = true), a.phase)
            // Only the one who paused resumes; the cameras stay off until each person turns theirs on.
            assertEquals(ErrorCode.PEER_ILLEGAL_TRANSITION, a.space.activities.resume().code())
            assertOk(b.space.activities.resume())
            settle(1.seconds)
            assertFalse(a.call.veiled || b.call.veiled)
            assertFalse(a.call.cameraOn || b.call.cameraOn)

            // Stop ends the call on both phones.
            assertOk(a.space.activities.stop())
            settle(1.seconds)
            assertEquals(1, a.call.ends)
            assertEquals(1, b.call.ends)
            settle(1.seconds)
            assertEquals(0, a.call.unrecorded + b.call.unrecorded)
            assertEquals(1, a.call.starts)
        }

    @Test
    fun `a call that drops stops the activity for both, and locking ends an Intimacy call`() = runTest {
        val (a, b) = together()
        assertOk(a.space.activities.propose(HeatLevel.Romantic, ActivityKind.Call))
        settle(1.seconds)
        assertOk(b.space.activities.join())
        settle(1.seconds)
        b.call.drop()
        settle(1.seconds)
        assertTrue(a.phase is Phase.Ended)
        assertTrue(b.phase is Phase.Ended)
        assertEquals("a dropped call is never placed again for that session", 1, b.call.starts)

        assertOk(b.space.activities.propose(HeatLevel.Romantic, ActivityKind.Call))
        settle(1.seconds)
        assertOk(a.space.activities.join())
        settle(1.seconds)
        assertEquals(2, a.call.starts)
        a.space.lockNow()
        settle(1.seconds)
        // Fail closed on the locking phone: the call is hung up (its second end: the first was the dropped call's);
        // the partner sees the lock's pause.
        assertEquals(2, a.call.ends)
        assertTrue(b.call.veiled)
    }

    @Test
    fun `a call hung up as not Private stops the activity for both and is never placed again`() = runTest {
        // Re-review L3: CallModes ignored the Private choice (another call ran), so the app hung up and refused.
        val (a, b) = together()
        assertOk(a.space.activities.propose(HeatLevel.Romantic, ActivityKind.Call))
        settle(1.seconds)
        b.call.connects = false
        assertOk(b.space.activities.join())
        settle(1.seconds)
        assertEquals(1, b.call.starts)
        b.call.refuse()
        settle(1.seconds)
        assertTrue(a.phase is Phase.Ended)
        assertTrue(b.phase is Phase.Ended)
        assertEquals("a refused session is never placed again", 1, b.call.starts)
    }

    @Test
    fun `cards and next card refuse a call session`() = runTest {
        val (a, b) = together()
        assertOk(a.space.activities.propose(HeatLevel.Romantic, ActivityKind.Call))
        settle(1.seconds)
        assertOk(b.space.activities.join())
        settle(1.seconds)
        assertEquals(ErrorCode.PEER_ILLEGAL_TRANSITION, a.space.activities.next().code())
    }

    // ---- (3) Custom cards and deck import.

    @Test
    fun `custom cards are sealed, reach the partner and open only there`() = runTest {
        val (a, b) = together()
        val secret = "Tell me the moment you knew"
        assertOk(a.space.cards.add(HeatLevel.Sensual, secret))
        settle()
        val seen = b.space.cardsView.value.single()
        assertEquals(secret, seen.text)
        assertEquals(HeatLevel.Sensual, seen.level)
        assertFalse(seen.mine)
        // Sealed: the text is in neither phone's shared tables, and every card value has one size.
        val needle = secret.toByteArray(Charsets.UTF_8)
        for (phone in listOf(a, b)) assertTrue(phone.sharedBytes().none { it.containsRun(needle) })
        assertOk(b.space.cards.add(HeatLevel.Romantic, "Hi"))
        settle()
        val sizes = listOf(a, b).flatMap { p ->
            p.store.allItems(IntimacyCollections.cards.text).mapNotNull { it.value?.size }
        }.toSet()
        assertEquals(1, sizes.size)
        // Either removes a card for both.
        assertOk(b.space.cards.remove(seen.id))
        settle()
        assertEquals(listOf("Hi"), a.space.cardsView.value.map { it.text })
    }

    @Test
    fun `an imported deck arrives whole, within the bound, and stop sharing removes the cards`() = runTest {
        val (a, b) = together()
        val deck = List(40) { CustomCard(HeatLevel.Flirty, "Question $it") }
        assertOk(a.space.cards.addAll(deck))
        settle()
        assertEquals(40, b.space.cardsView.value.size)
        val tooMany = List(SpaceCards.MY_CARDS) { CustomCard(HeatLevel.Romantic, "More $it") }
        assertEquals(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED, a.space.cards.addAll(tooMany).code())
        assertEquals(40, a.space.cardsView.value.size)
        assertOk(a.space.leave())
        settle()
        assertEquals(0, a.visible(IntimacyCollections.cards) + b.visible(IntimacyCollections.cards))
    }

    @Test
    fun `a session of our own cards shows the same card on both phones, capped at the agreed level`() = runTest {
        val (a, b) = together()
        assertOk(a.space.cards.addAll(HeatLevel.entries.map { CustomCard(it, "Card ${it.name}") }))
        settle()
        assertOk(a.space.activities.propose(HeatLevel.Spicy, ActivityKind.OurCards))
        settle(1.seconds)
        assertOk(b.space.activities.join())
        settle(1.seconds)
        val session = requireNotNull(a.view.activity.session)
        // Both still at Romantic: only the Romantic card shows.
        val onA = OurDeck.cardAt(session, 0, a.view.agreed, a.space.cardsView.value)
        val onB = OurDeck.cardAt(requireNotNull(b.view.activity.session), 0, b.view.agreed, b.space.cardsView.value)
        assertEquals("Card Romantic", onA?.text)
        assertEquals(onA?.text, onB?.text)
    }

    // ---- (2) The gallery.

    @Test
    fun `a photo travels sealed, arrives without metadata under the receiver's key, and leaves the shared tables`() =
        runTest {
            val (a, b) = together()
            val clean = jpeg(Random(7))
            val location = "GPSLatitude=48.8584;GPSLongitude=2.2945".toByteArray(Charsets.US_ASCII)
            val dirty = clean.copyOfRange(0, 2) + segment(0xE1, "Exif\u0000\u0000".toByteArray() + location) +
                clean.copyOfRange(2, clean.size)
            assertOk(a.space.gallery.send(dirty))
            // On its way: only ciphertext in the shared tables, nothing of the photo in the clear.
            val head = clean.copyOfRange(clean.size / 2, clean.size / 2 + 64)
            assertTrue(a.sharedBytes().none { it.containsRun(head) || it.containsRun(location) })
            settle()
            // Arrived whole, but nothing is stored until B accepts (FR-MEDIA-6): an offer, its pieces still sealed.
            assertTrue(b.space.galleryView.value.items.isEmpty())
            val offer = b.space.galleryView.value.offers.single()
            assertTrue(b.visible(IntimacyCollections.gallery) > 0)
            assertFalse(File(folder.root, "b/gallery").listFiles().orEmpty().any { it.name != "index.bin" })
            assertEquals(GalleryState.Sending, a.space.galleryView.value.items.single().state)
            assertOk(b.space.gallery.accept(offer.id))
            settle()
            assertTrue(b.space.galleryView.value.offers.isEmpty())
            val received = b.space.galleryView.value.items.single()
            assertEquals(GalleryState.Received, received.state)
            val opened = (b.space.gallery.read(received.id) as Outcome.Success).value
            assertFalse("the location never reaches the partner's gallery", opened.containsRun(location))
            // What arrives is the photo as the stripper leaves it: the pixels' bytes, every application segment gone.
            assertArrayEquals((PhotoClean.clean(clean) as Outcome.Success).value, opened)
            // Stored on B: every piece and the receipt are gone from both phones' shared tables, and A shows it as sent
            // because B's phone answered that it stored it.
            assertEquals(0, a.visible(IntimacyCollections.gallery) + b.visible(IntimacyCollections.gallery))
            assertEquals(GalleryState.Sent, a.space.galleryView.value.items.single().state)
            // Nothing in the clear on either phone's disk, and nothing outside the tier's own directory.
            for (dir in listOf(File(folder.root, "a"), File(folder.root, "b"))) {
                dir.walkTopDown().filter { it.isFile }.forEach { file ->
                    assertTrue(file.relativeTo(dir).path, !file.readBytes().containsRun(head))
                }
            }
            val allowed = Regex("[ab]/(key\\.bin|store\\.bin|gallery/[0-9a-f]{32}\\.bin|gallery/index\\.bin)")
            val outside = folder.root.walkTopDown().filter { it.isFile }
                .map { it.relativeTo(folder.root).invariantSeparatorsPath }
                .filterNot { it.matches(allowed) }
                .toList()
            assertEquals(emptyList<String>(), outside)
        }

    @Test
    fun `a photo kept here never leaves, and delete crypto-shreds it`() = runTest {
        val (a, b) = together()
        assertOk(a.space.gallery.keep(jpeg(Random(8))))
        settle()
        assertEquals(0, b.space.galleryView.value.items.size)
        assertEquals(0, a.opCountOf(IntimacyCollections.gallery))
        val item = a.space.galleryView.value.items.single()
        val files = File(folder.root, "a/gallery").listFiles()!!.map { it.name }.toSet()
        assertOk(a.space.gallery.delete(item.id))
        settle()
        assertTrue(a.space.galleryView.value.items.isEmpty())
        val after = File(folder.root, "a/gallery").listFiles()!!.map { it.name }.toSet()
        assertEquals(setOf("index.bin"), after)
        assertTrue(files.size == 2)
        assertEquals(ErrorCode.STORAGE_NOT_FOUND, a.space.gallery.read(item.id).code())
    }

    @Test
    fun `locked means unreadable, and turning off leaves no gallery residue`() = runTest {
        val (a, _) = together()
        assertOk(a.space.gallery.keep(jpeg(Random(9))))
        settle()
        val id = a.space.galleryView.value.items.single().id
        a.space.lockNow()
        settle()
        assertEquals(ErrorCode.STORAGE_LOCKED, a.space.gallery.read(id).code())
        assertTrue(a.space.galleryView.value.items.isEmpty())
        assertOk(a.space.disable())
        settle()
        assertEquals(0, a.vault.residue())
        assertFalse(File(folder.root, "a/gallery").exists())
    }

    @Test
    fun `a photo is refused while not together, when not a JPEG, and beyond the in-flight bound`() = runTest {
        val (a, b, link) = together()
        assertEquals(ErrorCode.MEDIA_UNSUPPORTED_FORMAT, a.space.gallery.send(ByteArray(100) { 1 }).code())
        link.disconnect()
        assertOk(a.space.gallery.send(jpeg(Random(10))))
        assertOk(a.space.gallery.send(jpeg(Random(11))))
        assertEquals(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED, a.space.gallery.send(jpeg(Random(12))).code())
        settle()
        // Still on their way while apart: neither photo is taken for one that has left.
        assertEquals(
            listOf(GalleryState.Sending, GalleryState.Sending),
            a.space.galleryView.value.items.map { it.state },
        )
        link.connect()
        settle()
        assertEquals(2, b.space.galleryView.value.offers.size)
        for (offer in b.space.galleryView.value.offers) assertOk(b.space.gallery.accept(offer.id))
        settle()
        assertEquals(2, b.space.galleryView.value.items.size)
        assertEquals(listOf(GalleryState.Sent, GalleryState.Sent), a.space.galleryView.value.items.map { it.state })
        assertOk(b.space.leave())
        settle()
        assertEquals(ErrorCode.PEER_ILLEGAL_TRANSITION, a.space.gallery.send(jpeg(Random(13))).code())
    }

    @Test
    fun `with incoming media paused a whole photo is never stored, offered or accepted, and its pieces stay`() =
        runTest {
            val (a, b) = together()
            b.mediaPaused = true
            assertOk(a.space.gallery.send(jpeg(Random(14))))
            settle()
            val pieces = b.visible(IntimacyCollections.gallery)
            assertTrue(pieces > 0)
            val view = b.space.galleryView.value
            assertTrue("nothing stored while paused", view.items.isEmpty())
            assertTrue("nothing offered while paused", view.offers.isEmpty())
            assertTrue(view.incomingPaused)
            assertFalse(File(folder.root, "b/gallery").listFiles().orEmpty().any { it.name != "index.bin" })
            // Even an answer the page never offered is refused while paused.
            val id = a.space.galleryView.value.items.single().id
            assertEquals(ErrorCode.PEER_ILLEGAL_TRANSITION, b.space.gallery.accept(id).code())
            b.space.gallery.refresh()
            settle()
            assertTrue(b.space.galleryView.value.items.isEmpty())
            assertEquals(pieces, b.visible(IntimacyCollections.gallery))
            assertEquals(GalleryState.Sending, a.space.galleryView.value.items.single().state)
            // The pause lifted: the photo is offered on the next look, still not stored until accepted.
            b.mediaPaused = false
            b.space.gallery.refresh()
            settle()
            assertTrue(b.space.galleryView.value.items.isEmpty())
            assertFalse(b.space.galleryView.value.incomingPaused)
            assertArrayEquals(id, b.space.galleryView.value.offers.single().id)
        }

    @Test
    fun `while paused the partner's values stay sealed, so their answers settle nothing until the pause lifts`() =
        runTest {
            // Re-review L2: a paused pass opens none of the partner's values. B's own photo is answered by A as
            // stored, but B, paused, never opens that answer: it stays on its way (never read as Not delivered from
            // the pieces being gone), and is settled as Sent only once the pause lifts.
            val (a, b) = together()
            b.mediaPaused = true
            assertOk(b.space.gallery.send(jpeg(Random(20))))
            settle()
            assertOk(a.space.gallery.accept(a.space.galleryView.value.offers.single().id))
            settle()
            assertEquals(GalleryState.Received, a.space.galleryView.value.items.single().state)
            b.space.gallery.refresh()
            settle()
            assertEquals(GalleryState.Sending, b.space.galleryView.value.items.single().state)
            assertTrue("the held answer is announced, unopened", b.space.galleryView.value.incomingPaused)
            assertTrue(b.visible(IntimacyCollections.gallery) > 0)
            b.mediaPaused = false
            b.space.gallery.refresh()
            settle()
            assertEquals(GalleryState.Sent, b.space.galleryView.value.items.single().state)
            assertFalse(b.space.galleryView.value.incomingPaused)
            assertEquals(0, a.visible(IntimacyCollections.gallery) + b.visible(IntimacyCollections.gallery))
        }

    @Test
    fun `a declined photo whose removal failed is never offered again, and the sender shows not delivered`() =
        runTest {
            // Re-review L4: the not-stored receipt is written, then removing the pieces fails. Apart, the sender
            // cannot tidy them; the next passes must remove them again rather than offer the photo a second time.
            val (a, b, link) = together()
            assertOk(a.space.gallery.send(jpeg(Random(21))))
            settle()
            val offer = b.space.galleryView.value.offers.single()
            link.disconnect()
            b.failRemovesIn = IntimacyCollections.gallery
            assertEquals(ErrorCode.STORAGE_IO, b.space.gallery.decline(offer.id).code())
            b.space.gallery.refresh()
            settle()
            assertTrue("never offered again", b.space.galleryView.value.offers.isEmpty())
            assertTrue(b.visible(IntimacyCollections.gallery) > 0)
            // The store recovers: the next pass removes the pieces, still without offering the photo.
            b.failRemovesIn = null
            b.space.gallery.refresh()
            settle()
            assertTrue(b.space.galleryView.value.offers.isEmpty())
            assertTrue(b.space.galleryView.value.items.isEmpty())
            link.connect()
            settle()
            assertEquals(GalleryState.NotDelivered, a.space.galleryView.value.items.single().state)
            assertEquals(0, a.visible(IntimacyCollections.gallery) + b.visible(IntimacyCollections.gallery))
            assertFalse(File(folder.root, "b/gallery").listFiles().orEmpty().any { it.name != "index.bin" })
        }

    @Test
    fun `a declined photo is never stored, and the sender shows not delivered rather than sent`() = runTest {
        val (a, b) = together()
        assertOk(a.space.gallery.send(jpeg(Random(15))))
        settle()
        val offer = b.space.galleryView.value.offers.single()
        assertOk(b.space.gallery.decline(offer.id))
        settle()
        assertTrue(b.space.galleryView.value.items.isEmpty())
        assertTrue(b.space.galleryView.value.offers.isEmpty())
        assertEquals(0, a.visible(IntimacyCollections.gallery) + b.visible(IntimacyCollections.gallery))
        assertEquals(GalleryState.NotDelivered, a.space.galleryView.value.items.single().state)
        assertFalse(File(folder.root, "b/gallery").listFiles().orEmpty().any { it.name != "index.bin" })
    }

    @Test
    fun `pieces that vanish without a receipt are not delivered, never sent`() = runTest {
        val (a, b) = together()
        assertOk(a.space.gallery.send(jpeg(Random(16))))
        settle()
        // B stops sharing (every shared item goes for both) and shares again: no receipt was ever written.
        assertOk(b.space.leave())
        settle()
        assertOk(b.space.share())
        settle()
        assertEquals(Link.Together, a.view.link)
        assertEquals(GalleryState.NotDelivered, a.space.galleryView.value.items.single().state)
        assertTrue(b.space.galleryView.value.items.isEmpty())
    }

    @Test
    fun `a partner photo declaring huge dimensions is never offered and is removed unseen`() = runTest {
        val (a, b) = together()
        // A modified partner build: a small, real JPEG whose frame header claims 30000 by 30000 pixels.
        val huge = jpeg(Random(17)).also { declareSize(it, 30_000, 30_000) }
        writeRawPhoto(a, huge)
        settle()
        assertTrue(b.space.galleryView.value.offers.isEmpty())
        assertTrue(b.space.galleryView.value.items.isEmpty())
        // Removed for both and answered as not stored.
        assertEquals(0, a.visible(IntimacyCollections.gallery) + b.visible(IntimacyCollections.gallery))
    }

    /** Sets the width and height a JPEG's first frame header (SOF0) declares. */
    private fun declareSize(jpeg: ByteArray, width: Int, height: Int) {
        var at = 2
        while (at + 9 < jpeg.size) {
            val marker = jpeg[at + 1].toInt() and 0xFF
            val length = ((jpeg[at + 2].toInt() and 0xFF) shl 8) or (jpeg[at + 3].toInt() and 0xFF)
            if (marker == 0xC0) {
                jpeg[at + 5] = (height shr 8).toByte()
                jpeg[at + 6] = height.toByte()
                jpeg[at + 7] = (width shr 8).toByte()
                jpeg[at + 8] = width.toByte()
                return
            }
            at += 2 + length
        }
        error("no SOF0")
    }

    /** Writes [photo] as sealed pieces from [phone], bypassing its own checks (as a modified build could). */
    private suspend fun writeRawPhoto(phone: IntimacyPhone, photo: ByteArray) {
        val core = phone.space.core
        val u = (core.mode.value as Mode.Open).unlocked
        val partner = requireNotNull(core.keys.view.first().partner?.let(IntimacyWire::decodeKey))
        val seal = requireNotNull(u.sealFor(partner))
        val id = Random(18).nextBytes(GalleryWire.ID_SIZE)
        val digest = Sha256.digest(photo)
        val count = GalleryWire.chunksFor(photo.size)
        val values = (0 until count).map { index ->
            val from = index * GalleryWire.DATA_SIZE
            val data = photo.copyOfRange(from, minOf(from + GalleryWire.DATA_SIZE, photo.size))
            val chunk = Chunk(id, index, count, photo.size, digest, data)
            requireNotNull(
                core.sealValue(seal, IntimacyCollections.GALLERY, IntimacyCollections.ITEM_CHUNK) {
                    GalleryWire.encode(chunk)
                },
            )
        }
        assertOk(
            core.engine.change(IntimacyCollections.gallery) {
                values.forEach { value ->
                    val item = core.engine.newItemId()
                    add(item, IntimacyCollections.ITEM_CHUNK)
                    setValue(item, value)
                }
            },
        )
    }

    /** A real JPEG of random pixels (several pieces long), encoded by the JVM's ImageIO. */
    private fun jpeg(random: Random): ByteArray {
        val image = BufferedImage(160, 120, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until 120) for (x in 0 until 160) image.setRGB(x, y, random.nextInt(0x1000000))
        return ByteArrayOutputStream().also { ImageIO.write(image, "jpg", it) }.toByteArray()
    }

    private fun segment(marker: Int, body: ByteArray): ByteArray =
        byteArrayOf(0xFF.toByte(), marker.toByte(), ((body.size + 2) shr 8).toByte(), (body.size + 2).toByte()) + body

    private fun IntimacyPhone.opCountOf(collection: nook.core.protocol.shared.CollectionId): Int =
        store.allOps(collection.text).size

    private fun assertOk(outcome: Outcome<*>) {
        assertTrue("expected success, got ${(outcome as? Outcome.Failure)?.error?.code}", outcome.isSuccess)
    }

    private fun Outcome<*>.code(): ErrorCode? = (this as? Outcome.Failure)?.error?.code

    private fun ByteArray.containsRun(needle: ByteArray): Boolean {
        if (needle.size > size) return false
        outer@ for (i in 0..size - needle.size) {
            for (j in needle.indices) if (this[i + j] != needle[j]) continue@outer
            return true
        }
        return false
    }

    private companion object {
        const val SEED = 121L
    }
}
