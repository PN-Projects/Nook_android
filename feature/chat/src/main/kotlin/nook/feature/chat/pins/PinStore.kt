package nook.feature.chat.pins

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.chat.MessageId
import nook.core.shared.SharedEngine
import nook.core.shared.SharedLimits

/**
 * Chat pins (ADR-108) as an add-wins set over core:shared (CLAUDE.md rule 12): one item per pinned message, named by
 * the message's own identifier, whose value is only the pin time ([PinCodec]: 9 bytes). Both phones already hold the
 * message, so neither its text nor its media is ever in an operation; each phone derives the preview locally
 * ([MarkRules]). Pinning re-asserts presence, so a pin concurrent with the partner's unpin keeps the pin; two pins of
 * one message keep the later time. Operations ride the chat ratchet (rule 19); nothing here talks to the partner.
 *
 * Bound (ADR-108 item 3 and its amendment): this phone refuses to pin once it holds [PinLimits.MAX_PINS] pinned
 * messages of the current pairing (both phones' pins together), with PLATFORM_RESOURCE_EXHAUSTED, rather than unpinning
 * anything on its own. Two phones apart may each pin up to the bound, so up to twice as many can be present; each
 * phone then shows the newest [PinLimits.MAX_PINS] it holds, the same on both when both hold the same messages.
 *
 * Cost: reading is one bounded query of at most [PinLimits.READ] items and an O(n log n) sort; a pin adds one
 * primary-key read of at most [PinLimits.READ] messages; a write is one engine transaction. Local writes are
 * serialized, so the count check before a pin holds.
 */
class PinStore(
    private val engine: SharedEngine,
    private val marks: MarkStore,
    private val now: () -> Long,
) {
    private val writes = Mutex()

    /** Every pin read, newest pin first; what shows is worked out with the messages ([PinnedRow.of]). */
    val listing: Flow<PinListing> = engine.items(PinCollections.pins, PinLimits.READ).map(PinListing::of)

    /** Changes when a restore's shared hold is released (ADR-103): writes the hold refused are tried again. */
    val writable: Flow<Long> = engine.holdReleases

    /**
     * Pins message [id]; true when a pin was written, false when the message was pinned already (nothing is written, so
     * no "You pinned a message" line either: ADR-108 item 2, security review L3). PROTOCOL_INVALID_FIELD for an
     * identifier that is not a message identifier, a message that may not be pinned (a system line, deleted, an
     * imported archive row, or **one kept from an earlier pairing**, whose identifier would tell the partner when it
     * was written: security review H1), or a pairing that changed while pinning; PEER_NO_PARTNER without a verified
     * partner; STORAGE_NOT_FOUND when it is not on this phone; PLATFORM_RESOURCE_EXHAUSTED at the bound;
     * PEER_STATE_DIVERGED while a restore holds shared state; STORAGE_LOCKED while locked; STORAGE_IO when storage
     * does not answer in time (a retry is safe).
     *
     * The pin write is the only way a message identifier enters this phone's outgoing pin operations, so it fails
     * closed: the pairing is read first, the message is checked against it, and the write's own transaction refuses
     * the change unless the pairing is still the same (re-review L1: an unpairing between the check and the write
     * would otherwise leave the old message's identifier in the log for the next partner).
     *
     * The bound counts the pins this phone holds in the current pairing (re-review L2): a partner's pin of a message
     * not here neither shows nor blocks this phone. Pins past [PinLimits.READ] are never read, so that many present
     * items refuse a new pin whatever they name.
     */
    suspend fun pin(id: String): Outcome<Boolean> = bounded {
        val target = MessageId.parse(id)?.takeIf { it.text == id }
            ?: return@bounded failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        writes.withLock {
            val stamp = when (val read = engine.pairingStamp()) {
                is Outcome.Failure -> return@withLock failure(read.error.code)
                is Outcome.Success -> read.value ?: return@withLock failure(ErrorCode.PEER_NO_PARTNER)
            }
            val message = when (val found = marks.messages(listOf(id))) {
                is Outcome.Failure -> return@withLock failure(found.error.code)
                is Outcome.Success -> found.value.firstOrNull { it.id == id }
                    ?: return@withLock failure(ErrorCode.STORAGE_NOT_FOUND)
            }
            if (!MarkRules.pinnable(message)) return@withLock failure(ErrorCode.PROTOCOL_INVALID_FIELD)
            val pins = listing.first()
            val held = when (val rows = marks.messages(pins.ordered.map { it.messageId })) {
                is Outcome.Failure -> return@withLock failure(rows.error.code)
                is Outcome.Success -> PinnedRow.heldCount(pins, rows.value)
            }
            val full = held >= PinLimits.MAX_PINS || pins.present >= PinLimits.READ
            val value = PinCodec.encode(now().coerceAtLeast(0))
            var refused = false
            var wrote = false
            val written = engine.change(PinCollections.pins, guard = { tx -> tx.pairingStamp() == stamp }) {
                when {
                    item(target) != null -> Unit
                    full -> refused = true
                    else -> {
                        add(target, PinCollections.ITEM_PIN)
                        setValue(target, value)
                        wrote = true
                    }
                }
            }
            when {
                written is Outcome.Failure -> written
                refused -> failure(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED)
                else -> Outcome.Success(wrote)
            }
        }
    }

    /** Unpins [id] on both phones (at the next session when apart). Unpinning what is not pinned changes nothing. */
    suspend fun unpin(id: String): Outcome<Unit> = unpinAll(listOf(id))

    /**
     * Unpins every pinned one of [ids] (ADR-108 item 4: a message deleted for both, or removed when it disappeared).
     * Only pins present here are removed, in changes of at most [SharedLimits.MAX_CHANGE_OPS], so a long list of
     * deletions writes nothing for messages that were never pinned. O(k) engine work for k identifiers.
     */
    suspend fun unpinAll(ids: List<String>): Outcome<Unit> = bounded {
        val parsed = ids.asSequence().mapNotNull { MessageId.parse(it) }.distinct().toList()
        if (parsed.isEmpty()) return@bounded Outcome.Success(Unit)
        writes.withLock {
            var result: Outcome<Unit> = Outcome.Success(Unit)
            for (chunk in parsed.chunked(SharedLimits.MAX_CHANGE_OPS)) {
                val written = engine.change(PinCollections.pins) {
                    chunk.forEach { id -> if (item(id) != null) remove(id) }
                }
                if (written is Outcome.Failure) result = written
            }
            result
        }
    }

    private suspend fun <T> bounded(block: suspend () -> Outcome<T>): Outcome<T> =
        withTimeoutOrNull(PinLimits.WRITE_TIMEOUT_MILLIS) { block() } ?: failure(ErrorCode.STORAGE_IO)
}
