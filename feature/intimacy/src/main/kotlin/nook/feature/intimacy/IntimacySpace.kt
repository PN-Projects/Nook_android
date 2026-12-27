package nook.feature.intimacy

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nook.core.common.error.ErrorCode
import nook.core.common.log.LogEvent
import nook.core.common.log.NoOpLogger
import nook.core.common.log.NookLogger
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.shared.PersonalRegister
import nook.core.shared.PersonalView
import nook.core.shared.SharedEngine
import nook.feature.intimacy.call.IntimacyCallMode
import nook.feature.intimacy.call.IntimacyCallPort
import nook.feature.intimacy.call.LiveCall
import nook.feature.intimacy.call.NoIntimacyCall
import nook.feature.intimacy.gallery.GalleryStore
import nook.feature.intimacy.media.IntimacyMediaPort
import nook.feature.intimacy.store.IntimacyVault
import nook.feature.intimacy.wire.ActivityKind
import nook.feature.intimacy.wire.HeatLevel
import nook.feature.intimacy.wire.IntimacyWire

/**
 * Intimacy Mode on this phone (INTIMACY_MODE.md, ADR-109): its key tier, its lock, and the mutual state both phones
 * share over the one shared collections engine (CLAUDE.md rule 12).
 *
 * - Off: no key exists and nothing is written. Turning it on makes the Intimacy key and shares nothing; the person
 *   shares their public key (the invitation, or joining) only by choice. Content opens only once both phones shared
 *   theirs, because only then can either derive the pair key that seals every shared value.
 * - Locked: the key is wrapped and not in memory; nothing inside can be read.
 * - Open: unlocked by a fresh credential. [lockNow] (synchronous, idempotent) closes every key the section holds; the
 *   panic lock, Cover, the app lock and leaving the section all call it.
 * - [disable] crypto-shreds the tier first (nothing can cancel or delay that), then removes everything shared for both
 *   phones and withdraws this phone's key. The partner's phone cannot derive the pair key from the moment its engine
 *   sees the withdrawal.
 * - While off (after a restore, or a disable whose shared writes failed) this phone converges to sharing nothing.
 *
 * Every action is serialized, bounded by a timeout and returns a typed [Outcome]. Logs carry event names and error
 * codes only; nothing of the mode ever reaches a notification.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class IntimacySpace internal constructor(
    engine: SharedEngine,
    vault: IntimacyVault,
    contentShown: StateFlow<Boolean>,
    storageOpen: StateFlow<Boolean>,
    random: SecureRandomSource,
    private val scope: CoroutineScope,
    io: CoroutineDispatcher,
    logger: NookLogger = NoOpLogger(),
    /** feature:call's Private call, supplied by the app (ADR-121 item 1); none in a build or test without calls. */
    callPort: IntimacyCallPort = NoIntimacyCall,
    /**
     * The person's "Pause incoming media" (FR-MEDIA-6), supplied by the app from the chat's media settings. Required,
     * with no default (re-review L1): a default that never paused would let a caller forget the setting silently.
     */
    mediaPort: IntimacyMediaPort,
) {
    internal val core = SpaceCore(engine, vault, contentShown, storageOpen, random, io, logger)
    internal val activities = SpaceActivities(core)
    internal val notes = SpaceNotes(core)
    internal val boundaries = SpaceBoundaries(core)

    /** The couple's own cards (ADR-121 item 3). */
    internal val cards = SpaceCards(core)

    /** The Just us gallery, under the Intimacy key tier only (ADR-121 item 2). */
    internal val gallery = SpaceGallery(core, GalleryStore(vault.galleryDirectory, vault, random), mediaPort)

    /** What the section shows. Content flows only while open and while content may be shown (ADR-084). */
    val state: StateFlow<SpaceState> = combine(core.mode, core.keys.view, core.contentShown) { m, k, shown ->
        Triple(m, k, shown)
    }.flatMapLatest { (m, k, shown) ->
        when {
            m is Mode.Unknown -> flowOf(SpaceState.Off(invited = false))
            !shown -> flowOf(if (m is Mode.Off) SpaceState.Off(invited = false) else SpaceState.Locked)
            m is Mode.Off -> flowOf(SpaceState.Off(invited = k.partner?.let(IntimacyWire::decodeKey) != null))
            m is Mode.Open -> openView(m.unlocked, k)
            else -> flowOf(SpaceState.Locked)
        }
    }.stateIn(scope, SharingStarted.Eagerly, SpaceState.Off(invited = false))

    /** The couple's own cards while open and together (ADR-121 item 3). */
    internal val cardsView: StateFlow<List<CardView>> =
        cards.view().stateIn(scope, SharingStarted.Eagerly, emptyList())

    /** The gallery while open (ADR-121 item 2). */
    internal val galleryView: StateFlow<GalleryView> =
        gallery.view().stateIn(scope, SharingStarted.Eagerly, GalleryView.EMPTY)

    /**
     * Intimacy Call Mode (ADR-121 item 1): follows the Call activity, which exists only while the section is open, and
     * the call. The section closing during an Intimacy call veils it and hangs up (fail closed).
     */
    internal val call = IntimacyCallMode(
        callPort,
        state.map { current ->
            (current as? SpaceState.Open)?.view?.activity?.let { activity ->
                activity.session?.takeIf { it.kind == ActivityKind.Call }?.let { LiveCall(it.tag, activity.phase) }
            }
        },
        stopActivity = { core.outcome(CALL_STOP_FAILED, activities.stop()) },
        scope = scope,
    )

    /** True while the section is unlocked. */
    val isOpen: Boolean get() = core.mode.value is Mode.Open

    /** Reads whether the tier exists and starts the rules that keep shared state consistent. Call once. */
    fun start() {
        scope.launch {
            val enabled = withContext(core.io) { core.vault.isEnabled() }
            core.mode.compareAndSet(Mode.Unknown, if (enabled) Mode.Locked else Mode.Off)
        }
        // The app lock hides content: the section locks with it (Cover, the panic and the timeout all end there).
        scope.launch { core.contentShown.filter { !it }.collect { lockNow() } }
        // The lock's pause goes whenever storage is open, hidden content or not: every app-lock path hides content
        // before it closes storage, and a delivery hold keeps storage open (re-review M). A failure is retried with
        // back-off while storage stays open; closing storage cancels the retries, opening it starts them again.
        scope.launch {
            combine(core.storageOpen, core.pendingPause) { open, pending -> open && pending != null }
                .collectLatest { ready -> if (ready) core.outcome(PAUSE_FAILED, core.flushPendingWithRetry()) }
        }
        scope.launch { keepOffClean() }
        scope.launch { boundaries.run() }
        scope.launch { boundaries.keepWithdrawn() }
        scope.launch { gallery.run() }
        call.start()
    }

    /**
     * Locks the section now: every key it holds is closed before this returns, and an unlock still in flight will not
     * open it ([SpaceCore.lockGeneration]). An activity this person is in (running, proposed by them, or paused only by
     * the partner) is paused for the partner with a value sealed just before the keys close
     * ([SpaceActivities.pausedOnLeave]). It is sent by the rule started in [start] as soon as storage is open, which on
     * Cover, an app-lock timeout or a held lock is right away (storage closes only after content is hidden); a failed
     * send is retried with back-off while storage stays open, and if storage closed first it goes when storage opens
     * again ([SpaceCore.pendingPause]). Idempotent; safe on any thread.
     */
    fun lockNow() {
        lockSealing()
    }

    /**
     * The app lock's last step before it closes storage (feature:lock BeforeStorageCloses, wired by the app; ADR-109
     * item 5). Content is already hidden and storage still takes sealed writes: this locks the section (sealing the
     * pause, if any) and writes the pending pause now rather than leaving it to the rule in [start], which on a lock
     * without a delivery hold would run only after storage refuses writes. When a pause was pending it then gives the
     * shared engine [SEND_GRACE_MILLIS] to hand it to the open session before storage closes. The app lock waits for
     * this at most its own bound and closes storage whatever happens here.
     */
    suspend fun pauseBeforeStorageCloses() {
        val sealed = lockSealing()
        if (!sealed && core.pendingPause.value == null) return
        core.outcome(PAUSE_FAILED, core.flushPending())
        delay(SEND_GRACE_MILLIS)
    }

    /** [lockNow]; true when it sealed a pause for the partner. */
    private fun lockSealing(): Boolean {
        core.lockGeneration.incrementAndGet()
        val current = core.mode.value as? Mode.Open ?: return false
        if (!core.mode.compareAndSet(current, Mode.Locked)) return false
        val pause = activities.pausedOnLeave(current.unlocked)
        current.unlocked.close()
        core.event(LOCKED)
        // Sent by the rule started in [start] whenever storage is open, or by [pauseBeforeStorageCloses].
        if (pause != null) core.pendingPause.value = pause
        return pause != null
    }

    /**
     * Turns the mode on. The caller has just shown the adult confirmation and a fresh credential prompt: wrapping the
     * new key needs that authentication. Nothing is shared yet, and the section is left locked: it is turned on from
     * Settings, outside the section, and entering it asks for the credential again (every entry does).
     */
    internal suspend fun enable(): Outcome<Unit> = core.action {
        if (core.mode.value !is Mode.Off) return@action failure(ErrorCode.PEER_ILLEGAL_TRANSITION)
        // The blocking create runs to the end even if the action times out: its key is closed and the mode follows
        // what is on disk, so a late result never leaves files behind a mode that says Off.
        withContext(NonCancellable) {
            val created = withContext(core.io) { core.vault.create() }
            if (created is Outcome.Success) created.value.close()
            val enabled = withContext(core.io) { core.vault.isEnabled() }
            if (enabled) core.mode.compareAndSet(Mode.Off, Mode.Locked)
            when (created) {
                is Outcome.Failure -> created
                is Outcome.Success -> Outcome.Unit.also { core.event(ENABLED) }
            }
        }
    }

    /**
     * Unlocks the section after a fresh credential prompt. Refused (STORAGE_LOCKED) if the section was locked again
     * meanwhile, for example because the person left the page while the key unwrapped.
     */
    internal suspend fun unlock(): Outcome<Unit> {
        val generation = core.lockGeneration.get()
        return core.action {
            when (core.mode.value) {
                is Mode.Open -> Outcome.Unit
                Mode.Locked -> core.openVault(generation).also { core.outcome(UNLOCK_FAILED, it) }
                else -> failure(ErrorCode.PEER_ILLEGAL_TRANSITION)
            }
        }
    }

    /**
     * Turns the mode off, locked or open (either person can end it at once). The tier ends on this phone first: its
     * keys close (no pause is sent: everything shared goes next), the mode is Off and the tier is crypto-shredded,
     * in a context nothing cancels and without waiting for any other action. Only then is everything shared removed
     * for both phones and this phone's key withdrawn, as a best effort; the off-state rule finishes it if it fails.
     */
    internal suspend fun disable(): Outcome<Unit> {
        val shredded = core.turnOff() ?: return Outcome.Unit
        core.event(DISABLED)
        val withdrawn = core.action { core.clearShared() }
        return if (shredded is Outcome.Failure) shredded else withdrawn
    }

    /** Shares this phone's public key: the invitation, or joining the partner's. */
    internal suspend fun share(): Outcome<Unit> =
        core.withOpen { u -> core.keys.publish(IntimacyWire.encodeKey(u.publicKey)) }

    /** Stops sharing: everything shared is removed for both and this phone's key is withdrawn. Stays on and open. */
    internal suspend fun leave(): Outcome<Unit> = core.withOpen { core.clearShared() }

    private fun openView(u: Unlocked, k: PersonalView<ByteArray>): Flow<SpaceState> {
        val link = linkOf(u.publicKey, k)
        val partner = k.partner?.let(IntimacyWire::decodeKey)
        val derived = if (link == Link.Together && partner != null) u.sealFor(partner) else null
        if (derived == null || partner == null) {
            u.latest.set(null)
            // A partner key that does not derive (malformed) reads as not joined yet: nothing opens.
            val shown = if (link == Link.Together) Link.Waiting else link
            return u.record.map { record ->
                val status = if (record.run == null) BoundaryStatus.NotShared else BoundaryStatus.Waiting
                SpaceState.Open(
                    OpenView(
                        shown,
                        record.heat,
                        HeatLevel.Romantic,
                        ActivityView.NONE,
                        emptyList(),
                        status,
                        record.answers,
                    ),
                )
            }
        }
        return combine(
            core.engine.items(IntimacyCollections.activity, SpaceCore.ACTIVITY_READ),
            core.engine.items(IntimacyCollections.stance, PersonalRegister.MAX_ITEMS),
            core.engine.items(IntimacyCollections.boundaries, PersonalRegister.MAX_ITEMS),
            core.engine.latestItems(IntimacyCollections.notes, SpaceModel.NOTE_READ),
            u.record,
        ) { activity, stance, shares, notes, record ->
            // Asked for on each emission, never kept: a seal is O(1) once derived, and none is used after it closed.
            val seal = u.sealFor(partner)
            if (u.closed || seal == null) return@combine SpaceState.Locked
            val content = SpaceModel.open(seal, activity, stance, shares, notes)
            u.latest.set(content)
            SpaceState.Open(
                OpenView(
                    link = Link.Together,
                    heat = record.heat,
                    agreed = HeatLevel.agreed(record.heat, content.partnerStance?.heat),
                    activity = SpaceModel.activity(content),
                    notes = SpaceModel.notes(content, record),
                    boundaries = SpaceModel.boundaries(content, record, Topics.ids),
                    answers = record.answers,
                ),
            )
        }
    }

    private fun linkOf(publicKey: ByteArray, k: PersonalView<ByteArray>): Link {
        val mine = core.mineIs(k, publicKey)
        val partner = k.partner?.let(IntimacyWire::decodeKey) != null
        return when {
            mine && partner -> Link.Together
            mine -> Link.Waiting
            partner -> Link.Invited
            else -> Link.NotShared
        }
    }

    /** While off, this phone shares nothing of the mode; while open, it withdraws a key that is not its own. */
    private suspend fun keepOffClean() {
        val anyContent = combine(IntimacyCollections.content.map { core.engine.items(it, 1) }) { lists ->
            lists.any { it.isNotEmpty() }
        }
        combine(core.mode, core.keys.view, core.contentShown, anyContent) { m, k, shown, content ->
            when {
                !shown -> Cleanup.None
                m is Mode.Off && (k.mine != null || content) -> Cleanup.Off
                m is Mode.Open && k.mine != null && !core.mineIs(k, m.unlocked.publicKey) -> Cleanup.Stale
                else -> Cleanup.None
            }
        }.distinctUntilChanged().collect { task ->
            when (task) {
                Cleanup.Off -> core.outcome(CLEAN_FAILED, core.action { core.clearShared() })
                Cleanup.Stale -> core.outcome(CLEAN_FAILED, core.action { core.keys.publish(null) })
                Cleanup.None -> Unit
            }
        }
    }

    private enum class Cleanup { None, Off, Stale }

    private companion object {
        /** Time for the engine to send a just-written pause over the open session before storage closes. */
        const val SEND_GRACE_MILLIS = 150L
        val LOCKED = LogEvent.of("intimacy.locked")
        val ENABLED = LogEvent.of("intimacy.enabled")
        val DISABLED = LogEvent.of("intimacy.disabled")
        val UNLOCK_FAILED = LogEvent.of("intimacy.unlockFailed")
        val CLEAN_FAILED = LogEvent.of("intimacy.cleanFailed")
        val PAUSE_FAILED = LogEvent.of("intimacy.pauseFailed")
        val CALL_STOP_FAILED = LogEvent.of("intimacy.callStopFailed")
    }
}
