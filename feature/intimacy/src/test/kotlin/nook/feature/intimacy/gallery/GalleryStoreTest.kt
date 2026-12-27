package nook.feature.intimacy.gallery

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.crypto.SecretBytes
import nook.core.testing.FakeKeyWrapper
import nook.core.testing.SeededRandomSource
import nook.feature.intimacy.store.IntimacyVault
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The gallery's own area (ADR-121 item 2): photos open only with the Intimacy key that sealed their index, a tampered
 * file is refused, an interrupted write's leftovers are swept, the bound holds, delete leaves no file and no key, and
 * nothing is written once the tier is shredded.
 */
class GalleryStoreTest {
    @get:Rule
    val folder = TemporaryFolder()

    private fun tier(): Pair<IntimacyVault, SecretBytes> {
        val random = SeededRandomSource(1)
        val vault = IntimacyVault(folder.root, FakeKeyWrapper(SeededRandomSource(2)), random)
        val opened = (vault.create() as Outcome.Success).value
        return vault to opened.key
    }

    private fun store(vault: IntimacyVault) = GalleryStore(vault.galleryDirectory, vault, SeededRandomSource(3))

    @Test
    fun `a photo opens only under the key that sealed it, and nothing on disk is in the clear`() {
        val (vault, key) = tier()
        val store = store(vault)
        val photo = ByteArray(5000) { (it * 7).toByte() }
        val id = ByteArray(16) { 4 }
        val index = (store.put(key, GalleryIndex.EMPTY, id, photo, GalleryState.Kept) as Outcome.Success).value
        assertArrayEquals(photo, (store.read(index, id) as Outcome.Success).value)
        // Read back from disk with the right key; another key opens nothing.
        val loaded = (store.load(key) as Outcome.Success).value
        assertEquals(1, loaded.entries.size)
        val other = SecretBytes.random(32, SeededRandomSource(99))
        assertTrue(store.load(other) is Outcome.Failure)
        val needle = photo.copyOfRange(100, 164)
        for (file in vault.galleryDirectory.listFiles()!!) {
            val bytes = file.readBytes()
            assertTrue((0..bytes.size - needle.size).none { i -> needle.indices.all { bytes[i + it] == needle[it] } })
        }
    }

    @Test
    fun `a tampered photo is refused, and leftovers of an interrupted write are swept`() {
        val (vault, key) = tier()
        val store = store(vault)
        val id = ByteArray(16) { 5 }
        val index = (
            store.put(key, GalleryIndex.EMPTY, id, ByteArray(300) { 1 }, GalleryState.Received) as
                Outcome.Success
            ).value
        val file = vault.galleryDirectory.listFiles()!!.single { it.name != "index.bin" }
        file.writeBytes(file.readBytes().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() })
        assertEquals(ErrorCode.CRYPTO_AUTHENTICATION_FAILED, (store.read(index, id) as Outcome.Failure).error.code)
        File(vault.galleryDirectory, "orphan.bin").writeBytes(ByteArray(10))
        File(vault.galleryDirectory, "gallery.tmp").writeBytes(ByteArray(10))
        store.load(key)
        assertEquals(setOf("index.bin", file.name), vault.galleryDirectory.listFiles()!!.map { it.name }.toSet())
    }

    @Test
    fun `the gallery is bounded, delete leaves no file, and a shredded tier takes no write`() {
        val (vault, key) = tier()
        val store = store(vault)
        var index = GalleryIndex.EMPTY
        repeat(GalleryIndex.MAX_ITEMS) { i ->
            index = (
                store.put(key, index, ByteArray(16) { i.toByte() }, ByteArray(10), GalleryState.Kept) as
                    Outcome.Success
                ).value
        }
        val full = store.put(key, index, ByteArray(16) { -1 }, ByteArray(10), GalleryState.Kept)
        assertEquals(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED, (full as Outcome.Failure).error.code)
        val first = index.entries.first()
        val keyBytes = first.key
        index = (store.delete(key, index, first.id) as Outcome.Success).value
        assertTrue("the deleted photo's key is zeroed", keyBytes.all { it == 0.toByte() })
        assertEquals(GalleryIndex.MAX_ITEMS - 1, index.entries.size)
        assertEquals(GalleryIndex.MAX_ITEMS, vault.galleryDirectory.listFiles()!!.size)
        assertTrue(vault.shred() is Outcome.Success)
        assertEquals(0, vault.residue())
        val late = store.put(key, GalleryIndex.EMPTY, ByteArray(16) { 7 }, ByteArray(10), GalleryState.Kept)
        assertEquals(ErrorCode.STORAGE_NOT_FOUND, (late as Outcome.Failure).error.code)
        assertTrue(!vault.galleryDirectory.exists())
    }
}
