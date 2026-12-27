package nook.feature.intimacy

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import nook.core.common.error.ErrorCode
import nook.core.common.log.LogEvent
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.crypto.ConstantTime
import nook.core.crypto.primitive.Sha256
import nook.core.protocol.chat.MessageId
import nook.core.shared.CollectionItem
import nook.core.shared.SharedLimits
import nook.feature.intimacy.crypto.PairSeal
import nook.feature.intimacy.gallery.GalleryIndex
import nook.feature.intimacy.gallery.GalleryState
import nook.feature.intimacy.gallery.GalleryStore
import nook.feature.intimacy.gallery.PhotoClean
import nook.feature.intimacy.media.IntimacyMediaPort
import nook.feature.intimacy.wire.Chunk
import nook.feature.intimacy.wire.GalleryWire
import nook.feature.intimacy.wire.IntimacyWire
import nook.feature.intimacy.wire.Receipt

/** One photo as the gallery page lists it: no pixels, no thumbnail (everything is sensitive by default). */
internal class GalleryItemView(id: ByteArray, val state: GalleryState) {
    val id: ByteArray = id.copyOf()

    override fun toString(): String = "GalleryItemView(redacted)"
}

/** A partner's photo that arrived whole and waits for this person's Accept or Decline: its id only, nothing of it. */
internal class GalleryOfferView(id: ByteArray) {
    val id: ByteArray = id.copyOf()

    override fun toString(): String = "GalleryOfferView(redacted)"
}

/**
 * The gallery page's state: the photos (newest first), the partner's photos waiting for an answer ([offers]), whether
 * partner photos are held because incoming media is paused ([incomingPaused]), and whether an offer waits for room.
 */
internal class GalleryView(
    val items: List<GalleryItemView>,
    val offers: List<GalleryOfferView>,
    val incomingPaused: Boolean,
    val waitingForRoom: Boolean,
) {
    override fun toString(): String = "GalleryView(${items.size}, ${offers.size}, redacted)"

    companion object {
        val EMPTY = GalleryView(emptyList(), emptyList(), incomingPaused = false, waitingForRoom = false)
    }
}

/**
 * What the last gallery pass found from the partner: whole photos waiting for an answer ([offers], ids only) and
 * whether partner photos are held because incoming media is paused. In memory only; emptied when the tier closes.
 */
internal class GalleryInbox(offers: List<ByteArray>, val paused: Boolean) {
    val offers: List<ByteArray> = offers.map { it.copyOf() }

    override fun toString(): String = "GalleryInbox(${offers.size}, paused=$paused)"

    companion object {
        val EMPTY = GalleryInbox(emptyList(), paused = false)
    }
}

/**
 * The Just us gallery (INTIMACY_MODE.md section 3.7, FR-INT-11, ADR-121 item 2). Photos live only under the Intimacy
 * key tier ([GalleryStore]); a photo shared with the partner travels in pieces over collection 0x0607, each sealed
 * under the pair key and padded to one size, over the shared collections engine and so inside the chat ratchet (rules
 * 12 and 19).
 *
 * Nothing the partner sends is stored without this person's answer (FR-MEDIA-6). A photo whose pieces all arrived and
 * check out (agreeing pieces, SHA-256, a JPEG cleaned of metadata, at most PhotoPrep.MAX_SIDE pixels a side) is listed
 * as an offer while its pieces stay sealed in the shared table; [accept] stores it under this phone's own Intimacy key
 * and [decline] removes it unopened. While "Pause incoming media" is on ([IntimacyMediaPort]) a pass opens none of the
 * partner's values (re-review L2): their pieces are held on this phone, sealed and unopened, and nothing is offered or
 * accepted; the partner's answers about this person's own photos wait unopened too, so none of those is settled
 * meanwhile. An answer (or a broken photo) is a sealed receipt, the same item
 * type and size as a piece, written before the pieces are removed for both phones: the sender shows "Sent" only on a
 * stored receipt and "Not delivered" otherwise, never merely because its pieces are gone.
 *
 * Bounds: [GalleryIndex.MAX_ITEMS] photos here; [MAX_IN_FLIGHT] own photos on their way at once (so at most 2 × 207
 * pieces from each phone); [READ] items read per pass. A pass ([step]) opens every item it reads (only this phone's own
 * while paused): O(n) for n up to [READ] values of at most 2 KB each, plus O(size) to assemble, hash and check a photo
 * not checked before.
 */
internal class SpaceGallery(
    private val core: SpaceCore,
    private val store: GalleryStore,
    private val media: IntimacyMediaPort,
) {
    /** Asks for a pass ([refresh]): the page came on screen, and the pause may have been turned off meanwhile. */
    private val wakes = MutableStateFlow(0L)

    /** The page's view while open (empty while locked or before the index is read). */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun view(): Flow<GalleryView> = core.mode.flatMapLatest { m ->
        val u = (m as? Mode.Open)?.unlocked ?: return@flatMapLatest flowOf(GalleryView.EMPTY)
        combine(u.gallery, u.inbox) { index, inbox ->
            val list = index?.entries.orEmpty().asReversed().map { GalleryItemView(it.id, it.state) }
            val offers = inbox.offers.map(::GalleryOfferView)
            GalleryView(list, offers, inbox.paused, waitingForRoom = index?.full == true && offers.isNotEmpty())
        }
    }

    /** Looks at the partner's photos again soon (the page came on screen). Never blocks. */
    fun refresh() {
        wakes.update { it + 1 }
    }

    /** Keeps [photo] (JPEG) in this phone's gallery only. */
    suspend fun keep(photo: ByteArray): Outcome<Unit> = core.withOpen { u ->
        val clean = PhotoClean.clean(photo)
        if (clean is Outcome.Failure) return@withOpen clean
        val bytes = (clean as Outcome.Success).value
        try {
            put(u, core.random.nextBytes(GalleryWire.ID_SIZE), bytes, GalleryState.Kept)
        } finally {
            bytes.fill(0)
        }
    }

    /**
     * Keeps [photo] (JPEG) here and offers it to the partner's gallery. PEER_ILLEGAL_TRANSITION unless both share the
     * space; PLATFORM_RESOURCE_EXHAUSTED with [MAX_IN_FLIGHT] photos still on their way or a full gallery.
     */
    suspend fun send(photo: ByteArray): Outcome<Unit> = core.withTogether { u, seal, _ ->
        val index = index(
            u
        ).let { if (it is Outcome.Failure) return@withTogether it else (it as Outcome.Success).value }
        if (index.full || index.entries.count { it.state == GalleryState.Sending } >= MAX_IN_FLIGHT) {
            return@withTogether failure(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED)
        }
        val clean = PhotoClean.clean(photo)
        if (clean is Outcome.Failure) return@withTogether clean
        val bytes = (clean as Outcome.Success).value
        try {
            val id = core.random.nextBytes(GalleryWire.ID_SIZE)
            val kept = put(u, id, bytes, GalleryState.Sending)
            if (kept is Outcome.Failure) return@withTogether kept
            val sent = writePieces(seal, id, bytes)
            // Not sent: it stays kept here only, and nothing of it is left half-written in the shared tables.
            if (sent is Outcome.Failure) setState(u, id, GalleryState.Kept)
            sent
        } finally {
            bytes.fill(0)
        }
    }

    /**
     * Stores the partner's photo [id] (an offer) under this phone's own key, then answers with a stored receipt and
     * removes its pieces for both. PEER_ILLEGAL_TRANSITION while incoming media is paused or not together;
     * PLATFORM_RESOURCE_EXHAUSTED with a full gallery; STORAGE_NOT_FOUND when it is no longer waiting. A photo that
     * no longer checks out is answered as not stored, removed unseen, and its failure returned.
     */
    suspend fun accept(id: ByteArray): Outcome<Unit> = core.withTogether { u, seal, _ ->
        if (media.incomingPaused()) return@withTogether failure(ErrorCode.PEER_ILLEGAL_TRANSITION)
        val index = when (val loaded = index(u)) {
            is Outcome.Failure -> return@withTogether loaded
            is Outcome.Success -> loaded.value
        }
        val shared = readShared(seal, openPartner = true)
        try {
            val group = shared.pieces.filter { it.item.valueByPartner && it.chunk.photo.contentEquals(id) }
            val answered = shared.receipts.any { !it.item.valueByPartner && it.receipt.photo.contentEquals(id) }
            when {
                group.isEmpty() -> failure(ErrorCode.STORAGE_NOT_FOUND).also { dropOffer(u, id) }
                // Already here (the next pass tidies its pieces), or an id this phone uses: nothing to store.
                index.find(id) != null -> Outcome.Unit.also { dropOffer(u, id) }
                index.full -> failure(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED)
                else -> storeOffer(u, seal, id, group, answered)
            }
        } finally {
            shared.wipe()
        }
    }

    /** Declines the partner's photo [id]: a not-stored receipt, then its pieces are removed for both, never opened. */
    suspend fun decline(id: ByteArray): Outcome<Unit> = core.withTogether { u, seal, _ ->
        val shared = readShared(seal, openPartner = true)
        try {
            val group = shared.pieces.filter { it.item.valueByPartner && it.chunk.photo.contentEquals(id) }
            val answered = shared.receipts.any { !it.item.valueByPartner && it.receipt.photo.contentEquals(id) }
            dropOffer(u, id)
            if (group.isEmpty()) Outcome.Unit else finish(seal, id, stored = false, group, answered)
        } finally {
            shared.wipe()
        }
    }

    /** Opens photo [id] into memory for the hold-to-view viewer; the caller zeroes it once drawn. */
    suspend fun read(id: ByteArray): Outcome<ByteArray> = core.actionOf {
        val u = (core.mode.value as? Mode.Open)?.unlocked ?: return@actionOf failure(ErrorCode.STORAGE_LOCKED)
        val index = index(u).let { if (it is Outcome.Failure) return@actionOf it else (it as Outcome.Success).value }
        withContext(core.io) { store.read(index, id) }
    }

    /**
     * Deletes photo [id] on this phone by crypto-shredding. A photo of this person's still on its way is taken back
     * too (its pieces leave the shared tables, best effort). A photo already on the partner's phone stays there: the
     * partner deletes their own copy.
     */
    suspend fun delete(id: ByteArray): Outcome<Unit> = core.withOpen { u ->
        val index = index(u).let { if (it is Outcome.Failure) return@withOpen it else (it as Outcome.Success).value }
        val entry = index.find(id) ?: return@withOpen Outcome.Unit
        if (entry.state == GalleryState.Sending) core.outcome(TAKE_BACK_FAILED, removePieces(own = true, photo = id))
        when (val next = withContext(core.io) { store.delete(u.opened.key, index, id) }) {
            is Outcome.Failure -> next
            is Outcome.Success -> Outcome.Unit.also { u.keepGallery(next.value) }
        }
    }

    /** Receives the partner's photos and settles this phone's own, whenever open and together. Runs for the life. */
    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun run() {
        core.mode.flatMapLatest { m ->
            val u = (m as? Mode.Open)?.unlocked ?: return@flatMapLatest emptyFlow()
            combine(core.keys.view, core.engine.items(IntimacyCollections.gallery, READ), wakes) { k, items, _ ->
                Triple(u, k, items)
            }
        }.collect { (u, k, items) ->
            val partner = k.partner?.let(IntimacyWire::decodeKey)
            if (partner == null || !core.mineIs(k, u.publicKey)) {
                publish(u, GalleryInbox.EMPTY)
                core.outcome(FAILED, core.action { index(u).let { if (it is Outcome.Failure) it else Outcome.Unit } })
                return@collect
            }
            // The emission only wakes the step: it reads the items again under the action lock, so a photo written
            // by a send that held the lock meanwhile is never taken for one that has left (and taken back).
            val sending = u.gallery.value?.entries?.any { it.state == GalleryState.Sending } == true
            if (items.isNotEmpty() || sending || u.inbox.value.offers.isNotEmpty()) {
                core.outcome(FAILED, core.action { step(u, partner) })
            } else {
                publish(u, GalleryInbox.EMPTY)
                core.outcome(FAILED, core.action { index(u).let { if (it is Outcome.Failure) it else Outcome.Unit } })
            }
        }
    }

    private suspend fun step(u: Unlocked, partner: ByteArray): Outcome<Unit> {
        if (u.closed) return Outcome.Unit
        val seal = u.sealFor(partner) ?: return failure(ErrorCode.CRYPTO_KEY_UNAVAILABLE)
        val index = index(u).let { if (it is Outcome.Failure) return it else (it as Outcome.Success).value }
        // Re-review L2: while paused the partner's values stay sealed; the pause is read before anything is opened.
        val paused = media.incomingPaused()
        val shared = readShared(seal, openPartner = !paused)
        try {
            val mine = settleMine(u, index, shared, partnerRead = !paused)
            val incoming = if (paused) {
                Outcome.Unit.also { publish(u, GalleryInbox(emptyList(), paused = shared.partnerHeld > 0)) }
            } else {
                incoming(u, seal, u.gallery.value ?: index, shared)
            }
            return if (mine is Outcome.Failure) mine else incoming
        } finally {
            shared.wipe()
        }
    }

    /**
     * This person's photos on their way: a stored receipt makes one "Sent"; a not-stored receipt, or pieces gone with
     * no receipt, makes it "Not delivered" (kept here only). Its remaining pieces and the receipt are then removed; so
     * are pieces of a photo this phone no longer sends (deleted, an interrupted send) and receipts for one it does not
     * send. A group mixing both authors is never read as gone: only this phone's own pieces count here. Unless the
     * partner's values were opened ([partnerRead], false while incoming media is paused) an answer may be among them
     * unseen, so no photo is settled from its absence.
     */
    private suspend fun settleMine(
        u: Unlocked,
        index: GalleryIndex,
        shared: Shared,
        partnerRead: Boolean,
    ): Outcome<Unit> {
        val pieces = shared.pieces.filter { !it.item.valueByPartner }.groupBy { it.photoKey }
        val answers = shared.receipts.filter { it.item.valueByPartner }.groupBy { it.photoKey }
        val sending = index.entries.filter { it.state == GalleryState.Sending }
        val sendingKeys = sending.map { key(it.id) }.toSet()
        val done = ArrayList<MessageId>()
        var result: Outcome<Unit> = Outcome.Unit
        for (entry in sending) {
            val k = key(entry.id)
            val answer = answers[k]
            val next = when {
                answer != null -> if (answer.any { it.receipt.stored }) GalleryState.Sent else GalleryState.NotDelivered
                !partnerRead -> null
                k !in pieces -> GalleryState.NotDelivered
                else -> null
            }
            val set = next?.let { setState(u, entry.id, it) }
            if (set is Outcome.Failure) result = set
            if (set is Outcome.Success) {
                answer?.forEach { done += it.item.id }
                pieces[k]?.forEach { done += it.item.id }
            }
        }
        pieces.filterKeys { it !in sendingKeys }.values.forEach { list -> list.forEach { done += it.item.id } }
        answers.filterKeys { it !in sendingKeys }.values.forEach { list -> list.forEach { done += it.item.id } }
        if (done.isNotEmpty()) core.outcome(FAILED, remove(done))
        return result
    }

    /**
     * The partner's photos, only while incoming media is not paused ([step] never opens them while it is). A photo
     * still arriving waits; a whole one that checks out is offered (never stored without [accept]); a broken one is
     * answered as not stored and removed unseen; one already stored here (accepted, its pieces not all gone yet) is
     * answered again if its receipt is missing, and tidied. One this phone already answered without storing it
     * (declined, or broken) whose removal failed is removed again, never offered again (re-review L4): accepting it
     * then would leave the sender reading the earlier answer, "Not delivered", for a photo stored here.
     */
    private suspend fun incoming(u: Unlocked, seal: PairSeal, index: GalleryIndex, shared: Shared): Outcome<Unit> {
        val groups = shared.pieces.filter { it.item.valueByPartner }.groupBy { it.photoKey }
        if (groups.isEmpty()) return Outcome.Unit.also { publish(u, GalleryInbox.EMPTY) }
        val answered = shared.receipts.filter { !it.item.valueByPartner }.map { it.photoKey }.toSet()
        val known = u.inbox.value.offers.map(::key).toSet()
        val offers = ArrayList<ByteArray>()
        var result: Outcome<Unit> = Outcome.Unit
        for ((k, group) in groups) {
            val id = group.first().chunk.photo
            val entry = index.find(id)
            val done: Outcome<Unit> = when {
                entry?.state == GalleryState.Received -> finish(seal, id, stored = true, group, k in answered)
                // A partner photo named like one of this person's own: removed unseen, never answered.
                entry != null -> remove(group.map { it.item.id })
                k in answered -> remove(group.map { it.item.id })
                k in known && complete(group) -> Outcome.Unit.also { offers += id }
                else -> when (val whole = whole(group)) {
                    null -> Outcome.Unit
                    is Outcome.Failure -> finish(seal, id, stored = false, group, k in answered)
                    is Outcome.Success -> Outcome.Unit.also {
                        whole.value.fill(0)
                        offers += id
                    }
                }
            }
            if (done is Outcome.Failure) result = done
        }
        publish(u, GalleryInbox(offers, paused = false))
        return result
    }

    /** Stores one checked partner photo under this phone's own key, then answers with a stored receipt. */
    private suspend fun storeOffer(
        u: Unlocked,
        seal: PairSeal,
        id: ByteArray,
        group: List<Piece>,
        answered: Boolean,
    ): Outcome<Unit> {
        val clean = when (val whole = whole(group)) {
            null -> return failure(ErrorCode.STORAGE_NOT_FOUND)
            is Outcome.Failure -> {
                dropOffer(u, id)
                core.outcome(FAILED, finish(seal, id, stored = false, group, answered))
                return whole
            }
            is Outcome.Success -> whole.value
        }
        val stored = try {
            put(u, id, clean, GalleryState.Received)
        } finally {
            clean.fill(0)
        }
        if (stored is Outcome.Failure) return stored
        dropOffer(u, id)
        // Stored: a failed receipt or removal is repeated by the next pass (the photo is then found already here).
        core.outcome(FAILED, finish(seal, id, stored = true, group, answered))
        return Outcome.Unit
    }

    /**
     * A partner photo whose pieces all arrived and agree, whose SHA-256 matches, and which [PhotoClean] accepts (a JPEG
     * of at most PhotoPrep.MAX_SIDE pixels a side, metadata stripped): its cleaned bytes, which the caller zeroes. Null
     * while pieces are still arriving; a failure for a broken photo. O(size).
     */
    private fun whole(group: List<Piece>): Outcome<ByteArray>? {
        val first = group.first().chunk
        val agree = group.all { p ->
            p.chunk.count == first.count && p.chunk.total == first.total && p.chunk.digest.contentEquals(first.digest)
        }
        val indices = group.map { it.chunk.index }.toSet()
        if (agree && indices.size < first.count && group.size == indices.size) return null
        if (!complete(group)) return failure(ErrorCode.MEDIA_UNSUPPORTED_FORMAT)
        val photo = assemble(group)
        try {
            if (!ConstantTime.equals(Sha256.digest(photo), first.digest)) {
                return failure(ErrorCode.MEDIA_UNSUPPORTED_FORMAT)
            }
            return PhotoClean.clean(photo)
        } finally {
            photo.fill(0)
        }
    }

    /** Every piece of the photo exactly once, all agreeing on count, size and digest. O(n). */
    private fun complete(group: List<Piece>): Boolean {
        val first = group.first().chunk
        val agree = group.all { p ->
            p.chunk.count == first.count && p.chunk.total == first.total && p.chunk.digest.contentEquals(first.digest)
        }
        return agree && group.size == first.count && group.map { it.chunk.index }.toSet().size == first.count
    }

    /** Answers the partner about [id] (unless already [answered]), then removes its pieces for both phones. */
    private suspend fun finish(
        seal: PairSeal,
        id: ByteArray,
        stored: Boolean,
        group: List<Piece>,
        answered: Boolean,
    ): Outcome<Unit> {
        if (!answered) {
            val sealed = core.sealValue(seal, IntimacyCollections.GALLERY, IntimacyCollections.ITEM_CHUNK) {
                GalleryWire.encodeReceipt(Receipt(id, stored))
            } ?: return failure(ErrorCode.CRYPTO_KEY_UNAVAILABLE)
            val item = core.engine.newItemId()
            val written = core.engine.change(IntimacyCollections.gallery) {
                add(item, IntimacyCollections.ITEM_CHUNK)
                setValue(item, sealed)
            }
            if (written is Outcome.Failure) return written
        }
        return remove(group.map { it.item.id })
    }

    private fun publish(u: Unlocked, inbox: GalleryInbox) {
        if (!u.closed) u.inbox.value = inbox
    }

    private fun dropOffer(u: Unlocked, id: ByteArray) {
        val current = u.inbox.value
        publish(u, GalleryInbox(current.offers.filterNot { it.contentEquals(id) }, current.paused))
    }

    private fun assemble(group: List<Piece>): ByteArray {
        val total = group.first().chunk.total
        val out = ByteArray(total)
        for (piece in group) {
            val data = piece.chunk.data
            data.copyInto(out, piece.chunk.index * GalleryWire.DATA_SIZE)
            data.fill(0)
        }
        return out
    }

    /** Seals and writes [bytes] as pieces, at most [PIECES_PER_CHANGE] per engine change; on failure removes them. */
    private suspend fun writePieces(seal: PairSeal, id: ByteArray, bytes: ByteArray): Outcome<Unit> {
        val digest = Sha256.digest(bytes)
        val count = GalleryWire.chunksFor(bytes.size)
        val written = ArrayList<MessageId>(count)
        var index = 0
        while (index < count) {
            val batch = ArrayList<Pair<MessageId, ByteArray>>(PIECES_PER_CHANGE)
            while (index < count && batch.size < PIECES_PER_CHANGE) {
                val from = index * GalleryWire.DATA_SIZE
                val data = bytes.copyOfRange(from, minOf(from + GalleryWire.DATA_SIZE, bytes.size))
                val chunk = Chunk(id, index, count, bytes.size, digest, data)
                data.fill(0)
                val sealed = core.sealValue(seal, IntimacyCollections.GALLERY, IntimacyCollections.ITEM_CHUNK) {
                    GalleryWire.encode(chunk)
                }
                chunk.wipe()
                if (sealed == null) {
                    remove(written)
                    return failure(ErrorCode.CRYPTO_KEY_UNAVAILABLE)
                }
                batch += core.engine.newItemId() to sealed
                index++
            }
            val changed = core.engine.change(IntimacyCollections.gallery) {
                batch.forEach { (item, value) ->
                    add(item, IntimacyCollections.ITEM_CHUNK)
                    setValue(item, value)
                }
            }
            if (changed is Outcome.Failure) {
                remove(written)
                return changed
            }
            written += batch.map { it.first }
        }
        return Outcome.Unit
    }

    /** Removes this phone's own (or the partner's) pieces of [photo] that are present now. */
    private suspend fun removePieces(own: Boolean, photo: ByteArray): Outcome<Unit> {
        val u = (core.mode.value as? Mode.Open)?.unlocked ?: return failure(ErrorCode.STORAGE_LOCKED)
        val k = core.keys.view.first()
        val partner = k.partner?.let(IntimacyWire::decodeKey) ?: return Outcome.Unit
        val seal = u.sealFor(partner) ?: return failure(ErrorCode.CRYPTO_KEY_UNAVAILABLE)
        val shared = readShared(seal, openPartner = !own)
        try {
            val ids = shared.pieces.filter { it.item.valueByPartner != own && it.chunk.photo.contentEquals(photo) }
            return remove(ids.map { it.item.id })
        } finally {
            shared.wipe()
        }
    }

    /** Removes [ids] for both phones, at most [SharedLimits.MAX_CHANGE_OPS] per change. */
    private suspend fun remove(ids: List<MessageId>): Outcome<Unit> {
        for (batch in ids.chunked(SharedLimits.MAX_CHANGE_OPS)) {
            val removed = core.engine.change(IntimacyCollections.gallery) { batch.forEach { remove(it) } }
            if (removed is Outcome.Failure) return removed
        }
        return Outcome.Unit
    }

    private suspend fun index(u: Unlocked): Outcome<GalleryIndex> {
        u.gallery.value?.let { return Outcome.Success(it) }
        if (u.closed) return failure(ErrorCode.STORAGE_LOCKED)
        return when (val loaded = withContext(core.io) { store.load(u.opened.key) }) {
            is Outcome.Failure -> loaded
            is Outcome.Success -> if (u.keepGallery(loaded.value)) loaded else failure(ErrorCode.STORAGE_LOCKED)
        }
    }

    private suspend fun put(u: Unlocked, id: ByteArray, bytes: ByteArray, state: GalleryState): Outcome<Unit> {
        val index = index(u).let { if (it is Outcome.Failure) return it else (it as Outcome.Success).value }
        if (u.closed) return failure(ErrorCode.STORAGE_LOCKED)
        return when (val next = withContext(core.io) { store.put(u.opened.key, index, id, bytes, state) }) {
            is Outcome.Failure -> next
            is Outcome.Success -> if (u.keepGallery(next.value)) Outcome.Unit else failure(ErrorCode.STORAGE_LOCKED)
        }
    }

    private suspend fun setState(u: Unlocked, id: ByteArray, state: GalleryState): Outcome<Unit> {
        val index = index(u).let { if (it is Outcome.Failure) return it else (it as Outcome.Success).value }
        if (u.closed) return failure(ErrorCode.STORAGE_LOCKED)
        return when (val next = withContext(core.io) { store.setState(u.opened.key, index, id, state) }) {
            is Outcome.Failure -> next
            is Outcome.Success -> Outcome.Unit.also { u.keepGallery(next.value) }
        }
    }

    /**
     * Every piece and receipt of 0x0607 present now, opened under the pair seal; the caller wipes it. Unless
     * [openPartner], the partner's values are filtered out before anything is opened and only counted
     * ([Shared.partnerHeld]): while incoming media is paused they stay sealed, never decrypted in memory. O(n).
     */
    private suspend fun readShared(seal: PairSeal, openPartner: Boolean): Shared {
        val all = core.engine.items(IntimacyCollections.gallery, READ).first()
        // Filtered before anything is opened: a held partner value never reaches openValue.
        val (heldItems, items) = all.partition { it.valueByPartner && !openPartner }
        val held = heldItems.count { it.type == IntimacyCollections.ITEM_CHUNK && it.value != null }
        val pieces = ArrayList<Piece>()
        val receipts = ArrayList<Answer>()
        for (item in items) {
            val plain = openValue(seal, item) ?: continue
            try {
                val chunk = GalleryWire.decode(plain)
                if (chunk != null) {
                    pieces += Piece(item, chunk)
                } else {
                    GalleryWire.decodeReceipt(plain)?.let { receipts += Answer(item, it) }
                }
            } finally {
                plain.fill(0)
            }
        }
        return Shared(pieces, receipts, held)
    }

    /** [item]'s plaintext under the pair seal, or null (another item type, no value, or it does not open). */
    private fun openValue(seal: PairSeal, item: CollectionItem): ByteArray? {
        if (item.type != IntimacyCollections.ITEM_CHUNK) return null
        val value = item.value ?: return null
        val opened = seal.open(IntimacyCollections.GALLERY, item.type, value, item.valueByPartner)
        return (opened as? Outcome.Success)?.value
    }

    private class Piece(val item: CollectionItem, val chunk: Chunk) {
        val photoKey: String = key(chunk.photo)
    }

    private class Answer(val item: CollectionItem, val receipt: Receipt) {
        val photoKey: String = key(receipt.photo)
    }

    /** [partnerHeld]: the partner's values left sealed and unopened by this read (none when they were opened). */
    private class Shared(val pieces: List<Piece>, val receipts: List<Answer>, val partnerHeld: Int) {
        fun wipe() = pieces.forEach { it.chunk.wipe() }
    }

    companion object {
        /** Own photos on their way at once. */
        const val MAX_IN_FLIGHT = 2

        /** Pieces written per engine change: an add and a value each, within [SharedLimits.MAX_CHANGE_OPS]. */
        const val PIECES_PER_CHANGE = SharedLimits.MAX_CHANGE_OPS / 2

        /** Items read per pass: both phones' photos on their way and their receipts, with room to spare. */
        const val READ = 4 * MAX_IN_FLIGHT * GalleryWire.MAX_CHUNKS + 16

        private val FAILED = LogEvent.of("intimacy.galleryFailed")
        private val TAKE_BACK_FAILED = LogEvent.of("intimacy.galleryTakeBackFailed")

        private fun key(id: ByteArray): String = id.joinToString("") { "%02x".format(it) }
    }
}
