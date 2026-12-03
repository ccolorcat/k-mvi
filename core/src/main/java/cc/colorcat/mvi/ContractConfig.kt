package cc.colorcat.mvi

/**
 * Construction-time configuration for a single [ReactiveContract].
 *
 * This groups the bounded queues and buffers that participate in a contract's input and output
 * pipelines. Overflow policies for the snapshot and event buffers are fixed internally to
 * `DROP_OLDEST`; only their capacities are configurable.
 *
 * @property intentQueue Configuration for the dispatch entry queue. It controls when
 *                      [ReactiveContract.dispatch] may return [DispatchResult.Full].
 * @property snapshotBufferCapacity Capacity of the snapshot buffer between state accumulation and
 *                                 the shared state/event streams. Must be positive.
 * @property eventBufferCapacity Capacity of the event-only buffer after events are extracted from
 *                              snapshots. It bounds how many newer pending events are retained when
 *                              an event collector is slow. Must be positive.
 */
data class ContractConfig(
    val intentQueue: IntentQueueConfig = IntentQueueConfig(),
    val snapshotBufferCapacity: Int = DEFAULT_SNAPSHOT_BUFFER_CAPACITY,
    val eventBufferCapacity: Int = DEFAULT_EVENT_BUFFER_CAPACITY,
) {
    init {
        require(snapshotBufferCapacity > 0) {
            "snapshotBufferCapacity must be positive, was $snapshotBufferCapacity"
        }
        require(eventBufferCapacity > 0) {
            "eventBufferCapacity must be positive, was $eventBufferCapacity"
        }
    }

    companion object {
        /**
         * Default capacity of the snapshot buffer.
         *
         * The buffer protects the reducer and intent pipeline from downstream backpressure. A
         * moderate window absorbs short bursts while keeping the number of retained immutable
         * snapshots bounded.
         */
        const val DEFAULT_SNAPSHOT_BUFFER_CAPACITY: Int = 64

        /**
         * Default capacity of the event-only buffer.
         *
         * Events are intended to be low-frequency, time-sensitive UI effects. A smaller window than
         * the snapshot buffer limits how many stale effects can be delivered after a slow collector
         * recovers.
         */
        const val DEFAULT_EVENT_BUFFER_CAPACITY: Int = 16
    }
}
