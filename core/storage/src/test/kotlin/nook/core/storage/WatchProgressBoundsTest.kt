package nook.core.storage

import kotlinx.coroutines.test.runTest
import nook.core.storage.db.SubtitleAssetEntity
import nook.core.storage.db.WatchDao
import nook.core.storage.db.WatchProgressEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The bound on remembered watch positions (ADR-105): [WatchDao.saveProgressBounded]'s own logic, run against a map
 * that answers the DAO's queries with the same ordering the SQL states (oldest watched first, ties by key).
 */
class WatchProgressBoundsTest {
    private class MapDao : WatchDao {
        val rows = HashMap<String, WatchProgressEntity>()

        override suspend fun progress(fingerprint: String) = rows[fingerprint]

        override suspend fun saveProgress(progress: WatchProgressEntity) {
            rows[progress.fingerprint] = progress
        }

        override suspend fun progressCount() = rows.size

        override suspend fun deleteOldestProgress(count: Int) {
            rows.values.sortedWith(compareBy({ it.lastWatchedAt }, { it.fingerprint })).take(count)
                .forEach { rows.remove(it.fingerprint) }
        }

        override suspend fun deleteProgress(fingerprint: String) {
            rows.remove(fingerprint)
        }

        override suspend fun clearProgress() = rows.clear()

        override suspend fun saveSubtitle(asset: SubtitleAssetEntity) = Unit

        override suspend fun subtitles(fingerprint: String) = emptyList<SubtitleAssetEntity>()
    }

    private fun row(key: String, at: Long) = WatchProgressEntity(key, "", 120_000, 7_200_000, at, null, null)

    @Test
    fun `the table never holds more than the cap and the least recently watched leave first`() = runTest {
        val dao = MapDao()
        repeat(60) { dao.saveProgressBounded(row("k$it", 1_000L + it), 50) }
        assertEquals(50, dao.rows.size)
        (0 until 10).forEach { assertNull(dao.rows["k$it"]) }
        (10 until 60).forEach { assertNotNull(dao.rows["k$it"]) }
    }

    @Test
    fun `saving a film again refreshes it instead of adding a row`() = runTest {
        val dao = MapDao()
        repeat(50) { dao.saveProgressBounded(row("k$it", 1_000L + it), 50) }
        dao.saveProgressBounded(row("k0", 5_000), 50)
        dao.saveProgressBounded(row("new", 5_001), 50)
        assertEquals(50, dao.rows.size)
        assertNotNull(dao.rows["k0"])
        assertNull(dao.rows["k1"])
    }

    @Test
    fun `rows an import added beyond the cap are trimmed by the next save`() = runTest {
        val dao = MapDao()
        repeat(80) { dao.saveProgress(row("i$it", it.toLong())) }
        dao.saveProgressBounded(row("mine", 10_000), 50)
        assertEquals(50, dao.rows.size)
        assertNotNull(dao.rows["mine"])
    }
}
