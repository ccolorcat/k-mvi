package cc.colorcat.mvi

/**
 * Handles terminal failures in the MVI processing pipeline.
 *
 * This hook is for developer errors and failures that the configured [RetryPolicy] gives up on.
 * It also receives cancellation exceptions that escape a handler Flow or custom transformer while
 * the contract scope is still active; these are terminal and are not retried. Normal cancellation
 * caused by contract-scope shutdown bypasses this hook.
 * K-MVI cancels the contract's intent queue before invoking it, so it cannot recover or restart
 * processing. Implementations choose how the terminal failure is exposed:
 * - Return normally to suppress exception propagation after observing or reporting the failure.
 * - Throw the received error or another exception to propagate it from the processing coroutine.
 *
 * In either case, the contract remains unavailable and later dispatches return
 * [DispatchResult.Unavailable].
 *
 * ## Execution Thread
 *
 * [handle] is invoked inside the contract pipeline's `catch` operator, which runs on
 * [kotlinx.coroutines.Dispatchers.Default] (the pipeline is `flowOn(Default)`, and `catch`
 * sits upstream of it). Do **not** perform UI work directly here; switch to the main
 * dispatcher first if needed:
 *
 * ```kotlin
 * errorHandler = FatalErrorHandler { error ->
 *     crashlytics.recordException(error)   // safe: background work
 *     // Toast.makeText(context, ...)     // WRONG: crashes on the Default dispatcher
 * }
 * ```
 */
fun interface FatalErrorHandler {
    /**
     * Handles the terminal [error]. Returning suppresses exception propagation; throwing exposes
     * the original or a replacement exception. Neither choice resumes contract processing.
     *
     * Invoked on [kotlinx.coroutines.Dispatchers.Default] — see the interface KDoc.
     */
    fun handle(error: Throwable)

    companion object {
        /**
         * Propagates the original error from the processing coroutine.
         */
        val Rethrow: FatalErrorHandler = FatalErrorHandler { error ->
            throw error
        }
    }
}
