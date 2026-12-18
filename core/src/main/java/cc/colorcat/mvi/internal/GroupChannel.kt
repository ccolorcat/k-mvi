package cc.colorcat.mvi.internal

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.channels.Channel
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

private const val GROUP_CAPACITY_WARNING_PERCENT = 80
private const val GROUP_CAPACITY_WARNING_RESET_PERCENT = 50
private const val PERCENT_BASE = 100

// Read once, matching Channel.Factory; the system property should be configured at JVM startup.
@OptIn(DelicateCoroutinesApi::class)
private val defaultBufferedChannelCapacity: Int =
    resolveBufferedChannelCapacity(System.getProperty(Channel.DEFAULT_BUFFER_PROPERTY_NAME))

/**
 * Group channel plus an optional bounded-capacity monitor.
 *
 * The monitor is installed for [Channel.BUFFERED] and positive bounded capacities; otherwise
 * [onBuffered], [onFull], and [onConsumed] are no-ops.
 *
 * Valid only while its consumer flow is active. When that flow completes, the owner must terminate
 * the channel: [close] for graceful shutdown, or [cancel] to abort a send already suspended on it.
 * Buffered but unconsumed intents may be discarded either way.
 */
internal class GroupChannel<I>(val tag: Any, capacity: Int) {
    val channel = Channel<I>(capacity)

    // Advisory fast path; a close racing with the check is handled by sendWithReopen.
    @OptIn(DelicateCoroutinesApi::class)
    val isClosedForSend: Boolean
        get() = channel.isClosedForSend

    private val capacityMonitor = when (capacity) {
        Channel.BUFFERED -> CapacityMonitor(tag, defaultBufferedChannelCapacity)
        in 1 until Channel.UNLIMITED -> CapacityMonitor(tag, capacity)
        else -> null
    }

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

/**
 * Best-effort fill monitor for a bounded group channel.
 *
 * [onBuffered] and [onConsumed] may run in different coroutines, so the tracked depth is
 * approximate and can briefly go negative. This affects only diagnostics, never routing or
 * backpressure; a custom throwing [cc.colorcat.mvi.Logger] propagates to the routing coroutine.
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
                "(>=${GROUP_CAPACITY_WARNING_PERCENT}%): handler is slow; shared routing blocks when full. " +
                "Throttle producers or increase groupChannelCapacity."
        }
    }

    private fun warnFull() {
        logger.w(TAG) {
            "HYBRID group ${tag.tagLabel} channel is FULL at trySend (capacity=$capacity). " +
                "Routing may suspend; ALL groups will be blocked until capacity frees up. " +
                "Increase groupChannelCapacity or use Channel.UNLIMITED."
        }
    }
}

private fun Int.percentageCeiling(percent: Int): Int =
    ((toLong() * percent + PERCENT_BASE - 1L) / PERCENT_BASE).toInt()

private fun Int.percentageFloor(percent: Int): Int =
    (toLong() * percent / PERCENT_BASE).toInt()
