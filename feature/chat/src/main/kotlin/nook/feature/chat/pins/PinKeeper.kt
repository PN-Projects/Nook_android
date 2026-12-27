package nook.feature.chat.pins

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import nook.core.common.result.Outcome

/**
 * Keeps pins true to the chat on this phone (ADR-108 items 6 and 7, and the amendment), for the life of the process:
 * - each pin of the partner's not announced before becomes a local line ([announce]: the chat engine's single writer,
 *   which checks again in its transaction). Only pins of a message this phone holds in the current pairing are
 *   offered (security review H1 and L2), so a pin naming an earlier partner's message, or one not here, writes nothing;
 *   a pin whose message arrives later is offered once it arrives;
 * - a pinned message that reads as deleted for both is unpinned (a pin that met a deletion while the phones were
 *   apart, or one the partner made of a message this phone had deleted). Deletions this phone sees happen are
 *   unpinned at once by the chat engine's callback; this covers the rest;
 * - a pinned message removed when its disappearing time came is unpinned from the record the sweep wrote in the same
 *   transaction ([PinForget], review L1), retried with backoff and again on unlock until the unpin went through.
 *
 * While a restore holds shared state (ADR-103) pins are co-edited, so every unpin is refused (PEER_STATE_DIVERGED): the
 * record stays as it is, and both the record and the deleted pins are tried again when the hold is released
 * ([PinStore.writable]).
 *
 * Both phones do the same, and removing twice is harmless, so the pins converge. Cost: per change of the pins, one
 * O(n log n) listing (n ≤ [PinLimits.READ]); per change of the message table while pins exist, two primary-key reads
 * of at most [PinLimits.MAX_PINS] rows; per change of the record, one unpin of at most [PinForget.MAX] pins.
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
            pins.listing.map { it.partnerPins }
                .distinctUntilChanged()
                .flatMapLatest { ids -> held(ids) }
                .distinctUntilChanged()
                .collect { ids -> if (ids.isNotEmpty()) announce(ids) }
        }
        launch {
            pins.listing.map { listing -> listing.ordered.map { it.messageId } }
                .distinctUntilChanged()
                .flatMapLatest { ids -> marks.observe(ids) }
                .map { rows -> rows.filter { MarkRules.preview(it) == MarkPreview.Deleted }.map { it.id } }
                .distinctUntilChanged()
                // Tried again when a restore's hold is released: the hold refuses the unpin (ADR-103).
                .combine(pins.writable) { gone, _ -> gone }
                .collect { gone -> if (gone.isNotEmpty()) pins.unpinAll(gone) }
        }
        launch {
            marks.toForget().distinctUntilChanged()
                .combine(pins.writable) { ids, _ -> ids }
                .collectLatest { ids -> if (ids.isNotEmpty()) forget(ids) }
        }
    }

    /** Of [ids], in their order, those whose message this phone holds in the current pairing and may be pinned. */
    private fun held(ids: List<String>) = if (ids.isEmpty()) {
        flowOf(emptyList())
    } else {
        marks.observe(ids).map { rows ->
            val pinnable = rows.asSequence().filter(MarkRules::pinnable).map { it.id }.toHashSet()
            ids.filter { it in pinnable }
        }
    }

    /**
     * Unpins [ids] and takes them off the record, retrying a failure ([PinLimits.FORGET_ATTEMPTS] tries, backing off
     * from [PinLimits.FORGET_BACKOFF_MILLIS]); after that the record waits for its next change or an unlock.
     */
    private suspend fun forget(ids: List<String>) {
        var wait = PinLimits.FORGET_BACKOFF_MILLIS
        repeat(PinLimits.FORGET_ATTEMPTS) {
            if (pins.unpinAll(ids) is Outcome.Success && marks.forgotten(ids) is Outcome.Success) return
            delay(wait)
            wait *= 2
        }
    }
}

/**
 * The chat engine's hooks for pins and stars (ADR-108), joined once when the engine is made. O(k) per call for k
 * messages gone, bounded by the stores' chunking.
 */
class ChatMarkHooks(private val pins: PinStore, private val marks: MarkStore, private val stars: StarStore) {
    /**
     * A message deleted for both or gone when it disappeared takes its pin and star with it. One bounded queue drained
     * by one coroutine (review L1), never a coroutine per event: past [PinLimits.GONE_QUEUE] waiting reports the
     * oldest is dropped, which loses nothing durable (a deleted message is unpinned by [PinKeeper], a removed one by
     * the sweep's record, and its star went with the row by the foreign key).
     */
    fun forgetter(scope: CoroutineScope): (List<String>) -> Unit {
        val gone = Channel<List<String>>(PinLimits.GONE_QUEUE, BufferOverflow.DROP_OLDEST)
        scope.launch {
            for (ids in gone) {
                pins.unpinAll(ids)
                stars.unstar(ids)
            }
        }
        return { ids -> if (ids.isNotEmpty()) gone.trySend(ids.toList()) }
    }

    /** Lines for the partner's pins, and unpinning of messages deleted while apart, for the life of [scope]. */
    fun keep(scope: CoroutineScope, announce: suspend (List<String>) -> Unit) {
        scope.launch { PinKeeper(pins, marks, announce).run() }
    }
}
