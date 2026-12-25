package nook.feature.chat.pins

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Keeps pins true to the chat on this phone (ADR-108 items 4 and 5), for the life of the process:
 * - each pin of the partner's not announced before becomes a local line ([announce]: the chat engine's single writer);
 * - a pinned message that reads as deleted for both is unpinned (a pin that met a deletion while the phones were
 *   apart, or one the partner made of a message this phone had deleted). Deletions this phone sees happen are
 *   unpinned at once by the chat engine's callback; this covers the rest.
 *
 * Both phones do the same, and removing twice is harmless, so the pins converge. Cost: per change of the pins, one
 * O(n log n) listing (n ≤ [PinLimits.READ]); per change of the message table while pins exist, one primary-key read
 * of at most [PinLimits.MAX_PINS] rows.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PinKeeper(
    private val pins: PinStore,
    private val marks: MarkStore,
    private val announce: suspend (List<String>) -> Unit,
) {
    /** Runs until cancelled. */
    suspend fun run() = coroutineScope {
        launch {
            pins.listing.map { it.partnerPins }.distinctUntilChanged().collect { ids ->
                if (ids.isNotEmpty()) announce(ids)
            }
        }
        launch {
            pins.listing.map { listing -> listing.shown.map { it.messageId } }
                .distinctUntilChanged()
                .flatMapLatest { ids -> marks.observe(ids) }
                .map { rows -> rows.filter { MarkRules.preview(it) == MarkPreview.Deleted }.map { it.id } }
                .distinctUntilChanged()
                .collect { gone -> if (gone.isNotEmpty()) pins.unpinAll(gone) }
        }
    }
}

/**
 * The chat engine's hooks for pins and stars (ADR-108), joined once when the engine is made. O(k) per call for k
 * messages gone, bounded by the stores' chunking.
 */
class ChatMarkHooks(private val pins: PinStore, private val marks: MarkStore, private val stars: StarStore) {
    /** A message deleted for both or gone when it disappeared takes its pin and star with it. */
    fun forgetter(scope: CoroutineScope): (List<String>) -> Unit = { ids ->
        scope.launch {
            pins.unpinAll(ids)
            stars.unstar(ids)
        }
    }

    /** Lines for the partner's pins, and unpinning of messages deleted while apart, for the life of [scope]. */
    fun keep(scope: CoroutineScope, announce: suspend (List<String>) -> Unit) {
        scope.launch { PinKeeper(pins, marks, announce).run() }
    }
}
