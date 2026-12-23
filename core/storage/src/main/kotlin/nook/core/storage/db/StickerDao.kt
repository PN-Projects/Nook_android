package nook.core.storage.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

/**
 * Stickers, packs, memberships and tags (STICKERS.md, DATA_MODEL.md; ADR-070). Every list is bounded by a LIMIT or by
 * the pack and library limits, and every lookup uses an index (DATA_MODEL.md complexity targets). Locked packs hide
 * their stickers from the tray, search and recents: callers pass [unlocked] only after the person authenticated.
 * Blocking, like TransferDao: callers run it on the IO dispatcher inside one transaction with the chat tables.
 */
// One DAO for the sticker tables; each function is one statement.
@Suppress("TooManyFunctions")
@Dao
interface StickerDao {
    // ---- Stickers ---------------------------------------------------------------------------------------------------

    /** Inserts a new sticker; -1 when one with the same hash exists (the caller keeps that one). */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insert(sticker: StickerEntity): Long

    @Query("SELECT * FROM sticker WHERE hash = :hash")
    fun byHash(hash: ByteArray): StickerEntity?

    /** Gives a sticker that had no bytes yet its file. 0 when it already has one (the caller shreds the new file). */
    @Query(
        """
        UPDATE sticker SET file_id = :fileId, vault_file_name = :fileName, wrapped_file_key = :wrappedKey,
            byte_size = :byteSize
        WHERE hash = :hash AND vault_file_name IS NULL
        """,
    )
    fun attachFile(hash: ByteArray, fileId: String, fileName: String, wrappedKey: ByteArray, byteSize: Int): Int

    /**
     * The description read from the bytes themselves replaces what an offer claimed, so a partner's first offer of a
     * hash can never pin a false size or frame count on it.
     */
    @Query(
        """
        UPDATE sticker SET animated = :animated, width = :width, height = :height, frames = :frames,
            duration_ms = :durationMs
        WHERE hash = :hash
        """,
    )
    fun describe(hash: ByteArray, animated: Boolean, width: Int, height: Int, frames: Int, durationMs: Int): Int

    /** Sticky: once anything marked a sticker sensitive it stays so (STICKERS.md section 5 rule 2). */
    @Query("UPDATE sticker SET sensitive = 1 WHERE hash = :hash")
    fun markSensitive(hash: ByteArray): Int

    @Query("UPDATE sticker SET thumbnail = :thumbnail WHERE hash = :hash")
    fun setThumbnail(hash: ByteArray, thumbnail: ByteArray): Int

    @Query("SELECT thumbnail FROM sticker WHERE hash = :hash")
    fun thumbnail(hash: ByteArray): ByteArray?

    @Query("UPDATE sticker SET use_count = use_count + 1, last_used_at = :at WHERE hash = :hash")
    fun markUsed(hash: ByteArray, at: Long): Int

    @Query("UPDATE sticker SET favorite = :favorite WHERE hash = :hash")
    fun setFavorite(hash: ByteArray, favorite: Boolean): Int

    @Query("DELETE FROM sticker WHERE hash = :hash")
    fun delete(hash: ByteArray): Int

    @Query("SELECT COUNT(*) FROM sticker")
    fun count(): Int

    /**
     * Recently used stickers, newest first (index_sticker_recent). Sensitive stickers never appear (STICKERS.md
     * section 5 rule 2), and stickers of a locked pack only once [unlocked].
     */
    @Query(
        """
        SELECT s.hash, s.animated, s.width, s.height, s.sensitive, s.favorite,
            s.vault_file_name IS NOT NULL AS has_file
        FROM sticker s
        WHERE s.last_used_at IS NOT NULL AND s.sensitive = 0
            AND (:unlocked OR NOT EXISTS (
                SELECT 1 FROM sticker_membership m JOIN sticker_pack p ON p.id = m.pack_id
                WHERE m.hash = s.hash AND p.locked = 1))
        ORDER BY s.last_used_at DESC LIMIT :limit
        """,
    )
    fun recents(unlocked: Boolean, limit: Int): List<StickerRow>

    @Query(
        """
        SELECT s.hash, s.animated, s.width, s.height, s.sensitive, s.favorite,
            s.vault_file_name IS NOT NULL AS has_file
        FROM sticker s
        WHERE s.favorite = 1
            AND (:unlocked OR NOT EXISTS (
                SELECT 1 FROM sticker_membership m JOIN sticker_pack p ON p.id = m.pack_id
                WHERE m.hash = s.hash AND p.locked = 1))
        ORDER BY s.last_used_at DESC LIMIT :limit
        """,
    )
    fun favorites(unlocked: Boolean, limit: Int): List<StickerRow>

    /** Whether a sticker sits in any locked pack (then it is shown only after authentication). */
    @Query(
        """
        SELECT EXISTS (SELECT 1 FROM sticker_membership m JOIN sticker_pack p ON p.id = m.pack_id
            WHERE m.hash = :hash AND p.locked = 1)
        """,
    )
    fun inLockedPack(hash: ByteArray): Boolean

    // ---- Tags -------------------------------------------------------------------------------------------------------

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insertTags(tags: List<StickerTagEntity>)

    @Query("SELECT tag FROM sticker_tag WHERE hash = :hash ORDER BY tag")
    fun tags(hash: ByteArray): List<String>

    @Query("DELETE FROM sticker_tag WHERE hash = :hash")
    fun clearTags(hash: ByteArray)

    /**
     * Stickers with a tag starting with [prefix] (the range [prefix, [upper]) on the tag primary key): O(log n +
     * matches). Locked packs only once [unlocked].
     */
    @Query(
        """
        SELECT DISTINCT s.hash, s.animated, s.width, s.height, s.sensitive, s.favorite,
            s.vault_file_name IS NOT NULL AS has_file
        FROM sticker_tag t JOIN sticker s ON s.hash = t.hash
        WHERE t.tag >= :prefix AND t.tag < :upper AND s.vault_file_name IS NOT NULL
            AND (:unlocked OR NOT EXISTS (
                SELECT 1 FROM sticker_membership m JOIN sticker_pack p ON p.id = m.pack_id
                WHERE m.hash = s.hash AND p.locked = 1))
        LIMIT :limit
        """,
    )
    fun search(prefix: String, upper: String, unlocked: Boolean, limit: Int): List<StickerRow>

    // ---- Packs ------------------------------------------------------------------------------------------------------

    @Insert(onConflict = OnConflictStrategy.ABORT)
    fun insertPack(pack: StickerPackEntity)

    @Query("SELECT * FROM sticker_pack WHERE id = :id")
    fun pack(id: String): StickerPackEntity?

    /** Packs in their order with count and animated count; locked packs only once [unlocked]. O(packs + members). */
    @Query(
        """
        SELECT p.id, p.name, p.cover_hash, p.origin, p.locked, p.position,
            (SELECT COUNT(*) FROM sticker_membership m WHERE m.pack_id = p.id) AS count,
            (SELECT COUNT(*) FROM sticker_membership m JOIN sticker s ON s.hash = m.hash
                WHERE m.pack_id = p.id AND s.animated = 1) AS animated_count,
            (SELECT c.sensitive FROM sticker c WHERE c.hash = p.cover_hash) AS cover_sensitive
        FROM sticker_pack p
        WHERE :unlocked OR p.locked = 0
        ORDER BY p.position, p.id
        """,
    )
    fun packs(unlocked: Boolean): List<PackRow>

    @Query("SELECT COUNT(*) FROM sticker_pack")
    fun packCount(): Int

    @Query("SELECT position FROM sticker_pack ORDER BY position DESC LIMIT 1")
    fun lastPackPosition(): String?

    @Query("UPDATE sticker_pack SET name = :name, updated_at = :at WHERE id = :id")
    fun renamePack(id: String, name: String, at: Long): Int

    @Query("UPDATE sticker_pack SET cover_hash = :hash, updated_at = :at WHERE id = :id")
    fun setCover(id: String, hash: ByteArray?, at: Long): Int

    @Query("UPDATE sticker_pack SET locked = :locked, updated_at = :at WHERE id = :id")
    fun setLocked(id: String, locked: Boolean, at: Long): Int

    @Query("UPDATE sticker_pack SET position = :position, updated_at = :at WHERE id = :id")
    fun movePack(id: String, position: String, at: Long): Int

    @Query("DELETE FROM sticker_pack WHERE id = :id")
    fun deletePack(id: String): Int

    // ---- Membership -------------------------------------------------------------------------------------------------

    /** -1 when the sticker is already in the pack (duplicate detection, STICKERS.md section 8 test 4). */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insertMembership(membership: StickerMembershipEntity): Long

    @Query("DELETE FROM sticker_membership WHERE pack_id = :packId AND hash = :hash")
    fun deleteMembership(packId: String, hash: ByteArray): Int

    @Query("UPDATE sticker_membership SET position = :position WHERE pack_id = :packId AND hash = :hash")
    fun moveMembership(packId: String, hash: ByteArray, position: String): Int

    @Query("SELECT COUNT(*) FROM sticker_membership WHERE pack_id = :packId")
    fun memberCount(packId: String): Int

    @Query("SELECT position FROM sticker_membership WHERE pack_id = :packId ORDER BY position DESC LIMIT 1")
    fun lastMemberPosition(packId: String): String?

    @Query("SELECT pack_id FROM sticker_membership WHERE hash = :hash")
    fun packsOf(hash: ByteArray): List<String>

    /** A pack's stickers in order (index_sticker_membership_order); at most a pack's limit of rows. */
    @Query(
        """
        SELECT s.hash, s.animated, s.width, s.height, s.sensitive, s.favorite,
            s.vault_file_name IS NOT NULL AS has_file
        FROM sticker_membership m JOIN sticker s ON s.hash = m.hash
        WHERE m.pack_id = :packId
        ORDER BY m.position, m.hash LIMIT :limit
        """,
    )
    fun members(packId: String, limit: Int): List<StickerRow>

    @Query("SELECT * FROM sticker_membership WHERE pack_id = :packId ORDER BY position, hash LIMIT :limit")
    fun memberships(packId: String, limit: Int): List<StickerMembershipEntity>

    // ---- Reference counting -----------------------------------------------------------------------------------------

    /**
     * Stickers nothing refers to any more: in no pack, not a favourite, and in no chat message (the attachment rows of
     * kind Sticker name it by content hash, index_attachment_content_hash). A sticker made on this phone after
     * [madeBefore] is spared: it may be on its way to a pack or a message (security review M6A L1). At most [limit]
     * per call. A scan of the sticker table: run only for library-wide cleanup, not per message.
     */
    @Query(
        """
        SELECT s.hash, s.vault_file_name FROM sticker s
        WHERE s.favorite = 0 AND (s.source = 'Received' OR s.created_at < :madeBefore)
            AND NOT EXISTS (SELECT 1 FROM sticker_membership m WHERE m.hash = s.hash)
            AND NOT EXISTS (SELECT 1 FROM attachment a WHERE a.content_hash = s.hash AND a.kind = 'Sticker')
        LIMIT :limit
        """,
    )
    fun unreferenced(madeBefore: Long, limit: Int): List<StickerFile>

    /** [unreferenced] for the given hashes only: O(k log n) through the primary key and the hash indexes. */
    @Query(
        """
        SELECT s.hash, s.vault_file_name FROM sticker s
        WHERE s.hash IN (:hashes) AND s.favorite = 0 AND (s.source = 'Received' OR s.created_at < :madeBefore)
            AND NOT EXISTS (SELECT 1 FROM sticker_membership m WHERE m.hash = s.hash)
            AND NOT EXISTS (SELECT 1 FROM attachment a WHERE a.content_hash = s.hash AND a.kind = 'Sticker')
        """,
    )
    fun unreferencedAmong(hashes: List<ByteArray>, madeBefore: Long): List<StickerFile>

    /** Rows whose vault file the startup sweep found missing: they become "not held" again. */
    @Query(
        """
        UPDATE sticker SET file_id = NULL, vault_file_name = NULL, wrapped_file_key = NULL
        WHERE vault_file_name IN (:names)
        """,
    )
    fun forgetFiles(names: List<String>): Int

    /** Every sticker file name, for the startup sweep (shreds vault files no row names). */
    @Query("SELECT vault_file_name FROM sticker WHERE vault_file_name IS NOT NULL")
    fun allVaultFileNames(): List<String>
}
