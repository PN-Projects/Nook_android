package nook.feature.play.games

import android.content.Context
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import nook.core.games.DeckFormat
import nook.core.games.KnowMe
import nook.core.games.OptionDeck
import nook.core.games.RatherDeck
import nook.core.games.Wavelength
import java.io.IOException

/** The bundled "Would you rather" deck; null when it cannot be read or does not validate (fail closed). */
fun interface RatherDeckSource {
    suspend fun deck(): RatherDeck?
}

/**
 * The deck from the app's assets (core:assets, licensed in assets/LICENSES.tsv), read once and kept. The read is
 * bounded ([readBoundedAsset]): a file over [DeckFormat.MAX_CHARS] bytes is refused, never loaded whole. A failed read
 * is retried at the next call.
 */
class AssetRatherDeckSource(private val context: Context, private val io: CoroutineDispatcher) : RatherDeckSource {
    private val lock = Mutex()
    private var cached: RatherDeck? = null

    override suspend fun deck(): RatherDeck? = lock.withLock {
        cached ?: withContext(io) { read() }?.also { cached = it }
    }

    private fun read(): RatherDeck? = readBoundedAsset(context, RatherDeck.ASSET)?.let(RatherDeck::from)
}

/** The ADR-120 decks by game kind ([KnowMe], [Wavelength]); null when unknown, unreadable or invalid (fail closed). */
fun interface OptionDeckSource {
    suspend fun deck(kind: Int): OptionDeck?
}

/** The ADR-120 decks as loaded for one board: either may be missing (another edition shows neutral labels). */
class OptionDecks(val knowMe: OptionDeck?, val wavelength: OptionDeck?) {
    /** The deck of [kind], or null. */
    operator fun get(kind: Int): OptionDeck? = when (kind) {
        KnowMe.kind -> knowMe
        Wavelength.kind -> wavelength
        else -> null
    }

    override fun toString(): String = "OptionDecks(redacted)"

    companion object {
        val NONE = OptionDecks(null, null)

        suspend fun of(source: OptionDeckSource): OptionDecks =
            OptionDecks(source.deck(KnowMe.kind), source.deck(Wavelength.kind))
    }
}

/**
 * The ADR-120 decks from the app's assets (core:assets, licensed in assets/LICENSES.tsv), each read once and kept,
 * with the same bounded read as the "Would you rather" deck. A failed read is retried at the next call.
 */
class AssetOptionDeckSource(private val context: Context, private val io: CoroutineDispatcher) : OptionDeckSource {
    private val lock = Mutex()
    private val cached = HashMap<Int, OptionDeck>(2)

    override suspend fun deck(kind: Int): OptionDeck? {
        val asset = when (kind) {
            KnowMe.kind -> OptionDeck.KNOW_ME
            Wavelength.kind -> OptionDeck.WAVELENGTH
            else -> return null
        }
        return lock.withLock {
            cached[kind] ?: withContext(io) { readBoundedAsset(context, asset)?.let(OptionDeck::from) }
                ?.also { cached[kind] = it }
        }
    }
}

/**
 * The UTF-8 text of [asset], or null when it cannot be read or is over [DeckFormat.MAX_CHARS] bytes (never loaded
 * whole: one byte past the limit means too large). API 26 has no readNBytes. O(n) in the file size.
 */
private fun readBoundedAsset(context: Context, asset: String): String? = try {
    context.applicationContext.assets.open(asset).use { input ->
        val buffer = ByteArray(DeckFormat.MAX_CHARS + 1)
        var filled = 0
        while (filled < buffer.size) {
            val read = input.read(buffer, filled, buffer.size - filled)
            if (read < 0) break
            filled += read
        }
        if (filled > DeckFormat.MAX_CHARS) null else String(buffer, 0, filled, Charsets.UTF_8)
    }
} catch (_: IOException) {
    null
}
