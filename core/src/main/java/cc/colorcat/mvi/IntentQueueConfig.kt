package cc.colorcat.mvi

import cc.colorcat.mvi.internal.requireSupportedChannelConfig
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel

/**
 * Configuration for the dispatch entry queue.
 *
 * [DispatchResult.Submitted] from [ReactiveContract.dispatch] only means the queue policy accepted
 * the request.
 * With a non-`SUSPEND` overflow policy, Kotlinx materializes [Channel.BUFFERED] and
 * [Channel.RENDEZVOUS] as channels with effective capacity `1`.
 *
 * @property capacity Queue capacity: [Channel.BUFFERED], [Channel.CONFLATED],
 *   [Channel.RENDEZVOUS], or a positive integer.
 * @property onBufferOverflow Policy used when the queue is full. [Channel.CONFLATED] requires
 *   [BufferOverflow.SUSPEND].
 */
data class IntentQueueConfig(
    val capacity: Int = DEFAULT_CAPACITY,
    val onBufferOverflow: BufferOverflow = BufferOverflow.SUSPEND,
) {
    init {
        requireSupportedChannelConfig(
            name = "IntentQueueConfig",
            capacity = capacity,
            onBufferOverflow = onBufferOverflow,
        )
    }

    companion object {
        const val DEFAULT_CAPACITY: Int = 256
    }
}
