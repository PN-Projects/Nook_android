package nook.feature.together.skies

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import nook.core.common.error.ErrorCode
import nook.core.common.log.LogEvent
import nook.core.common.log.LogField
import nook.core.common.log.LogTag
import nook.core.common.log.NookLogger
import nook.core.common.log.debug
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.shared.CollectionId
import nook.core.protocol.skies.SkyCodec
import nook.core.protocol.skies.SkyShare
import nook.core.shared.PersonalRegister
import nook.core.shared.PersonalView
import nook.core.shared.SharedEngine
import nook.core.shared.SharedType
import nook.core.shared.ValueCodec
import nook.core.storage.sharing.SharedItem
import nook.core.storage.sharing.SharingSettings
import java.time.ZoneId

/** The skies collection (PROTOCOL.md section 12.5, ADR-092): one singleton per pairing, one register per author. */
object SkyCollections {
    val skies: CollectionId = CollectionId.singleton(SkyCodec.COLLECTION_TYPE)

    // Owner-written: each phone writes only its own person's share (ADR-103 amendment C).
    val type: SharedType = SharedType(SkyCodec.COLLECTION_TYPE, setOf(SkyCodec.ITEM_SHARE), ownerWritten = true)

    /** Unreadable values (another version, a broken one) decode to null and count as nothing shared. */
    val codec: ValueCodec<SkyShare> = object : ValueCodec<SkyShare> {
        override fun encode(value: SkyShare): ByteArray =
            checkNotNull(SkyCodec.encode(value)) { "Invariant: only encodable shares are published" }

        override fun decode(bytes: ByteArray): SkyShare? = (SkyCodec.decode(bytes) as? Outcome.Success)?.value
    }
}

/** Both people's sky shares as this phone sees them; the publisher writes only this phone's own. */
interface SkyBoard {
    val view: Flow<PersonalView<SkyShare>>

    /** Makes this phone's share [share], or withdraws it when null. */
    suspend fun publish(share: SkyShare?): Outcome<Unit>

    /** Changes when writes are taken again after a restore's shared hold (ADR-103 amendment): decide again then. */
    val writable: Flow<Long> get() = flowOf(0L)
}

/** [SkyBoard] over a [PersonalRegister] of the shared collections engine (CLAUDE.md rule 12). */
class SharedSkyBoard(engine: SharedEngine) : SkyBoard {
    private val register = PersonalRegister(engine, SkyCollections.skies, SkyCodec.ITEM_SHARE, SkyCollections.codec)

    override val view: Flow<PersonalView<SkyShare>> = register.view

    override suspend fun publish(share: SkyShare?): Outcome<Unit> = register.publish(share)

    override val writable: Flow<Long> = register.writable
}

/**
 * Keeps this phone's published sky share equal to what the person chose (COUPLE_FEATURES.md section 4, FR-LD-13,
 * ADR-092, CLAUDE.md rule 11):
 * - "Local time" off, or sharing paused: nothing is published, and a share published before is withdrawn.
 * - "Local time" on: the zone. "Sleep hours" on as well, with hours set: the zone and the sleep window. A sleep window
 *   is never published without the zone.
 * - Nothing is decided until the choices and the sleep hours have been read after unlock and the shared state is on
 *   screen ([visible]): before that every toggle reads off, and acting on it would withdraw what the person shares.
 *
 * It writes only when the wanted share differs from the one present (a zone change while travelling, a toggle, new
 * hours), so steady state costs nothing; the zone is read again whenever [zoneChanges] fires or the gate opens. A
 * failed write is retried by a bounded back-off ([RETRY_DELAYS_MILLIS]) and then waits for the next change. Every
 * write is one shared-engine transaction with a timeout ([WRITE_TIMEOUT_MILLIS]). O(1) per decision.
 *
 * While a restore holds shared state (ADR-103) only a withdrawal is written: a changed share withdraws the one
 * published (the board does that), and the wanted share is published again once the hold is released
 * ([SkyBoard.writable]), so turning a toggle off during a restore never leaves the old share with the partner (security
 * re-review M-1).
 */
// Every argument is a distinct input of the decision.
@Suppress("LongParameterList")
class SkyPublisher(
    private val board: SkyBoard,
    private val sharing: SharingSettings,
    private val sleep: Flow<SleepState>,
    private val visible: Flow<Boolean>,
    private val zoneNow: () -> ZoneId,
    private val zoneChanges: Flow<Unit>,
    private val scope: CoroutineScope,
    private val logger: NookLogger,
) {
    /** What the publisher should do. */
    sealed interface Plan {
        /** Not known yet what the person chose: write nothing. */
        data object Wait : Plan

        /** Make the published share [share] (null: none). */
        data class Publish(val share: SkyShare?) : Plan
    }

    private var job: Job? = null

    fun start() {
        if (job != null) return
        // One snapshot of the choices, never several flows: the decision must not see one toggle updated and another
        // (or "ready") not yet, which could withdraw a share for a moment.
        val choices = combine(
            sharing.snapshot,
            visible,
            sleep,
            zoneChanges.onStart { emit(Unit) },
        ) { snapshot, shown, hours, _ ->
            if (snapshot.ready && shown) {
                plan(snapshot.shared(SharedItem.LocalTime), snapshot.shared(SharedItem.SleepWindow), hours, zoneNow())
            } else {
                Plan.Wait
            }
        }.distinctUntilChanged()
        val present = board.view.map { it.mine }.distinctUntilChanged()
        job = scope.launch {
            var attempt: Job? = null
            combine(choices, present, board.writable) { plan, mine, _ -> plan to mine }.collect { (plan, mine) ->
                attempt?.cancel()
                if (plan is Plan.Publish && plan.share != mine) attempt = launch { publish(plan.share) }
            }
        }
    }

    private suspend fun publish(share: SkyShare?) {
        for (wait in RETRY_DELAYS_MILLIS) {
            val written = withTimeoutOrNull(WRITE_TIMEOUT_MILLIS) { board.publish(share) }
                ?: failure(ErrorCode.STORAGE_IO)
            if (written is Outcome.Success) return
            val code = (written as Outcome.Failure).error.code
            logger.debug(TAG, FAILED) { listOf(LogField.Code("code", code)) }
            if (code == ErrorCode.PLATFORM_RESOURCE_EXHAUSTED) return
            delay(wait)
        }
    }

    companion object {
        /** Waits between failed writes: three tries, then the next change of input tries again. */
        val RETRY_DELAYS_MILLIS = longArrayOf(30_000L, 60_000L, 120_000L)
        const val WRITE_TIMEOUT_MILLIS = 10_000L

        /**
         * The share the person's choices allow (rule 11): null when local time is off (or paused, which reads as
         * off); the sleep window only when it is shared too and set; [Plan.Wait] while the hours are not read yet
         * but would be shared. A zone this codec cannot carry shares nothing. O(1).
         */
        fun plan(localTime: Boolean, sleepShared: Boolean, hours: SleepState, zone: ZoneId): Plan {
            if (!localTime) return Plan.Publish(null)
            val window = when {
                !sleepShared -> null
                hours is SleepState.Known -> hours.window
                else -> return Plan.Wait
            }
            val share = SkyShare(zone.id, window)
            return Plan.Publish(share.takeIf { SkyCodec.encode(it) != null })
        }

        private val TAG = LogTag.of("Skies")
        private val FAILED = LogEvent.of("skies.publishFailed")
    }
}
