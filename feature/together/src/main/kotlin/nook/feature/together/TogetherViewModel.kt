package nook.feature.together

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import nook.core.common.platform.NookClock
import nook.core.protocol.chat.MessageId
import nook.core.protocol.together.CheckInKind
import nook.core.protocol.together.PulsePattern
import nook.core.protocol.together.TalkAnswer
import javax.inject.Inject

/** Our space's handle on the app-wide [TogetherEngine] (ADR-087, ADR-093). No logic: every rule lives in the engine. */
@HiltViewModel
class TogetherViewModel @Inject constructor(
    private val engine: TogetherEngine,
    private val clock: NookClock,
) : ViewModel() {
    private val outcome = MutableStateFlow<SendResult?>(null)

    val ui: StateFlow<TogetherUi> get() = engine.ui

    val live: SharedFlow<LiveEffect> get() = engine.effectsLive

    /** The last tap's outcome, for one quiet line; null when there is nothing to say. */
    val notice: StateFlow<SendResult?> = outcome.asStateFlow()

    fun now(): Long = clock.nowEpochMillis()

    fun pulse(pattern: PulsePattern) = launchAct { engine.pulse(pattern) }

    fun ask() = launchAct { engine.askToTalk() }

    fun answer(question: MessageId, answer: TalkAnswer) = launchAct { engine.answer(question, answer) }

    fun dismiss(card: MessageId) = engine.dismiss(card)

    fun checkIn(kind: CheckInKind, note: String) = launchAct { engine.checkIn(kind, note) }

    fun callMeWhenFree() = launchAct { engine.callMeWhenFree() }

    fun clearCallMe() = launchAct { engine.clearCallMe() }

    private fun launchAct(act: suspend () -> SendResult) {
        viewModelScope.launch { outcome.value = act() }
    }
}
