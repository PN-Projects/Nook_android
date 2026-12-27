package nook.core.storage

import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import nook.core.storage.db.AttachmentEntity
import nook.core.storage.db.AttachmentSource
import nook.core.storage.db.BuddyKeys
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
import nook.core.storage.db.StickerEntity
import nook.core.storage.db.StickerSource
import nook.core.storage.db.SystemLines
import nook.core.storage.db.TogetherKeys
import nook.core.storage.db.TransferState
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
        assertEquals(listOf(id(13), id(4), id(3), id(2)), dao.restorable(RESTORE_NEWEST, 10, false).map { it.id })
        assertEquals(4L, dao.restorableCount(false))
        assertEquals(listOf(id(4), id(3)), dao.restorable(id(13), 2, false).map { it.id })
        assertEquals(listOf(id(2)), dao.restorable(id(3), 10, false).map { it.id })
        assertEquals(emptyList<String>(), dao.restorable(id(2), 10, false).map { it.id })
        // With restored media (ADR-073) still neither: 10 is text that names an attachment, 11 a sticker without one.
        assertEquals(listOf(id(13), id(4), id(3), id(2)), dao.restorable(RESTORE_NEWEST, 10, true).map { it.id })
        assertEquals(4L, dao.restorableCount(true))
    }

    @Test
    fun mediaRowsCarryTheirFileAndWhetherThisPhoneHoldsIt() {
        runBlocking { pairing.resetPairingData(now = 5) }
        insert(id(1), direction = "Incoming", kind = "Photo", attachment = true, attachmentId = "a1")
        attach("a1", id(1), AttachmentSource.Received, TransferState.Complete, held = true, size = 100)
        insert(id(2), direction = "Incoming", kind = "Photo", attachment = true, attachmentId = "a2")
        attach("a2", id(2), AttachmentSource.Received, TransferState.Pending, held = false, size = 200)
        insert(id(3), kind = "Photo", attachment = true, attachmentId = "a3")
        attach("a3", id(3), AttachmentSource.Sent, TransferState.Pending, held = true, size = 300, key = KEY)
        insert(id(4), direction = "Incoming", kind = "Sticker", attachment = true, attachmentId = "a4")
        attach("a4", id(4), AttachmentSource.Received, TransferState.Complete, held = false, size = 400, seed = 4)
        assertTrue(dao.offerSticker(sticker(seed = 4, sensitive = true)) > 0)
        // An attachment message whose row is gone (shredded): read, but with nothing to serve.
        insert(id(5), direction = "Incoming", kind = "Photo", attachment = true, attachmentId = "gone")

        val rows = dao.restorable(RESTORE_NEWEST, 10, true).associateBy { it.id }
        assertEquals(5, rows.size)
        assertTrue(rows.getValue(id(1)).attachmentHeld)
        assertEquals(100L, rows.getValue(id(1)).attachmentSize)
        assertFalse("never fetched", rows.getValue(id(2)).attachmentHeld)
        assertTrue(rows.getValue(id(3)).liveKey!!.contentEquals(KEY))
        assertNull(rows.getValue(id(1)).liveKey)
        val stickerRow = rows.getValue(id(4))
        assertTrue(stickerRow.stickerHeld)
        assertEquals(true, stickerRow.stickerSensitive)
        assertNull(rows.getValue(id(5)).attachmentSize)

        // Only files this phone holds and can serve: 1, 3 and the sticker 4 (schema 8 counts held files only).
        val totals = dao.restorableMedia(true)
        assertEquals(3L, totals.items)
        assertEquals(800L, totals.bytes)
        assertTrue(dao.stickerHeld(hash(4)))
        assertFalse(dao.stickerHeld(hash(5)))
        assertEquals(0L, dao.restorableMedia(false).items)

        assertTrue(dao.servable(id(1), true)!!.attachmentHeld)
        assertFalse(dao.servable(id(2), true)!!.attachmentHeld)
        assertTrue(dao.servable(id(4), true)!!.stickerHeld)
        assertNull("no attachment row, nothing to serve", dao.servable(id(5), true))
        assertNull("only while the partner restores media", dao.servable(id(1), false))
    }

    @Test
    fun aFetchedRestoredItemSettlesAsItsMessageSays() {
        val transfers = database.transferDao()
        insert(id(1), kind = "Photo", attachment = true, attachmentId = "mine")
        attach("mine", id(1), AttachmentSource.Restored, TransferState.Pending, held = false, size = 10, key = KEY)
        insert(id(2), direction = "Incoming", kind = "Photo", attachment = true, attachmentId = "theirs")
        attach("theirs", id(2), AttachmentSource.Restored, TransferState.Pending, held = false, size = 20, key = KEY)
        insert(id(3), direction = "Incoming", kind = "Photo", attachment = true, attachmentId = "later")
        attach("later", id(3), AttachmentSource.Restored, TransferState.Pending, held = false, size = 30, key = KEY)

        assertEquals(3L, dao.restoredWaiting())
        assertEquals(3L, dao.restoredUnaccepted().items)
        assertEquals(60L, dao.restoredUnaccepted().bytes)
        assertTrue("nothing is fetched before the person chooses", transfers.waitingRestored(10).isEmpty())
        assertTrue(transfers.accept("mine") > 0)
        assertEquals(listOf("mine"), transfers.waitingRestored(10).map { it.id })
        assertEquals(2, dao.acceptRestored())
        assertEquals(listOf("theirs", "mine", "later"), transfers.waitingRestored(10).map { it.id })

        for (id in listOf("mine", "theirs")) {
            assertTrue(transfers.startIncoming(id, "p-$id", KEY) > 0)
            assertTrue(transfers.completeIncoming(id, "v-$id", KEY) > 0)
        }
        assertEquals(AttachmentSource.Sent, transfers.find("mine")!!.source)
        assertEquals(AttachmentSource.Received, transfers.find("theirs")!!.source)
        assertEquals(1L, dao.restoredWaiting())
        // Past the grant, or on Cancel, every file still to fetch is given up, chosen or not: its key goes, and its
        // partial file stays named until the transfer engine shreds it.
        assertTrue(transfers.startIncoming("later", "p-later", KEY) > 0)
        assertEquals(1, dao.giveUpRestored(7000))
        val given = transfers.find("later")!!
        assertEquals(TransferState.Failed, given.transferState)
        assertNull(given.transferKey)
        assertFalse(given.accepted)
        assertEquals(0L, dao.restoredWaiting())
        assertEquals(listOf("later"), transfers.abandonedPartials(8).map { it.id })
        assertEquals(1, transfers.clearPartial("later"))
        assertTrue(transfers.abandonedPartials(8).isEmpty())
    }

    @Test
    fun aRestoredStickerIsOfferedOnceAndSensitivityOnlyGrows() {
        assertTrue(dao.offerSticker(sticker(seed = 9, sensitive = false)) > 0)
        assertEquals(-1L, dao.offerSticker(sticker(seed = 9, sensitive = true)))
        assertEquals(1, dao.markStickerSensitive(hash(9)))
        assertEquals(1, count("SELECT sensitive FROM sticker"))
        assertEquals(0, dao.markStickerSensitive(hash(10)))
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
        assertEquals(RestoreKeys.HOLD_SOURCE, dao.setting(RestoreKeys.SHARED_HOLD))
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
    fun pinsAndStarsSeeOnlyThisPairingAndAnUnpairingDropsStars() = runBlocking {
        // ADR-108 items 5 and 9 (security review H1 of pins): an earlier partner's message is never this pairing's.
        db.execSQL("INSERT INTO setting (`key`, value) VALUES ('${HistoryKeys.LEGACY_ROWID}', '1')")
        insert(id(1), direction = "Incoming")
        db.execSQL("INSERT INTO starred_message (message_id, starred_at) VALUES ('${id(1)}', 1)")
        pairing.upsertPartner(partner(OLD, pairedAt = 1))
        val marks = database.markDao()
        assertTrue(marks.messagesNow(listOf(id(1))).single().thisPairing)
        pairing.resetPairingData(now = 5)
        pairing.deletePartner()
        pairing.upsertPartner(partner(NEW, pairedAt = 7))
        insert(id(2), direction = "Incoming")
        val rows = marks.messagesNow(listOf(id(1), id(2))).associateBy { it.id }
        assertFalse(rows.getValue(id(1)).thisPairing)
        assertTrue(rows.getValue(id(2)).thisPairing)
        assertEquals(0, count("SELECT COUNT(*) FROM starred_message"))
        assertEquals(2, count("SELECT COUNT(*) FROM message"))
        // The Starred page lists only this pairing's messages, whatever the star table holds (review L5).
        db.execSQL("INSERT INTO starred_message (message_id, starred_at) VALUES ('${id(1)}', 2)")
        db.execSQL("INSERT INTO starred_message (message_id, starred_at) VALUES ('${id(2)}', 3)")
        assertEquals(listOf(id(2)), marks.starred(limit = 10).first().map { it.message.id })
    }

    @Test
    fun anUnpairingForgetsEveryRestoreKey() = runBlocking {
        RestoreKeys.PAIRING_SCOPED.forEach {
            db.execSQL("INSERT INTO setting (`key`, value) VALUES ('$it', '1')")
        }
        pairing.resetPairingData(now = 5)
        RestoreKeys.PAIRING_SCOPED.forEach { assertNull(it, dao.setting(it)) }
    }

    @Test
    fun aRolledBackVerificationForgetsBuddyBackupKeys() = runBlocking {
        // Security re-review L2: the rolled-back partner's half-received blob key and this phone's own backup state go.
        pairing.upsertPartner(partner("rolled-back", pairedAt = 7))
        BuddyKeys.ENDS_WITH_PAIRING.forEach { db.execSQL("INSERT INTO setting (`key`, value) VALUES ('$it', '1')") }
        db.execSQL("INSERT INTO setting (`key`, value) VALUES ('${BuddyKeys.HELD_FILE}', 'kept')")
        pairing.rollBackVerification("rolled-back", now = 9)
        BuddyKeys.ENDS_WITH_PAIRING.forEach { assertNull(it, dao.setting(it)) }
        // A whole kept blob is not this pairing's to delete here (ADR-104 item 7).
        assertEquals("kept", dao.setting(BuddyKeys.HELD_FILE))
    }

    @Test
    fun anUnpairingDeletesTogetherStateAtOnce() = runBlocking {
        // ADR-087 item 7: a former partner's cards and own unsent signals go in the unpairing's transaction.
        db.execSQL("INSERT INTO setting (`key`, value) VALUES ('${TogetherKeys.STATE}', '0:AQ==')")
        pairing.resetPairingData(now = 5)
        assertNull(dao.setting(TogetherKeys.STATE))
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
        attachmentId: String = "a",
    ) = db.execSQL(
        "INSERT INTO message (id, direction, kind, body, reply_to, state, failure_code, created_at, sent_at, " +
            "delivered_at, read_at, disappear_after_seconds, disappear_deadline, view_once, view_once_consumed, " +
            "edited, deleted, attachment_id, retry_count, next_attempt_at, capture_protected, edited_at) VALUES " +
            "('$id', '$direction', '$kind', 'b', NULL, '$state', NULL, 5, NULL, NULL, NULL, " +
            "${if (disappear) "60" else "NULL"}, NULL, ${if (viewOnce) 1 else 0}, 0, 0, ${if (deleted) 1 else 0}, " +
            "${if (attachment) "'$attachmentId'" else "NULL"}, 0, NULL, 0, NULL)",
    )

    @Suppress("LongParameterList") // One value per column the restore reads.
    private fun attach(
        id: String,
        messageId: String,
        source: AttachmentSource,
        state: TransferState,
        held: Boolean,
        size: Long,
        key: ByteArray? = null,
        seed: Int = 1,
    ) = database.transferDao().insert(
        AttachmentEntity(
            id = id, messageId = messageId, kind = MessageKind.Photo,
            vaultFileName = if (held) "v-$id" else null, displayName = null, byteSize = size,
            mimeType = "image/jpeg", contentHash = hash(seed), wrappedFileKey = if (held) KEY else null,
            thumbnail = null, width = 1, height = 1, durationMs = null, transferState = state,
            bytesTransferred = 0, source = source, savedToVault = held, exported = false, createdAt = 5,
            transferKey = key,
        ),
    )

    private fun sticker(seed: Int, sensitive: Boolean) = StickerEntity(
        hash = hash(seed), fileId = "f$seed", vaultFileName = "s$seed", wrappedFileKey = KEY, animated = false,
        width = 64, height = 64, frames = 1, durationMs = 0, byteSize = 400, sensitive = sensitive,
        source = StickerSource.Received, createdAt = 5,
    )

    private fun hash(seed: Int) = ByteArray(32) { (seed + it).toByte() }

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
        val KEY = ByteArray(32) { 3 }
    }
}
