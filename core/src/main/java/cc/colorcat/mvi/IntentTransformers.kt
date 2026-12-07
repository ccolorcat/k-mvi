@file:OptIn(ExperimentalCoroutinesApi::class)

package cc.colorcat.mvi

import cc.colorcat.mvi.internal.TAG
import cc.colorcat.mvi.internal.diagnosticName
import cc.colorcat.mvi.internal.groupHandle
import cc.colorcat.mvi.internal.i
import cc.colorcat.mvi.internal.logger
import cc.colorcat.mvi.internal.w
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flatMapConcat
import kotlinx.coroutines.flow.flatMapMerge
import kotlinx.coroutines.flow.flattenMerge
import kotlinx.coroutines.flow.retryWhen
import java.util.concurrent.ConcurrentHashMap

/**
 * Low-level extension point between dispatched intents and snapshot changes.
 *
 * The returned Flow must stay open for the contract lifetime. Normal completion while the scope is
 * active is treated as a fatal error.
 */
fun interface IntentTransformer<I : Mvi.Intent, S : Mvi.State, E : Mvi.Event> {
    /**
     * Transforms [intentFlow] into partial changes.
     */
    fun transform(intentFlow: Flow<I>): Flow<Mvi.PartialChange<S, E>>
}

internal fun <I : Mvi.Intent, S : Mvi.State, E : Mvi.Event> strategyTransformer(
    handleStrategy: HandleStrategy,
    hybridStrategyConfig: HybridStrategyConfig,
    groupTagSelector: GroupTagSelector<I>,
    handler: IntentHandler<I, S, E>,
    retryPolicy: RetryPolicy<I>,
): IntentTransformer<I, S, E> {
    return StrategyIntentTransformer(handleStrategy, hybridStrategyConfig, groupTagSelector, handler, retryPolicy)
}

internal fun <I : Mvi.Intent, S : Mvi.State, E : Mvi.Event> Flow<I>.toPartialChange(
    transformer: IntentTransformer<I, S, E>,
): Flow<Mvi.PartialChange<S, E>> = transformer.transform(this)

private object ConcurrentGroup
private object SequentialGroup

internal class StrategyIntentTransformer<I : Mvi.Intent, S : Mvi.State, E : Mvi.Event>(
    private val handleStrategy: HandleStrategy,
    private val hybridStrategyConfig: HybridStrategyConfig,
    private val groupTagSelector: GroupTagSelector<I>,
    private val handler: IntentHandler<I, S, E>,
    private val retryPolicy: RetryPolicy<I>,
) : IntentTransformer<I, S, E> {
    private val conflictIntentTypes = ConcurrentHashMap.newKeySet<Class<*>>()

    private fun handleWithRetry(intent: I): Flow<Mvi.PartialChange<S, E>> {
        return handler.handle(intent).retryWhen { cause, attempt ->
            cause !is CancellationException && retryPolicy.shouldRetry(intent, attempt, cause)
        }
    }

    override fun transform(intentFlow: Flow<I>): Flow<Mvi.PartialChange<S, E>> {
        logger.i(TAG) {
            if (handleStrategy == HandleStrategy.HYBRID) {
                "Transforming intents using handleStrategy=$handleStrategy, hybridStrategyConfig=$hybridStrategyConfig"
            } else {
                "Transforming intents using handleStrategy=$handleStrategy"
            }
        }
        return when (handleStrategy) {
            HandleStrategy.CONCURRENT -> intentFlow.flatMapMerge { handleWithRetry(it) }
            HandleStrategy.SEQUENTIAL -> intentFlow.flatMapConcat { handleWithRetry(it) }
            HandleStrategy.HYBRID -> intentFlow.hybrid().flattenMerge(concurrency = Int.MAX_VALUE)
        }
    }

    private fun Flow<I>.hybrid(): Flow<Flow<Mvi.PartialChange<S, E>>> {
        return groupHandle(hybridStrategyConfig, ::assignGroupTag) {
            handleByTag(it)
        }
    }

    private fun Flow<I>.handleByTag(tag: Any): Flow<Mvi.PartialChange<S, E>> {
        return if (tag === ConcurrentGroup) {
            flatMapMerge { handleWithRetry(it) }
        } else {
            flatMapConcat { handleWithRetry(it) }
        }
    }

    private fun assignGroupTag(intent: I): Any {
        val isConcurrent = intent is Mvi.Intent.Concurrent
        val isSequential = intent is Mvi.Intent.Sequential
        return when {
            isConcurrent && isSequential -> {
                if (conflictIntentTypes.add(intent.javaClass)) {
                    logger.w(TAG) {
                        "${intent.diagnosticName} implements both Concurrent and Sequential; " +
                            "falling back to hybrid group selection."
                    }
                }
                groupTagSelector.selectTag(intent)
            }

            isConcurrent -> ConcurrentGroup
            isSequential -> SequentialGroup
            else -> groupTagSelector.selectTag(intent)
        }
    }
}
