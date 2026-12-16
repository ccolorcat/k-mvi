package cc.colorcat.mvi.internal

import cc.colorcat.mvi.GroupTagSelector
import cc.colorcat.mvi.HandleStrategy
import cc.colorcat.mvi.HybridStrategyConfig
import cc.colorcat.mvi.IntentHandler
import cc.colorcat.mvi.IntentHandlerDelegate
import cc.colorcat.mvi.IntentTransformer
import cc.colorcat.mvi.Mvi
import cc.colorcat.mvi.RetryPolicy
import cc.colorcat.mvi.strategyTransformer

internal fun <I : Mvi.Intent, S : Mvi.State, E : Mvi.Event> testStrategyTransformer(
    handleStrategy: HandleStrategy,
    hybridStrategyConfig: HybridStrategyConfig,
    groupTagSelector: GroupTagSelector<I>,
    handler: IntentHandler<I, S, E>,
    retryPolicy: RetryPolicy<I>,
): IntentTransformer<I, S, E> {
    return strategyTransformer(
        handleStrategy = handleStrategy,
        hybridStrategyConfig = hybridStrategyConfig,
        groupTagSelector = groupTagSelector,
        handler = IntentHandlerDelegate(defaultHandler = handler, retryPolicy = retryPolicy),
    )
}
