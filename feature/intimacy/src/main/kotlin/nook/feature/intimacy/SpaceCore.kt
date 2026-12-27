package nook.feature.intimacy

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import nook.core.common.error.ErrorCode
import nook.core.common.log.LogEvent
import nook.core.common.log.LogField
import nook.core.common.log.LogLevel
import nook.core.common.log.LogTag
import nook.core.common.log.NookLogger
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.crypto.primitive.X25519
import nook.core.protocol.shared.CollectionId
import nook.core.shared.PersonalRegister
import nook.core.shared.PersonalView
import nook.core.shared.SharedEngine
import nook.core.shared.SharedLimits
import nook.core.shared.ValueCodec
import nook.feature.intimacy.crypto.PairSeal
import nook.feature.intimacy.gallery.GalleryIndex
import nook.feature.intimacy.store.IntimacyVault
import nook.feature.intimacy.store.LocalRecord
import nook.feature.intimacy.store.OpenVault
import nook.feature.intimacy.wire.IntimacyWire
import nook.feature.intimacy.wire.Stance
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Where the tier stands on this phone. */
internal sealed interface Mode {
    /** Not read yet: nothing is decided, written or shown. */
    data object Unknown : Mode

    data object Off : Mode

    data object Locked : Mode

    class Open(val unlocked: Unlocked) : Mode
}

/** The tier while open: the vault, this phone's public key, its record and, once both shared, the pair seal. */
internal class Unlocked(val opened: OpenVault, val publicKey: ByteArray) {
    val record = MutableStateFlow(opened.record)
    private val sealLock = Any()
    private var seal: PairSeal? = null

    /** The content last opened, for a lock that seals one last pause without reading the engine. */
    val latest = AtomicReference<Content?>(null)

    /** The gallery's index once read (ADR-121 item 2); its item keys are zeroed by [close]. */
    val gallery = MutableStateFlow<GalleryIndex?>(null)

    /** The partner's photos waiting for this person's answer, as the last gallery pass found them (ids only). */
    val inbox = MutableStateFlow(GalleryInbox.EMPTY)

    @Volatile
    var closed = false
        private set

    /**
     * The pair seal for [partner]; derived once per partner key (one X25519 and one HKDF), O(1) afterwards. Derived
     * under a lock, so two callers right after unlock get the same seal and neither closes one the other holds
     * (security review). A seal is closed only when the partner's key changed (its content no longer opens anyway)
     * or by [close]; callers ask for it again on each use rather than keeping it.
     */
    fun sealFor(partner: ByteArray): PairSeal? = synchronized(sealLock) {
        if (closed) return null
        seal?.takeIf { it.isFor(partner) }?.let { return it }
        val derived = SpaceModel.secret(opened.record.agreementPrivate).use { private ->
            (PairSeal.derive(private, publicKey, partner) as? Outcome.Success)?.value
        } ?: return null
        seal?.close()
        seal = derived
        derived
    }

    /**
     * Keeps [index] as the gallery's current index unless the tier closed meanwhile, in which case its keys are zeroed
     * at once (ADR-121 item 2: locked means unreadable). True when kept.
     */
    fun keepGallery(index: GalleryIndex): Boolean = synchronized(sealLock) {
        if (closed) {
            index.wipe()
            false
        } else {
            gallery.value = index
            true
        }
    }

    /** The seal derived last, without deriving (for the lock's last pause). */
    fun currentSeal(): PairSeal? = synchronized(sealLock) { if (closed) null else seal }

    fun close() {
        synchronized(sealLock) {
            closed = true
            seal?.close()
            seal = null
        }
        latest.set(null)
        gallery.value?.wipe()
        gallery.value = null
        inbox.value = GalleryInbox.EMPTY
        opened.close()
    }
}

/**
 * The shared machinery of Intimacy Mode: the mode, the registers, the serialized action runner and the helpers every
 * part uses (ADR-109). Each action holds [actions] for at most [ACTION_MILLIS]. Stance writes (consent) have their
 * own lock, [stanceLock], and never wait for [actions] or its timeout: a Pause or Stop is never queued behind another
 * action (security review). Each stance step holds [stanceLock] for at most [STANCE_MILLIS] and then fails with
 * STORAGE_TIMEOUT, so a stuck engine read cannot hold back every later Pause, Stop or clear (re-review L3). Lock order:
 * [actions] before [stanceLock], never the reverse.
 */
internal class SpaceCore(
    val engine: SharedEngine,
    val vault: IntimacyVault,
    val contentShown: StateFlow<Boolean>,
    /** Storage is open (StorageSession.isUnlocked): sealed writes succeed even while the app lock hides content. */
    val storageOpen: StateFlow<Boolean>,
    val random: SecureRandomSource,
    val io: CoroutineDispatcher,
    val logger: NookLogger,
) {
    val mode = MutableStateFlow<Mode>(Mode.Unknown)
    private val actions = Mutex()
    private val stanceLock = Mutex()

    /**
     * Counts locks. [IntimacySpace.lockNow] and turning off increment it even when already locked; an unlock records
     * it before opening the vault and refuses to open if it moved meanwhile (the person left while it unwrapped).
     */
    val lockGeneration = AtomicLong()

    /**
     * A paused stance (sealed) the lock has not sent yet. Sent whenever storage is open, whether or not content may be
     * shown (the app lock hides content before it closes storage, and a delivery hold keeps storage open), retried
     * with back-off while storage stays open, and sent before any other stance write. In memory only; a process that
     * dies with it pending loses it (ADR-109 item 5).
     */
    val pendingPause = MutableStateFlow<ByteArray?>(null)
    val keys = PersonalRegister(engine, IntimacyCollections.keys, IntimacyCollections.ITEM_KEY, Raw)
    val stances = PersonalRegister(engine, IntimacyCollections.stance, IntimacyCollections.ITEM_STANCE, Raw)
    val shares = PersonalRegister(engine, IntimacyCollections.boundaries, IntimacyCollections.ITEM_BOUNDARIES, Raw)

    suspend fun action(block: suspend () -> Outcome<Unit>): Outcome<Unit> = actionOf(block)

    /** [action] for a step with a result (reading a gallery photo, ADR-121). */
    suspend fun <T> actionOf(block: suspend () -> Outcome<T>): Outcome<T> =
        withTimeoutOrNull(ACTION_MILLIS) { actions.withLock { block() } } ?: failure(ErrorCode.STORAGE_IO)

    suspend fun withOpen(block: suspend (Unlocked) -> Outcome<Unit>): Outcome<Unit> = action {
        val u = (mode.value as? Mode.Open)?.unlocked ?: return@action failure(ErrorCode.STORAGE_LOCKED)
        block(u)
    }

    /** Runs [block] only while both phones share the space, with freshly read and opened content. */
    suspend fun withTogether(block: suspend (Unlocked, PairSeal, Content) -> Outcome<Unit>): Outcome<Unit> =
        withOpen { u ->
            val k = keys.view.first()
            val partner = k.partner?.let(IntimacyWire::decodeKey)
            if (partner == null || !mineIs(k, u.publicKey)) return@withOpen failure(ErrorCode.PEER_ILLEGAL_TRANSITION)
            val seal = u.sealFor(partner) ?: return@withOpen failure(ErrorCode.CRYPTO_KEY_UNAVAILABLE)
            val content = SpaceModel.open(
                seal,
                engine.items(IntimacyCollections.activity, ACTIVITY_READ).first(),
                engine.items(IntimacyCollections.stance, PersonalRegister.MAX_ITEMS).first(),
                engine.items(IntimacyCollections.boundaries, PersonalRegister.MAX_ITEMS).first(),
                engine.latestItems(IntimacyCollections.notes, SpaceModel.NOTE_READ).first(),
            )
            u.latest.set(content)
            block(u, seal, content)
        }

    /** Seals the record and replaces the store; the open record follows only on success. */
    suspend fun save(u: Unlocked, record: LocalRecord): Outcome<Unit> {
        if (u.closed) return failure(ErrorCode.STORAGE_LOCKED)
        return withContext(io) { vault.save(u.opened, record) }.also {
            if (it is Outcome.Success) u.record.value = record
        }
    }

    /** Seals [plain]'s bytes (zeroed afterwards) as this phone's write; null when the seal is closed. */
    inline fun sealValue(seal: PairSeal, type: Int, itemType: Int, plain: () -> ByteArray): ByteArray? {
        val bytes = plain()
        return try {
            (seal.seal(type, itemType, bytes, random) as? Outcome.Success)?.value
        } finally {
            bytes.fill(0)
        }
    }

    /**
     * Writes this person's stance in the space that is open now: [change] maps the activity and both stances, read
     * fresh from the engine and opened under the pair seal, to the next stance, or null when not allowed in this phase
     * (PEER_ILLEGAL_TRANSITION). Holds only [stanceLock]: never [actions], never the general timeout. A pending pause
     * is sent first, so a newer stance is built on it. Bounded by [STANCE_MILLIS] once the lock is held ([stanceStep]).
     * A Join, Resume or heat change still in flight when the section locks would otherwise leave the activity running
     * for the partner (re-review): its paused version is sealed too while the seal is open, and if the section closed
     * by the time the write is done it becomes [pendingPause], sent after this step (the lock orders it). O(1): a few
     * register items read, two seals and one write.
     */
    suspend fun writeStance(change: (Content) -> Stance?): Outcome<Unit> = stanceStep {
        val u = (mode.value as? Mode.Open)?.unlocked ?: return@stanceStep failure(ErrorCode.STORAGE_LOCKED)
        val k = keys.view.first()
        val partner = k.partner?.let(IntimacyWire::decodeKey)
        if (partner == null || !mineIs(k, u.publicKey)) return@stanceStep failure(ErrorCode.PEER_ILLEGAL_TRANSITION)
        val seal = u.sealFor(partner) ?: return@stanceStep failure(ErrorCode.CRYPTO_KEY_UNAVAILABLE)
        flushPendingLocked()
        val content = SpaceModel.open(
            seal,
            engine.items(IntimacyCollections.activity, ACTIVITY_READ).first(),
            engine.items(IntimacyCollections.stance, PersonalRegister.MAX_ITEMS).first(),
            emptyList(),
            emptyList(),
        )
        val stance = change(content) ?: return@stanceStep failure(ErrorCode.PEER_ILLEGAL_TRANSITION)
        val bytes = sealValue(seal, IntimacyCollections.STANCE, IntimacyCollections.ITEM_STANCE) {
            IntimacyWire.encodeStance(stance)
        } ?: return@stanceStep failure(ErrorCode.CRYPTO_KEY_UNAVAILABLE)
        val pausedBytes = if (stance.joined && !stance.stopped && !stance.paused) {
            sealValue(seal, IntimacyCollections.STANCE, IntimacyCollections.ITEM_STANCE) {
                IntimacyWire.encodeStance(Stance(stance.heat, stance.session, stance.flags or Stance.PAUSED))
            } ?: return@stanceStep failure(ErrorCode.CRYPTO_KEY_UNAVAILABLE)
        } else {
            null
        }
        if (u.closed) return@stanceStep failure(ErrorCode.STORAGE_LOCKED)
        val sent = stances.publish(bytes)
        // Locked while it was written: the partner must not see this stance as the last word.
        if (u.closed && pausedBytes != null && sent is Outcome.Success) pendingPause.value = pausedBytes
        sent
    }

    /**
     * Runs [block] under [stanceLock] with its own deadline: once the lock is held, [block] has [STANCE_MILLIS] before
     * it is cancelled and STORAGE_TIMEOUT returned, so the lock is released and the next Pause or Stop goes. A waiter
     * waits only for the holder's own bounded step (or a [clearShared], bounded by its action's timeout).
     */
    suspend fun stanceStep(block: suspend () -> Outcome<Unit>): Outcome<Unit> = stanceLock.withLock {
        withTimeoutOrNull(STANCE_MILLIS) { block() } ?: failure(ErrorCode.STORAGE_TIMEOUT)
    }

    /** Sends [pendingPause] if there is one. Success when nothing is pending. */
    suspend fun flushPending(): Outcome<Unit> = stanceStep { flushPendingLocked() }

    /**
     * Sends [pendingPause] until it goes or [FLUSH_TRIES] attempts failed, waiting [FLUSH_FIRST_MILLIS] after the
     * first failure and doubling up to [FLUSH_MAX_MILLIS] (about two minutes in all). The caller runs it only while
     * storage is open and cancels it when storage closes; the next opening, a newer pending pause or any stance write
     * tries again. Returns the last attempt's outcome.
     */
    suspend fun flushPendingWithRetry(): Outcome<Unit> {
        var wait = FLUSH_FIRST_MILLIS
        var last: Outcome<Unit> = Outcome.Unit
        repeat(FLUSH_TRIES) {
            if (pendingPause.value == null) return Outcome.Unit
            last = flushPending()
            if (last is Outcome.Failure) {
                delay(wait)
                wait = minOf(wait * 2, FLUSH_MAX_MILLIS)
            }
        }
        return if (pendingPause.value == null) Outcome.Unit else last
    }

    private suspend fun flushPendingLocked(): Outcome<Unit> {
        val bytes = pendingPause.value ?: return Outcome.Unit
        val sent = stances.publish(bytes)
        if (sent is Outcome.Success) pendingPause.compareAndSet(bytes, null)
        return sent
    }

    /**
     * Removes every shared item of the mode (for both phones) and withdraws this phone's key. Holds [stanceLock]
     * without the stance deadline (a large clear takes several changes); every caller runs it inside [action], whose
     * timeout bounds it. Items go in batches of at most [SharedLimits.MAX_CHANGE_OPS] removals, the most one engine
     * change may write, re-reading until each collection is empty, so a collection of any size (an honest one holds
     * more than 64 notes and replies, a hostile build may flood it) is emptied. Every collection is tried; the first
     * failure's code is returned. O(n) for n items, in n / 64 transactions.
     */
    suspend fun clearShared(): Outcome<Unit> = stanceLock.withLock {
        pendingPause.value = null
        var result: Outcome<Unit> = Outcome.Unit
        for (collection in IntimacyCollections.content) {
            val cleared = clear(collection)
            if (cleared is Outcome.Failure && result is Outcome.Success) result = cleared
        }
        val withdrawn = keys.publish(null)
        if (withdrawn is Outcome.Failure && result is Outcome.Success) result = withdrawn
        result
    }

    private suspend fun clear(collection: CollectionId): Outcome<Unit> {
        repeat(CLEAR_BATCHES) {
            val items = engine.items(collection, SharedLimits.MAX_CHANGE_OPS).first()
            if (items.isEmpty()) return Outcome.Unit
            val removed = engine.change(collection) { items.forEach { remove(it.id) } }
            if (removed is Outcome.Failure) return removed
        }
        return if (engine.items(collection, 1).first().isEmpty()) {
            Outcome.Unit
        } else {
            failure(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED)
        }
    }

    /**
     * Opens the vault (a fresh credential was just presented) into the mode, unless a lock happened since [generation]
     * was read. The blocking open runs to the end even if the action times out, and an [OpenVault] nobody will own is
     * closed at once, so no key is left in memory unzeroed (security review).
     */
    suspend fun openVault(generation: Long): Outcome<Unit> {
        val caller = currentCoroutineContext()
        return withContext(NonCancellable) {
            when (val opened = withContext(io) { vault.open() }) {
                is Outcome.Failure -> opened
                is Outcome.Success -> if (caller.isActive) {
                    openInto(opened.value, generation)
                } else {
                    opened.value.close()
                    failure(ErrorCode.STORAGE_LOCKED)
                }
            }
        }
    }

    /**
     * Opens [opened] into the mode: only from Locked, only while content may be shown, and only if no lock happened
     * since [generation]. A lock that races the switch is seen either by the lock (the mode is Open: it locks) or by
     * the re-check here (the generation moved: this undoes the switch).
     */
    fun openInto(opened: OpenVault, generation: Long): Outcome<Unit> {
        val public = SpaceModel.secret(opened.record.agreementPrivate).use(X25519::publicKeyFromPrivate)
        if (public is Outcome.Failure) {
            opened.close()
            return public
        }
        val unlocked = Unlocked(opened, (public as Outcome.Success).value)
        val open = Mode.Open(unlocked)
        val allowed = contentShown.value && lockGeneration.get() == generation
        if (!allowed || !mode.compareAndSet(Mode.Locked, open)) {
            unlocked.close()
            return failure(ErrorCode.STORAGE_LOCKED)
        }
        if (lockGeneration.get() != generation) {
            if (mode.compareAndSet(open, Mode.Locked)) unlocked.close()
            return failure(ErrorCode.STORAGE_LOCKED)
        }
        return Outcome.Unit
    }

    /**
     * Ends the tier on this phone first, before anything shared: no pause is sent, every key closes, the mode is Off,
     * then the vault is shredded in a context nothing can cancel. Null when the mode was not on.
     */
    suspend fun turnOff(): Outcome<Unit>? = withContext(NonCancellable) {
        lockGeneration.incrementAndGet()
        pendingPause.value = null
        var before = mode.value
        while (before !is Mode.Off && before !is Mode.Unknown && !mode.compareAndSet(before, Mode.Off)) {
            before = mode.value
        }
        if (before is Mode.Off || before is Mode.Unknown) return@withContext null
        (before as? Mode.Open)?.unlocked?.close()
        withContext(io) { vault.shred() }
    }

    fun mineIs(k: PersonalView<ByteArray>, publicKey: ByteArray): Boolean =
        k.mine?.let(IntimacyWire::decodeKey)?.contentEquals(publicKey) == true

    fun event(event: LogEvent) {
        if (logger.isEnabled(LogLevel.Info)) logger.log(LogLevel.Info, TAG, event)
    }

    fun outcome(event: LogEvent, outcome: Outcome<Unit>) {
        val code = (outcome as? Outcome.Failure)?.error?.code ?: return
        if (logger.isEnabled(LogLevel.Warn)) logger.log(LogLevel.Warn, TAG, event, listOf(LogField.Code("code", code)))
    }

    /** Values as stored: the feature seals and opens them itself, so the registers carry raw bytes. */
    private object Raw : ValueCodec<ByteArray> {
        override fun encode(value: ByteArray): ByteArray = value.copyOf()

        override fun decode(bytes: ByteArray): ByteArray = bytes.copyOf()
    }

    companion object {
        const val ACTION_MILLIS = 10_000L

        /** Deadline of one stance step once its lock is held: a consent write is a few reads and one write. */
        const val STANCE_MILLIS = 4_000L
        const val FLUSH_TRIES = 20
        const val FLUSH_FIRST_MILLIS = 250L
        const val FLUSH_MAX_MILLIS = 8_000L
        const val ACTIVITY_READ = 4

        /** Batches of removals at most: enough for every item a collection may hold. */
        private const val CLEAR_BATCHES = SharedLimits.MAX_ITEMS / SharedLimits.MAX_CHANGE_OPS + 1
        private val TAG = LogTag.of("Intimacy")
    }
}
