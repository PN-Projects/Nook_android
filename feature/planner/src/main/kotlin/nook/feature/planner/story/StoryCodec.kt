package nook.feature.planner.story

import nook.core.protocol.chat.MessageId
import nook.core.shared.ValueCodec
import nook.feature.planner.dates.PlanText
import nook.feature.planner.dates.WireText
import java.nio.ByteBuffer
import java.time.DateTimeException
import java.time.LocalDate

/**
 * A milestone's value register bytes (ADR-110, PROTOCOL.md section 12.5). Big-endian, nothing may follow:
 *
 * | Field | Size |
 * |-------|------|
 * | version | u8, 1 |
 * | flags | u8: bit 0 a note follows the title, bit 1 a photo reference follows; other bits zero |
 * | source | u8, [MilestoneSource.code] |
 * | day | year (u16), month (u8), day (u8) |
 * | title length, title | u8 1 to 240, strict UTF-8, trimmed, checked as [PlanText.problem] does |
 * | note length, note | u16 1 to 1,120, strict UTF-8, trimmed, line feeds allowed (only with bit 0) |
 * | photo | 16 bytes: the vault item's identifier (only with bit 1) |
 *
 * At most 1,386 bytes, inside the engine's value bound. [decode] is total: anything else gives null and the milestone
 * is skipped. O(n) for n bytes.
 */
object StoryCodec : ValueCodec<Milestone> {
    const val VERSION = 1
    private const val FLAG_NOTE = 1
    private const val FLAG_PHOTO = 2
    private const val KNOWN_FLAGS = FLAG_NOTE or FLAG_PHOTO
    private const val HEADER = 3 + 4
    const val MAX_TITLE_BYTES = StoryLimits.MAX_TITLE_CHARS * PlanText.MAX_BYTES_PER_POINT
    const val MAX_NOTE_BYTES = StoryLimits.MAX_NOTE_CHARS * PlanText.MAX_BYTES_PER_POINT
    const val MAX_BYTES = HEADER + 1 + MAX_TITLE_BYTES + 2 + MAX_NOTE_BYTES + MessageId.SIZE

    override fun encode(value: Milestone): ByteArray {
        val title = value.title.toByteArray(Charsets.UTF_8)
        val note = value.note?.toByteArray(Charsets.UTF_8)
        val photo = value.photo?.bytes
        var flags = 0
        if (note != null) flags = flags or FLAG_NOTE
        if (photo != null) flags = flags or FLAG_PHOTO
        val buffer = ByteBuffer.allocate(MAX_BYTES)
        buffer.put(VERSION.toByte())
        buffer.put(flags.toByte())
        buffer.put(value.source.code.toByte())
        buffer.putShort(value.day.year.toShort())
        buffer.put(value.day.monthValue.toByte())
        buffer.put(value.day.dayOfMonth.toByte())
        buffer.put(title.size.toByte())
        buffer.put(title)
        if (note != null) {
            buffer.putShort(note.size.toShort())
            buffer.put(note)
        }
        if (photo != null) buffer.put(photo)
        return buffer.array().copyOf(buffer.position())
    }

    override fun decode(bytes: ByteArray): Milestone? {
        if (bytes.size !in HEADER + 2..MAX_BYTES) return null
        val buffer = ByteBuffer.wrap(bytes)
        val version = buffer.get().toInt() and U8
        val flags = buffer.get().toInt() and U8
        val source = MilestoneSource.of(buffer.get().toInt() and U8)
        val year = buffer.getShort().toInt() and U16
        val month = buffer.get().toInt() and U8
        val dayOfMonth = buffer.get().toInt() and U8
        if (version != VERSION || flags and KNOWN_FLAGS.inv() != 0 || source == null) return null
        val day = date(year, month, dayOfMonth) ?: return null
        val title = WireText.read(buffer, MAX_TITLE_BYTES, wide = false)?.takeIf { it == it.trim() } ?: return null
        val tail = tail(buffer, flags) ?: return null
        val checked = Milestone.of(title, day, tail.note, tail.photo, source) as? MilestoneCheck.Valid
        // Only canonical bytes are read: the check may not change what was sent (a note made blank, say).
        return checked?.milestone?.takeIf { it.title == title && it.note == tail.note }
    }

    private class Tail(val note: String?, val photo: MessageId?)

    /** The optional note and photo the [flags] announce, all bytes consumed; null when anything is off. */
    private fun tail(buffer: ByteBuffer, flags: Int): Tail? {
        val note = if (flags and FLAG_NOTE != 0) {
            WireText.read(buffer, MAX_NOTE_BYTES, wide = true)?.takeIf { it == it.trim() } ?: return null
        } else {
            null
        }
        val photo = when {
            flags and FLAG_PHOTO == 0 -> null
            buffer.remaining() < MessageId.SIZE -> return null
            else -> MessageId.fromBytes(ByteArray(MessageId.SIZE).also { buffer.get(it) }) ?: return null
        }
        return if (buffer.hasRemaining()) null else Tail(note, photo)
    }

    private fun date(year: Int, month: Int, day: Int): LocalDate? = try {
        LocalDate.of(year, month, day)
    } catch (_: DateTimeException) {
        null
    }

    private const val U8 = 0xFF
    private const val U16 = 0xFFFF
}
