package cc.colorcat.mvi.internal

import cc.colorcat.mvi.HybridStrategyConfig
import cc.colorcat.mvi.Mvi
import kotlinx.coroutines.flow.Flow

/**
 * Groups intents by tag, emitting one inner Flow per active tag.
 *
 * A group lives while its inner Flow is active. If its consumer is cancelled without a cause while
 * routing stays active, the intent is retried once on a fresh group; other exceptions and routing
 * cancellation propagate, and if the replacement also closes before accepting, groupHandle fails.
 *
 * The handler must keep collecting its receiver flow. When it completes, the channel is closed or
 * cancelled (aborting a suspended send); buffered, unconsumed intents may be discarded.
 *
 * Handler cancellation while routing is active is a recoverable group completion: accepted intents
 * (in flight or buffered) are dropped without retry, an unaccepted intent may be retried once on
 * the replacement group, and it is logged at WARN. Shutdown cancellation is logged at DEBUG only.
 * The next intent for the same tag opens a new group.
 *
 * Equal tags run sequentially, different tags in parallel. All groups share one routing coroutine,
 * so a full group channel blocks every group. Callers must flatten with high concurrency, e.g.
 * `flattenMerge(Int.MAX_VALUE)`.
 */
internal fun <I : Mvi.Intent, R> Flow<I>.groupHandle(
    config: HybridStrategyConfig,
    tagSelector: (I) -> Any,
    handler: Flow<I>.(tag: Any) -> Flow<R>,
): Flow<Flow<R>> = HybridGroupRouter(config, tagSelector, handler).handle(this)
