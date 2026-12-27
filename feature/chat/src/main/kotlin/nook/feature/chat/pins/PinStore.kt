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
 * Bound (ADR-108 item 3): this phone refuses to pin once [PinLimits.MAX_PINS] pins are present (both phones' together),
 * with PLATFORM_RESOURCE_EXHAUSTED, rather than unpinning anything on its own. Two phones apart may each pin up to
 * the bound, so up to twice as many can be present; both phones then show the same newest [PinLimits.MAX_PINS].
 *
 * Cost: reading is one bounded query of at most [PinLimits.READ] items and an O(n log n) sort; a write is one engine
 * transaction. Local writes are serialized, so the count check before a pin holds.
 */
class PinStore(
    private val engine: SharedEngine,
    private val marks: MarkStore,
    private val now: () -> Long,
) {
    private val writes = Mutex()

    /** The pins this phone shows, newest pin first. */
    val listing: Flow<PinListing> = engine.items(PinCollections.pins, PinLimits.READ).map(PinListing::of)

    /**
     * Pins message [id]; true when a pin was written, false when the message was pinned already (nothing is written, so
     * no "You pinned a message" line either: ADR-108 item 2, security review L3). PROTOCOL_INVALID_FIELD for an
     * identifier that is not a message identifier or a message that may not be pinned (a system line, deleted, an
     * imported archive row, or **one kept from an earlier pairing**, whose identifier would tell the partner when it
     * was written: security review H1); STORAGE_NOT_FOUND when it is not on this phone; PLATFORM_RESOURCE_EXHAUSTED at
     * the bound; STORAGE_LOCKED while locked; STORAGE_IO when storage does not answer in time (a retry is safe).
     *
     * The pin write is the only way a message identifier enters this phone's outgoing pin operations, so the pairing
     * check is made here, under the write lock, immediately before the write: it fails closed.
     */
    suspend fun pin(id: String): Outcome<Boolean> = bounded {
        val target = MessageId.parse(id)?.takeIf { it.text == id }
            ?: return@bounded failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        writes.withLock {
            val message = when (val found = marks.messages(listOf(id))) {
                is Outcome.Failure -> return@withLock failure(found.error.code)
                is Outcome.Success -> found.value.firstOrNull { it.id == id }
                    ?: return@withLock failure(ErrorCode.STORAGE_NOT_FOUND)
            }
            if (!MarkRules.pinnable(message)) return@withLock failure(ErrorCode.PROTOCOL_INVALID_FIELD)
            val full = !listing.first().canPin
            val value = PinCodec.encode(now().coerceAtLeast(0))
            var refused = false
            var wrote = false
            val written = engine.change(PinCollections.pins) {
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
