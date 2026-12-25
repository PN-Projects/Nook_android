package nook.feature.planner.lists

import nook.core.protocol.chat.MessageId
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/** An entry's value: the list it belongs to and its text. Content: [toString] is redacted. */
class EntryValue(val list: MessageId, val text: String) {
    override fun equals(other: Any?): Boolean = other is EntryValue && other.list == list && other.text == text

    override fun hashCode(): Int = list.hashCode() * HASH + text.hashCode()

    override fun toString(): String = "EntryValue(redacted)"

    private companion object {
        const val HASH = 31
    }
}

/**
 * The value register bytes of the lists collection (ADR-094, PROTOCOL.md section 12.5). Big-endian; nothing may
 * follow:
 *
 * | Item | Bytes |
 * |------|-------|
 * | list header (type 1) | version u8 = 1, name length u8 (1 to 240), name |
 * | entry (type 2) | version u8 = 1, list identifier (16 bytes), text length u16 (1 to 800), text |
 * | checked (type 3) | version u8 = 1, checked u8 (0 or 1) |
 *
 * Texts are strict UTF-8, already trimmed, and must pass [ListText]. Every decoder is total: anything else (a newer
 * version, a broken value, an oversized text) gives null and the item is skipped, never shown wrong. O(n) for n
 * bytes, at most [MAX_ENTRY_BYTES].
 */
object ListCodec {
    const val VERSION = 1
    private const val U8 = 0xFF
    private const val U16 = 0xFFFF

    private const val MIN_HEADER_BYTES = 3
    const val MAX_HEADER_BYTES = 2 + ListText.MAX_NAME_BYTES
    const val MAX_ENTRY_BYTES = 1 + MessageId.SIZE + 2 + ListText.MAX_ITEM_BYTES
    const val CHECK_BYTES = 2

    /** [name] must already be trimmed and valid ([ListText.nameProblem] null). */
    fun encodeHeader(name: String): ByteArray {
        require(name == name.trim() && ListText.nameProblem(name) == null) { "Invariant: valid name" }
        val bytes = name.toByteArray(Charsets.UTF_8)
        return ByteBuffer.allocate(2 + bytes.size).put(VERSION.toByte()).put(bytes.size.toByte()).put(bytes).array()
    }

    fun decodeHeader(bytes: ByteArray): String? {
        if (bytes.size !in MIN_HEADER_BYTES..MAX_HEADER_BYTES || (bytes[0].toInt() and U8) != VERSION) return null
        val length = bytes[1].toInt() and U8
        if (length != bytes.size - 2) return null
        return strict(bytes, 2, length)?.takeIf { it == it.trim() && ListText.nameProblem(it) == null }
    }

    /** [value]'s text must already be trimmed and valid ([ListText.itemProblem] null). */
    fun encodeEntry(value: EntryValue): ByteArray {
        require(value.text == value.text.trim() && ListText.itemProblem(value.text) == null) { "Invariant: valid text" }
        val text = value.text.toByteArray(Charsets.UTF_8)
        return ByteBuffer.allocate(1 + MessageId.SIZE + 2 + text.size)
            .put(VERSION.toByte())
            .put(value.list.bytes)
            .putShort(text.size.toShort())
            .put(text)
            .array()
    }

    fun decodeEntry(bytes: ByteArray): EntryValue? {
        val head = 1 + MessageId.SIZE + 2
        if (bytes.size !in head + 1..MAX_ENTRY_BYTES || (bytes[0].toInt() and U8) != VERSION) return null
        val buffer = ByteBuffer.wrap(bytes)
        buffer.get()
        val list = MessageId.fromBytes(ByteArray(MessageId.SIZE).also { buffer.get(it) }) ?: return null
        val length = buffer.getShort().toInt() and U16
        if (length != buffer.remaining()) return null
        val text = strict(bytes, head, length)?.takeIf { it == it.trim() && ListText.itemProblem(it) == null }
        return text?.let { EntryValue(list, it) }
    }

    fun encodeCheck(checked: Boolean): ByteArray = byteArrayOf(VERSION.toByte(), if (checked) 1 else 0)

    fun decodeCheck(bytes: ByteArray): Boolean? = when {
        bytes.size != CHECK_BYTES || (bytes[0].toInt() and U8) != VERSION -> null
        bytes[1].toInt() == 0 -> false
        bytes[1].toInt() == 1 -> true
        else -> null
    }

    /** [length] bytes of strict UTF-8 at [offset] (malformed or unmappable input is refused), or null. */
    private fun strict(bytes: ByteArray, offset: Int, length: Int): String? = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes, offset, length))
            .toString()
    } catch (_: CharacterCodingException) {
        null
    }
}
