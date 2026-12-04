package cc.colorcat.mvi

/**
 * Handles terminal pipeline failures after the intent queue has been cancelled.
 *
 * Returning suppresses propagation; throwing propagates the error. In both cases the contract
 * remains unavailable.
 */
fun interface FatalErrorHandler {
    /**
     * Handles [error]. Returning does not recover the contract.
     */
    fun handle(error: Throwable)

    companion object {
        /**
         * Propagates the original error.
         */
        val Rethrow: FatalErrorHandler = FatalErrorHandler { error ->
            throw error
        }
    }
}
