package nook.core.storage

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import nook.core.storage.db.AttachmentEntity
import nook.core.storage.db.AttachmentSource
import nook.core.storage.db.Direction
import nook.core.storage.db.MessageEntity
import nook.core.storage.db.MessageKind
import nook.core.storage.db.MessageState
import nook.core.storage.db.NookDatabase
import nook.core.storage.db.PackOrigin
import nook.core.storage.db.StickerEntity
import nook.core.storage.db.StickerFile
import nook.core.storage.db.StickerMembershipEntity
import nook.core.storage.db.StickerPackEntity
import nook.core.storage.db.StickerRow
import nook.core.storage.db.StickerSource
import nook.core.storage.db.StickerTagEntity
import nook.core.storage.db.TransferState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The sticker queries on a real SQLite (M6A, STICKERS.md sections 5, 6 and 8; ADR-070): locked packs hide their
 * stickers from recents, favourites, search and the pack list until unlocked; sensitive stickers never reach
 * recents; saving twice into a pack is refused; a sticker is collected only once no pack, favourite or chat message
 * refers to it; and pack deletion cascades to memberships only.
 */
@RunWith(AndroidJUnit4::class)
class StickerDaoTest {
    private lateinit var database: NookDatabase
    private val dao get() = database.stickerDao()

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(
            InstrumentationRegistry.getInstrumentation().targetContext,
            NookDatabase::class.java,
        ).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() = database.close()

    @Test
    fun lockedPacksStayHiddenUntilUnlocked() {
        val open = sticker(1, usedAt = 10)
        val hidden = sticker(2, usedAt = 20, favorite = true)
        pack("open", locked = false, "a")
        pack("locked", locked = true, "b")
        member("open", open)
        member("locked", hidden)
        dao.insertTags(listOf(StickerTagEntity("love", open), StickerTagEntity("lovely", hidden)))

        assertEquals(listOf(1), dao.recents(unlocked = false, limit = 10).ids())
        assertTrue(dao.favorites(unlocked = false, limit = 10).isEmpty())
        assertEquals(listOf(1), dao.search("lov", "lov\uFFFF", unlocked = false, limit = 10).ids())
        assertEquals(listOf("open"), dao.packs(unlocked = false).map { it.id })
        assertTrue(dao.inLockedPack(hidden))

        assertEquals(listOf(2, 1), dao.recents(unlocked = true, limit = 10).ids())
        assertEquals(listOf(2), dao.favorites(unlocked = true, limit = 10).ids())
        assertEquals(2, dao.search("lov", "lov\uFFFF", unlocked = true, limit = 10).size)
        assertEquals(listOf("open", "locked"), dao.packs(unlocked = true).map { it.id })
    }

    @Test
    fun sensitiveStickersNeverReachRecents() {
        sticker(1, usedAt = 10)
        sticker(2, usedAt = 20, sensitive = true)
        assertEquals(listOf(1), dao.recents(unlocked = true, limit = 10).ids())
    }

    @Test
    fun savingTwiceIntoAPackIsADuplicate() {
        val hash = sticker(1)
        pack("p", locked = false, "a")
        assertTrue(dao.insertMembership(StickerMembershipEntity("p", hash, "a", 1)) >= 0)
        assertEquals(-1L, dao.insertMembership(StickerMembershipEntity("p", hash, "b", 2)))
        assertEquals(1, dao.memberCount("p"))
    }

    @Test
    fun onlyStickersNothingRefersToAreCollected() {
        val inPack = sticker(1)
        val favourite = sticker(2, favorite = true)
        val inChat = sticker(3)
        val orphan = sticker(4)
        pack("p", locked = false, "a")
        member("p", inPack)
        chatSticker("att-3", inChat)

        assertEquals(listOf(4), dao.unreferenced(ANY_TIME, 10).ids())

        // Deleting the pack removes its memberships (cascade), not the sticker: it becomes collectable.
        dao.deletePack("p")
        assertEquals(setOf(1, 4), dao.unreferenced(ANY_TIME, 10).ids().toSet())
        assertTrue(dao.byHash(inPack) != null)
        assertFalse(
            dao.unreferenced(ANY_TIME, 10).any { it.hash.contentEquals(favourite) || it.hash.contentEquals(inChat) }
        )
        assertTrue(dao.unreferenced(ANY_TIME, 10).any { it.hash.contentEquals(orphan) })
    }

    @Test
    fun aStickerJustMadeIsSparedAndAScopedCollectLooksOnlyAtItsHashes() {
        val fresh = hash(5)
        dao.insert(entity(fresh).copy(createdAt = 1_000))
        val old = sticker(6)
        assertEquals(listOf(6), dao.unreferenced(madeBefore = 500, limit = 10).ids())
        assertEquals(listOf(6), dao.unreferencedAmong(listOf(old, fresh), madeBefore = 500).ids())
        assertTrue(dao.unreferencedAmong(listOf(fresh), madeBefore = 500).isEmpty())
        // A received sticker has no grace: nothing on this phone is about to use it.
        val received = hash(7)
        dao.insert(entity(received).copy(createdAt = 1_000, source = StickerSource.Received))
        assertEquals(listOf(7), dao.unreferencedAmong(listOf(received), madeBefore = 500).ids())
    }

    @Test
    fun aReceivedStickerTakesItsFileOnceAndItsDescriptionFromTheBytes() {
        val hash = hash(1)
        dao.insert(entity(hash, file = false, frames = 1, animated = false))
        assertEquals(1, dao.attachFile(hash, "att-1", "v-1", ByteArray(1), 100))
        assertEquals(0, dao.attachFile(hash, "att-2", "v-2", ByteArray(1), 100))
        dao.describe(hash, animated = true, width = 256, height = 128, frames = 12, durationMs = 1_200)
        val row = dao.byHash(hash)!!
        assertEquals("v-1", row.vaultFileName)
        assertTrue(row.animated)
        assertEquals(12, row.frames)
        assertEquals(listOf("v-1"), dao.allVaultFileNames())
    }

    private fun List<StickerRow>.ids(): List<Int> = map { it.hash[0].toInt() }

    private companion object {
        const val ANY_TIME = Long.MAX_VALUE
    }

    @JvmName("fileIds")
    private fun List<StickerFile>.ids(): List<Int> = map { it.hash[0].toInt() }

    private fun hash(n: Int) = ByteArray(32).also { it[0] = n.toByte() }

    private fun entity(hash: ByteArray, file: Boolean = true, frames: Int = 1, animated: Boolean = false) =
        StickerEntity(
            hash = hash, fileId = if (file) "sticker-${hash[0]}" else null,
            vaultFileName = if (file) "v-${hash[0]}" else null, wrappedFileKey = if (file) ByteArray(1) else null,
            animated = animated, width = 512, height = 512, frames = frames, durationMs = 0, byteSize = 1,
            sensitive = false, source = StickerSource.Image, createdAt = 1,
        )

    private fun sticker(
        n: Int,
        usedAt: Long? = null,
        favorite: Boolean = false,
        sensitive: Boolean = false,
    ): ByteArray {
        val hash = hash(n)
        dao.insert(entity(hash).copy(lastUsedAt = usedAt, favorite = favorite, sensitive = sensitive))
        return hash
    }

    private fun pack(id: String, locked: Boolean, position: String) =
        dao.insertPack(StickerPackEntity(id, id, null, PackOrigin.Mine, locked, position, 1, 1))

    private fun member(packId: String, hash: ByteArray) {
        dao.insertMembership(StickerMembershipEntity(packId, hash, "a", 1))
    }

    private fun chatSticker(id: String, hash: ByteArray) {
        kotlinx.coroutines.runBlocking {
            database.messageDao().insert(
                MessageEntity(
                    id = "m-$id", direction = Direction.Incoming, kind = MessageKind.Sticker, body = null,
                    replyTo = null, state = MessageState.Delivered, failureCode = null, createdAt = 1, sentAt = null,
                    deliveredAt = null, readAt = null, disappearAfterSeconds = null, disappearDeadline = null,
                    viewOnce = false, viewOnceConsumed = false, edited = false, deleted = false, attachmentId = id,
                    retryCount = 0, nextAttemptAt = null, captureProtected = false,
                ),
            )
            database.attachmentDao().insert(
                AttachmentEntity(
                    id = id, messageId = "m-$id", kind = MessageKind.Sticker, vaultFileName = null,
                    displayName = null, byteSize = 1, mimeType = "image/webp", contentHash = hash,
                    wrappedFileKey = null, thumbnail = null, width = null, height = null, durationMs = null,
                    transferState = TransferState.Complete, bytesTransferred = 1, source = AttachmentSource.Received,
                    savedToVault = true, exported = false, createdAt = 1,
                ),
            )
        }
    }
}
