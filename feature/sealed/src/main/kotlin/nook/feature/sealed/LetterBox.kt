package nook.feature.sealed

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.chat.MessageId
import nook.core.protocol.sealed.SealedCodec
import nook.core.protocol.sealed.SealedLetter
import nook.core.protocol.shared.CollectionId
import nook.core.shared.SharedEngine
import nook.core.shared.SharedType

/**
 * The sealed collection (ADR-089, PROTOCOL.md section 12.5): one singleton shared collection holding the letters of
 * both partners. The shared engine carries it inside the chat ratchet (rule 19), keeps it in the encrypted database
 * on both phones and delivers it when the phones next meet (rule 12: no sync of its own).
 */
object SealedCollection {
    val ID: CollectionId = CollectionId.singleton(SealedCodec.COLLECTION_TYPE)

    /** Registered with the shared engine through the app's `Set<SharedType>` multibinding (SealedModule). */
    val TYPE: SharedType = SharedType(SealedCodec.COLLECTION_TYPE, setOf(SealedCodec.ITEM_LETTER))

    /** Letters read from the collection at most, both partners together. */
    const val MAX_LETTERS = 256

    /** Letters this phone may have in the collection at once: half, so the partner's always fit. */
    const val MAX_OWN = MAX_LETTERS / 2
}

/** Where letters live and travel; the shared collection in the app, an in-memory engine in tests. */
interface LetterBox {
    /** Every letter of both partners, at most [SealedCollection.MAX_LETTERS]; unreadable ones are skipped. */
    val letters: Flow<List<Letter>>

    /** Seals [letter] for the partner; it travels at the next session. Its new identifier on success. */
    suspend fun put(letter: SealedLetter): Outcome<MessageId>

    /** Removes [id] from both phones. */
    suspend fun delete(id: MessageId): Outcome<Unit>
}

/**
 * [LetterBox] over the shared engine. Sent and received are told apart by who wrote the value
 * ([nook.core.shared.CollectionItem.valueByPartner]), which comes from the authenticated session, never from the
 * letter itself. O(n) per emission for n letters.
 */
class SharedLetterBox(private val engine: SharedEngine) : LetterBox {
    override val letters: Flow<List<Letter>> =
        engine.items(SealedCollection.ID, SealedCollection.MAX_LETTERS).map { items ->
            items.mapNotNull { item ->
                val bytes = item.value?.takeIf { item.type == SealedCodec.ITEM_LETTER } ?: return@mapNotNull null
                when (val decoded = SealedCodec.decode(bytes)) {
                    is Outcome.Failure -> null
                    is Outcome.Success -> Letter(item.id, decoded.value, received = item.valueByPartner)
                }
            }
        }

    override suspend fun put(letter: SealedLetter): Outcome<MessageId> {
        val bytes = SealedCodec.encode(letter) ?: return failure(ErrorCode.PROTOCOL_OVERSIZE)
        val id = engine.newItemId()
        // The engine keeps its own copy of the value; this one is cleared once written.
        val written = try {
            engine.change(SealedCollection.ID) {
                add(id, SealedCodec.ITEM_LETTER)
                setValue(id, bytes)
            }
        } finally {
            bytes.fill(0)
        }
        return when (written) {
            is Outcome.Failure -> written
            is Outcome.Success -> Outcome.Success(id)
        }
    }

    override suspend fun delete(id: MessageId): Outcome<Unit> = engine.change(SealedCollection.ID) { remove(id) }
}
