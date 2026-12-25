package nook.feature.planner.lists

import nook.core.protocol.chat.MessageId
import nook.core.shared.CollectionItem

/**
 * Every list as this phone holds it, decoded from the lists collection (ADR-094).
 *
 * - [lists]: readable lists in collection order (position, then identifier), at most [ListLimits.maxShownLists];
 *   each with its readable items in list order, at most [ListLimits.maxShownEntries]. Both phones hold the same
 *   items once synced and the order is total, so what is cut off is the same on both (deterministic truncation).
 * - [presentLists] and [presentEntries]: every present header and entry, unreadable ones included, which is what
 *   the store's bounds count.
 * - [orphans]: entries whose list is gone and checked registers whose entry is gone (a deletion concurrent with an
 *   add or a check on the other phone), at most [MAX_ORPHANS], for [ListStore.sweep].
 */
class ListsSnapshot internal constructor(
    val lists: List<SharedListView>,
    val presentLists: Int,
    val presentEntries: Int,
    internal val orphans: List<Orphan>,
    private val limits: ListLimits,
) {
    private val byId: Map<MessageId, SharedListView> = lists.associateBy { it.id }

    fun list(id: MessageId): SharedListView? = byId[id]

    /** True when [ListStore.createList] would not refuse for the count. */
    val canAddList: Boolean get() = presentLists < limits.maxLists

    /** True when [ListStore.addEntry] to [list] would not refuse for a count. */
    fun canAddEntry(list: SharedListView): Boolean =
        list.present < limits.maxEntriesPerList && presentEntries < limits.maxEntriesTotal

    /** An item to collect: [id] is the item to remove; [list] is the list whose absence makes an entry an orphan. */
    internal class Orphan(val id: MessageId, val list: MessageId?)

    companion object {
        const val MAX_ORPHANS = 256

        val EMPTY: ListsSnapshot = ListsSnapshot(emptyList(), 0, 0, emptyList(), ListLimits())

        /**
         * Decodes [items] (the collection in list order). O(n) time and space for n items, which the engine's read
         * limit bounds; values are decoded once each.
         */
        fun of(items: List<CollectionItem>, limits: ListLimits): ListsSnapshot {
            val parts = Parts.of(items)
            val grouped = LinkedHashMap<MessageId, MutableList<ListEntry>>()
            val counts = HashMap<MessageId, Int>()
            parts.headers.forEach { grouped[it.first] = ArrayList() }
            val orphans = ArrayList<Orphan>()
            for ((id, value) in parts.entries) {
                val shown = grouped[value.list]
                if (shown == null) {
                    if (orphans.size < MAX_ORPHANS) orphans += Orphan(id, value.list)
                    continue
                }
                counts[value.list] = (counts[value.list] ?: 0) + 1
                if (shown.size < limits.maxShownEntries) shown += ListEntry(id, value.text, parts.checks[id] == true)
            }
            for (check in parts.strayChecks) {
                if (orphans.size < MAX_ORPHANS) orphans += Orphan(check, null)
            }
            val lists = parts.headers.asSequence()
                .mapNotNull { (id, name) ->
                    name?.let { SharedListView(id, it, grouped.getValue(id), counts[id] ?: 0) }
                }
                .take(limits.maxShownLists)
                .toList()
            return ListsSnapshot(lists, parts.headers.size, parts.presentEntries, orphans, limits)
        }
    }

    /** The collection split by item type in one pass. */
    private class Parts(
        val headers: List<Pair<MessageId, String?>>,
        val entries: List<Pair<MessageId, EntryValue>>,
        val checks: Map<MessageId, Boolean>,
        val strayChecks: List<MessageId>,
        val presentEntries: Int,
    ) {
        companion object {
            fun of(items: List<CollectionItem>): Parts {
                val headers = ArrayList<Pair<MessageId, String?>>()
                val entries = ArrayList<Pair<MessageId, EntryValue>>()
                val entryIds = HashSet<MessageId>()
                val checkIds = ArrayList<MessageId>()
                val checks = HashMap<MessageId, Boolean>()
                for (item in items) {
                    when (item.type) {
                        ListCollections.ITEM_LIST -> headers += item.id to item.value?.let(ListCodec::decodeHeader)
                        ListCollections.ITEM_ENTRY -> {
                            entryIds += item.id
                            item.value?.let(ListCodec::decodeEntry)?.let { entries += item.id to it }
                        }
                        ListCollections.ITEM_CHECK -> {
                            checkIds += item.id
                            val checked = item.value?.let(ListCodec::decodeCheck)
                            if (checked != null) checks[ListCollections.checkIdOf(item.id)] = checked
                        }
                        else -> Unit
                    }
                }
                val stray = checkIds.filter { ListCollections.checkIdOf(it) !in entryIds }
                return Parts(headers, entries, checks, stray, entryIds.size)
            }
        }
    }
}
