package nook.core.history.buddy

import kotlinx.coroutines.runBlocking
import nook.core.common.error.ErrorCode
import nook.core.common.error.NookError
import nook.core.common.result.Outcome
import nook.core.crypto.SecretBytes
import nook.core.crypto.buddy.BuddyCipher
import nook.core.crypto.buddy.BuddyHeader
import nook.core.crypto.buddy.RecoveryCode
import nook.core.storage.db.ChatSettingKeys
import nook.core.testing.SeededRandomSource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import kotlin.random.Random

/**
 * The buddy blob (ADR-104 item 5): what the writer produces the reader accepts and returns unchanged; a wrong key,
 * truncation and tampering are refused with a typed error before any record is trusted; the cap holds; the record
 * codec is total.
 */
class BuddyBlobTest {
    private val header = BuddyHeader.fresh(SeededRandomSource(3))
    private val key = SecretBytes.copyOf(ByteArray(32) { it.toByte() })
    private val one = BuddyStickers.bytes(3_000)
    private val two = BuddyStickers.bytes(70_000)

    private fun snapshot(): Pair<BuddySnapshot, MemoryBuddyStore> {
        val store = MemoryBuddyStore()
        store.settings[ChatSettingKeys.AUTO_ACCEPT_MEDIA] = "1"
        store.settings[ChatSettingKeys.MEDIA_PAUSED] = "0"
        store.settings["lock.pin"] = "secret"
        store.addSticker(BuddyStickers.record(one, sensitive = true), one)
        store.addSticker(BuddyStickers.record(two, tags = listOf("kiss", "night")), two)
        store.packs["P1"] = BuddyRecord.Pack("P1", "Ours", false, true, Hex.of(MemoryBuddyStore.sha(one)), 5)
        store.memberships += BuddyRecord.Membership("P1", MemoryBuddyStore.sha(one), "a", 6)
        store.memberships += BuddyRecord.Membership("P1", MemoryBuddyStore.sha(two), "b", 7)
        val snapshot = runBlocking { store.snapshot(BuddyLimits.ALL_PARTS) } as Outcome.Success
        return snapshot.value to store
    }

    private fun blob(parts: Int = BuddyLimits.ALL_PARTS): ByteArray {
        val (snapshot, store) = snapshot()
        val out = ByteArrayOutputStream()
        val files = BuddyStickerFiles { row -> store.files[row.fileName]?.let { ByteArrayInputStream(it.bytes) } }
        val written = BuddyBlobWriter.write(key, header, snapshot, parts, 42, files, out)
        assertTrue(written is Outcome.Success)
        return out.toByteArray()
    }

    private class Collect : BuddyVisitor {
        val settings = mutableListOf<BuddyRecord.Setting>()
        val stickers = mutableListOf<Pair<BuddyRecord.Sticker, ByteArray>>()
        val packs = mutableListOf<BuddyRecord.Pack>()
        val memberships = mutableListOf<BuddyRecord.Membership>()

        override suspend fun setting(record: BuddyRecord.Setting) {
            settings += record
        }

        override suspend fun sticker(record: BuddyRecord.Sticker, bytes: ByteArray) {
            stickers += record to bytes.copyOf()
        }

        override suspend fun pack(record: BuddyRecord.Pack) {
            packs += record
        }

        override suspend fun membership(record: BuddyRecord.Membership) {
            memberships += record
        }
    }

    private fun walk(
        bytes: ByteArray,
        with: SecretBytes = key,
        visitor: BuddyVisitor = Collect(),
    ): Outcome<BuddySummary> = runBlocking {
        val input = ByteArrayInputStream(bytes)
        when (val read = BuddyHeader.read(input)) {
            is Outcome.Failure -> read
            is Outcome.Success -> try {
                Outcome.Success(BuddyBlobReader.walk(with, read.value, input, visitor))
            } catch (stop: BuddyStop) {
                Outcome.Failure(NookError(stop.code))
            }
        }
    }

    private fun code(result: Outcome<*>): ErrorCode? = (result as? Outcome.Failure)?.error?.code

    /**
     * Security review (low): the reader compares (pack, hash) as a pair, as the writer sorts, so pack ids that are
     * prefixes of others (with '-' or '_', which sort around the old '/' separator) still read back. Property over
     * random id sets drawn from the pack id alphabet.
     */
    @Test
    fun `memberships of packs whose ids prefix each other read back`() {
        val random = Random(17)
        val alphabet = "ab-_0Z"
        repeat(PROPERTY_RUNS) {
            val ids = buildSet {
                add("a")
                add("a-b")
                add("a_b")
                repeat(random.nextInt(1, 6)) {
                    add(String(CharArray(random.nextInt(1, 5)) { alphabet[random.nextInt(alphabet.length)] }))
                }
            }
            val store = MemoryBuddyStore()
            store.addSticker(BuddyStickers.record(one), one)
            store.addSticker(BuddyStickers.record(two), two)
            ids.forEachIndexed { index, id ->
                store.packs[id] = BuddyRecord.Pack(id, "Pack $index", false, false, null, index.toLong())
                store.memberships += BuddyRecord.Membership(id, MemoryBuddyStore.sha(one), "a", 1)
                store.memberships += BuddyRecord.Membership(id, MemoryBuddyStore.sha(two), "b", 2)
            }
            val snapshot = (runBlocking { store.snapshot(BuddyLimits.ALL_PARTS) } as Outcome.Success).value
            val out = ByteArrayOutputStream()
            val files = BuddyStickerFiles { row -> store.files[row.fileName]?.let { ByteArrayInputStream(it.bytes) } }
            assertTrue(BuddyBlobWriter.write(key, header, snapshot, BuddyLimits.ALL_PARTS, 42, files, out).isSuccess())
            val collect = Collect()
            assertTrue(walk(out.toByteArray(), visitor = collect) is Outcome.Success)
            assertEquals(ids.size * 2, collect.memberships.size)
        }
    }

    private fun Outcome<*>.isSuccess() = this is Outcome.Success

    @Test
    fun `a written blob reads back record for record`() {
        val collect = Collect()
        val summary = walk(blob(), visitor = collect)
        assertTrue(summary is Outcome.Success)
        summary as Outcome.Success
        assertEquals(BuddyRecord.End(2, 2, 1, 2, (one.size + two.size).toLong()), summary.value.end)
        assertEquals(42L, summary.value.builtAtMillis)
        // Only allow-listed settings, in key order; never "lock.pin".
        assertEquals(
            listOf(ChatSettingKeys.AUTO_ACCEPT_MEDIA, ChatSettingKeys.MEDIA_PAUSED).sorted(),
            collect.settings.map { it.key },
        )
        val byHash = collect.stickers.associate { Hex.of(it.first.hash) to it }
        assertArrayEquals(one, byHash.getValue(Hex.of(MemoryBuddyStore.sha(one))).second)
        assertArrayEquals(two, byHash.getValue(Hex.of(MemoryBuddyStore.sha(two))).second)
        assertTrue(byHash.getValue(Hex.of(MemoryBuddyStore.sha(one))).first.sensitive)
        assertEquals(listOf("kiss", "night"), byHash.getValue(Hex.of(MemoryBuddyStore.sha(two))).first.tags)
        assertEquals("Ours", collect.packs.single().name)
        assertTrue(collect.packs.single().locked)
        assertEquals(2, collect.memberships.size)
    }

    @Test
    fun `parts leave out what was not chosen`() {
        val settingsOnly = Collect()
        walk(blob(BuddyLimits.PART_SETTINGS), visitor = settingsOnly)
        assertEquals(2, settingsOnly.settings.size)
        assertTrue(settingsOnly.stickers.isEmpty() && settingsOnly.packs.isEmpty())
        val stickersOnly = Collect()
        walk(blob(BuddyLimits.PART_STICKERS), visitor = stickersOnly)
        assertTrue(stickersOnly.settings.isEmpty())
        assertEquals(2, stickersOnly.stickers.size)
    }

    @Test
    fun `the blob is ciphertext - no sticker byte run or setting appears in it`() {
        val bytes = blob()
        val window = two.copyOfRange(1_000, 1_032)
        assertFalse(contains(bytes, window))
        assertFalse(contains(bytes, ChatSettingKeys.AUTO_ACCEPT_MEDIA.toByteArray()))
        assertArrayEquals(header.encoded, bytes.copyOf(BuddyHeader.SIZE))
    }

    @Test
    fun `a wrong key fails closed as unreadable`() {
        val wrong = SecretBytes.copyOf(ByteArray(32) { 9 })
        assertEquals(ErrorCode.STORAGE_ARCHIVE_UNREADABLE, code(walk(blob(), with = wrong)))
    }

    @Test
    fun `every truncation is refused`() {
        val bytes = blob()
        val cuts = (0 until bytes.size step 997) + listOf(bytes.size - 1, bytes.size - 17, BuddyHeader.SIZE)
        cuts.forEach { cut ->
            val result = walk(bytes.copyOf(cut))
            assertTrue("cut $cut", result is Outcome.Failure)
        }
    }

    @Test
    fun `any flipped byte is refused`() {
        val bytes = blob()
        val random = Random(5)
        repeat(200) {
            val at = random.nextInt(bytes.size)
            val tampered = bytes.copyOf().also { it[at] = (it[at].toInt() xor (1 + random.nextInt(255))).toByte() }
            val result = walk(tampered)
            assertTrue("byte $at", result is Outcome.Failure)
        }
    }

    @Test
    fun `appended bytes are refused`() {
        assertTrue(walk(blob() + ByteArray(1)) is Outcome.Failure)
    }

    @Test
    fun `a blob over the cap fails as a size limit and never reaches it`() {
        // 44 stickers of 1.5 MiB are over 64 MiB; their bytes are made as they are read, never held together.
        val size = BuddyLimits.MAX_STICKER_BYTES
        val rows = (0 until 44).map { i ->
            val bytes = big(i, size)
            BuddyStickerRow(BuddyStickers.record(bytes), "id$i", "n$i", MemoryBuddyStore.WRAPPED)
        }
        val snapshot = BuddySnapshot(emptyList(), rows, emptyList(), emptyList())
        val files = BuddyStickerFiles { row -> ByteArrayInputStream(big(row.fileId.removePrefix("id").toInt(), size)) }
        val sink = Counting()
        val written = BuddyBlobWriter.write(key, header, snapshot, BuddyLimits.ALL_PARTS, 1, files, sink)
        assertEquals(ErrorCode.MEDIA_SIZE_LIMIT_EXCEEDED, code(written))
        assertTrue(sink.count <= BuddyLimits.MAX_BLOB_BYTES)
    }

    private fun big(seed: Int, size: Int): ByteArray = ByteArray(size).also { Random(seed).nextBytes(it) }

    private class Counting : OutputStream() {
        var count = 0L
        override fun write(b: Int) {
            count++
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            count += len
        }
    }

    @Test
    fun `a sticker whose file changed is left out, not written wrong`() {
        val (snapshot, store) = snapshot()
        val files = BuddyStickerFiles { row ->
            store.files[row.fileName]?.let { ByteArrayInputStream(it.bytes.copyOf().also { b -> b[100] = 0 }) }
        }
        val out = ByteArrayOutputStream()
        val written = BuddyBlobWriter.write(key, header, snapshot, BuddyLimits.ALL_PARTS, 1, files, out)
        assertEquals(0, (written as Outcome.Success).value.stickers)
        val collect = Collect()
        assertTrue(walk(out.toByteArray(), visitor = collect) is Outcome.Success)
        assertTrue(collect.memberships.isEmpty())
    }

    @Test
    fun `record encodings are frozen`() {
        assertEquals(
            "0001" + "0000000102030405" + "03",
            Hex.of(BuddyRecordCodec.encode(BuddyRecord.Manifest(1, 0x0102030405, 3))),
        )
        assertEquals(
            "06" + "636861742e61" + "0001" + "31",
            Hex.of(BuddyRecordCodec.encode(BuddyRecord.Setting("chat.a", "1"))),
        )
        assertEquals(
            "00000001" + "00000002" + "00000003" + "00000004" + "0000000000000005",
            Hex.of(BuddyRecordCodec.encode(BuddyRecord.End(1, 2, 3, 4, 5))),
        )
        assertEquals(
            "02" + "5031" + "0004" + "4f757273" + "02" + "0000000000000009",
            Hex.of(BuddyRecordCodec.encode(BuddyRecord.Pack("P1", "Ours", false, true, null, 9))),
        )
    }

    @Test
    fun `the record codec is total on any input`() {
        val random = Random(11)
        repeat(20_000) {
            val type = random.nextInt(0, 10)
            val payload = random.nextBytes(random.nextInt(0, 200))
            BuddyRecordCodec.decode(type, payload)
        }
        val valid = BuddyRecordCodec.encode(BuddyStickers.record(one))
        for (cut in 0 until valid.size) {
            assertTrue(BuddyRecordCodec.decode(BuddyRecordCodec.STICKER, valid.copyOf(cut)) is Outcome.Failure)
        }
        assertTrue(BuddyRecordCodec.decode(BuddyRecordCodec.STICKER, valid) is Outcome.Success)
    }

    @Test
    fun `restore checks first and then merges, without replacing local settings`() = runBlocking {
        val code = RecoveryCode.generate(SeededRandomSource(9))
        val secret = code.secret()
        val derived = (BuddyCipher.deriveKey(secret, header) as Outcome.Success).value
        val bytes = derived.use { k ->
            val (snapshot, source) = snapshot()
            val out = ByteArrayOutputStream()
            val files = BuddyStickerFiles { row -> source.files[row.fileName]?.let { ByteArrayInputStream(it.bytes) } }
            BuddyBlobWriter.write(k, header, snapshot, BuddyLimits.ALL_PARTS, 1, files, out)
            out.toByteArray()
        }
        val target = MemoryBuddyStore()
        target.settings[ChatSettingKeys.MEDIA_PAUSED] = "1"
        target.files["blob"] = MemoryBuddyStore.Stored("buddy.fetch", bytes)
        val file = BuddyFile("blob", bytes.size.toLong(), MemoryBuddyStore.sha(bytes), MemoryBuddyStore.WRAPPED)

        // A key that is not this blob's (in the engine the keeper's token check stops a wrong code before this).
        val wrong = RecoveryCode.generate(SeededRandomSource(10)).secret()
        val wrongKey = (BuddyCipher.deriveKey(wrong, header) as Outcome.Success).value
        val refused = wrongKey.use { BuddyRestore(target).restore("buddy.fetch", file, it, header) }
        assertEquals(ErrorCode.STORAGE_ARCHIVE_UNREADABLE, code(refused))
        assertEquals(1, target.settings.size)
        assertTrue(target.library.isEmpty())
        // A blob whose header is not the one the key was derived for is refused before any key is used.
        val other = BuddyHeader.fresh(SeededRandomSource(11))
        val moved = (BuddyCipher.deriveKey(secret, other) as Outcome.Success).value
        val mismatch = moved.use { BuddyRestore(target).restore("buddy.fetch", file, it, other) }
        assertEquals(ErrorCode.STORAGE_ARCHIVE_INVALID, code(mismatch))

        val key = (BuddyCipher.deriveKey(secret, header) as Outcome.Success).value
        val merged = key.use { BuddyRestore(target).restore("buddy.fetch", file, it, header) }
        assertEquals(BuddyMerged(settings = 1, stickers = 2, packs = 1, skipped = 1), (merged as Outcome.Success).value)
        assertEquals("1", target.settings[ChatSettingKeys.MEDIA_PAUSED])
        assertEquals("1", target.settings[ChatSettingKeys.AUTO_ACCEPT_MEDIA])
        assertEquals(2, target.library.size)
        assertEquals(2, target.memberships.size)

        // A tampered copy fails in pass one: nothing more is written.
        val before = target.settings.toMap()
        val tampered = bytes.copyOf().also { it[it.size / 2] = (it[it.size / 2].toInt() xor 1).toByte() }
        val fresh = MemoryBuddyStore()
        fresh.files["blob"] = MemoryBuddyStore.Stored("buddy.fetch", tampered)
        val again = (BuddyCipher.deriveKey(secret, header) as Outcome.Success).value
        assertTrue(again.use { BuddyRestore(fresh).restore("buddy.fetch", file, it, header) } is Outcome.Failure)
        assertTrue(fresh.settings.isEmpty() && fresh.library.isEmpty())
        assertEquals(before, target.settings.toMap())
        secret.close()
        wrong.close()
    }

    private fun contains(haystack: ByteArray, needle: ByteArray): Boolean =
        (0..haystack.size - needle.size).any { i -> needle.indices.all { haystack[i + it] == needle[it] } }

    private companion object {
        const val PROPERTY_RUNS = 50
    }
}
