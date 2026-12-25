package nook.core.storage

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import nook.core.storage.db.ChatSettingKeys
import nook.core.storage.db.NookDatabase
import nook.core.storage.db.SettingEntity
import nook.core.storage.db.SharedAuthor
import nook.core.storage.db.SharedCollectionEntity
import nook.core.storage.db.SharedItemEntity
import nook.core.storage.db.SharedOpEntity
import nook.core.storage.db.SharedSettingKeys
import nook.core.storage.sharing.SharedItem
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The shared collection tables on a real SQLite (M5A, ADR-066): list order by plain text comparison of position keys,
 * the operation identity, the queries the engine relies on, and the pairing reset that wipes everything shared. The
 * encrypted file and the 3 -> 4 migration are covered by MigrationTest.
 */
@RunWith(AndroidJUnit4::class)
class SharedDaoTest {
    private lateinit var database: NookDatabase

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
    fun visibleItemsFollowPositionKeysThenIdentifiersAndSkipTombstones() = runBlocking {
        val dao = database.sharedDao()
        // Keys use 0-9A-Za-z, whose ASCII order is their numeric order: the database must agree.
        listOf("i1" to "a", "i2" to "Z", "i3" to "9", "i4" to "a", "i5" to null, "i6" to "Zz").forEach { (id, key) ->
            dao.putItem(item(id, key))
        }
        dao.putItem(item("i7", "0V", deleted = true))
        dao.putItem(item("i8", "b"), collection = OTHER)
        val order = dao.visibleItems(LIST, 100).first().map { it.item }
        assertEquals(listOf("i5", "i3", "i2", "i6", "i1", "i4"), order)
        assertEquals(order.reversed(), dao.latestItems(LIST, 100).first().map { it.item })
        assertEquals(listOf("i4", "i1"), dao.latestItems(LIST, 2).first().map { it.item })
        assertEquals(2, dao.visibleItems(LIST, 2).first().size)
        assertEquals("Zz", dao.positionAfter(LIST, "Z"))
        assertNull(dao.positionAfter(LIST, "a"))
    }

    @Test
    fun operationsAreIdentifiedByCollectionAuthorAndCounter() {
        val dao = database.sharedDao()
        assertTrue(dao.insertOp(op(SharedAuthor.MINE, 1)) != -1L)
        assertEquals(-1L, dao.insertOp(op(SharedAuthor.MINE, 1, value = byteArrayOf(9))))
        assertTrue(dao.insertOp(op(SharedAuthor.PARTNER, 1)) != -1L)
        (2L..5L).forEach { dao.insertOp(op(SharedAuthor.MINE, it)) }
        assertEquals(listOf(3L, 4L), dao.ownOpsAfter(LIST, 2, 2).map { it.counter })
        assertNull(dao.op(LIST, SharedAuthor.MINE, 1)!!.value)
        assertEquals(6, dao.itemOps(LIST, "i1").size)
        assertEquals(1, dao.deleteOp(LIST, SharedAuthor.PARTNER, 1))
        assertEquals(5, dao.allOps(LIST).size)
    }

    @Test
    fun collectionsPageInTextOrder() {
        val dao = database.sharedDao()
        dao.putCollection(collection(OTHER, origin = SharedAuthor.PARTNER, bytes = 100))
        dao.putCollection(collection(LIST, bytes = 20))
        assertEquals(2, dao.collectionCount())
        assertEquals(1, dao.partnerCollectionCount())
        assertEquals(120L, dao.totalBytes())
        assertEquals(listOf(LIST), dao.collectionsAfter("", 1).map { it.collection })
        assertEquals(listOf(OTHER), dao.collectionsAfter(LIST, 10).map { it.collection })
        dao.putCollection(collection(LIST).copy(ownCounter = 7))
        assertEquals(7L, dao.collection(LIST)!!.ownCounter)
    }

    @Test
    fun aPairingResetWipesEverySharedRowAndTheRank() = runBlocking {
        val shared = database.sharedDao()
        shared.putCollection(collection(LIST))
        shared.insertOp(op(SharedAuthor.MINE, 1))
        shared.putItem(item("i1", "V", gcPending = true))
        shared.putSetting(SettingEntity(SharedSettingKeys.RANK, "0"))
        assertNotNull(shared.setting(SharedSettingKeys.RANK))
        assertEquals(1, shared.gcPending(LIST, "", 10).size)
        assertTrue(shared.gcPending(LIST, "i1", 10).isEmpty())

        database.pairingDao().resetPairingData(now = 42)

        assertEquals(0, shared.collectionCount())
        assertTrue(shared.allOps(LIST).isEmpty())
        assertTrue(shared.allItems(LIST).isEmpty())
        assertNull(shared.setting(SharedSettingKeys.RANK))
        assertEquals("42", shared.setting(ChatSettingKeys.CHANGES_SENT_AT))
    }

    @Test
    fun aPairingResetEndsConsentGivenToThatPartnerOnly() = runBlocking {
        val shared = database.sharedDao()
        SharedItem.PAIRING_SCOPED_KEYS.forEach { shared.putSetting(SettingEntity(it, "on")) }
        shared.putSetting(SettingEntity("share.pausedAll", "on"))
        shared.putSetting(SettingEntity("share.presence", "off"))

        database.pairingDao().resetPairingData(now = 42)

        // Local time and sleep hours were shared with the partner who is gone (ADR-092 item 10).
        SharedItem.PAIRING_SCOPED_KEYS.forEach { assertNull(it, shared.setting(it)) }
        // The pause and the older toggles are this phone's own.
        assertEquals("on", shared.setting("share.pausedAll"))
        assertEquals("off", shared.setting("share.presence"))
    }

    private fun collection(id: String, origin: Int = SharedAuthor.MINE, bytes: Long = 0) =
        SharedCollectionEntity(id, 1, 0, 0, 0, 0, 0, 0, 0, origin, bytes, 0)

    private fun op(author: Int, counter: Long, value: ByteArray? = null) =
        SharedOpEntity(LIST, author, counter, 0, counter, 3, "i1", 0, value, null)

    private fun item(id: String, position: String?, deleted: Boolean = false, gcPending: Boolean = false) =
        SharedItemEntity(LIST, id, 1, null, 0, 0, position, 1, 0, 1, 0, 0, 0, deleted, gcPending, 0)

    private fun nook.core.storage.db.SharedDao.putItem(item: SharedItemEntity, collection: String) =
        putItem(
            SharedItemEntity(collection, item.item, 1, null, 0, 0, item.position, 1, 0, 1, 0, 0, 0, false, false, 0),
        )

    private companion object {
        const val LIST = "0001.00000000000000000000000000"
        const val OTHER = "0002.00000000000000000000000000"
    }
}
