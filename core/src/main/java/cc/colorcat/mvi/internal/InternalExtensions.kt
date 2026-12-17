package cc.colorcat.mvi.internal

import cc.colorcat.mvi.HybridStrategyConfig
import cc.colorcat.mvi.Mvi
import kotlinx.coroutines.flow.Flow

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
