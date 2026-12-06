package cc.colorcat.mvi.internal

import cc.colorcat.mvi.HybridStrategyConfig
import cc.colorcat.mvi.Mvi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Class-only diagnostic name for logs. Never includes intent field data.
 */
internal val Mvi.Intent.diagnosticName: String
    get() = this::class.qualifiedName ?: this.javaClass.name

private const val DEFAULT_BUFFERED_CHANNEL_CAPACITY = 64
private const val GROUP_CAPACITY_WARNING_PERCENT = 80
private const val GROUP_CAPACITY_WARNING_RESET_PERCENT = 50
private const val PERCENT_BASE = 100

/**
 * Tracks group channel fill and emits sparse diagnostics.
 */
@OptIn(ExperimentalCoroutinesApi::class)
private class GroupChannel<I>(tag: Any, capacity: Int) {
    val channel = Channel<I>(capacity)

    val isClosedForSend: Boolean
        get() = channel.isClosedForSend

    // Negative means percentage-based monitoring is not meaningful.
    private val fixedCapacity = when (capacity) {
        Channel.BUFFERED -> DEFAULT_BUFFERED_CHANNEL_CAPACITY
        in 1 until Channel.UNLIMITED -> capacity
        else -> -1
    }
    private val warnAt = if (fixedCapacity > 0) {
        fixedCapacity.percentageCeiling(GROUP_CAPACITY_WARNING_PERCENT)
    } else {
        -1
    }
    private val rearmAt = if (fixedCapacity > 0) {
        fixedCapacity.percentageFloor(GROUP_CAPACITY_WARNING_RESET_PERCENT)
    } else {
        -1
    }

    private val depth = AtomicInteger(0)
    private val nearFullWarned = AtomicBoolean(false)
    private val fullWarned = AtomicBoolean(false)
    private val tagLabel = tag.tagLabel

    fun onBuffered() {
        if (fixedCapacity <= 0) return
        val current = depth.incrementAndGet()
        if (current >= warnAt && nearFullWarned.compareAndSet(false, true)) {
            logger.w(TAG) {
                "HYBRID group $tagLabel channel at $current/$fixedCapacity (>=80%). " +
                    "Handler is slower than intent arrival; the shared router will block " +
                    "when this channel fills. Throttle producers, review grouping, " +
                    "or increase groupChannelCapacity."
            }
        }
    }

    fun onWillSuspend() {
        if (fixedCapacity <= 0) return
        if (fullWarned.compareAndSet(false, true)) {
            logger.w(TAG) {
                "HYBRID group $tagLabel channel is FULL (capacity=$fixedCapacity). " +
                    "Routing suspended — ALL groups are now blocked. " +
                    "Increase groupChannelCapacity or use Channel.UNLIMITED."
            }
        }
    }

    fun onConsumed() {
        if (fixedCapacity <= 0) return
        if (depth.decrementAndGet() <= rearmAt) {
            nearFullWarned.set(false)
            fullWarned.set(false)
        }
    }

    fun close(cause: Throwable?) = channel.close(cause)
}

private fun Int.percentageCeiling(percent: Int): Int =
    ((toLong() * percent + PERCENT_BASE - 1L) / PERCENT_BASE).toInt()

private fun Int.percentageFloor(percent: Int): Int =
    (toLong() * percent / PERCENT_BASE).toInt()

/**
 * Groups intents by tag, emitting one inner Flow per active tag.
 *
 * A group remains registered while its inner Flow is active and is removed once that Flow
 * completes. Equal tags are processed sequentially; different tags may run in parallel. All
 * groups share one routing coroutine, so a full group channel blocks routing for every group.
 * The caller must flatten the outer Flow with high concurrency, for example
 * `flattenMerge(Int.MAX_VALUE)`.
 */
internal fun <I : Mvi.Intent, R> Flow<I>.groupHandle(
    config: HybridStrategyConfig,
    tagSelector: (I) -> Any,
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

    suspend fun openGroup(tag: Any): GroupChannel<I> {
        val group = GroupChannel<I>(tag, config.groupChannelCapacity)
        activeGroups[tag] = group
        val groupFlow = group.channel.consumeAsFlow()
            .onEach { group.onConsumed() }
            .handler(tag)
            .onCompletion {
                // The group can no longer accept intents once its handler Flow completes.
                // Remove only this exact registration so a concurrently opened replacement
                // for the same tag is never removed.
                activeGroups.remove(tag, group)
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
                // Remove the stale entry first so openGroup writes a clean new mapping.
                if (existingGroup != null) {
                    // Completion cleanup may already have removed it. Only log when this
                    // routing path actually removed the stale registration.
                    if (activeGroups.remove(tag, existingGroup)) {
                        logger.w(TAG) { "Stale channel detected for group ${tag.tagLabel}, reopening." }
                    }
                }
                openGroup(tag)
            } else {
                existingGroup
            }

            // Try a non-blocking send first so a full channel can be diagnosed before suspending.
            val result = group.channel.trySend(intent)
            when {
                result.isSuccess -> group.onBuffered()
                result.isClosed -> {
                    // The channel closed between the check and trySend; propagate its
                    // cancellation instead of reopening.
                    group.channel.send(intent)
                    group.onBuffered()
                }

                else -> {
                    group.onWillSuspend()
                    group.channel.send(intent)
                    group.onBuffered()
                }
            }
        }
    } catch (e: CancellationException) {
        cause = e
        throw e
    } catch (e: Exception) {
        logger.e(TAG, e) { "groupHandle failed, upstream will be cancelled" }
        cause = e
        throw e
    } finally {
        // Propagate the upstream cause so inner flows terminate instead of completing silently.
        val groups = activeGroups.values.toList()
        activeGroups.clear()
        groups.forEach { it.close(cause) }
    }
}
