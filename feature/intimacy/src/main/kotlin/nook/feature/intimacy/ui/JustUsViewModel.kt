package nook.feature.intimacy.ui

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import nook.core.common.error.ErrorCode
import nook.core.common.platform.DispatcherProvider
import nook.core.common.result.Outcome
import nook.core.games.Card
import nook.core.protocol.chat.MessageId
import nook.feature.intimacy.AssetQuestionDeck
import nook.feature.intimacy.IntimacySpace
import nook.feature.intimacy.QuestionDeck
import nook.feature.intimacy.SpaceState
import nook.feature.intimacy.store.Answer
import nook.feature.intimacy.wire.HeatLevel
import nook.feature.intimacy.wire.Plan
import nook.feature.intimacy.wire.ReplyAnswer
import nook.feature.intimacy.wire.Session
import javax.inject.Inject

/** What a person may say about the current activity; each is their own stance (ADR-109 item 5). */
enum class Consent { Join, Decline, Pause, Resume, Stop }

/**
 * The section's view model (ADR-109). Every action runs once at a time ([busy]); a failure is kept as a code for calm
 * copy, never as text from the error. The fresh credential prompt runs in the UI before [enable] and [unlock].
 */
@HiltViewModel
class JustUsViewModel @Inject constructor(
    private val space: IntimacySpace,
    @ApplicationContext context: Context,
    dispatchers: DispatcherProvider,
) : ViewModel() {
    val state: StateFlow<SpaceState> = space.state

    private val decks = AssetQuestionDeck(context, dispatchers.io)
    private val deckState = MutableStateFlow<QuestionDeck?>(null)
    private val problemState = MutableStateFlow<ErrorCode?>(null)
    private val busyState = MutableStateFlow(false)

    internal val deck: StateFlow<QuestionDeck?> = deckState.asStateFlow()
    val problem: StateFlow<ErrorCode?> = problemState.asStateFlow()
    val busy: StateFlow<Boolean> = busyState.asStateFlow()

    init {
        viewModelScope.launch { deckState.value = decks.deck() }
    }

    /** The card to show, never above [agreed] (the gentler of both heat levels as this phone knows them now). */
    internal fun cardFor(session: Session, position: Int, agreed: HeatLevel): Card? =
        deckState.value?.cardAt(session, position, agreed)

    fun enable(onDone: () -> Unit = {}) = launchAction({ space.enable() }, onDone)

    fun unlock() = launchAction({ space.unlock() })

    fun disable(onDone: () -> Unit = {}) = launchAction({ space.disable() }, onDone)

    fun lockNow() = space.lockNow()

    fun share() = launchAction({ space.share() })

    fun leave() = launchAction({ space.leave() })

    internal fun setHeat(level: HeatLevel) = launchAction({ space.activities.setHeat(level) })

    internal fun propose(level: HeatLevel) = launchAction({ space.activities.propose(level) })

    /** Join, decline, pause, resume or stop the current activity: one write of this person's own stance. */
    fun consent(action: Consent) = launchAction({
        when (action) {
            Consent.Join -> space.activities.join()
            Consent.Decline -> space.activities.decline()
            Consent.Pause -> space.activities.pause()
            Consent.Resume -> space.activities.resume()
            Consent.Stop -> space.activities.stop()
        }
    })

    fun next() = launchAction({ space.activities.next() })

    fun sendSpark(line: Int) = launchAction({ space.notes.sendSpark(line) })

    fun sendText(text: String, onDone: () -> Unit) = launchAction({ space.notes.sendText(text) }, onDone)

    internal fun sendInvitation(plan: Plan, text: String, onDone: () -> Unit) =
        launchAction({ space.notes.sendInvitation(plan, text) }, onDone)

    internal fun reply(invitation: MessageId, answer: ReplyAnswer) =
        launchAction({ space.notes.reply(invitation, answer) })

    fun openNote(id: MessageId) = launchAction({ space.notes.open(id) })

    internal fun setAnswer(index: Int, answer: Answer) = launchAction({ space.boundaries.setAnswer(index, answer) })

    fun shareBoundaries() = launchAction({ space.boundaries.share() })

    fun dismissProblem() {
        problemState.value = null
    }

    /** Pause wins over [busy]: it is never queued behind another action's button state. */
    private fun launchAction(action: suspend () -> Outcome<Unit>, onDone: () -> Unit = {}) {
        viewModelScope.launch {
            busyState.value = true
            try {
                when (val outcome = action()) {
                    is Outcome.Success -> {
                        problemState.value = null
                        onDone()
                    }
                    is Outcome.Failure -> problemState.value = outcome.error.code
                }
            } finally {
                busyState.value = false
            }
        }
    }
}
