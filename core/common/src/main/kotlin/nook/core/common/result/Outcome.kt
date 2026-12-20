package nook.core.common.result

import nook.core.common.error.ErrorCode
import nook.core.common.error.NookError
import nook.core.common.error.SafeContext
import kotlin.coroutines.cancellation.CancellationException

/**
 * The result type returned by every public module function (ENGINEERING_STANDARDS.md section 2): a value or a typed
 * [NookError], never an unchecked exception across a module boundary.
 */
sealed interface Outcome<out T> {
    data class Success<out T>(val value: T) : Outcome<T>

    data class Failure(val error: NookError) : Outcome<Nothing>

    val isSuccess: Boolean get() = this is Success

    companion object {
        val Unit: Outcome<kotlin.Unit> = Success(kotlin.Unit)
    }
}

fun <T> success(value: T): Outcome<T> = Outcome.Success(value)

fun failure(error: NookError): Outcome<Nothing> = Outcome.Failure(error)

fun failure(code: ErrorCode, context: SafeContext = SafeContext.EMPTY, cause: Throwable? = null): Outcome<Nothing> =
    Outcome.Failure(NookError(code, context, cause))

inline fun <T, R> Outcome<T>.map(transform: (T) -> R): Outcome<R> = when (this) {
    is Outcome.Success -> Outcome.Success(transform(value))
    is Outcome.Failure -> this
}

inline fun <T, R> Outcome<T>.flatMap(transform: (T) -> Outcome<R>): Outcome<R> = when (this) {
    is Outcome.Success -> transform(value)
    is Outcome.Failure -> this
}

inline fun <T> Outcome<T>.mapError(transform: (NookError) -> NookError): Outcome<T> = when (this) {
    is Outcome.Success -> this
    is Outcome.Failure -> Outcome.Failure(transform(error))
}

inline fun <T, R> Outcome<T>.fold(onSuccess: (T) -> R, onFailure: (NookError) -> R): R = when (this) {
    is Outcome.Success -> onSuccess(value)
    is Outcome.Failure -> onFailure(error)
}

inline fun <T> Outcome<T>.onSuccess(action: (T) -> Unit): Outcome<T> = also {
    if (it is Outcome.Success) action(it.value)
}

inline fun <T> Outcome<T>.onFailure(action: (NookError) -> Unit): Outcome<T> = also {
    if (it is Outcome.Failure) action(it.error)
}

fun <T> Outcome<T>.getOrNull(): T? = (this as? Outcome.Success)?.value

fun <T> Outcome<T>.errorOrNull(): NookError? = (this as? Outcome.Failure)?.error

inline fun <T> Outcome<T>.getOrElse(fallback: (NookError) -> T): T = when (this) {
    is Outcome.Success -> value
    is Outcome.Failure -> fallback(error)
}

/**
 * Runs [block] and converts only exceptions of type [E] into a typed failure with [code]. Everything else propagates,
 * which keeps catches narrow (ENGINEERING_STANDARDS.md section 2 rule 3). Cancellation is always rethrown.
 *
 * Example: `catching<IOException, Bytes>(ErrorCode.STORAGE_IO) { file.readBytes() }`.
 */
@Suppress("InstanceOfCheckForException") // A reified type cannot be caught directly; see the catch clause.
inline fun <reified E : Exception, T> catching(
    code: ErrorCode,
    context: SafeContext = SafeContext.EMPTY,
    block: () -> T,
): Outcome<T> = try {
    Outcome.Success(block())
} catch (cancellation: CancellationException) {
    throw cancellation
} catch (
    // Kotlin forbids reified type parameters in catch clauses; every exception other than E is rethrown unchanged,
    // so this is a narrow catch in effect.
    @Suppress("TooGenericExceptionCaught") expected: Exception,
) {
    if (expected is E) Outcome.Failure(NookError(code, context, expected)) else throw expected
}
