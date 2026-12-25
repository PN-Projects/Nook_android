package nook.feature.play.games

import android.content.Context
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import nook.core.games.DeckFormat
import nook.core.games.RatherDeck
import java.io.IOException

/** The bundled "Would you rather" deck; null when it cannot be read or does not validate (fail closed). */
fun interface RatherDeckSource {
    suspend fun deck(): RatherDeck?
}

/**
 * The deck from the app's assets (core:assets, licensed in assets/LICENSES.tsv), read once and kept. The read is
 * bounded: a file over [DeckFormat.MAX_CHARS] bytes is refused, never loaded whole. A failed read is retried at the
 * next call.
 */
class AssetRatherDeckSource(private val context: Context, private val io: CoroutineDispatcher) : RatherDeckSource {
    private val lock = Mutex()
    private var cached: RatherDeck? = null

    override suspend fun deck(): RatherDeck? = lock.withLock {
        cached ?: withContext(io) { read() }?.also { cached = it }
    }

    private fun read(): RatherDeck? = try {
        context.applicationContext.assets.open(RatherDeck.ASSET).use { input ->
            // Bounded read (API 26 has no readNBytes): one byte past the limit means the file is too large.
            val buffer = ByteArray(MAX_BYTES + 1)
            var filled = 0
            while (filled < buffer.size) {
                val read = input.read(buffer, filled, buffer.size - filled)
                if (read < 0) break
                filled += read
            }
            if (filled > MAX_BYTES) null else RatherDeck.from(String(buffer, 0, filled, Charsets.UTF_8))
        }
    } catch (_: IOException) {
        null
    }

    private companion object {
        const val MAX_BYTES = DeckFormat.MAX_CHARS
    }
}
