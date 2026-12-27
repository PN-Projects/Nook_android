package nook.feature.intimacy.gallery

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.media.strip.MetadataStripper
import nook.core.media.strip.StripFormat
import nook.feature.intimacy.wire.GalleryWire
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/**
 * The last metadata pass before a photo enters the Just us gallery, on this phone's own photos and on every photo the
 * partner's phone sends (ADR-121 item 2, FR-MEDIA-2). Photos taken or chosen here are already re-encoded from their
 * pixels, which writes no metadata at all; this pass removes any EXIF, XMP, ICC, comment or other application segment
 * that is still there (core:media's JPEG stripper, which keeps the encoded pixels), so a modified partner build cannot
 * put a location into this phone's gallery either. Only JPEG is accepted, and only one whose frame header declares at
 * most [PhotoPrep.MAX_SIDE] pixels a side ([JpegSize]): a small file that declares a huge picture would otherwise make
 * every decoder allocate far more than the file's size (MEDIA_SIZE_LIMIT_EXCEEDED). In memory only, bounded by
 * [GalleryWire.MAX_PHOTO_BYTES]; O(n).
 */
internal object PhotoClean {
    fun clean(photo: ByteArray): Outcome<ByteArray> {
        if (photo.isEmpty() || photo.size > GalleryWire.MAX_PHOTO_BYTES) {
            return failure(ErrorCode.MEDIA_SIZE_LIMIT_EXCEEDED)
        }
        val head = photo.copyOf(minOf(photo.size, MetadataStripper.HEAD_SIZE))
        if (MetadataStripper.detect(head) != StripFormat.Jpeg) return failure(ErrorCode.MEDIA_UNSUPPORTED_FORMAT)
        val out = ByteArrayOutputStream(photo.size)
        val stripped = MetadataStripper.strip(
            StripFormat.Jpeg,
            ByteArrayInputStream(photo),
            out,
            maxBytes = GalleryWire.MAX_PHOTO_BYTES.toLong(),
            maxBuffered = GalleryWire.MAX_PHOTO_BYTES.toLong(),
        )
        return when (stripped) {
            is Outcome.Failure -> stripped
            is Outcome.Success -> {
                val bytes = out.toByteArray()
                val size = JpegSize.of(bytes)
                when {
                    size == null -> failure(ErrorCode.MEDIA_UNSUPPORTED_FORMAT).also { bytes.fill(0) }
                    size.longer > PhotoPrep.MAX_SIDE ->
                        failure(ErrorCode.MEDIA_SIZE_LIMIT_EXCEEDED).also { bytes.fill(0) }
                    else -> Outcome.Success(bytes)
                }
            }
        }
    }
}
