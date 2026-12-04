package cc.colorcat.mvi

/**
 * Construction-time queue and buffer settings for one contract.
 *
 * Snapshot and event buffers are bounded and use `DROP_OLDEST`.
 *
 * @property intentQueue Dispatch entry queue configuration.
 * @property snapshotBufferCapacity Snapshot buffer capacity; must be positive.
 * @property eventBufferCapacity Event buffer capacity; must be positive.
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
        const val DEFAULT_SNAPSHOT_BUFFER_CAPACITY: Int = 64
        const val DEFAULT_EVENT_BUFFER_CAPACITY: Int = 16
    }
}
