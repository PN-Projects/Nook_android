package nook.feature.intimacy

import nook.core.protocol.chat.MessageId
import nook.core.protocol.shared.CollectionId
import nook.core.shared.SharedType

/**
 * The shared collection types of Intimacy Mode (ADR-109, ADR-121, PROTOCOL.md section 12.5). The range 0x0601 to
 * 0x060F is reserved for Intimacy Mode alone. Every type is a singleton collection per pairing and its item-type set
 * is frozen: new phases use the value's version byte, never a new item type.
 *
 * Only [KEYS] carries a value in the clear (a public key, the invitation). Every other value is sealed under the pair
 * key, which exists only while both phones have the mode on, so nothing outside feature:intimacy can read it.
 */
internal object IntimacyCollections {
    /** One register per author: the X25519 public key of that phone's Intimacy tier, present while it is shared. */
    const val KEYS = 0x0601

    /** Co-edited: the current activity (item 1) and its card position (item 2). Sealed. */
    const val ACTIVITY = 0x0602

    /** One register per author: heat level and the stance in the current activity (joined, paused, stopped). */
    const val STANCE = 0x0603

    /** One register per author: this phone's boundaries exchange (the mutual-match rounds). Sealed. */
    const val BOUNDARIES = 0x0604

    /** Add-wins set: sparks, notes and invitations (item 1) and replies to invitations (item 2). Sealed. */
    const val NOTES = 0x0605

    /** Add-wins set: the couple's own question cards (ADR-121 item 3). Sealed, padded to one size. */
    const val CARDS = 0x0606

    /**
     * Add-wins set: photos on their way into the partner's Just us gallery (ADR-121 item 2), one item per chunk.
     * Sealed, padded to one size; the receiving phone removes every chunk once the photo is stored under its own
     * Intimacy key.
     */
    const val GALLERY = 0x0607

    const val ITEM_KEY = 1
    const val ITEM_SESSION = 1
    const val ITEM_POSITION = 2
    const val ITEM_STANCE = 1
    const val ITEM_BOUNDARIES = 1
    const val ITEM_NOTE = 1
    const val ITEM_REPLY = 2
    const val ITEM_CARD = 1
    const val ITEM_CHUNK = 1

    val keys: CollectionId = CollectionId.singleton(KEYS)
    val activity: CollectionId = CollectionId.singleton(ACTIVITY)
    val stance: CollectionId = CollectionId.singleton(STANCE)
    val boundaries: CollectionId = CollectionId.singleton(BOUNDARIES)
    val notes: CollectionId = CollectionId.singleton(NOTES)
    val cards: CollectionId = CollectionId.singleton(CARDS)
    val gallery: CollectionId = CollectionId.singleton(GALLERY)

    /** The collections whose values are sealed under the pair key: everything shared once both are on. */
    val content: List<CollectionId> = listOf(activity, stance, boundaries, notes, cards, gallery)

    /** The registrations the app's `Set<SharedType>` multibinding receives. */
    val sharedTypes: List<SharedType> = listOf(
        SharedType(KEYS, setOf(ITEM_KEY), ownerWritten = true),
        SharedType(ACTIVITY, setOf(ITEM_SESSION, ITEM_POSITION)),
        SharedType(STANCE, setOf(ITEM_STANCE), ownerWritten = true),
        SharedType(BOUNDARIES, setOf(ITEM_BOUNDARIES), ownerWritten = true),
        SharedType(NOTES, setOf(ITEM_NOTE, ITEM_REPLY)),
        SharedType(CARDS, setOf(ITEM_CARD)),
        SharedType(GALLERY, setOf(ITEM_CHUNK)),
    )

    /** The fixed identifiers of the activity's two co-edited registers. */
    val sessionItem: MessageId = fixedId(1)
    val positionItem: MessageId = fixedId(2)

    private fun fixedId(last: Int): MessageId =
        checkNotNull(MessageId.fromBytes(ByteArray(MessageId.SIZE).also { it[MessageId.SIZE - 1] = last.toByte() }))
}
