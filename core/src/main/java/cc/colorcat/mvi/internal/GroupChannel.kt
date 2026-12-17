package cc.colorcat.mvi.internal

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

private const val GROUP_CAPACITY_WARNING_PERCENT = 80
private const val GROUP_CAPACITY_WARNING_RESET_PERCENT = 50
private const val PERCENT_BASE = 100

// Read once, matching Channel.Factory; the system property should be configured at JVM startup.
private val defaultBufferedChannelCapacity: Int =
    resolveBufferedChannelCapacity(System.getProperty(Channel.DEFAULT_BUFFER_PROPERTY_NAME))

/**
 * Group channel plus an optional bounded-capacity monitor.
 *
 * A monitor is installed for [Channel.BUFFERED] (using the resolved default buffered capacity) and
 * for positive bounded capacities. [Channel.UNLIMITED], [Channel.RENDEZVOUS], [Channel.CONFLATED],
 * and non-positive capacities install no monitor, so [onBuffered], [onFull], and [onConsumed] are
 * no-ops.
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

    private val capacityMonitor = createCapacityMonitor(tag, capacity)

    fun onBuffered() = capacityMonitor?.onBuffered()

    fun onFull() = capacityMonitor?.onFull()

    fun onConsumed() = capacityMonitor?.onConsumed()

    /**
     * Closes the channel without aborting sends that already suspended on it.
     */
    fun close(cause: Throwable?) = channel.close(cause)

    /**
     * Cancels the channel and aborts sends that already suspended on it.
     */
    fun cancel(cause: CancellationException?) = channel.cancel(cause)
}

private fun createCapacityMonitor(tag: Any, capacity: Int): CapacityMonitor? = when (capacity) {
    Channel.BUFFERED -> CapacityMonitor(tag, defaultBufferedChannelCapacity)
    in 1 until Channel.UNLIMITED -> CapacityMonitor(tag, capacity)
    else -> null
}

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
private class CapacityMonitor(private val tag: Any, private val capacity: Int) {
    private val warnAt = capacity.percentageCeiling(GROUP_CAPACITY_WARNING_PERCENT)
    private val rearmAt = capacity.percentageFloor(GROUP_CAPACITY_WARNING_RESET_PERCENT)
    private val depth = AtomicInteger(0)
    private val nearFullWarned = AtomicBoolean(false)
    private val fullWarned = AtomicBoolean(false)

    fun onBuffered() {
        val current = depth.incrementAndGet()
        if (current >= warnAt && nearFullWarned.compareAndSet(false, true)) {
            warnNearFull(current)
        }
    }

    fun onFull() {
        if (fullWarned.compareAndSet(false, true)) {
            warnFull()
        }
    }

    fun onConsumed() {
        if (depth.decrementAndGet() <= rearmAt) {
            rearm()
        }
    }

    private fun rearm() {
        nearFullWarned.set(false)
        fullWarned.set(false)
    }

    private fun warnNearFull(current: Int) {
        logger.w(TAG) {
            "HYBRID group ${tag.tagLabel} channel at $current/$capacity " +
                "(>=${GROUP_CAPACITY_WARNING_PERCENT}%). " +
                "Handler is slower than intent arrival; the shared router will block " +
                "when this channel fills. Throttle producers, review grouping, " +
                "or increase groupChannelCapacity."
        }
    }

    private fun warnFull() {
        logger.w(TAG) {
            "HYBRID group ${tag.tagLabel} channel is FULL at trySend (capacity=$capacity). " +
                "Routing may suspend; if it does, ALL groups will be blocked until capacity becomes available. " +
                "Increase groupChannelCapacity or use Channel.UNLIMITED."
        }
    }
}

private fun Int.percentageCeiling(percent: Int): Int =
    ((toLong() * percent + PERCENT_BASE - 1L) / PERCENT_BASE).toInt()

private fun Int.percentageFloor(percent: Int): Int =
    (toLong() * percent / PERCENT_BASE).toInt()
