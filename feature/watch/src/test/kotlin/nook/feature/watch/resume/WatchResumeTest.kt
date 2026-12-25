package nook.feature.watch.resume

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.crypto.DomainLabel
import nook.core.crypto.SecretBytes
import nook.core.crypto.keystore.KeyedHash
import nook.core.crypto.keystore.SoftwareKeyedHash
import nook.core.media.watch.WatchPhase
import nook.core.storage.db.SubtitleAssetEntity
import nook.core.storage.db.WatchDao
import nook.core.storage.db.WatchProgressEntity
import nook.core.testing.FakeClock
import nook.core.testing.TestDispatcherProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Resume where you left off (ADR-105): the offer rules, keyed names that never hold the film's identity, the bound of
 * 50 with the least recently watched leaving first, "Forget watch positions", and when the coordinator's keeper
 * writes.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WatchResumeTest {
    /** The DAO's own bounded save over a map that answers its queries as the SQL orders them. */
    private class MapDao : WatchDao {
        val rows = LinkedHashMap<String, WatchProgressEntity>()

        override suspend fun progress(fingerprint: String) = rows[fingerprint]

        override suspend fun saveProgress(progress: WatchProgressEntity) {
            rows[progress.fingerprint] = progress
        }

        override suspend fun progressCount() = rows.size

        override suspend fun deleteOldestProgress(count: Int) {
            rows.values.sortedWith(compareBy({ it.lastWatchedAt }, { it.fingerprint })).take(count).toList()
                .forEach { rows.remove(it.fingerprint) }
        }

        override suspend fun deleteProgress(fingerprint: String) {
            rows.remove(fingerprint)
        }

        override suspend fun clearProgress() = rows.clear()

        override suspend fun saveSubtitle(asset: SubtitleAssetEntity) = Unit

        override suspend fun subtitles(fingerprint: String) = emptyList<SubtitleAssetEntity>()
    }

    /** [ResumeRows] as StorageResumeRows maps it, over [MapDao]; [locked] answers like locked storage. */
    private class MapRows(val dao: MapDao = MapDao()) : ResumeRows {
        var locked = false

        override suspend fun read(key: String): Outcome<ResumeRow?> = guard {
            dao.progress(key)?.let { ResumeRow(it.fingerprint, it.lastPositionMs, it.lastWatchedAt) }
        }

        override suspend fun save(row: ResumeRow, cap: Int): Outcome<Unit> = guard {
            val entity = WatchProgressEntity(
                fingerprint = row.key,
                displayName = "",
                lastPositionMs = row.positionMillis,
                durationMs = StorageResumeRows.NO_DURATION,
                lastWatchedAt = row.watchedAtMillis,
                audioLanguage = null,
                subtitleLanguage = null,
            )
            dao.saveProgressBounded(entity, cap)
        }

        override suspend fun delete(key: String): Outcome<Unit> = guard { dao.deleteProgress(key) }

        override suspend fun clear(): Outcome<Unit> = guard { dao.clearProgress() }

        private inline fun <T> guard(block: () -> T): Outcome<T> =
            if (locked) failure(ErrorCode.STORAGE_LOCKED) else Outcome.Success(block())
    }

    /** A software key that, like the Keystore one, comes back fresh after [destroy]. */
    private class RenewableHash : KeyedHash {
        private var generation = 1
        private var current = SoftwareKeyedHash(SecretBytes.adopt(ByteArray(32) { 1 }))

        override fun tag(label: DomainLabel, message: ByteArray) = current.tag(label, message)

        override fun destroy(): Outcome<Unit> {
            current.destroy()
            generation++
            current = SoftwareKeyedHash(SecretBytes.adopt(ByteArray(32) { generation.toByte() }))
            return Outcome.Unit
        }
    }

    private val clock = FakeClock()
    private val rows = MapRows()

    private fun TestScope.store(hash: KeyedHash = RenewableHash()) =
        WatchResume(hash, rows, clock, TestDispatcherProvider(StandardTestDispatcher(testScheduler)))

    private fun film(n: Int) = FilmIdentity(1_000_000L + n, ByteArray(32) { (n % 251).toByte() })

    @Test
    fun `offer thresholds - not under a minute, not in the last three minutes, not without a duration`() {
        val hour = 3_600_000L
        assertFalse(ResumeRules.offerable(59_999, hour))
        assertTrue(ResumeRules.offerable(60_000, hour))
        assertTrue(ResumeRules.offerable(hour - 180_000, hour))
        assertFalse(ResumeRules.offerable(hour - 179_999, hour))
        assertFalse(ResumeRules.offerable(hour, hour))
        assertFalse(ResumeRules.offerable(120_000, 0))
        // A film shorter than four minutes is never offered.
        assertFalse(ResumeRules.offerable(60_000, 239_999))
        assertTrue(ResumeRules.offerable(60_000, 240_000))
    }

    @Test
    fun `a remembered position is offered for the same film only`() = runTest {
        val resume = store()
        assertTrue(resume.remember(film(1), 2_530_000, 7_200_000))
        assertEquals(2_530_000L, resume.offerFor(FilmIdentity(1_000_001L, ByteArray(32) { 1 })))
        assertNull(resume.offerFor(film(2)))
        // Same content fingerprint, different size: another film.
        assertNull(resume.offerFor(FilmIdentity(1_000_002L, ByteArray(32) { 1 })))
    }

    @Test
    fun `rows hold a keyed name and no film identity`() = runTest {
        val resume = store()
        val identity = film(7)
        resume.remember(identity, 600_000, 7_200_000)
        val row = rows.dao.rows.values.single()
        assertEquals("", row.displayName)
        assertTrue(row.fingerprint.matches(Regex("w1\\.[0-9a-f]{64}")))
        val fingerprintHex = ByteArray(32) { 7 }.joinToString("") { "%02x".format(it) }
        assertFalse(row.fingerprint.contains(fingerprintHex))
        // The key is the HMAC of the identity: another key names the same film differently.
        val other = WatchResume(
            SoftwareKeyedHash(SecretBytes.adopt(ByteArray(32) { 9 })),
            MapRows(),
            clock,
            TestDispatcherProvider(StandardTestDispatcher(testScheduler)),
        )
        other.remember(identity, 600_000, 7_200_000)
        assertNull(other.offerFor(film(8)))
        assertEquals(600_000L, other.offerFor(identity))
    }

    @Test
    fun `rows keep no duration, so a row cannot be matched to a film by its length`() = runTest {
        val resume = store()
        resume.remember(film(1), 2_530_000, 7_212_345)
        resume.remember(film(2), 600_000, 5_400_000)
        assertTrue(rows.dao.rows.values.all { it.durationMs == 0L })
        // The offer rule held when written; the offer needs no stored length.
        assertEquals(2_530_000L, resume.offerFor(film(1)))
        assertEquals(600_000L, resume.offerFor(film(2)))
    }

    @Test
    fun `a row under a minute that this phone never wrote is not offered`() = runTest {
        val resume = store()
        resume.remember(film(1), 2_530_000, 7_200_000)
        val key = rows.dao.rows.keys.single()
        rows.dao.rows[key] = rows.dao.rows.getValue(key).copy(lastPositionMs = 59_999)
        assertNull(resume.offerFor(film(1)))
    }

    @Test
    fun `at most fifty films are remembered and the least recently watched leave first`() = runTest {
        val resume = store()
        repeat(60) { n ->
            clock.advanceMillis(1_000)
            resume.remember(film(n), 120_000L + n, 7_200_000)
        }
        assertEquals(ResumeRules.CAP, rows.dao.rows.size)
        (0 until 10).forEach { assertNull(resume.offerFor(film(it))) }
        (10 until 60).forEach { assertEquals(120_000L + it, resume.offerFor(film(it))) }
        // Watching an old one again makes it the most recent.
        clock.advanceMillis(1_000)
        resume.remember(film(10), 300_000, 7_200_000)
        clock.advanceMillis(1_000)
        resume.remember(film(99), 300_000, 7_200_000)
        assertEquals(300_000L, resume.offerFor(film(10)))
        assertNull(resume.offerFor(film(11)))
    }

    @Test
    fun `a position that would not be offered removes the film`() = runTest {
        val resume = store()
        resume.remember(film(1), 2_530_000, 7_200_000)
        // Finished: the end of the film.
        resume.remember(film(1), 7_199_000, 7_200_000)
        assertNull(resume.offerFor(film(1)))
        assertTrue(rows.dao.rows.isEmpty())
    }

    @Test
    fun `forget deletes every row and the key`() = runTest {
        val hash = RenewableHash()
        val resume = store(hash)
        resume.remember(film(1), 2_530_000, 7_200_000)
        val before = (hash.tag(DomainLabel.WatchResume, film(1).encoded()) as Outcome.Success).value
        assertTrue(resume.forget())
        assertTrue(rows.dao.rows.isEmpty())
        assertNull(resume.offerFor(film(1)))
        val after = (hash.tag(DomainLabel.WatchResume, film(1).encoded()) as Outcome.Success).value
        assertFalse(before.contentEquals(after))
    }

    @Test
    fun `locked storage offers nothing, saves nothing and forgets nothing`() = runTest {
        val resume = store()
        resume.remember(film(1), 2_530_000, 7_200_000)
        rows.locked = true
        assertNull(resume.offerFor(film(1)))
        assertFalse(resume.remember(film(2), 2_530_000, 7_200_000))
        assertFalse(resume.forget())
        rows.locked = false
        assertEquals(2_530_000L, resume.offerFor(film(1)))
    }

    @Test
    fun `a broken key offers and saves nothing`() = runTest {
        val broken = object : KeyedHash {
            override fun tag(label: DomainLabel, message: ByteArray): Outcome<ByteArray> =
                failure(ErrorCode.CRYPTO_KEYSTORE_FAILURE)

            override fun destroy(): Outcome<Unit> = Outcome.Unit
        }
        val resume = store(broken)
        assertFalse(resume.remember(film(1), 2_530_000, 7_200_000))
        assertNull(resume.offerFor(film(1)))
        assertTrue(rows.dao.rows.isEmpty())
    }

    @Test
    fun `the keeper writes only once the film played, then every thirty seconds and on close`() = runTest {
        val resume = store()
        val keeper = ResumeKeeper(resume, this, StandardTestDispatcher(testScheduler))
        var position = FilmPosition(film(1), 0, 7_200_000)
        val second = 1_000_000_000L
        // Preparing, then a failed start: nothing is written, the old position stays.
        resume.remember(film(1), 2_530_000, 7_200_000)
        keeper.observe(WatchPhase.Preparing, 0) { position }
        keeper.closing(position)
        advanceUntilIdle()
        assertEquals(2_530_000L, resume.offerFor(film(1)))
        // Playing from the remembered position: the first write comes thirty seconds in.
        position = FilmPosition(film(1), 2_530_000, 7_200_000)
        keeper.observe(WatchPhase.Playing, 0) { position }
        position = FilmPosition(film(1), 2_550_000, 7_200_000)
        keeper.observe(WatchPhase.Playing, 20 * second) { position }
        advanceUntilIdle()
        assertEquals(2_530_000L, resume.offerFor(film(1)))
        position = FilmPosition(film(1), 2_560_000, 7_200_000)
        keeper.observe(WatchPhase.Playing, 30 * second) { position }
        advanceUntilIdle()
        assertEquals(2_560_000L, resume.offerFor(film(1)))
        // Closing writes where it stopped.
        keeper.closing(FilmPosition(film(1), 2_600_000, 7_200_000))
        advanceUntilIdle()
        assertEquals(2_600_000L, resume.offerFor(film(1)))
    }

    @Test
    fun `after forget, a film still playing is not remembered again`() = runTest {
        val resume = store()
        val keeper = ResumeKeeper(resume, this, StandardTestDispatcher(testScheduler))
        val second = 1_000_000_000L
        val position = FilmPosition(film(1), 2_530_000, 7_200_000)
        keeper.observe(WatchPhase.Playing, 0) { position }
        keeper.observe(WatchPhase.Playing, 30 * second) { position }
        advanceUntilIdle()
        assertEquals(2_530_000L, resume.offerFor(film(1)))
        assertTrue(resume.forget())
        // The next scheduled write and the write at close come from a session started before the Forget.
        keeper.observe(WatchPhase.Playing, 60 * second) { FilmPosition(film(1), 2_560_000, 7_200_000) }
        keeper.closing(FilmPosition(film(1), 2_600_000, 7_200_000))
        advanceUntilIdle()
        assertTrue(rows.dao.rows.isEmpty())
        assertNull(resume.offerFor(film(1)))
        // A session started after the Forget is remembered as usual.
        keeper.observe(WatchPhase.Playing, 100 * second) { position }
        keeper.closing(FilmPosition(film(1), 2_700_000, 7_200_000))
        advanceUntilIdle()
        assertEquals(2_700_000L, resume.offerFor(film(1)))
    }

    @Test
    fun `film identity encoding is unambiguous`() {
        val a = FilmIdentity(0x0102030405060708L, ByteArray(32) { 3 }).encoded()
        assertEquals(41, a.size)
        assertEquals(0x01, a[0].toInt())
        assertEquals(0x08, a[7].toInt())
        assertEquals(32, a[8].toInt())
        assertTrue(a.copyOfRange(9, 41).all { it == 3.toByte() })
    }
}
