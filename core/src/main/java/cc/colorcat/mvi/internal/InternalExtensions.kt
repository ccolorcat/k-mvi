@file:OptIn(DelicateCoroutinesApi::class)

package cc.colorcat.mvi.internal

import cc.colorcat.mvi.HybridStrategyConfig
import cc.colorcat.mvi.Mvi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

private const val GROUP_CAPACITY_WARNING_PERCENT = 80
private const val GROUP_CAPACITY_WARNING_RESET_PERCENT = 50
private const val PERCENT_BASE = 100

// Read once, matching Channel.Factory; the system property should be configured at JVM startup.
private val defaultBufferedChannelCapacity: Int =
    resolveBufferedChannelCapacity(System.getProperty(Channel.DEFAULT_BUFFER_PROPERTY_NAME))

/**
 * Best-effort fill monitor for a bounded group channel.
 *
 * The tracked depth is intentionally approximate: [onBuffered] and [onConsumed] can run in
 * different coroutines, so their atomic updates may interleave with a real receive. The tracked
 * depth can therefore transiently differ from the channel's actual buffer occupancy, including
 * briefly negative values. This affects only diagnostic timing and values, never routing or
 * backpressure; the only exception is a custom [cc.colorcat.mvi.Logger] that throws, whose
 * exception propagates to the routing coroutine.
 */
private class FillMonitor(private val tag: Any, private val capacity: Int) {
    private val warnAt = capacity.percentageCeiling(GROUP_CAPACITY_WARNING_PERCENT)
    private val rearmAt = capacity.percentageFloor(GROUP_CAPACITY_WARNING_RESET_PERCENT)
    private val depth = AtomicInteger(0)
    private val nearFullWarned = AtomicBoolean(false)
    private val fullWarned = AtomicBoolean(false)

    fun onBuffered() {
        val current = depth.incrementAndGet()
        if (current >= warnAt && nearFullWarned.compareAndSet(false, true)) {
            logger.w(TAG) {
                "HYBRID group ${tag.tagLabel} channel at $current/$capacity " +
                    "(>=${GROUP_CAPACITY_WARNING_PERCENT}%). " +
                    "Handler is slower than intent arrival; the shared router will block " +
                    "when this channel fills. Throttle producers, review grouping, " +
                    "or increase groupChannelCapacity."
            }
        }
    }

    fun onFull() {
        if (fullWarned.compareAndSet(false, true)) {
            logger.w(TAG) {
                "HYBRID group ${tag.tagLabel} channel is FULL at trySend (capacity=$capacity). " +
                    "Routing may suspend; if it does, ALL groups will be blocked until capacity becomes available. " +
                    "Increase groupChannelCapacity or use Channel.UNLIMITED."
            }
        }
    }

    fun onConsumed() {
        if (depth.decrementAndGet() <= rearmAt) {
            nearFullWarned.set(false)
            fullWarned.set(false)
        }
    }
}

/**
 * Group channel plus an optional bounded-capacity monitor.
 *
 * A monitor is installed for [Channel.BUFFERED] (using the resolved default buffered capacity) and
 * for positive bounded capacities. [Channel.UNLIMITED], [Channel.RENDEZVOUS], [Channel.CONFLATED],
 * and non-positive capacities install no monitor, so [onBuffered], [onFull], and
 * [onConsumed] are no-ops.
 *
 * The channel is valid only while its consumer flow is active. When that flow completes the owner
 * must terminate it: [close] for graceful shutdown, or [cancel] when the handler flow has already
 * completed and a send suspended on this channel must be aborted. Intents buffered but not consumed
 * may be discarded either way.
 */
internal class GroupChannel<I>(tag: Any, capacity: Int) {
    val channel = Channel<I>(capacity)

    val isClosedForSend: Boolean
        get() = channel.isClosedForSend

    private val fillMonitor = when (capacity) {
        Channel.BUFFERED -> FillMonitor(tag, defaultBufferedChannelCapacity)
        in 1 until Channel.UNLIMITED -> FillMonitor(tag, capacity)
        else -> null
    }

    fun onBuffered() = fillMonitor?.onBuffered()

    fun onFull() = fillMonitor?.onFull()

    fun onConsumed() = fillMonitor?.onConsumed()

    /**
     * Closes the channel without aborting sends that already suspended on it.
     */
    fun close(cause: Throwable?) = channel.close(cause)

    /**
     * Cancels the channel and aborts sends that already suspended on it.
     */
    fun cancel(cause: CancellationException?) = channel.cancel(cause)
}

private fun Int.percentageCeiling(percent: Int): Int =
    ((toLong() * percent + PERCENT_BASE - 1L) / PERCENT_BASE).toInt()

private fun Int.percentageFloor(percent: Int): Int =
    (toLong() * percent / PERCENT_BASE).toInt()

/**
 * Groups intents by tag, emitting one inner Flow per active tag.
 *
 * A group remains registered while its inner Flow is active and is removed once that Flow
 * completes. If a group consumer is cancelled without a cause while routing remains active, a
 * fresh group is opened and the intent is retried once. Exceptional closures and routing
 * cancellation are propagated. If the replacement also closes before accepting the intent,
 * groupHandle fails.
 *
 * The handler must keep collecting its receiver flow for the lifetime of the group. When the handler
 * flow completes, the group channel is closed or cancelled (so a suspended send is aborted and
 * routing can continue); intents already buffered but not consumed may be discarded.
 *
 * A handler flow that ends with a cancellation exception while routing is still active is treated as
 * a recoverable group completion: intents already accepted by that group (in flight or buffered) are
 * dropped without retry, an intent still waiting to be accepted may be retried once on the
 * replacement group, and the cancellation is logged at WARN. Cancellation caused by routing or
 * parent-scope shutdown is logged at DEBUG only. The next intent for the same tag opens a new group.
 *
 * Equal tags are processed sequentially; different tags may run in parallel. All groups share one
 * routing coroutine, so a full group channel blocks routing for every group. The caller must
 * flatten the outer Flow with high concurrency, for example `flattenMerge(Int.MAX_VALUE)`.
 */
internal fun <I : Mvi.Intent, R> Flow<I>.groupHandle(
    config: HybridStrategyConfig,
    tagSelector: (I) -> Any,
    handler: Flow<I>.(tag: Any) -> Flow<R>,
): Flow<Flow<R>> = HybridGroupRouter(config, tagSelector, handler).handle(this)
