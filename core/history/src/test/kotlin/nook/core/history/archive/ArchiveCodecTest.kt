package nook.core.history.archive

import kotlinx.coroutines.runBlocking
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.protocol.chat.ChatCodec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.security.MessageDigest

/** Archive records and the walker's rules (ADR-082 items 3 and 5), over plain (unencrypted) record streams. */
class ArchiveCodecTest {
    private val manifest = ArchiveRecord.Manifest(1, 1_700_000_000_000, ByteArray(32) { 7 })
    private val text = ArchiveRecord.Message(
        id = "01HZX0000000000000000000AA", outgoing = true, kind = ArchiveKind.Text, body = "hello \u00e9",
        replyTo = null,
        read = true, createdAt = 1, sentAt = 2, deliveredAt = 3, readAt = 4, edited = true, editedAt = 5,
        captureProtected = false, attachmentId = null,
    )
    private val fileBytes = ByteArray(150_000) { (it % 251).toByte() }
    private val photo = text.copy(
        id = "01HZX0000000000000000000AB", outgoing = false, kind = ArchiveKind.Photo, body = null,
        read = false, edited = false, editedAt = null, captureProtected = true,
        attachmentId = "01HZX0000000000000000000AB",
    )
    private val attachment = ArchiveRecord.Attachment(
        id = "01HZX0000000000000000000AB", kind = ArchiveKind.Photo, displayName = "a.jpg",
        byteSize = fileBytes.size.toLong(), mimeType = "image/jpeg", contentHash = sha(fileBytes),
        thumbnail = byteArrayOf(1, 2),
        width = 10, height = 20, durationMs = null, createdAt = 9, savedToVault = true,
    )

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun roundTrip(record: ArchiveRecord): ArchiveRecord =
        (ArchiveCodec.decode(ArchiveCodec.type(record), ArchiveCodec.encode(record)) as Outcome.Success).value

    @Test
    fun `every record type round-trips`() {
        assertEquals(text, roundTrip(text))
        assertEquals(photo, roundTrip(photo))
        val reaction = ArchiveRecord.Reaction(mine = false, emoji = "\u2764\ufe0f", time = 42)
        assertEquals(reaction, roundTrip(reaction))
        val back = roundTrip(attachment) as ArchiveRecord.Attachment
        assertEquals(attachment.id, back.id)
        assertArrayEquals(attachment.contentHash, back.contentHash)
        assertArrayEquals(attachment.thumbnail, back.thumbnail)
        assertEquals(attachment.displayName, back.displayName)
        val sticker = ArchiveRecord.Attachment(
            id = "0123456789abcdef0123456789abcdef", kind = ArchiveKind.Sticker, displayName = null, byteSize = 10,
            mimeType = "image/webp",
            contentHash = ByteArray(32), thumbnail = null, width = 512, height = 512, durationMs = 1_200, createdAt = 1,
            savedToVault = false, animated = true, frames = 12, sensitive = true,
        )
        val stickerBack = roundTrip(sticker) as ArchiveRecord.Attachment
        assertEquals(listOf(true, 12, true), listOf(stickerBack.animated, stickerBack.frames, stickerBack.sensitive))
        val watch = ArchiveRecord.Watch("fp", "Film", 1, 2, 3, "en", null)
        assertEquals(watch, roundTrip(watch))
        val end = ArchiveRecord.End(1, 2, 3, 4, 5)
        assertEquals(end, roundTrip(end))
        assertEquals(1, (roundTrip(manifest) as ArchiveRecord.Manifest).contentVersion)
    }

    @Test
    fun `identifiers, emoji and stickers follow the reader's rules, and the writer refuses what the reader would`() {
        val hex = "0123456789abcdef0123456789abcdef"
        fun attachment(
            id: String = attachment.id,
            kind: ArchiveKind = ArchiveKind.Photo,
            thumbnail: ByteArray? = attachment.thumbnail,
            width: Int? = 10,
        ) = ArchiveRecord.Attachment(
            id = id, kind = kind, displayName = null, byteSize = 10, mimeType = "image/jpeg",
            contentHash = ByteArray(32),
            thumbnail = thumbnail, width = width, height = 20, durationMs = 0, createdAt = 9, savedToVault = false,
            frames = if (kind == ArchiveKind.Sticker) 1 else null,
        )
        // The sticker shape these bounds are probed against is itself accepted.
        assertTrue(RecordWriter.fits(attachment(kind = ArchiveKind.Sticker, thumbnail = ByteArray(16))))
        // A sent attachment's identifier is 32 hex characters (protocol review C1); a message's never is.
        assertEquals(hex, (roundTrip(attachment(id = hex)) as ArchiveRecord.Attachment).id)
        assertEquals(hex, (roundTrip(photo.copy(attachmentId = hex)) as ArchiveRecord.Message).attachmentId)
        val refused = listOf(
            text.copy(id = hex),
            text.copy(id = "01hzx0000000000000000000ab"), // not the canonical spelling
            text.copy(id = "01HZX0000000000000000000A"),
            photo.copy(attachmentId = hex.uppercase()),
            attachment(id = hex.dropLast(1)),
            ArchiveRecord.Reaction(true, "", 1), // security review H3
            ArchiveRecord.Reaction(true, "x".repeat(ArchiveLimits.MAX_EMOJI_BYTES + 1), 1),
            attachment(
                kind = ArchiveKind.Sticker,
                thumbnail = ByteArray(ArchiveLimits.MAX_STICKER_THUMBNAIL_BYTES + 1)
            ),
            attachment(kind = ArchiveKind.Sticker, width = ChatCodec.MAX_STICKER_SIDE + 1),
            attachment(kind = ArchiveKind.Sticker, width = 0),
            attachment(kind = ArchiveKind.Sticker, width = null),
            ArchiveRecord.Watch("a b", "Film", 1, 2, 3, null, null),
        )
        refused.forEach { record ->
            assertTrue(
                "$record",
                ArchiveCodec.decode(ArchiveCodec.type(record), ArchiveCodec.encode(record)) is Outcome.Failure
            )
            assertFalse("$record", RecordWriter.fits(record))
            val stop = runCatching { RecordWriter(ByteArrayOutputStream()).write(record) }.exceptionOrNull()
            assertEquals("$record", ErrorCode.STORAGE_CORRUPT, (stop as ArchiveStop).code)
        }
    }

    /**
     * Frozen, computed by hand from the layout (u32-prefixed UTF-8, presence bytes, big-endian i64): a change to the
     * field layout breaks every archive already written, so it must be a new content version.
     */
    @Test
    fun `the message encoding is frozen`() {
        assertEquals(
            "0000001a3031485a583030303030303030303030303030303030303041410100010000000868656c6c6f20c3a9" +
                "000100000000000000010100000000000000020100000000000000030100000000000000040101000000000000000500",
            ArchiveCodec.encode(text).joinToString("") { "%02x".format(it) },
        )
    }

    @Test
    fun `decoding is total`() {
        val random = java.util.Random(3)
        val seeds = listOf(
            manifest,
            text,
            photo,
            attachment,
            ArchiveRecord.Watch("f", "n", 1, 2, 3, null, null),
            ArchiveRecord.End(1, 1, 1, 1, 1),
            ArchiveRecord.Reaction(true, "x", 1)
        )
        repeat(20_000) {
            val seed = seeds[random.nextInt(seeds.size)]
            val bytes = ArchiveCodec.encode(seed)
            val mutated = when (random.nextInt(3)) {
                0 -> bytes.copyOf(random.nextInt(bytes.size + 1))
                1 -> bytes.copyOf().also { b ->
                    if (b.isNotEmpty()) b[random.nextInt(b.size)] = random.nextInt().toByte()
                }
                else -> ByteArray(random.nextInt(64)).also(random::nextBytes)
            }
            val type = if (random.nextInt(10) == 0) random.nextInt(256) else ArchiveCodec.type(seed)
            when (val decoded = ArchiveCodec.decode(type, mutated)) {
                is Outcome.Success -> Unit
                is Outcome.Failure -> assertEquals(ErrorCode.STORAGE_ARCHIVE_INVALID, decoded.error.code)
            }
        }
    }

    @Test
    fun `a text message must have a body and media a file`() {
        listOf(text.copy(body = null), text.copy(attachmentId = "x"), photo.copy(attachmentId = null)).forEach {
            assertEquals(
                ErrorCode.STORAGE_ARCHIVE_INVALID,
                code(ArchiveCodec.decode(RecordType.MESSAGE, ArchiveCodec.encode(it)))
            )
        }
    }

    private fun code(outcome: Outcome<*>) = (outcome as Outcome.Failure).error.code

    // ---- The walker ---------------------------------------------------------------------------------------------

    private fun stream(vararg records: ArchiveRecord): ByteArray =
        ByteArrayOutputStream().also { out -> RecordWriter(out).apply { records.forEach(::write) } }.toByteArray()

    private fun chunks(bytes: ByteArray): Array<ArchiveRecord> =
        bytes.toList().chunked(ArchiveLimits.CHUNK_BYTES).map { ArchiveRecord.Chunk(it.toByteArray()) }.toTypedArray()

    private val valid = arrayOf(
        manifest, text, ArchiveRecord.Reaction(true, "a", 1), ArchiveRecord.Reaction(false, "b", 2),
        photo, attachment, *chunks(fileBytes), ArchiveRecord.Watch("a", "A", 1, 2, 3, null, null),
        ArchiveRecord.Watch("b", "B", 1, 2, 3, null, null),
        ArchiveRecord.End(2, 2, 1, 2, fileBytes.size.toLong()),
    )

    private class Collecting : ArchiveVisitor {
        val items = mutableListOf<ArchiveItem>()
        val files = mutableListOf<ByteArray>()
        val watch = mutableListOf<ArchiveRecord.Watch>()
        override suspend fun item(item: ArchiveItem, file: InputStream?) {
            items += item
            file?.let { files += it.readBytes() }
        }
        override suspend fun watch(record: ArchiveRecord.Watch) {
            watch += record
        }
    }

    private fun walk(bytes: ByteArray, visitor: ArchiveVisitor = Collecting()): Outcome<ArchiveRecord.End> =
        runBlocking {
            try {
                Outcome.Success(ArchiveWalker(ByteArrayInputStream(bytes)).walk(visitor))
            } catch (stop: ArchiveStop) {
                Outcome.Failure(nook.core.common.error.NookError(stop.code))
            }
        }

    @Test
    fun `a valid stream walks with every item, file and count`() {
        val visitor = Collecting()
        val end = (walk(stream(*valid), visitor) as Outcome.Success).value
        assertEquals(2L, end.messages)
        assertEquals(listOf(2, 0), visitor.items.map { it.reactions.size })
        assertArrayEquals(fileBytes, visitor.files.single())
        assertEquals(2, visitor.watch.size)
        // A visitor that ignores the file still walks: the walker reads and checks it.
        val ignoring = object : ArchiveVisitor {
            override suspend fun item(item: ArchiveItem, file: InputStream?) = Unit
            override suspend fun watch(record: ArchiveRecord.Watch) = Unit
        }
        assertEquals(end, (walk(stream(*valid), ignoring) as Outcome.Success).value)
    }

    @Test
    fun `a later manifest with fields this version does not know reads as that version, so it is unsupported`() {
        val later = ArchiveCodec.decode(RecordType.MANIFEST, byteArrayOf(0, 2, 9, 9, 9, 9))
        assertEquals(2, ((later as Outcome.Success).value as ArchiveRecord.Manifest).contentVersion)
        val current = byteArrayOf(0, 1, 9, 9, 9, 9)
        assertTrue(ArchiveCodec.decode(RecordType.MANIFEST, current) is Outcome.Failure)
    }

    @Test
    fun `a sticker meets the live chat's shape rules`() {
        fun sticker(animated: Boolean, frames: Int, duration: Long, size: Long) = ArchiveRecord.Attachment(
            id = "01HZX0000000000000000000AD", kind = ArchiveKind.Sticker, displayName = null, byteSize = size,
            mimeType = "image/webp", contentHash = ByteArray(32), thumbnail = null, width = 512, height = 512,
            durationMs = duration, createdAt = 1, savedToVault = false, animated = animated, frames = frames,
        )
        assertTrue(RecordWriter.fits(sticker(animated = false, frames = 1, duration = 0, size = 300 * 1024)))
        assertTrue(RecordWriter.fits(sticker(animated = true, frames = 120, duration = 6_000, size = 1_536 * 1024)))
        listOf(
            sticker(animated = false, frames = 2, duration = 0, size = 10),
            sticker(animated = false, frames = 1, duration = 0, size = 300 * 1024 + 1),
            sticker(animated = true, frames = 121, duration = 6_000, size = 10),
            sticker(animated = true, frames = 12, duration = 0, size = 10),
            sticker(animated = true, frames = 12, duration = 6_001, size = 10),
            sticker(animated = true, frames = 12, duration = 1_000, size = 1_536 * 1024 + 1),
        ).forEach { assertFalse(RecordWriter.fits(it)) }
    }

    @Test
    fun `every broken rule is refused`() {
        val list = valid.toList()
        val photoAt = list.indexOf(photo)
        val cases = mapOf(
            "no manifest" to list.drop(1),
            "version 2" to listOf(ArchiveRecord.Manifest(2, 0, ByteArray(0))) + list.drop(1),
            "out of order" to
                listOf(manifest, photo.copy(attachmentId = null, kind = ArchiveKind.Text, body = "x"), text) +
                list.takeLast(1),
            "two reactions by one person" to listOf(
                manifest, text, ArchiveRecord.Reaction(true, "a", 1),
                ArchiveRecord.Reaction(true, "b", 2), ArchiveRecord.End(1, 2, 0, 0, 0)
            ),
            "media without its attachment" to listOf(manifest, photo, ArchiveRecord.End(1, 0, 1, 0, 0)),
            "attachment of another message" to list.toMutableList().also {
                it[photoAt + 1] = ArchiveRecord.Attachment(
                    "01HZX0000000000000000000AC", ArchiveKind.Photo, null, attachment.byteSize, "image/jpeg",
                    attachment.contentHash,
                    null, null, null, null, 0, false,
                )
            },
            "short file" to list.filterNot { it is ArchiveRecord.Chunk && it.bytes.size < ArchiveLimits.CHUNK_BYTES },
            "long file" to list.toMutableList().also {
                it.add(list.indexOfLast { r -> r is ArchiveRecord.Chunk } + 1, ArchiveRecord.Chunk(byteArrayOf(1)))
            },
            "wrong hash" to list.map {
                if (it is ArchiveRecord.Chunk) {
                    ArchiveRecord.Chunk(it.bytes.copyOf().also { b -> b[0] = (b[0] + 1).toByte() })
                } else {
                    it
                }
            },
            "watch before a message" to listOf(
                manifest, ArchiveRecord.Watch("a", "A", 1, 2, 3, null, null), text,
                ArchiveRecord.End(1, 0, 0, 1, 0)
            ),
            "watch out of order" to list.toMutableList().also {
                val first = it.indexOfFirst { r -> r is ArchiveRecord.Watch }
                it[first] = list[first + 1]
                it[first + 1] = list[first]
            },
            "wrong counts" to list.dropLast(1) + ArchiveRecord.End(2, 2, 1, 2, 1),
            "no end" to list.dropLast(1),
            "something after the end" to list + text,
            "a second manifest" to list.take(1) + list,
        )
        cases.forEach { (name, records) ->
            val outcome = walk(stream(*records.toTypedArray()))
            if (outcome !is Outcome.Failure) fail("accepted: $name")
            val expected =
                if (name == "version 2") ErrorCode.STORAGE_ARCHIVE_UNSUPPORTED else ErrorCode.STORAGE_ARCHIVE_INVALID
            assertEquals(name, expected, (outcome as Outcome.Failure).error.code)
        }
        // A stream cut inside any record is refused, never thrown.
        val whole = stream(*valid)
        val random = java.util.Random(5)
        repeat(300) {
            val cut = whole.copyOf(random.nextInt(whole.size))
            assertEquals(ErrorCode.STORAGE_ARCHIVE_INVALID, code(walk(cut)))
        }
    }

    @Test
    fun `an oversized record length is refused before allocation`() {
        val bytes = stream(manifest) +
            byteArrayOf(RecordType.CHUNK.toByte(), 0x7F, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte())
        assertEquals(ErrorCode.STORAGE_ARCHIVE_INVALID, code(walk(bytes)))
    }
}
