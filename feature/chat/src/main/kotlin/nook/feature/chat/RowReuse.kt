package nook.feature.chat

/**
 * Structural sharing between two reads of the conversation window (ADR-111).
 *
 * Returns this list with every element that equals the previous window's element of the same id replaced by that
 * previous instance; if every element was reused in the same order and the sizes match, the previous list itself.
 * Compose then skips an unchanged bubble by a reference check, and anything remembered against a row (a decoded
 * thumbnail, an open viewer's file reference) stays valid while that row is unchanged.
 *
 * Complexity: O(n + m) time and O(m) extra space for n new and m previous rows (one hash map of the previous window,
 * one equality check per new row). Ids are unique within a window; were one repeated, the later previous row wins,
 * which only costs a missed reuse, never a wrong row: a row is reused only when it is equal.
 *
 * [carry] is given a changed row and the previous row of the same id, and may return the changed row with unchanged
 * parts taken from the previous one (it must return a value equal to the changed row).
 */
internal fun <T : Any> List<T>.reuseUnchanged(
    previous: List<T>,
    id: (T) -> Any,
    carry: (old: T, row: T) -> T = { _, row -> row },
): List<T> {
    if (isEmpty() || previous.isEmpty()) return this
    val before = HashMap<Any, T>(previous.size * 2)
    previous.forEach { before[id(it)] = it }
    var allReused = size == previous.size
    val shared = ArrayList<T>(size)
    forEachIndexed { index, row ->
        val old = before[id(row)]
        val kept = when {
            old == null -> row
            old == row -> old
            else -> carry(old, row)
        }
        if (kept !== previous.getOrNull(index)) allReused = false
        shared += kept
    }
    return if (allReused) previous else shared
}

/**
 * [reuseUnchanged] for conversation rows, by message id. O(n + m), plus one thumbnail comparison per changed row with
 * an attachment.
 *
 * A changed row keeps the previous row's attachment when that is equal (a reaction or a receipt changed), so the
 * media bubble is skipped too; otherwise it takes the previous thumbnail array when the bytes are the same (a
 * transfer step changed only the progress). The thumbnail memory is keyed by that array's identity (ADR-111), so a
 * picture in transfer is decoded once, not once per progress step (security review, ADR-111 item 5).
 */
internal fun List<ChatItem>.reuseUnchanged(previous: List<ChatItem>): List<ChatItem> =
    reuseUnchanged(previous, { it.id }, ::carryUnchangedParts)

private fun carryUnchangedParts(old: ChatItem, row: ChatItem): ChatItem {
    val before = old.attachment ?: return row
    val now = row.attachment ?: return row
    if (before === now) return row
    if (before == now) return row.copy(attachment = before)
    now.shareThumbnailWith(before)
    return row
}

/**
 * The conversation window for one StateFlow (ADR-111). It keeps the last window it produced, so a read after the
 * upstream restarted (`SharingStarted.WhileSubscribed`, on returning to the conversation) is shared against that
 * window: unchanged rows keep their instances across the restart and the StateFlow sees an equal list, never an empty
 * one in between. A `runningFold` seed was emitted on every restart, which flashed an empty conversation, lost the
 * scroll anchor, marked messages read that were not on screen and released the secure window for a frame (security
 * review, ADR-111 item 4).
 *
 * Confined to the single upstream collection of that StateFlow: sharing runs one collection at a time and joins the
 * cancelled one before starting the next, so [next] never runs concurrently. O(n + m) per window as [reuseUnchanged].
 */
internal class ReusedWindows<T : Any>(private val share: (rows: List<T>, previous: List<T>) -> List<T>) {
    @Volatile
    private var last: List<T> = emptyList()

    fun next(rows: List<T>): List<T> = share(rows, last).also { last = it }
}
