package nook.core.storage.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/** Where a sticker came from (DATA_MODEL.md, Sticker). */
enum class StickerSource { Image, Gif, Video, Text, Drawing, Received, BuiltIn }

/** Pack kinds by origin (STICKERS.md section 1.4). Shared is the collaborative "Ours" pack (P1). */
enum class PackOrigin { Mine, FromPartner, Shared, BuiltIn }

/**
 * One sticker this phone holds or is fetching (DATA_MODEL.md, Sticker; ADR-070). Its identity is the SHA-256 of its
 * canonical bytes, so one file serves every pack, favourite and chat message that shows it. The file lives only in
 * the vault under its own key, bound to [fileId] (STICKERS.md section 5 rule 1); [vaultFileName] is null while the
 * bytes are still on their way from the partner. Deleting the row crypto-shreds the file.
 */
@Entity(
    tableName = "sticker",
    indices = [
        Index(value = ["vault_file_name"], name = "index_sticker_vault_file", unique = true),
        // Recents (most recent first) and favourites rows of the tray, without a scan.
        Index(value = ["last_used_at"], name = "index_sticker_recent"),
        Index(value = ["favorite", "last_used_at"], name = "index_sticker_favorite"),
    ],
)
data class StickerEntity(
    @PrimaryKey val hash: ByteArray,
    /** The identifier the vault file's encryption is bound to (the creating attachment's id, or a fresh one). */
    @ColumnInfo(name = "file_id") val fileId: String?,
    @ColumnInfo(name = "vault_file_name") val vaultFileName: String?,
    /** Per-file key sealed under the vault key; null with no file yet. */
    @ColumnInfo(name = "wrapped_file_key") val wrappedFileKey: ByteArray?,
    val animated: Boolean,
    val width: Int,
    val height: Int,
    val frames: Int,
    @ColumnInfo(name = "duration_ms") val durationMs: Int,
    @ColumnInfo(name = "byte_size") val byteSize: Int,
    /** STICKERS.md section 5 rule 2: blurred in lists, never in recents or notifications. */
    val sensitive: Boolean,
    val source: StickerSource,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "use_count") val useCount: Int = 0,
    @ColumnInfo(name = "last_used_at") val lastUsedAt: Long? = null,
    val favorite: Boolean = false,
    /** The cover frame, small, for lists; only inside the encrypted database (STICKERS.md section 5 rule 7). */
    val thumbnail: ByteArray? = null,
) {
    override fun equals(other: Any?): Boolean = other is StickerEntity && other.hash.contentEquals(hash)
    override fun hashCode(): Int = hash.contentHashCode()
    override fun toString(): String = "StickerEntity(animated=$animated, sensitive=$sensitive)"
}

/** A sticker pack (DATA_MODEL.md, StickerPack). Its kind (static, animated, mixed) is derived from its members. */
@Entity(
    tableName = "sticker_pack",
    indices = [Index(value = ["position"], name = "index_sticker_pack_position")],
)
data class StickerPackEntity(
    @PrimaryKey val id: String,
    val name: String,
    @ColumnInfo(name = "cover_hash") val coverHash: ByteArray?,
    val origin: PackOrigin,
    /** Hidden from the tray, search and recents until the person authenticates (STICKERS.md section 5 rule 3). */
    val locked: Boolean,
    /** Fractional position key (PROTOCOL.md section 12.1): moving a pack rewrites one row. */
    val position: String,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
    /** The shared collection of a collaborative pack (P1); null otherwise. */
    @ColumnInfo(name = "collection_id") val collectionId: String? = null,
) {
    override fun equals(other: Any?): Boolean = other is StickerPackEntity && other.id == id
    override fun hashCode(): Int = id.hashCode()
    override fun toString(): String = "StickerPackEntity($origin, locked=$locked)"
}

/**
 * A sticker in a pack (DATA_MODEL.md, StickerMembership): unique on (pack, sticker), ordered by a fractional key.
 * Removing the pack or the sticker removes the membership.
 */
@Entity(
    tableName = "sticker_membership",
    primaryKeys = ["pack_id", "hash"],
    foreignKeys = [
        ForeignKey(
            entity = StickerPackEntity::class,
            parentColumns = ["id"],
            childColumns = ["pack_id"],
            onDelete = ForeignKey.CASCADE,
        ),
        ForeignKey(
            entity = StickerEntity::class,
            parentColumns = ["hash"],
            childColumns = ["hash"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        // A pack opens in its order: O(log n + pack size).
        Index(value = ["pack_id", "position"], name = "index_sticker_membership_order"),
        // Reference counting and the locked-pack check by sticker.
        Index(value = ["hash"], name = "index_sticker_membership_hash"),
    ],
)
data class StickerMembershipEntity(
    @ColumnInfo(name = "pack_id") val packId: String,
    val hash: ByteArray,
    val position: String,
    @ColumnInfo(name = "added_at") val addedAt: Long,
) {
    override fun equals(other: Any?): Boolean =
        other is StickerMembershipEntity && other.packId == packId && other.hash.contentEquals(hash)

    override fun hashCode(): Int = 31 * packId.hashCode() + hash.contentHashCode()
    override fun toString(): String = "StickerMembershipEntity"
}

/** One search tag of a sticker (up to three each); the primary key is the prefix index of tag search. */
@Entity(
    tableName = "sticker_tag",
    primaryKeys = ["tag", "hash"],
    foreignKeys = [
        ForeignKey(
            entity = StickerEntity::class,
            parentColumns = ["hash"],
            childColumns = ["hash"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index(value = ["hash"], name = "index_sticker_tag_hash")],
)
data class StickerTagEntity(val tag: String, val hash: ByteArray) {
    override fun equals(other: Any?): Boolean =
        other is StickerTagEntity && other.tag == tag && other.hash.contentEquals(hash)

    override fun hashCode(): Int = 31 * tag.hashCode() + hash.contentHashCode()
    override fun toString(): String = "StickerTagEntity"
}

/** A sticker as lists show it: no key and no thumbnail (they load per visible item). */
data class StickerRow(
    val hash: ByteArray,
    val animated: Boolean,
    val width: Int,
    val height: Int,
    val sensitive: Boolean,
    val favorite: Boolean,
    @ColumnInfo(name = "has_file") val hasFile: Boolean,
) {
    override fun equals(other: Any?): Boolean = other is StickerRow && other.hash.contentEquals(hash)
    override fun hashCode(): Int = hash.contentHashCode()
    override fun toString(): String = "StickerRow(animated=$animated)"
}

/** A pack with its derived count and kind, for the tray tabs and the pack manager. */
data class PackRow(
    val id: String,
    val name: String,
    @ColumnInfo(name = "cover_hash") val coverHash: ByteArray?,
    val origin: PackOrigin,
    val locked: Boolean,
    val position: String,
    val count: Int,
    @ColumnInfo(name = "animated_count") val animatedCount: Int,
    /** The cover sticker is sensitive: it is shown as a card, never as the picture (security review M6A L3). */
    @ColumnInfo(name = "cover_sensitive") val coverSensitive: Boolean? = null,
) {
    override fun equals(other: Any?): Boolean = other is PackRow && other.id == id
    override fun hashCode(): Int = id.hashCode()
    override fun toString(): String = "PackRow($origin, count=$count)"
}

/** A file to shred after the row that named it is gone. */
data class StickerFile(
    val hash: ByteArray,
    @ColumnInfo(name = "vault_file_name") val vaultFileName: String?,
) {
    override fun equals(other: Any?): Boolean = other is StickerFile && other.hash.contentEquals(hash)
    override fun hashCode(): Int = hash.contentHashCode()
    override fun toString(): String = "StickerFile"
}
