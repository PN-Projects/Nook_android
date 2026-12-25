package nook.feature.sealed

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
import nook.core.protocol.sealed.RevealAt
import java.time.LocalDateTime
import java.time.ZoneId
import javax.inject.Inject

/** Why the last action did not happen, in the screen's words. */
enum class SealedProblem { TooLong, TimePassed, TooMany, Locked, Failed }

/** The sealed letters screen (UX_SPEC.md 3.11, ADR-089). */
@HiltViewModel
class SealedViewModel @Inject constructor(private val reveals: SealedReveals) : ViewModel() {
    private val problemState = MutableStateFlow<SealedProblem?>(null)
    private val busyState = MutableStateFlow(false)

    val state: StateFlow<SealedSnapshot> = reveals.state
    val problem: StateFlow<SealedProblem?> = problemState.asStateFlow()
    val busy: StateFlow<Boolean> = busyState.asStateFlow()

    /** The screen is showing: check again now, and the reveal notification has done its work. */
    fun visible() {
        reveals.refresh()
        reveals.clearNotification()
    }

    fun dismissProblem() {
        problemState.value = null
    }

    /**
     * Seals [text] to open at [date] (the person's chosen day and time). [theirTime]: at that wall-clock time
     * wherever the partner is; otherwise at that moment for both, read in this phone's zone.
     */
    fun send(text: String, date: LocalDateTime, theirTime: Boolean, onSent: () -> Unit) {
        if (busyState.value) return
        val at = if (theirTime) {
            RevealAt.LocalMinute(RevealRule.localMinuteOf(date))
        } else {
            RevealAt.Moment(date.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli())
        }
        busyState.value = true
        viewModelScope.launch {
            try {
                when (val sent = reveals.send(text, at)) {
                    is Outcome.Success -> onSent()
                    is Outcome.Failure -> problemState.value = problemOf(sent.error.code)
                }
            } finally {
                busyState.value = false
            }
        }
    }

    fun open(id: MessageId) = act { reveals.open(id) }

    fun delete(id: MessageId) = act { reveals.delete(id) }

    private fun act(action: suspend () -> Outcome<*>) {
        viewModelScope.launch {
            val done = action()
            if (done is Outcome.Failure) {
                val locked = done.error.code == ErrorCode.STORAGE_LOCKED
                problemState.value = if (locked) SealedProblem.Locked else SealedProblem.Failed
            }
        }
    }

    private fun problemOf(code: ErrorCode): SealedProblem = when (code) {
        ErrorCode.PROTOCOL_OVERSIZE -> SealedProblem.TooLong
        ErrorCode.PROTOCOL_INVALID_FIELD -> SealedProblem.TimePassed
        ErrorCode.PLATFORM_RESOURCE_EXHAUSTED -> SealedProblem.TooMany
        ErrorCode.STORAGE_LOCKED -> SealedProblem.Locked
        else -> SealedProblem.Failed
    }
}
