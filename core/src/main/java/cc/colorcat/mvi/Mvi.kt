package cc.colorcat.mvi

/**
 * Core MVI types: intent input, persistent state, transient events, and snapshot transitions.
 *
 * Typical flow: `Intent -> IntentHandler -> PartialChange -> Snapshot/State/Event`.
 */
object Mvi {
    /**
     * Base marker for actions entering a contract.
     *
     * [Concurrent] and [Sequential] are mutually exclusive. Intents with neither marker use
     * HYBRID fallback grouping. An intent that implements both markers is a conflict: it falls back
     * to HYBRID group selection and logs a warning once per intent class for each contract.
     */
    interface Intent {
        /**
         * Marks intents that may run concurrently.
         *
         * Concurrent intents share the strategy's bounded concurrency group.
         */
        interface Concurrent : Intent

        /**
         * Marks intents that run one at a time in dispatch order.
         */
        interface Sequential : Intent
    }

    /**
     * Persistent UI state.
     *
     * Implementations should be immutable; changes are produced as new instances.
     */
    interface State

    /**
     * A transient, one-shot side effect.
     *
     * Events are delivered to active [Contract.eventFlow] collectors on a best-effort broadcast basis.
     * Keep an event attached to one [Snapshot] only; [Snapshot.updateState] clears it.
     */
    interface Event

    /**
     * A pure snapshot transformation: `Snapshot -> Snapshot`.
     *
     * [apply] runs synchronously inside the reducer. Keep it small, non-blocking, and non-throwing;
     * async or fallible work belongs in an [IntentHandler].
     */
    fun interface PartialChange<S : State, E : Event> {
        /**
         * Applies this change to [old] and returns the next snapshot.
         */
        fun apply(old: Snapshot<S, E>): Snapshot<S, E>
    }

    /**
     * Immutable `(state, event)` frame used during state accumulation.
     */
    data class Snapshot<S : State, E : Event>(
        val state: S,
        val event: E? = null,
    ) {

        /**
         * Returns a copy with transformed [state] and no event.
         *
         * Use [updateWith] when the next frame also needs an event. Do not chain
         * `withEvent(...).updateState(...)`: the latter clears the event.
         */
        fun updateState(transform: S.() -> S): Snapshot<S, E> {
            return copy(state = state.transform(), event = null)
        }

        /**
         * Returns a copy with the same state and [event] attached.
         */
        fun withEvent(event: E): Snapshot<S, E> = copy(event = event)

        /**
         * Returns a copy with transformed state and [event] attached.
         */
        fun updateWith(event: E, transform: S.() -> S): Snapshot<S, E> {
            return copy(state = state.transform(), event = event)
        }
    }
}
