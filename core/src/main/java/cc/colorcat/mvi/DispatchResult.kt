package cc.colorcat.mvi

/**
 * Result of a non-blocking [ReactiveContract.dispatch] call.
 *
 * Describes queue submission only, never handler start or completion.
 */
sealed class DispatchResult {
    /**
     * The queue accepted the request. Some queue policies may still drop it later.
     */
    data object Submitted : DispatchResult()

    /**
     * The contract is terminal and cannot process this or future intents.
     */
    data object Unavailable : DispatchResult()

    /**
     * The queue is temporarily full. The contract is still alive; retry later.
     */
    data object Full : DispatchResult()
}
