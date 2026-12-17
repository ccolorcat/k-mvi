package cc.colorcat.mvi.internal

import kotlinx.coroutines.CancellationException

/**
 * Wraps a pure [CancellationException] that escaped an intent handler while the collecting
 * coroutine was still active.
 *
 * Merge operators such as `flatMapMerge` and `flattenMerge` collect inner flows in child coroutines
 * and treat a child cancellation as a normal child completion. A handler cancellation must instead
 * be observed by the owning strategy (fatal for CONCURRENT/SEQUENTIAL, recoverable group completion
 * for HYBRID), so it is surfaced as this regular failure and unwrapped by the contract before the
 * [cc.colorcat.mvi.FatalErrorHandler] is invoked.
 */
internal class HandlerCancellationException(
    val cancellation: CancellationException,
) : IllegalStateException("Intent handler was cancelled while active", cancellation)

/**
 * Returns the first non-cancellation cause in this cancellation's cause chain, or null when the
 * chain consists only of cancellations.
 *
 * The chain is walked because coroutines may attach a recovery copy of the cancellation whose own
 * cause is the original cancellation.
 */
internal tailrec fun CancellationException.nonCancellationCauseOrNull(): Throwable? {
    val next = cause
    return when (next) {
        is CancellationException -> next.nonCancellationCauseOrNull()
        else -> next
    }
}

/**
 * Returns the wrapped cancellation when this throwable came from [HandlerCancellationException].
 */
internal fun Throwable.unwrapHandlerCancellation(): Throwable =
    if (this is HandlerCancellationException) cancellation else this
