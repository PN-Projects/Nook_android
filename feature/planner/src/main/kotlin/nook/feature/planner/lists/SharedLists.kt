package nook.feature.planner.lists

import nook.core.protocol.chat.MessageId
import nook.core.protocol.shared.CollectionId
import nook.core.shared.SharedType

/**
 * The shared lists collection (ADR-094, PROTOCOL.md section 12.5). One singleton collection per pairing holds every
 * list: a header item per list, an entry item per list item, and a checked register per entry that was ever checked.
 * One collection rather than one per list, because the engine never deletes a collection row: lists created and
 * deleted over the years would otherwise use up the engine's collection quota, which every shared feature shares.
 *
 * The item-type set is frozen at {1, 2, 3}: the engine refuses an Add with any other item type for this collection
 * (as ADR-089 notes for sealed letters), so a new kind of item needs a new value version or a new collection type.
 */
object ListCollections {
    /** Shared lists with templates (COUPLE_FEATURES.md D1, FR-LD-9). */
    const val LISTS = 0x0202

    /** A list: its value is [ListCodec.encodeHeader]'s bytes, its position orders the lists. */
    const val ITEM_LIST = 1

    /** An item of a list: [ListCodec.encodeEntry] (its list and text); its position orders it within its list. */
    const val ITEM_ENTRY = 2

    /** Whether an entry is checked: [ListCodec.encodeCheck]; its identifier is [checkIdOf] the entry's. No position. */
    const val ITEM_CHECK = 3

    val lists: CollectionId = CollectionId.singleton(LISTS)

    val listType: SharedType = SharedType(LISTS, setOf(ITEM_LIST, ITEM_ENTRY, ITEM_CHECK))

    private const val LAST = MessageId.SIZE - 1
    private const val FLIP = 0x80

    /**
     * The identifier of an entry's checked register: the entry's with the top bit of its last byte flipped. An
     * involution, so the entry of a register is `checkIdOf(register)`. Separate registers for text and checked state
     * mean a rename on one phone and a check on the other both survive (ADR-094 item 2). O(1).
     */
    fun checkIdOf(id: MessageId): MessageId {
        val bytes = id.bytes
        bytes[LAST] = (bytes[LAST].toInt() xor FLIP).toByte()
        return checkNotNull(MessageId.fromBytes(bytes))
    }
}

/**
 * Bounds of shared lists (ENGINEERING_STANDARDS: nothing unbounded; ADR-094 item 5). This phone refuses its own write
 * past a bound with PLATFORM_RESOURCE_EXHAUSTED. Both phones may each reach a bound while apart, so what is shown is
 * up to twice the bound; beyond that, what the partner sent is truncated deterministically (the first ones in list
 * order, the same on both phones, since both hold the same state once synced).
 */
data class ListLimits(
    /** Present lists, both phones' together, at which a new list is refused. */
    val maxLists: Int = 32,
    /** Present items of one list at which another is refused. */
    val maxEntriesPerList: Int = 500,
    /** Present items of all lists together (they share one collection) at which another is refused. */
    val maxEntriesTotal: Int = 2_000,
) {
    init {
        require(maxLists in 1..MAX_LISTS_CAP) { "Invariant: list bound" }
        require(maxEntriesPerList in 1..maxEntriesTotal) { "Invariant: entry bound" }
        require(maxEntriesTotal <= MAX_ENTRIES_CAP) { "Invariant: total bound" }
    }

    val maxShownLists: Int get() = maxLists * 2
    val maxShownEntries: Int get() = maxEntriesPerList * 2

    companion object {
        private const val MAX_LISTS_CAP = 64

        /**
         * Entries and their checked registers, both phones' bounds together, plus headers, stay under the engine's
         * own item bound (SharedLimits.MAX_ITEMS, 10,000): 2 × 2,000 × 2 + 2 × 64 = 8,128.
         */
        private const val MAX_ENTRIES_CAP = 2_000
    }
}

/** Why a list name or item text is not acceptable; the screens show each as calm copy. */
enum class ListTextProblem { Empty, TooLong, Characters }

/**
 * Checks for list names and item texts (ADR-094 item 5): trimmed, 1 to [maxChars] code points and at most four bytes
 * each in UTF-8, and no control characters, direction overrides or isolates, line or paragraph separators, or lone
 * surrogates (they can make a text read differently than it is). O(t) for t characters.
 */
object ListText {
    const val MAX_NAME_CHARS = 60
    const val MAX_NAME_BYTES = MAX_NAME_CHARS * 4
    const val MAX_ITEM_CHARS = 200
    const val MAX_ITEM_BYTES = MAX_ITEM_CHARS * 4

    /** Null when [text] (already trimmed) is a valid list name. */
    fun nameProblem(text: String): ListTextProblem? = problem(text, MAX_NAME_CHARS, MAX_NAME_BYTES)

    /** Null when [text] (already trimmed) is a valid item text. */
    fun itemProblem(text: String): ListTextProblem? = problem(text, MAX_ITEM_CHARS, MAX_ITEM_BYTES)

    private fun problem(text: String, maxChars: Int, maxBytes: Int): ListTextProblem? = when {
        text.isEmpty() -> ListTextProblem.Empty
        text.codePointCount(0, text.length) > maxChars -> ListTextProblem.TooLong
        text.toByteArray(Charsets.UTF_8).size > maxBytes -> ListTextProblem.TooLong
        text.codePoints().anyMatch(::forbidden) -> ListTextProblem.Characters
        else -> null
    }

    private fun forbidden(point: Int): Boolean = Character.isISOControl(point) || point in BIDI_EMBEDDINGS ||
        point in BIDI_ISOLATES || point == LINE_SEPARATOR || point == PARAGRAPH_SEPARATOR ||
        point in Char.MIN_SURROGATE.code..Char.MAX_SURROGATE.code

    private val BIDI_EMBEDDINGS = 0x202A..0x202E
    private val BIDI_ISOLATES = 0x2066..0x2069
    private const val LINE_SEPARATOR = 0x2028
    private const val PARAGRAPH_SEPARATOR = 0x2029
}

/** One item of a list as the screens show it. Content: never logged ([toString] is redacted). */
class ListEntry(val id: MessageId, val text: String, val checked: Boolean) {
    override fun equals(other: Any?): Boolean =
        other is ListEntry && other.id == id && other.text == text && other.checked == checked

    override fun hashCode(): Int = (id.hashCode() * HASH + text.hashCode()) * HASH + checked.hashCode()

    override fun toString(): String = "ListEntry(redacted)"
}

/**
 * One list: its name, its readable items in order (at most [ListLimits.maxShownEntries]), and [present], every
 * present item of the list this phone could read the list of, so [truncated] tells the screen some are not shown.
 */
class SharedListView(val id: MessageId, val name: String, val entries: List<ListEntry>, val present: Int) {
    val done: Int get() = entries.count { it.checked }
    val truncated: Boolean get() = present > entries.size

    override fun equals(other: Any?): Boolean = other is SharedListView && other.id == id && other.name == name &&
        other.entries == entries && other.present == present

    override fun hashCode(): Int =
        ((id.hashCode() * HASH + name.hashCode()) * HASH + entries.hashCode()) * HASH + present

    override fun toString(): String = "SharedListView(redacted)"
}

private const val HASH = 31
