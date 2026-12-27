package nook.feature.call.byhand

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import nook.core.common.error.ErrorCode
import kotlin.time.Duration

/**
 * The session's answer to a verified code handed to it (ADR-116, review L-2), in words the screen can be honest with.
 *
 * - Taken in time, and still this exchange's ([onTaken] true): null, the code was read.
 * - Not taken (another step, an ended attempt), or taken for an exchange that has since gone: PROTOCOL_INVALID_FIELD.
 * - No answer within [wait]: SIGNALING_WAIT_TIMEOUT, "still checking". The code's counter is already used, so reading
 *   it again could only say "already used"; instead the answer is still awaited on [scope] for up to [late], and a code
 *   taken late is marked read through [onTaken] as if it had been in time. Bounded: one waiter per code read, ended by
 *   the answer or by [late].
 *
 * [onTaken] marks the code read if its exchange is still the current one and says whether it was.
 */
internal suspend fun answerFor(
    taken: Deferred<Boolean>,
    scope: CoroutineScope,
    wait: Duration,
    late: Duration,
    onTaken: () -> Boolean,
): ErrorCode? = when (withTimeoutOrNull(wait) { taken.await() }) {
    true -> if (onTaken()) null else ErrorCode.PROTOCOL_INVALID_FIELD
    false -> ErrorCode.PROTOCOL_INVALID_FIELD
    null -> {
        scope.launch { if (withTimeoutOrNull(late) { taken.await() } == true) onTaken() }
        ErrorCode.SIGNALING_WAIT_TIMEOUT
    }
}
