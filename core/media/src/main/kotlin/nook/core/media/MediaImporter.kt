package nook.core.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.graphics.scale
import androidx.exifinterface.media.ExifInterface
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.withContext
import nook.core.common.error.ErrorCode
import nook.core.common.platform.DispatcherProvider
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.common.result.map
import nook.core.media.strip.MetadataStripper
import nook.core.media.strip.StripFormat
import nook.core.protocol.chat.AttachmentKind
import nook.core.protocol.chat.ChatCodec
import nook.core.storage.StorageSession
import nook.core.storage.UnlockedStorage
import nook.core.storage.vault.AttachmentVault
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import javax.inject.Inject
import javax.inject.Singleton

/**
 * A file the import pipeline wrote into the vault, metadata stripped, ready to offer (ADR-068). [cleaned] is false
 * only for a document sent as a file, whose contents Nook cannot clean (the send screen says so).
 */
// One value per field of the offer.
@Suppress("LongParameterList")
class ImportedMedia(
    val attachmentId: String,
    val kind: AttachmentKind,
    val file: AttachmentVault.StoredFile,
    val mediaType: String,
    val width: Int,
    val height: Int,
    val durationMillis: Long,
    thumbnail: ByteArray,
    val displayName: String,
    val cleaned: Boolean,
) {
    val thumbnail: ByteArray = thumbnail.copyOf()

    override fun toString(): String = "ImportedMedia($kind, size=${file.byteSize})"
}

/**
 * Brings media into the vault (FR-MEDIA-1, FR-MEDIA-2, INTIMATE_MEDIA_PROTECTION.md section 3):
 *
 * - **Photos and videos from the system photo picker** are read from the provider and written through the metadata
 *   stripper straight into the vault's encrypting stream: no plaintext copy, no temporary file.
 * - **A photo taken in the app** never leaves memory before it is sealed.
 * - **Recordings** (video, voice notes) are recorded into the private no-backup temporary directory, stripped into
 *   the vault and shredded at once; a leftover is shredded on the next start (FR-MEDIA-18).
 * - **Re-encoded, never sent as is:** HEIF and AVIF images, images the stripper does not know, and photos whose
 *   orientation lives only in Exif (stripping it would turn them) are decoded, turned upright, scaled to at most
 *   [MAX_IMAGE_SIDE] and re-encoded as JPEG.
 * - **File names** are kept for documents only: a photo's name often carries the time it was taken.
 *
 * Every step is bounded: the stripper holds at most one structure in memory, re-encoding at most one image of
 * [MAX_IMAGE_SIDE]. Failures are typed (MEDIA_UNSUPPORTED_FORMAT, MEDIA_SIZE_LIMIT_EXCEEDED, STORAGE_LOCKED...).
 */
@Singleton
class MediaImporter @Inject constructor(
    @ApplicationContext private val context: Context,
    private val session: StorageSession,
    private val dispatchers: DispatcherProvider,
    private val random: SecureRandomSource,
) {
    /** A picked item: [asFile] sends it as a document even when it is media. */
    suspend fun fromUri(uri: Uri, asFile: Boolean = false): Outcome<ImportedMedia> = withContext(dispatchers.io) {
        try {
            importUri(uri, asFile)
        } catch (io: IOException) {
            failure(ErrorCode.MEDIA_FILE_UNAVAILABLE, cause = io)
        } catch (denied: SecurityException) {
            failure(ErrorCode.MEDIA_FILE_UNAVAILABLE, cause = denied)
        }
    }

    /** A photo taken in the app: [jpeg] as the camera produced it, turned by [rotationDegrees]. */
    suspend fun fromCameraJpeg(jpeg: ByteArray, rotationDegrees: Int): Outcome<ImportedMedia> =
        withContext(dispatchers.io) { reencode({ ByteArrayInputStream(jpeg) }, rotationDegrees) }

    /**
     * A recording in the temporary directory ([newRecording]); it is shredded whatever happens. [kind] is Video or
     * VoiceNote.
     */
    suspend fun fromRecording(file: File, kind: AttachmentKind): Outcome<ImportedMedia> = withContext(dispatchers.io) {
        // Read now: a lock screen over a delivery hold leaves it to this import, which shreds it below.
        session.useTemporary(file, using = true)
        try {
            val head = FileInputStream(file).use { readHead(it) }
            if (MetadataStripper.detect(head) != StripFormat.IsoMedia) return@withContext failure(UNSUPPORTED)
            val stored = store(StripFormat.IsoMedia, file.length()) { FileInputStream(file) }
            stored.map { vaultFile ->
                val facts = retrieve({ it.setDataSource(file.path) }, wantFrame = kind == AttachmentKind.Video)
                ImportedMedia(
                    vaultFile.id, kind, vaultFile.file, if (kind == AttachmentKind.Video) VIDEO_MP4 else AUDIO_MP4,
                    facts.width, facts.height, facts.durationMillis, facts.thumbnail, "", cleaned = true,
                )
            }
        } catch (io: IOException) {
            failure(ErrorCode.MEDIA_FILE_UNAVAILABLE, cause = io)
        } finally {
            session.shredTemporaryFile(file)
            session.useTemporary(file, using = false)
        }
    }

    /** A new file for a recording, in the private no-backup temporary directory. */
    fun newRecording(suffix: String): Outcome<File> = session.newTemporaryFile(suffix)

    /** A recording that will not be offered (cancelled, empty): shredded now. */
    fun discardRecording(file: File): Boolean = session.shredTemporaryFile(file)

    /** The person did not send it after all: the vault file is shredded (it has no row, so no key survives). */
    suspend fun discard(media: ImportedMedia): Outcome<Unit> = flatten(
        session.withStorage { storage -> withContext(dispatchers.io) { storage.vault.shred(media.file.fileName) } },
    )

    private suspend fun importUri(uri: Uri, asFile: Boolean): Outcome<ImportedMedia> {
        val resolver = context.contentResolver
        val type = resolver.getType(uri)?.lowercase().orEmpty()
        val (name, size) = describe(uri)
        if (size != null && size > MAX_BYTES) return failure(ErrorCode.MEDIA_SIZE_LIMIT_EXCEEDED)
        val limit = size ?: MAX_BYTES
        val open = { resolver.openInputStream(uri) ?: throw IOException("no stream") }
        val format = open().use { MetadataStripper.detect(readHead(it)) }
        return when {
            asFile -> raw(open, type, name, limit)
            type in REENCODED_IMAGES || (type.startsWith("image/") && format == null) -> reencode(open, 0)
            format == StripFormat.IsoMedia && type.startsWith("video/") -> video(uri, open, limit, type)
            format == StripFormat.Jpeg && exifRotation(open) != 0 -> reencode(open, exifRotation(open))
            format != null && format != StripFormat.IsoMedia -> photo(open, format, limit)
            else -> raw(open, type, name, limit)
        }
    }

    private suspend fun photo(open: () -> InputStream, format: StripFormat, limit: Long): Outcome<ImportedMedia> =
        store(format, limit, open).map { stored ->
            val bounds = bounds(open)
            ImportedMedia(
                stored.id, AttachmentKind.Photo, stored.file, IMAGE_TYPES.getValue(format), bounds.first, bounds.second,
                0, decodeSampled(open, THUMBNAIL_SOURCE_SIDE)?.let(Thumbnails::tiny) ?: ByteArray(0), "",
                cleaned = true,
            )
        }

    private suspend fun video(
        uri: Uri,
        open: () -> InputStream,
        limit: Long,
        type: String,
    ): Outcome<ImportedMedia> = store(StripFormat.IsoMedia, limit, open).map { stored ->
        val facts = retrieve({ it.setDataSource(context, uri) }, wantFrame = true)
        ImportedMedia(
            stored.id, AttachmentKind.Video, stored.file, safeType(type) ?: VIDEO_MP4, facts.width, facts.height,
            facts.durationMillis, facts.thumbnail, "", cleaned = true,
        )
    }

    /** Decoded, turned upright, scaled down and re-encoded: nothing of the original container survives. */
    private suspend fun reencode(open: () -> InputStream, rotationDegrees: Int): Outcome<ImportedMedia> {
        val decoded = decodeSampled(open, MAX_IMAGE_SIDE) ?: return failure(UNSUPPORTED)
        val upright = rotate(decoded, rotationDegrees)
        val jpeg = ByteArrayOutputStream().use { out ->
            upright.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
            out.toByteArray()
        }
        val thumbnail = Thumbnails.tiny(upright) ?: ByteArray(0)
        val (width, height) = upright.width to upright.height
        upright.recycle()
        if (upright !== decoded) decoded.recycle()
        return try {
            store(StripFormat.Jpeg, jpeg.size.toLong()) { ByteArrayInputStream(jpeg) }.map { stored ->
                ImportedMedia(
                    stored.id, AttachmentKind.Photo, stored.file, IMAGE_JPEG, width, height, 0, thumbnail, "",
                    cleaned = true,
                )
            }
        } finally {
            jpeg.fill(0)
        }
    }

    /** A document, copied as it is: Nook cannot clean what is inside (the send screen says so). */
    private suspend fun raw(
        open: () -> InputStream,
        type: String,
        name: String,
        limit: Long,
    ): Outcome<ImportedMedia> {
        val id = newId()
        val stored = flatten(
            session.withStorage { storage ->
                withContext(dispatchers.io) { open().use { storage.vault.write(id, it, limit) } }
            },
        )
        return stored.map { file ->
            ImportedMedia(
                id, AttachmentKind.File, file, safeType(type) ?: OCTET_STREAM, 0, 0, 0, ByteArray(0), name,
                cleaned = false,
            )
        }
    }

    private class Stored(val id: String, val file: AttachmentVault.StoredFile)

    /** Strips [format] from the stream into the vault in one pass; a failed strip leaves nothing behind. */
    private suspend fun store(format: StripFormat, limit: Long, open: () -> InputStream): Outcome<Stored> {
        val id = newId()
        val written = flatten(
            session.withStorage { storage: UnlockedStorage ->
                withContext(dispatchers.io) {
                    storage.vault.writeWith(id, limit) { out ->
                        open().use { input -> MetadataStripper.strip(format, input, out, limit) }.map { }
                    }
                }
            },
        )
        return written.map { Stored(id, it) }
    }

    /** The provider's display name (documents only) and size, if it gives them. */
    private fun describe(uri: Uri): Pair<String, Long?> {
        val columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return context.contentResolver.query(uri, columns, null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) return@use "" to null
            val name = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let(cursor::getString)
            val size = cursor.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 && !cursor.isNull(it) }
                ?.let(cursor::getLong)
            safeName(name.orEmpty()) to size
        } ?: ("" to null)
    }

    private fun exifRotation(open: () -> InputStream): Int = try {
        when (open().use { ExifInterface(it) }.getAttributeInt(ExifInterface.TAG_ORIENTATION, 0)) {
            ExifInterface.ORIENTATION_ROTATE_90 -> QUARTER
            ExifInterface.ORIENTATION_ROTATE_180 -> HALF
            ExifInterface.ORIENTATION_ROTATE_270 -> THREE_QUARTERS
            else -> 0
        }
    } catch (_: IOException) {
        0
    }

    private fun bounds(open: () -> InputStream): Pair<Int, Int> {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        open().use { BitmapFactory.decodeStream(it, null, options) }
        return options.outWidth.coerceIn(0, U16_MAX) to options.outHeight.coerceIn(0, U16_MAX)
    }

    private class Facts(val width: Int, val height: Int, val durationMillis: Long, val thumbnail: ByteArray)

    /** MediaMetadataRetriever is AutoCloseable only from API 29: released by hand. */
    private fun retrieve(source: (MediaMetadataRetriever) -> Unit, wantFrame: Boolean): Facts {
        val retriever = MediaMetadataRetriever()
        return try {
            source(retriever)
            facts(retriever, wantFrame)
        } catch (_: RuntimeException) {
            // A file the platform cannot read still goes; it shows without size or preview.
            Facts(0, 0, 0, ByteArray(0))
        } finally {
            retriever.release()
        }
    }

    private fun facts(retriever: MediaMetadataRetriever, wantFrame: Boolean): Facts {
        fun number(key: Int) = retriever.extractMetadata(key)?.toLongOrNull() ?: 0L
        val rotation = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION).toInt()
        var width = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH).toInt()
        var height = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT).toInt()
        if (rotation == QUARTER || rotation == THREE_QUARTERS) width = height.also { height = width }
        val duration = number(MediaMetadataRetriever.METADATA_KEY_DURATION).coerceIn(0, ChatCodec.MAX_DURATION_MILLIS)
        val frame = if (wantFrame) {
            retriever.frameAtTime?.let { bitmap -> Thumbnails.tiny(bitmap).also { bitmap.recycle() } }
        } else {
            null
        }
        return Facts(width.coerceIn(0, U16_MAX), height.coerceIn(0, U16_MAX), duration, frame ?: ByteArray(0))
    }

    private fun newId(): String = random.nextBytes(
        ID_BYTES
    ).joinToString("") { "%02x".format(it.toInt() and BYTE_MASK) }

    private fun <T> flatten(outer: Outcome<Outcome<T>>): Outcome<T> = when (outer) {
        is Outcome.Failure -> outer
        is Outcome.Success -> outer.value
    }

    companion object {
        /** The longest side of a re-encoded photo. */
        const val MAX_IMAGE_SIDE = 4096
        const val MAX_BYTES = ChatCodec.MAX_ATTACHMENT_BYTES
        private const val THUMBNAIL_SOURCE_SIDE = 256
        private const val JPEG_QUALITY = 90
        private const val HEAD = 32
        private const val ID_BYTES = 16
        private const val BYTE_MASK = 0xFF
        private const val U16_MAX = 0xFFFF
        private const val QUARTER = 90
        private const val HALF = 180
        private const val THREE_QUARTERS = 270
        private const val FULL_TURN = 360
        private const val MIN_TYPE_LENGTH = 3
        private const val MAX_NAME_BYTES = 128
        private const val IMAGE_JPEG = "image/jpeg"
        private const val VIDEO_MP4 = "video/mp4"
        private const val AUDIO_MP4 = "audio/mp4"
        private const val OCTET_STREAM = "application/octet-stream"
        private val UNSUPPORTED = ErrorCode.MEDIA_UNSUPPORTED_FORMAT
        private val REENCODED_IMAGES = setOf("image/heic", "image/heif", "image/avif", "image/heic-sequence")
        private val IMAGE_TYPES = mapOf(
            StripFormat.Jpeg to IMAGE_JPEG,
            StripFormat.Png to "image/png",
            StripFormat.WebP to "image/webp",
            StripFormat.Gif to "image/gif",
        )

        /** The same rule the offer codec applies (PROTOCOL.md section 6.2). */
        private val MEDIA_TYPE = Regex("[a-z0-9.+-]+/[a-z0-9.+-]+")

        fun safeType(type: String): String? =
            type.takeIf { it.length in MIN_TYPE_LENGTH..ChatCodec.MAX_MEDIA_TYPE_BYTES && MEDIA_TYPE.matches(it) }

        /** No path separators or control characters, at most 128 UTF-8 bytes. */
        fun safeName(name: String): String {
            val clean = name.filter { it != '/' && it != '\\' && !it.isISOControl() }.trim()
            var out = clean
            while (out.toByteArray(Charsets.UTF_8).size > MAX_NAME_BYTES) out = out.dropLast(1)
            return out
        }

        private fun readHead(input: InputStream): ByteArray {
            val head = ByteArray(HEAD)
            var filled = 0
            while (filled < HEAD) {
                val n = input.read(head, filled, HEAD - filled)
                if (n < 0) break
                filled += n
            }
            return head.copyOf(filled)
        }

        /** Two passes: bounds, then a power-of-two sample that keeps the longer side at least [maxSide]. */
        internal fun decodeSampled(open: () -> InputStream, maxSide: Int): Bitmap? {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            open().use { BitmapFactory.decodeStream(it, null, bounds) }
            val longest = maxOf(bounds.outWidth, bounds.outHeight)
            if (longest <= 0) return null
            var sample = 1
            while (longest / (sample * 2) >= maxSide) sample *= 2
            val decoded = open().use {
                BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
            }
                ?: return null
            val scale = maxSide.toFloat() / maxOf(decoded.width, decoded.height)
            if (scale >= 1f) return decoded
            return decoded.scale(
                (decoded.width * scale).toInt().coerceAtLeast(1),
                (decoded.height * scale).toInt().coerceAtLeast(1),
            ).also { if (it !== decoded) decoded.recycle() }
        }

        private fun rotate(bitmap: Bitmap, degrees: Int): Bitmap {
            if (degrees % FULL_TURN == 0) return bitmap
            val matrix = Matrix().apply { postRotate(degrees.toFloat()) }
            return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        }
    }
}

/** The tiny preview an offer carries (at most 4 KiB, PROTOCOL.md section 6.2): heavily blurred once shown large. */
object Thumbnails {
    const val SIDE = 32
    private val QUALITIES = intArrayOf(60, 40, 20)

    fun tiny(bitmap: Bitmap): ByteArray? {
        val scale = SIDE.toFloat() / maxOf(bitmap.width, bitmap.height, 1)
        val small = bitmap.scale(
            (bitmap.width * scale).toInt().coerceAtLeast(1),
            (bitmap.height * scale).toInt().coerceAtLeast(1),
        )
        try {
            for (quality in QUALITIES) {
                val bytes = ByteArrayOutputStream().use { out ->
                    small.compress(Bitmap.CompressFormat.JPEG, quality, out)
                    out.toByteArray()
                }
                if (bytes.size <= ChatCodec.MAX_THUMBNAIL_BYTES) return bytes
            }
            return null
        } finally {
            if (small !== bitmap) small.recycle()
        }
    }
}
