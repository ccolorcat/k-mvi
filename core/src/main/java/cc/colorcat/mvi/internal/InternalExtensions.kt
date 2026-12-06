package cc.colorcat.mvi.internal

import cc.colorcat.mvi.HybridStrategyConfig
import cc.colorcat.mvi.Mvi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

private val Any.typeName: String
    get() = this::class.qualifiedName ?: javaClass.name

/**
 * Class-only diagnostic name for logs. Never includes intent field data.
 */
internal val Mvi.Intent.diagnosticName: String
    get() = typeName

private const val FALLBACK_BUFFERED_CHANNEL_CAPACITY = 64
private const val GROUP_CAPACITY_WARNING_PERCENT = 80
private const val GROUP_CAPACITY_WARNING_RESET_PERCENT = 50
private const val PERCENT_BASE = 100

/**
 * Resolves the capacity used by [Channel.BUFFERED] for diagnostics.
 *
 * kotlinx.coroutines reads [Channel.DEFAULT_BUFFER_PROPERTY_NAME] once when its channel factory
 * initializes and fails if the value is invalid or outside `1 until Channel.UNLIMITED`. This
 * resolver instead falls back to 64 so diagnostics can never introduce an additional failure.
 * The property must be set before the JVM creates channels for both values to match.
 */
internal fun resolveBufferedChannelCapacity(propertyValue: String?): Int {
    return propertyValue
        ?.toIntOrNull()
        ?.takeIf { it in 1 until Channel.UNLIMITED }
        ?: FALLBACK_BUFFERED_CHANNEL_CAPACITY
}

/**
 * Whether closing the group channel represents recoverable group completion rather than failure.
 *
 * A null cause and [ClosedSendChannelException] represent normal closure. A [CancellationException]
 * whose cause chain contains only cancellation exceptions is treated as a recoverable consumer
 * cancellation while routing remains active; this includes early Flow aborts such as `take(1)`,
 * explicit channel cancellation, and child timeouts. Cancellation wrapping a non-cancellation cause
 * is a real downstream/handler failure and must be propagated.
 *
 * The chain is walked because kotlinx.coroutines may resume a suspended send with a
 * stack-trace-recovered copy of the close cause whose own cause is the original exception.
 */
internal fun Throwable?.isRecoverableGroupCloseCause(): Boolean {
    if (this == null || this is ClosedSendChannelException) return true
    if (this !is CancellationException) return false
    var current: Throwable? = cause
    while (current is CancellationException) {
        current = current.cause
    }
    return current == null
}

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

    fun onWillSuspend() {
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
 * and non-positive capacities install no monitor, so [onBuffered], [onWillSuspend], and
 * [onConsumed] are no-ops.
 *
 * The channel is valid only while its consumer flow is active. The owner must close it when that
 * flow completes; intents already buffered but not consumed at that point may be discarded.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class GroupChannel<I>(tag: Any, capacity: Int) {
    val channel = Channel<I>(capacity)

    val isClosedForSend: Boolean
        get() = channel.isClosedForSend

    private val fillMonitor = when (capacity) {
        Channel.BUFFERED -> FillMonitor(tag, defaultBufferedChannelCapacity)
        in 1 until Channel.UNLIMITED -> FillMonitor(tag, capacity)
        else -> null
    }

    fun onBuffered() {
        fillMonitor?.onBuffered()
    }

    fun onWillSuspend() {
        fillMonitor?.onWillSuspend()
    }

    fun onConsumed() {
        fillMonitor?.onConsumed()
    }

    fun close(cause: Throwable?) = channel.close(cause)
}

private fun Int.percentageCeiling(percent: Int): Int =
    ((toLong() * percent + PERCENT_BASE - 1L) / PERCENT_BASE).toInt()

private fun Int.percentageFloor(percent: Int): Int =
    (toLong() * percent / PERCENT_BASE).toInt()

/**
 * Sends [intent] to a group, reopening it once when the original channel closed recoverably
 * (normal close or cancellation without a cause).
 *
 * Non-recoverable close causes are propagated. When the replacement channel also closes
 * recoverably before accepting the intent, the send fails with an [IllegalStateException] carrying
 * the close cause, preventing an unbounded retry loop.
 */
internal suspend fun <I> GroupChannel<I>.sendWithReopen(
    intent: I,
    tag: Any,
    openReplacement: suspend () -> GroupChannel<I>,
    onStale: (GroupChannel<I>) -> Unit,
) {
    var group = this
    var retried = false

    fun completedBeforeAccepting(cause: Throwable?): IllegalStateException {
        return IllegalStateException(
            "Group handler for tag ${tag.tagLabel} completed before accepting intent",
            cause,
        )
    }

    suspend fun reopenAfterClose(cause: Throwable?) {
        // Cancellation must win over a close cause when both race.
        currentCoroutineContext().ensureActive()
        if (cause != null && !cause.isRecoverableGroupCloseCause()) throw cause
        if (retried) throw completedBeforeAccepting(cause)
        retried = true
        onStale(group)
        group = openReplacement()
    }

    while (true) {
        // Try a non-blocking send first so a full channel can be diagnosed before suspending.
        val result = group.channel.trySend(intent)
        when {
            result.isSuccess -> {
                group.onBuffered()
                return
            }

            result.isClosed -> {
                reopenAfterClose(result.exceptionOrNull())
            }

            else -> {
                group.onWillSuspend()
                try {
                    group.channel.send(intent)
                } catch (t: Throwable) {
                    // The channel can close after trySend reports capacity is available.
                    reopenAfterClose(t)
                    continue
                }
                // Keep this outside the send try: a monitoring/logging failure must not be
                // mistaken for a channel close and must never resend an already delivered intent.
                group.onBuffered()
                return
            }
        }
    }
}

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
 * flow completes, the group channel is closed; intents already buffered but not consumed may be
 * discarded.
 *
 * Equal tags are processed sequentially; different tags may run in parallel. All groups share one
 * routing coroutine, so a full group channel blocks routing for every group. The caller must
 * flatten the outer Flow with high concurrency, for example `flattenMerge(Int.MAX_VALUE)`.
 */
internal fun <I : Mvi.Intent, R> Flow<I>.groupHandle(
    config: HybridStrategyConfig,
    tagSelector: (I) -> Any,
    handler: Flow<I>.(tag: Any) -> Flow<R>,
): Flow<Flow<R>> = groupHandleWithHook(config, tagSelector, {}, handler)

/**
 * [groupHandle] with an internal hook invoked after resolving a group and before sending.
 * Production callers should use [groupHandle].
 */
internal fun <I : Mvi.Intent, R> Flow<I>.groupHandleWithHook(
    config: HybridStrategyConfig,
    tagSelector: (I) -> Any,
    beforeSend: (GroupChannel<I>) -> Unit,
    handler: Flow<I>.(tag: Any) -> Flow<R>,
): Flow<Flow<R>> = flow {
    // Both the routing coroutine and completed group flows mutate this map.
    val activeGroups = ConcurrentHashMap<Any, GroupChannel<I>>()
    var cause: Throwable? = null
    var nextWarningThreshold = config.groupCountWarningThreshold

    fun warnIfGroupCountHigh(tag: Any) {
        if (nextWarningThreshold == Int.MAX_VALUE) return
        val count = activeGroups.size
        if (count < nextWarningThreshold) return
        logger.w(TAG) {
            "groupHandle active groups reached $count " +
                "(threshold=$nextWarningThreshold, openedTag=${tag.tagLabel}). " +
                "High-cardinality group tags keep channels active; use bucketed tags unless " +
                "per-value ordering is required."
        }
        nextWarningThreshold = if (nextWarningThreshold <= Int.MAX_VALUE / 2) {
            nextWarningThreshold * 2
        } else {
            Int.MAX_VALUE
        }
    }

    fun removeStaleGroup(tag: Any, group: GroupChannel<I>) {
        // Completion cleanup may already have removed it. Only log when this routing path
        // actually removed the stale registration.
        if (activeGroups.remove(tag, group)) {
            logger.w(TAG) { "Stale channel detected for group ${tag.tagLabel}, reopening." }
        }
    }

    suspend fun openGroup(tag: Any): GroupChannel<I> {
        val group = GroupChannel<I>(tag, config.groupChannelCapacity)
        activeGroups[tag] = group
        val groupFlow = group.channel.consumeAsFlow()
            .onEach { group.onConsumed() }
            .handler(tag)
            .onCompletion { closeCause ->
                // The group can no longer accept intents once its handler Flow completes.
                // Close before removal so a later lookup cannot observe an open, consumerless
                // channel. An already in-flight send may still race with group completion.
                group.close(closeCause)
                // Remove only this exact registration so a concurrently opened replacement
                // for the same tag is never removed.
                if (activeGroups.remove(tag, group)) {
                    when {
                        closeCause == null -> logger.d(TAG) {
                            "Group flow completed normally and was removed: ${tag.tagLabel}"
                        }

                        closeCause.isRecoverableGroupCloseCause() -> logger.d(TAG) {
                            "Group flow aborted and was removed: ${tag.tagLabel}, cause=${closeCause.typeName}"
                        }

                        else -> logger.d(TAG) {
                            "Group flow failed and was removed: ${tag.tagLabel}, cause=${closeCause.typeName}"
                        }
                    }
                }
            }
        emit(groupFlow)
        warnIfGroupCountHigh(tag)
        return group
    }

    try {
        collect { intent ->
            val tag = tagSelector(intent)
            val existingGroup = activeGroups[tag]
            // Reopen if this is a new tag or the previous channel was torn down.
            val group = if (existingGroup == null || existingGroup.isClosedForSend) {
                if (existingGroup != null) {
                    removeStaleGroup(tag, existingGroup)
                }
                openGroup(tag)
            } else {
                existingGroup
            }

            beforeSend(group)
            group.sendWithReopen(
                intent = intent,
                tag = tag,
                openReplacement = { openGroup(tag) },
                onStale = { stale -> removeStaleGroup(tag, stale) },
            )
        }
    } catch (t: Throwable) {
        cause = t
        if (t !is CancellationException) {
            logger.e(TAG, t) { "groupHandle failed, upstream will be cancelled" }
        }
        throw t
    } finally {
        // Propagate the upstream cause so inner flows terminate instead of completing silently.
        val groups = activeGroups.values.toList()
        activeGroups.clear()
        groups.forEach { it.close(cause) }
    }
}
