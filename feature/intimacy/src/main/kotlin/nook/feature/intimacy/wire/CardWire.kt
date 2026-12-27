package nook.feature.intimacy.wire

import nook.core.games.DeckFormat

/**
 * One of the couple's own question cards (INTIMACY_MODE.md section 3.4, FR-INT-9, ADR-121 item 3): a heat level and
 * 1 to [CardWire.MAX_TEXT_CHARS] characters under core:games' card text rules. The couple may label a card with any of
 * the four levels; the app never reads, judges or uploads the text.
 */
internal class CustomCard(val level: HeatLevel, val text: String) {
    fun isValid(): Boolean = CardWire.validText(text)

    override fun toString(): String = "CustomCard(redacted)"
}

/**
 * The plaintext of a 0x0606 value before it is sealed under the pair key: `version (1) || level (u8) || length (u16) ||
 * UTF-8 text`, zero-padded to [PLAIN_SIZE] so the sealed size says nothing about the level or the length (as the notes
 * of ADR-109 item 7). Total: [decode] gives a card or null, never an exception. O(size).
 */
internal object CardWire {
    const val VERSION = 1
    const val MAX_TEXT_CHARS = DeckFormat.MAX_TEXT
    const val MAX_TEXT_BYTES = MAX_TEXT_CHARS * 4
    private const val HEADER = 4
    const val PLAIN_SIZE = HEADER + MAX_TEXT_BYTES

    /** Card text: core:games' rules (trimmed, no controls, line breaks, direction overrides or isolates), bounded. */
    fun validText(text: String): Boolean = DeckFormat.safeText(text) &&
        text.codePointCount(0, text.length) <= MAX_TEXT_CHARS &&
        text.toByteArray(Charsets.UTF_8).size <= MAX_TEXT_BYTES

    fun encode(card: CustomCard): ByteArray {
        require(card.isValid()) { "Invariant: card text" }
        val text = card.text.toByteArray(Charsets.UTF_8)
        val plain = ByteWriter().apply {
            u8(VERSION)
            u8(card.level.code)
            u16(text.size)
            bytes(text)
        }.toByteArray()
        text.fill(0)
        return plain.copyOf(PLAIN_SIZE).also { plain.fill(0) }
    }

    @Suppress("ReturnCount") // A total parser: each bound is its own refusal.
    fun decode(bytes: ByteArray): CustomCard? {
        if (bytes.size != PLAIN_SIZE) return null
        val reader = ByteReader(bytes)
        if (reader.u8() != VERSION) return null
        val level = reader.u8()?.let(HeatLevel::of) ?: return null
        val length = reader.u16() ?: return null
        if (length > MAX_TEXT_BYTES) return null
        val raw = reader.bytes(length) ?: return null
        if (!reader.restIsZero()) return null
        val text = Utf8.strict(raw) ?: return null
        return CustomCard(level, text).takeIf { it.isValid() }
    }
}
