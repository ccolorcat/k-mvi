package cc.colorcat.mvi

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * Read-only output surface of an MVI contract.
 *
 * State is persistent and replayed; events are transient and best-effort.
 */
interface Contract<S : Mvi.State, E : Mvi.Event> {
    /**
     * Hot, conflated state stream that always exposes the current state.
     *
     * New collectors receive the latest value. Slow collectors may skip intermediate values.
     */
    val stateFlow: StateFlow<S>

    /**
     * Hot broadcast stream of one-shot events.
     *
     * No replay. Each delivered event is offered to every active collector and may be dropped when
     * there is no active collector, a buffer overflows, or delivery is too slow.
     */
    val eventFlow: Flow<E>
}

/**
 * Mutable contract surface: output flows plus [dispatch].
 */
interface ReactiveContract<I : Mvi.Intent, S : Mvi.State, E : Mvi.Event> : Contract<S, E> {
    /**
     * Enqueues [intent] without blocking.
     *
     * The result describes queue submission only; it does not indicate handler completion.
     */
    fun dispatch(intent: I): DispatchResult
}

/**
 * Exposes this contract as read-only [Contract].
 */
fun <I : Mvi.Intent, S : Mvi.State, E : Mvi.Event> ReactiveContract<I, S, E>.asContract(): Contract<S, E> {
    return ReadOnlyContract(this)
}

private class ReadOnlyContract<S : Mvi.State, E : Mvi.Event>(delegate: Contract<S, E>) : Contract<S, E> by delegate
