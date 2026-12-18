package cc.colorcat.mvi.internal

import kotlinx.coroutines.CancellationException

/**
 * Wraps a [CancellationException] that escaped an intent handler while the collecting coroutine
 * was still active.
 *
 * Merge operators like `flatMapMerge`/`flattenMerge` treat child cancellation as normal completion.
 * This regular failure keeps it observable to the owning strategy (fatal for CONCURRENT/SEQUENTIAL,
 * recoverable group completion for HYBRID) until the contract unwraps it before
 * [cc.colorcat.mvi.FatalErrorHandler] is invoked.
 */
internal class HandlerCancellationException(
    val cancellation: CancellationException,
) : IllegalStateException("Intent handler was cancelled while active", cancellation)

/**
 * Returns the first non-cancellation cause in the cause chain, or null if all causes are
 * cancellations. Coroutines may attach a recovery copy whose own cause is the original cancellation.
 */
internal tailrec fun CancellationException.nonCancellationCauseOrNull(): Throwable? {
    return when (val next = cause) {
        is CancellationException -> next.nonCancellationCauseOrNull()
        else -> next
    }
}

/**
 * Returns the wrapped cancellation for [HandlerCancellationException]; other throwables as-is.
 */
internal fun Throwable.unwrapHandlerCancellation(): Throwable =
    if (this is HandlerCancellationException) cancellation else this
