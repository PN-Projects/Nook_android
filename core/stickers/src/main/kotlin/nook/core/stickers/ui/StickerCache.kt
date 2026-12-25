package nook.core.stickers.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.util.LruCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nook.core.common.error.ErrorCode
import nook.core.common.platform.DispatcherProvider
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.stickers.StickerHash
import nook.core.stickers.StickerLibrary
import nook.core.storage.StorageSession
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Decrypted stickers in bounded memory only (STICKERS.md section 6, INTIMATE_MEDIA_PROTECTION.md): canonical bytes
 * up to [MAX_BYTES] and decoded stills up to [MAX_BITMAP_BYTES], each evicting the least recently used. Nothing is
 * ever written to a disk cache. Both caches empty the moment storage locks, and on [clear].
 *
 * Animated stickers are decoded from the cached bytes each time they are shown (the platform decoder streams frames
 * from them), so no frame is cached at all.
 */
@Singleton
class StickerCache @Inject constructor(
    private val library: StickerLibrary,
    private val session: StorageSession,
    private val dispatchers: DispatcherProvider,
) {
    private val bytes = object : LruCache<String, ByteArray>(MAX_BYTES) {
        override fun sizeOf(key: String, value: ByteArray): Int = value.size
    }
    private val bitmaps = object : LruCache<String, Bitmap>(MAX_BITMAP_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount
    }

    init {
        // Empty the moment storage locks, not at the next draw (security review M6A H3): nothing decrypted stays in
        // the heap of a locked app longer than it takes to collect this flow.
        CoroutineScope(SupervisorJob() + dispatchers.default).launch {
            // contentShown, not isUnlocked (ADR-084): cleared the moment the screen locks, even over a delivery hold.
            session.contentShown.collect { shown -> if (!shown) clear(wipe = true) }
        }
    }

    /** The tray budget and the chat budget of simultaneously animated stickers (STICKERS.md section 6). */
    val trayBudget = AnimationBudget(TRAY_ANIMATIONS)
    val chatBudget = AnimationBudget(CHAT_ANIMATIONS)

    /** Drawable for [hash] at about [sidePx] pixels: animated where the platform can play it (Android 9 and later). */
    suspend fun drawable(hash: StickerHash, sidePx: Int, animated: Boolean): Outcome<Drawable> {
        if (!session.contentShown.value) {
            clear()
            return failure(ErrorCode.STORAGE_LOCKED)
        }
        val key = "${hash.hex}:$sidePx"
        if (!animated) bitmaps.get(key)?.let { return Outcome.Success(unscaled(it)) }
        val data = when (val read = canonical(hash)) {
            is Outcome.Failure -> return read
            is Outcome.Success -> read.value
        }
        return withContext(dispatchers.default) {
            try {
                val drawable = decode(data, sidePx, animated)
                if (drawable is BitmapDrawable) bitmaps.put(key, drawable.bitmap)
                Outcome.Success(drawable)
            } catch (error: IOException) {
                failure(ErrorCode.MEDIA_DECODER_FAILURE, cause = error)
            } catch (error: IllegalArgumentException) {
                failure(ErrorCode.MEDIA_DECODER_FAILURE, cause = error)
            }
        }
    }

    /**
     * Everything decrypted goes (on lock, and when the app leaves the foreground with a locked pack open). With
     * [wipe] (storage locked: nothing may be shown any more) the canonical bytes are overwritten first. Without it they
     * are only dropped, because an animation still on screen streams its frames from them. Decoded bitmaps are only
     * dropped: one may still be drawn behind the lock cover, and a recycled bitmap would crash that draw.
     */
    fun clear(wipe: Boolean = false) {
        if (wipe) bytes.snapshot().values.forEach { it.fill(0) }
        bytes.evictAll()
        bitmaps.evictAll()
    }

    private suspend fun canonical(hash: StickerHash): Outcome<ByteArray> {
        bytes.get(hash.hex)?.let { return Outcome.Success(it) }
        return library.bytes(hash).also { if (it is Outcome.Success) bytes.put(hash.hex, it.value) }
    }

    private fun decode(data: ByteArray, sidePx: Int, animated: Boolean): Drawable {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val source = ImageDecoder.createSource(ByteBuffer.wrap(data))
            val drawable = ImageDecoder.decodeDrawable(source) { decoder, info, _ ->
                val scale = sidePx.toFloat() / maxOf(info.size.width, info.size.height)
                if (scale < 1f) {
                    decoder.setTargetSize(
                        (info.size.width * scale).toInt().coerceAtLeast(1),
                        (info.size.height * scale).toInt().coerceAtLeast(1),
                    )
                }
            }
            if (drawable is AnimatedImageDrawable && !animated) drawable.stop()
            return drawable
        }
        // Android 8: the first frame only (ADR-070, ADR-013).
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample(data, sidePx)
        }
        val bitmap = BitmapFactory.decodeByteArray(data, 0, data.size, options)
            ?: throw IOException("sticker did not decode")
        return unscaled(bitmap)
    }

    private fun sample(data: ByteArray, sidePx: Int): Int {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= sidePx) sample *= 2
        return sample
    }

    // A drawable sized by its view, not by a screen density: there are no Resources in this singleton on purpose.
    @android.annotation.SuppressLint("UseKtx")
    private fun unscaled(bitmap: Bitmap): BitmapDrawable = BitmapDrawable(null, bitmap)

    private companion object {
        const val MAX_BYTES = 12 * 1024 * 1024
        const val MAX_BITMAP_BYTES = 24 * 1024 * 1024
        const val TRAY_ANIMATIONS = 12
        const val CHAT_ANIMATIONS = 6
    }
}

/**
 * A global limit on stickers animating at once: a sticker plays only while it holds a slot, and shows its still
 * frame otherwise. O(1) per acquire and release.
 */
class AnimationBudget(val limit: Int) {
    private val used = AtomicInteger(0)

    fun tryAcquire(): Boolean {
        while (true) {
            val now = used.get()
            if (now >= limit) return false
            if (used.compareAndSet(now, now + 1)) return true
        }
    }

    fun release() {
        used.updateAndGet { (it - 1).coerceAtLeast(0) }
    }
}
