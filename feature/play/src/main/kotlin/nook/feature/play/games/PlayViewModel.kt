package nook.feature.play.games

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.protocol.chat.MessageId
import javax.inject.Inject

/** The Play page (ADR-099, ADR-120). State comes from [Games.board]; every action reports a code for calm copy. */
@HiltViewModel
class PlayViewModel @Inject constructor(private val games: Games) : ViewModel() {
    val board: StateFlow<GameBoard?> = games.board

    private val problemState = MutableStateFlow<ErrorCode?>(null)
    private val busyState = MutableStateFlow(false)

    /** The last action that failed; cleared by the next success or [dismissProblem]. */
    val problem: StateFlow<ErrorCode?> = problemState.asStateFlow()

    /** True while an action is being written (its controls are disabled, so nothing is sent twice). */
    val busy: StateFlow<Boolean> = busyState.asStateFlow()

    fun begin(kind: Int, onStarted: (MessageId) -> Unit) = act({ games.begin(kind) }, onStarted)

    fun rematch(game: MessageId, onStarted: (MessageId) -> Unit) = act({ games.rematch(game) }, onStarted)

    fun place(game: MessageId, cell: Int) = act({ games.place(game, cell) }) {}

    fun pick(game: MessageId, option: Int) = act({ games.pick(game, option) }) {}

    fun answer(game: MessageId, self: Int, guess: Int) = act({ games.answer(game, self, guess) }) {}

    fun tell(game: MessageId, statements: List<String>, lie: Int) = act({ games.tell(game, statements, lie) }) {}

    fun guess(game: MessageId, pick: Int) = act({ games.guess(game, pick) }) {}

    fun leave(game: MessageId, onDone: () -> Unit) = act({ games.leave(game) }) { onDone() }

    fun dismissProblem() {
        problemState.value = null
    }

    private fun <T> act(action: suspend () -> Outcome<T>, onDone: (T) -> Unit) {
        if (busyState.value) return
        busyState.value = true
        viewModelScope.launch {
            try {
                when (val outcome = action()) {
                    is Outcome.Success -> {
                        problemState.value = null
                        onDone(outcome.value)
                    }
                    is Outcome.Failure -> problemState.value = outcome.error.code
                }
            } finally {
                busyState.value = false
            }
        }
    }
}
