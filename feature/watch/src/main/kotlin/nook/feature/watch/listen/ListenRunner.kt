package nook.feature.watch.listen

import android.net.Uri
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nook.core.media.watch.WatchEffect
import nook.core.media.watch.WatchFile
import nook.core.media.watch.WatchPhase
import nook.core.media.watch.WatchSession
import nook.core.protocol.watch.ListenSkip
import nook.core.protocol.watch.ListenStep
import nook.core.protocol.watch.ListenTrack
import nook.core.protocol.watch.TogetherWire
import nook.core.protocol.watch.WatchCodec
import nook.core.protocol.watch.WatchId
import nook.core.protocol.watch.WatchMessage
import nook.feature.watch.PickedFile
import nook.feature.watch.WatchFiles

/** What the watch coordinator lends Listen together. Main thread. */
internal interface ListenHost {
    val session: WatchSession

    fun run(effects: List<WatchEffect>)

    /** This phone's copy [file] is the session's file. */
    fun adopt(file: PickedFile)

    fun acceptStream()

    fun send(message: WatchMessage)

    /** Stream mode can run on the current link. */
    fun streamUsable(): Boolean

    fun positionMillis(): Long

    fun now(): Long

    fun publish()
}

/**
 * Listen together inside the watch coordinator (ADR-118): runs [ListenDriver]'s actions on the shared watch session,
 * keeps the foreground service ([ListenPresence]) up exactly while a playlist runs, and reads the picked files (on
 * [io], at most 50, each fingerprinted at constant cost like a film). Main thread except the file reads.
 */
internal class ListenRunner(
    private val host: ListenHost,
    private val presence: ListenShowing,
    /** Reads one picked file ([WatchFiles.inspect]); called on [io]. */
    private val inspect: (Uri) -> WatchFiles.Result,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    private val newSet: () -> WatchId,
) {
    val driver = ListenDriver<PickedFile> { WatchFile(it.name, it.size, it.fingerprint, it.durationMillis) }
    private var requested = false
    private var expiry: Job? = null

    /** The ended session already handed to the driver: each end is handled once, however often the session runs. */
    private var lastEnded: WatchId? = null

    /** Picked files are being read. */
    var checking = false
        private set

    /**
     * Music may play while Nook is out of sight (ADR-118): a playlist runs, the session's file is one of its tracks
     * (never a film or another playlist offered meanwhile, security review M) and its notification was verified on
     * screen ([ListenPresence.shown]).
     */
    val playsUnseen: Boolean get() = driver.active && driver.owns(host.session.file) && presence.shown.value

    /** Reads up to 50 picked [uris] and starts the playlist, in Stream mode when [stream] and the link allows it. */
    fun start(uris: List<Uri>, stream: Boolean, refused: () -> Unit) = read(uris, refused) { picked ->
        if (host.session.active) return@read refused()
        execute(driver.start(picked, stream && host.streamUsable(), newSet()))
    }

    /** Joins the invitation shown with this person's own copies [uris] (Sync mode). */
    fun join(uris: List<Uri>, refused: () -> Unit) = read(uris, refused) { picked ->
        val invited = host.session.phase as? WatchPhase.Invited ?: return@read
        execute(driver.join(invited.file, picked))
    }

    /** Joins the invitation shown from the leader's phone (Stream mode). */
    fun joinStream() {
        val invited = host.session.phase as? WatchPhase.Invited ?: return
        if (invited.file.listen != null && invited.file.stream) execute(driver.join(invited.file, emptyList()))
    }

    fun step(step: ListenStep) {
        execute(driver.step(step, host.session.sessionId, host.positionMillis(), host.session.role))
    }

    /** The partner's skip request. */
    fun onSkip(skip: ListenSkip) {
        execute(driver.onSkip(skip, host.session.sessionId, host.positionMillis(), host.now()))
    }

    /**
     * A new invitation arrived: the next track of a joined playlist is taken at once; a film or another playlist ends
     * the joined one here (the person answers it themselves).
     */
    fun onInvited() {
        val invited = host.session.phase as? WatchPhase.Invited ?: return
        execute(driver.onInvited(invited.file))
    }

    /** After every batch of the session's effects: a track that ended moves the playlist on. */
    fun afterRun() {
        if (!driver.active) return syncPresence()
        // A film or another playlist holds the session now (a crossed invitation the partner's won, an invitation
        // between two tracks, or one this person proposed or accepted): this playlist is over (security review M).
        if (host.session.active && !driver.owns(host.session.file)) {
            driver.stop()
            return syncPresence()
        }
        when (val phase = host.session.phase) {
            is WatchPhase.Ended -> {
                val id = host.session.sessionId
                if (id != lastEnded) {
                    lastEnded = id
                    execute(driver.onEnded(id, phase.why, host.now()))
                }
            }
            WatchPhase.Playing -> driver.onPlaying()
            else -> Unit
        }
        syncPresence()
    }

    /** The person left the playlist on this phone. */
    fun stop() {
        driver.stop()
        syncPresence()
    }

    /** What the system's media controls show; null outside a playlist. */
    fun snapshot(playing: Boolean, positionMillis: Long, durationMillis: Long): ListenSnapshot? {
        if (!driver.active) return null
        return ListenSnapshot(playing, positionMillis, durationMillis)
    }

    @Suppress("CyclomaticComplexMethod")
    private fun execute(actions: List<ListenAction<PickedFile>>) {
        for (action in actions) {
            when (action) {
                is ListenAction.Propose -> propose(action.file, action.stream, action.track)
                ListenAction.Finish -> host.run(host.session.finished())
                ListenAction.Restart -> host.run(host.session.seek(0, host.now()))
                is ListenAction.AcceptCopy -> {
                    host.adopt(action.file)
                    host.run(host.session.accept(action.file.size, action.file.fingerprint, host.now()))
                }
                ListenAction.AcceptStream -> host.acceptStream()
                // No copy here: an impossible fingerprint ends it as a different file, and the leader skips.
                ListenAction.NoCopy -> host.run(host.session.accept(0, NO_COPY, host.now()))
                is ListenAction.Send -> host.send(action.message)
            }
        }
        if (driver.active && !driver.leading && host.session.phase is WatchPhase.Ended) expireLater()
        syncPresence()
        host.publish()
    }

    private fun propose(file: PickedFile, stream: Boolean, track: ListenTrack) {
        if (host.session.phase is WatchPhase.Ended) host.session.dismiss()
        if (host.session.active) return
        host.adopt(file)
        val offered = WatchFile(file.name, file.size, file.fingerprint, file.durationMillis, stream, track)
        host.run(host.session.propose(offered, host.now()))
    }

    /** The partner waits for the next track at most [ListenDriver.NEXT_TRACK_WAIT_NANOS]; then the playlist is over. */
    private fun expireLater() {
        expiry?.cancel()
        expiry = scope.launch {
            delay(ListenDriver.NEXT_TRACK_WAIT_NANOS / NANOS_PER_MILLI + 1)
            driver.tick(host.now())
            syncPresence()
            host.publish()
        }
    }

    /** The service runs exactly while a playlist does (started from a visible screen: the person's own action). */
    private fun syncPresence() {
        if (driver.active && !requested) {
            requested = true
            presence.show()
        } else if (!driver.active && requested) {
            requested = false
            expiry?.cancel()
            presence.hide()
        }
    }

    private fun read(uris: List<Uri>, refused: () -> Unit, then: (List<PickedFile>) -> Unit) {
        if (checking || uris.isEmpty()) return
        checking = true
        host.publish()
        scope.launch {
            val picked = withContext(io) {
                uris.distinct().take(TogetherWire.MAX_TRACKS).mapNotNull { uri ->
                    (inspect(uri) as? WatchFiles.Result.Picked)?.file
                }
            }
            checking = false
            if (picked.isEmpty()) refused() else then(picked)
            host.publish()
        }
    }

    private companion object {
        const val NANOS_PER_MILLI = 1_000_000L

        /** No real file has this fingerprint with size 0: the session's match fails. */
        val NO_COPY = ByteArray(WatchCodec.FINGERPRINT_SIZE)
    }
}
