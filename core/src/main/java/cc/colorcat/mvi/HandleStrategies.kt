package cc.colorcat.mvi

import cc.colorcat.mvi.internal.requireSupportedChannelConfig
import kotlinx.coroutines.channels.Channel

/**
 * Intent scheduling strategy.
 *
 * [CONCURRENT] uses `flatMapMerge`, [SEQUENTIAL] uses `flatMapConcat`, and [HYBRID] combines both
 * by intent marker and fallback group tag. [HYBRID] is the default.
 */
enum class HandleStrategy {
    /**
     * Runs intents concurrently up to the Coroutines `flatMapMerge` default limit.
     *
     * No ordering guarantees; use for independent work.
     */
    CONCURRENT,

    /**
     * Processes every intent one at a time in FIFO order.
     */
    SEQUENTIAL,

    /**
     * Concurrent intents share one bounded group; sequential intents share one FIFO group.
     *
     * Unmarked intents are grouped by [GroupTagSelector] and run sequentially within a tag, in
     * parallel across tags. All groups share one routing coroutine: a full group channel blocks
     * routing for every group.
     *
     * If a handler Flow ends with a cancellation exception while routing is still active, the group
     * is closed and removed and the cancellation is logged at WARN. This also applies to the shared
     * concurrent group. Intents already accepted by that group (in flight or buffered) are dropped
     * without retry; an intent still waiting to be accepted may be retried once on the replacement
     * group. The next intent for the same tag opens a new group. Non-cancellation failures and
     * cancellation exceptions whose cause chain ends in a non-cancellation exception (unwrapped to
     * that failure) fail the contract.
     */
    HYBRID
}

/**
 * Selects the HYBRID fallback group tag for an intent.
 *
 * Equal tags are serialized; different tags may run concurrently. Tags should have stable
 * equals/hashCode behavior and low cardinality.
 */
fun interface GroupTagSelector<in I : Mvi.Intent> {
    fun selectTag(intent: I): Any

    companion object {
        fun <I : Mvi.Intent> byClass(): GroupTagSelector<I> {
            return GroupTagSelector { it.javaClass }
        }
    }
}

/**
 * Runtime settings for [HandleStrategy.HYBRID].
 *
 * Bounded groups log warnings at 80% capacity and when routing is about to suspend. Unlimited,
 * rendezvous, and conflated groups are not fill-monitored. Diagnostics never change routing.
 *
 * @property groupChannelCapacity Per-group channel capacity. [Channel.CONFLATED] is latest-wins
 *   and may replace an older pending intent in the same group.
 * @property groupCountWarningThreshold Active-group count that triggers the first warning; warnings
 *   double thereafter. [Int.MAX_VALUE] disables group-count warnings.
 */
data class HybridStrategyConfig(
    val groupChannelCapacity: Int = Channel.BUFFERED,
    val groupCountWarningThreshold: Int = DEFAULT_GROUP_COUNT_WARNING_THRESHOLD,
) {
    init {
        requireSupportedChannelConfig(
            name = "groupChannelCapacity",
            capacity = groupChannelCapacity,
        )
        require(groupCountWarningThreshold > 0) {
            "groupCountWarningThreshold must be positive; use Int.MAX_VALUE to disable warnings."
        }
    }

    override fun toString(): String {
        return "HybridStrategyConfig(" +
            "groupChannelCapacity=$groupChannelCapacity, " +
            "groupCountWarningThreshold=$groupCountWarningThreshold" +
            ")"
    }

    companion object {
        const val DEFAULT_GROUP_COUNT_WARNING_THRESHOLD: Int = 256
    }
}
