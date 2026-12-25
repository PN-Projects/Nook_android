package nook.feature.play.daily

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import javax.inject.Inject

/** The Daily question card in Our space (FR-LD-11, ADR-095). State comes from [DailyQuestions.board]. */
@HiltViewModel
class DailyQuestionViewModel @Inject constructor(private val daily: DailyQuestions) : ViewModel() {
    val board: StateFlow<DailyBoard?> = daily.board

    private val problemState = MutableStateFlow<ErrorCode?>(null)
    private val busyState = MutableStateFlow(false)

    /** The last action that failed, as a code for calm copy; cleared by the next success or [dismissProblem]. */
    val problem: StateFlow<ErrorCode?> = problemState.asStateFlow()

    /** True while an answer is being committed (the button is disabled, so it is never committed twice). */
    val busy: StateFlow<Boolean> = busyState.asStateFlow()

    /** Commits [text] for [day]; [onDone] runs only when it was committed. */
    fun answer(day: Int, text: String, onDone: () -> Unit = {}) {
        if (busyState.value) return
        busyState.value = true
        viewModelScope.launch {
            try {
                settle(daily.answer(day, text), onDone)
            } finally {
                busyState.value = false
            }
        }
    }

    /** Reveals both answers of [day] on this phone. */
    fun open(day: Int) {
        viewModelScope.launch { settle(daily.open(day)) {} }
    }

    fun dismissProblem() {
        problemState.value = null
    }

    private fun settle(outcome: Outcome<Unit>, onDone: () -> Unit) {
        when (outcome) {
            is Outcome.Success -> {
                problemState.value = null
                onDone()
            }
            is Outcome.Failure -> problemState.value = outcome.error.code
        }
    }
}
