package nook.feature.play.daily

import android.content.Context
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import nook.core.common.result.Outcome
import nook.core.games.DeckFormat
import nook.core.games.PairSeed
import nook.core.storage.StorageSession
import java.io.IOException

/**
 * The bundled deck from the app's assets (core:assets, licensed in assets/LICENSES.tsv), read once and kept. The read
 * is bounded: a file over [DeckFormat.MAX_CHARS] characters' worth of bytes is refused, never loaded whole. A deck
 * that cannot be read or validated gives null and is retried at the next call.
 */
class AssetDeckSource(private val context: Context, private val io: CoroutineDispatcher) : DeckSource {
    private val lock = Mutex()
    private var cached: DailyDeck? = null

    override suspend fun deck(): DailyDeck? = lock.withLock {
        cached ?: withContext(io) { read() }?.also { cached = it }
    }

    private fun read(): DailyDeck? = try {
        context.applicationContext.assets.open(DailyDeck.ASSET).use { input ->
            // Bounded read (API 26 has no readNBytes): one byte past the limit means the file is too large.
            val buffer = ByteArray(MAX_BYTES + 1)
            var filled = 0
            while (filled < buffer.size) {
                val read = input.read(buffer, filled, buffer.size - filled)
                if (read < 0) break
                filled += read
            }
            if (filled > MAX_BYTES) null else DailyDeck.from(String(buffer, 0, filled, Charsets.UTF_8))
        }
    } catch (_: IOException) {
        null
    }

    private companion object {
        const val MAX_BYTES = DeckFormat.MAX_CHARS
    }
}

/**
 * The pairing seed from the two identity signing public keys in the encrypted database ([PairSeed]). Two primary-key
 * reads; null while locked or unpaired.
 */
class StoredPairingSeed(private val session: StorageSession) : PairingSeedSource {
    override suspend fun seed(): ByteArray? {
        val outcome = session.withStorage { storage ->
            val identities = storage.database.identityDao()
            val mine = identities.localIdentity()
            val partner = identities.partner()
            if (mine == null || partner == null) null else PairSeed.of(mine.signingPublicKey, partner.signingPublicKey)
        }
        return (outcome as? Outcome.Success)?.value
    }
}
