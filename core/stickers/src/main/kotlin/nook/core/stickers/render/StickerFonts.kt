package nook.core.stickers.render

import android.content.Context
import android.content.res.Resources
import android.graphics.Typeface
import androidx.core.content.res.ResourcesCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import nook.core.assets.R
import nook.core.stickers.edit.TextFont
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The bundled faces for text on stickers (COUPLE_UI_AND_ASSETS.md section 3.6): never a downloadable font, never a
 * network request. Loaded once each; a missing face falls back to the platform's family of the same kind.
 */
@Singleton
class StickerFonts @Inject constructor(@ApplicationContext private val context: Context) {
    private val loaded = ConcurrentHashMap<TextFont, Typeface>()

    fun typeface(font: TextFont): Typeface = loaded.getOrPut(font) { load(font) }

    private fun load(font: TextFont): Typeface {
        val (id, fallback) = when (font) {
            TextFont.Sans -> R.font.nook_sans_semibold to Typeface.SANS_SERIF
            TextFont.Serif -> R.font.nook_serif_semibold to Typeface.SERIF
            TextFont.Hand -> R.font.nook_hand_medium to Typeface.SANS_SERIF
        }
        return try {
            ResourcesCompat.getFont(context, id) ?: fallback
        } catch (_: Resources.NotFoundException) {
            fallback
        }
    }
}
