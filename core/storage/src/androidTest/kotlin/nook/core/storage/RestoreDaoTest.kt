package nook.core.storage

import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import nook.core.storage.db.ChatSettingKeys
import nook.core.storage.db.Direction
import nook.core.storage.db.HistoryKeys
import nook.core.storage.db.MessageEntity
import nook.core.storage.db.MessageKind
import nook.core.storage.db.MessageState
import nook.core.storage.db.NookDatabase
import nook.core.storage.db.PartnerEntity
import nook.core.storage.db.RESTORE_NEWEST
import nook.core.storage.db.RestoreKeys
import nook.core.storage.db.SystemLines
import nook.core.storage.db.VerificationState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The restore queries and the identity swap on a real SQLite (M6B part 2a, ADR-072): only restorable messages of the
 * current pairing are read, newest first below a cursor; an import never overwrites; the swap blocks the old identity,
 * keeps the history and drops everything bound to the old identity, all at once; an unpairing forgets restore state.
 */
@RunWith(AndroidJUnit4::class)
class RestoreDaoTest {
    private lateinit var database: NookDatabase
    private val dao get() = database.restoreDao()
    private val pairing get() = database.pairingDao()
    private val db: SupportSQLiteDatabase get() = database.openHelper.writableDatabase

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(
            InstrumentationRegistry.getInstrumentation().targetContext,
            NookDatabase::class.java,
        ).allowMainThreadQueries().addCallback(NookDatabase.CALLBACK).build()
    }

    @After
    fun tearDown() = database.close()

    @Test
    fun onlyRestorableMessagesOfThisPairingAreReadNewestFirst() {
        insert(id(1), direction = "Incoming")
        runBlocking { pairing.resetPairingData(now = 5) }
        insert(id(2), direction = "Incoming")
        insert(id(3), state = "Delivered")
        insert(id(4), state = "Read")
        insert(id(5), state = "Sent")
        insert(id(6), state = "Queued")
        insert(id(7), direction = "Incoming", deleted = true)
        insert(id(8), direction = "Incoming", viewOnce = true)
        insert(id(9), direction = "Incoming", disappear = true)
        insert(id(10), direction = "Incoming", attachment = true)
        insert(id(11), direction = "Incoming", kind = "Sticker")
        insert(id(12), kind = "System")
        insert(id(13), direction = "Incoming")
        // Message 1 belongs to the pairing that ended; 5 and 6 never reached the partner; 7 to 12 are never restored.
        assertEquals(listOf(id(13), id(4), id(3), id(2)), dao.restorable(RESTORE_NEWEST, 10).map { it.id })
        assertEquals(4L, dao.restorableCount())
        assertEquals(listOf(id(4), id(3)), dao.restorable(id(13), 2).map { it.id })
        assertEquals(listOf(id(2)), dao.restorable(id(3), 10).map { it.id })
        assertEquals(emptyList<String>(), dao.restorable(id(2), 10).map { it.id })
    }

    @Test
    fun anImportKeepsWhatIsAlreadyHere() {
        insert(id(1), direction = "Incoming")
        val results = dao.importMessages(listOf(message(id(1), body = "other"), message(id(2), body = "new")))
        assertEquals(-1L, results[0])
        assertTrue(results[1] > 0)
        assertEquals("b", bodyOf(id(1)))
        assertEquals("new", bodyOf(id(2)))
    }

    @Test
    fun theSwapBlocksTheOldIdentityAndKeepsTheHistory() = runBlocking {
        pairing.upsertPartner(partner(OLD, pairedAt = 7))
        insert(id(1), direction = "Incoming")
        db.execSQL("INSERT INTO ratchet_record (kind, id, record) VALUES (1, 1, x'00')")
        db.execSQL("INSERT INTO setting (`key`, value) VALUES ('${ChatSettingKeys.READ_MARKER}', '${id(1)}')")
        val line = message(
            id(2),
            direction = Direction.Outgoing,
            kind = MessageKind.System,
            body = SystemLines.RESTORE_IDENTITY_CHANGED
        )

        // The new row's pairing time is ignored: the old one is copied inside the transaction.
        assertTrue(pairing.replaceForRestore(partner(NEW, pairedAt = 8), now = 9, line = line))

        assertEquals(NEW, pairing.verifiedPartnerHash())
        assertEquals(7L, count("SELECT paired_at FROM partner").toLong())
        assertTrue(pairing.isRevoked(OLD))
        assertEquals(0, count("SELECT COUNT(*) FROM ratchet_record"))
        assertNull(dao.setting(ChatSettingKeys.READ_MARKER))
        assertEquals("9", dao.setting(ChatSettingKeys.CHANGES_SENT_AT))
        assertEquals(NEW, dao.setting(RestoreKeys.SOURCE))
        assertEquals("1", dao.setting(RestoreKeys.SHARED_HOLD))
        // Chat's read position is reset, but kept for the restore's read state; the swap time and a mailbox wipe owed.
        assertEquals(id(1), dao.setting(RestoreKeys.SOURCE_READ_MARKER))
        assertEquals("9", dao.setting(RestoreKeys.SOURCE_SWAPPED_AT))
        assertEquals("1", dao.setting(RestoreKeys.MAILBOX_WIPE_OWED))
        assertEquals("b", bodyOf(id(1)))
        assertEquals(SystemLines.RESTORE_IDENTITY_CHANGED, bodyOf(id(2)))
    }

    @Test
    fun theSwapRefusesTheSameARevokedOrNoPartnerAndChangesNothing() = runBlocking {
        val line = message(id(2), direction = Direction.Outgoing, kind = MessageKind.System, body = "x")
        assertFalse(pairing.replaceForRestore(partner(NEW, pairedAt = 7), now = 9, line = line))
        pairing.upsertPartner(partner(OLD, pairedAt = 7))
        assertFalse(pairing.replaceForRestore(partner(OLD, pairedAt = 7), now = 9, line = line))
        db.execSQL("INSERT INTO revoked_identity (identity_hash, revoked_at) VALUES ('$NEW', 1)")
        assertFalse(pairing.replaceForRestore(partner(NEW, pairedAt = 7), now = 9, line = line))
        assertEquals(OLD, pairing.verifiedPartnerHash())
        assertFalse(pairing.isRevoked(OLD))
        assertEquals(0, count("SELECT COUNT(*) FROM message"))
        assertNull(dao.setting(RestoreKeys.SOURCE))
    }

    @Test
    fun restoredRowsAreOfThisPairingAndAnEarlierPartnersAreNot() {
        db.execSQL("INSERT INTO setting (`key`, value) VALUES ('${HistoryKeys.LEGACY_ROWID}', '1')")
        insert(id(1), direction = "Incoming")
        runBlocking { pairing.resetPairingData(now = 5) }
        insert(id(2), direction = "Incoming")
        val chat = database.chatDao()
        // Created before this pairing's time (5_000 below), yet written in this epoch: a restore imported it.
        assertTrue(chat.ofThisPairing(id(2), since = 5_000))
        // An earlier pairing's message never qualifies, whatever its time.
        assertFalse(chat.ofThisPairing(id(1), since = 0))
        assertFalse(chat.ofThisPairing("01K-missing", since = 0))
    }

    @Test
    fun anUnpairingForgetsEveryRestoreKey() = runBlocking {
        RestoreKeys.PAIRING_SCOPED.forEach {
            db.execSQL("INSERT INTO setting (`key`, value) VALUES ('$it', '1')")
        }
        pairing.resetPairingData(now = 5)
        RestoreKeys.PAIRING_SCOPED.forEach { assertNull(it, dao.setting(it)) }
    }

    private fun partner(hash: String, pairedAt: Long) = PartnerEntity(
        identityHash = hash,
        nickname = "",
        signingPublicKey = ByteArray(32),
        agreementPublicKey = ByteArray(32),
        wrappedRelationshipSecret = ByteArray(48),
        verificationState = VerificationState.Verified,
        pairedAt = pairedAt,
        lastSeenAt = null,
        lastAppVersion = null,
    )

    private fun message(
        id: String,
        body: String,
        direction: Direction = Direction.Incoming,
        kind: MessageKind = MessageKind.Text,
    ) = MessageEntity(
        id = id, direction = direction, kind = kind, body = body, replyTo = null, state = MessageState.Delivered,
        failureCode = null, createdAt = 5, sentAt = null, deliveredAt = null, readAt = null,
        disappearAfterSeconds = null, disappearDeadline = null, viewOnce = false, viewOnceConsumed = false,
        edited = false, deleted = false, attachmentId = null, retryCount = 0, nextAttemptAt = null,
    )

    @Suppress("LongParameterList") // One switch per excluded property.
    private fun insert(
        id: String,
        direction: String = "Outgoing",
        state: String = "Delivered",
        kind: String = "Text",
        deleted: Boolean = false,
        viewOnce: Boolean = false,
        disappear: Boolean = false,
        attachment: Boolean = false,
    ) = db.execSQL(
        "INSERT INTO message (id, direction, kind, body, reply_to, state, failure_code, created_at, sent_at, " +
            "delivered_at, read_at, disappear_after_seconds, disappear_deadline, view_once, view_once_consumed, " +
            "edited, deleted, attachment_id, retry_count, next_attempt_at, capture_protected, edited_at) VALUES " +
            "('$id', '$direction', '$kind', 'b', NULL, '$state', NULL, 5, NULL, NULL, NULL, " +
            "${if (disappear) "60" else "NULL"}, NULL, ${if (viewOnce) 1 else 0}, 0, 0, ${if (deleted) 1 else 0}, " +
            "${if (attachment) "'a'" else "NULL"}, 0, NULL, 0, NULL)",
    )

    private fun id(n: Int): String = "01K" + n.toString().padStart(ID_LENGTH - 3, '0')

    private fun bodyOf(id: String): String? = db.query("SELECT body FROM message WHERE id = '$id'").use {
        it.moveToFirst()
        it.getString(0)
    }

    private fun count(sql: String): Int = db.query(sql).use {
        it.moveToFirst()
        it.getInt(0)
    }

    private companion object {
        const val ID_LENGTH = 26
        const val OLD = "old-identity-hash"
        const val NEW = "new-identity-hash"
    }
}
