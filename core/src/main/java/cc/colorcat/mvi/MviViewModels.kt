package cc.colorcat.mvi

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cc.colorcat.mvi.internal.CoreReactiveContract
import cc.colorcat.mvi.internal.StrategyReactiveContract

/**
 * Low-level contract factory with a custom [IntentTransformer].
 *
 * The contract is created on first access and uses [viewModelScope]. No [RetryPolicy] is attached;
 * the transformer owns its retry behavior.
 *
 * Threading: the returned [Lazy] is not thread-safe. Call this on the main thread, especially the
 * first call, which creates the contract and starts its pipeline; a concurrent first access from
 * several threads may create more than one contract.
 *
 * @param initState Initial state.
 * @param contractConfig Queue and buffer configuration.
 * @param errorHandler Terminal failure handler.
 * @param transformer Converts incoming intents into partial changes.
 */
fun <I : Mvi.Intent, S : Mvi.State, E : Mvi.Event> ViewModel.contract(
    initState: S,
    contractConfig: ContractConfig = KMvi.contractConfig,
    errorHandler: FatalErrorHandler = KMvi.errorHandler,
    transformer: IntentTransformer<I, S, E>,
): Lazy<ReactiveContract<I, S, E>> {
    return ReactiveContractLazy {
        CoreReactiveContract(
            scope = viewModelScope,
            initState = initState,
            contractConfig = contractConfig,
            errorHandler = errorHandler,
            transformer = transformer,
        )
    }
}

/**
 * High-level contract factory with intent handler setup.
 *
 * The contract is created on first access and uses [viewModelScope].
 *
 * Threading: the returned [Lazy] is not thread-safe. Call this on the main thread, especially the
 * first call, which creates the contract, runs [setup] and starts the pipeline; a concurrent first
 * access from several threads may create more than one contract.
 *
 * @param initState Initial state.
 * @param contractConfig Queue and buffer configuration.
 * @param retryPolicy Per-intent retry policy for collected handler Flows.
 * @param errorHandler Terminal failure handler.
 * @param handleStrategy Intent scheduling strategy.
 * @param hybridStrategyConfig Runtime settings for [HandleStrategy.HYBRID].
 * @param groupTagSelector Tag selector for fallback intents in HYBRID mode.
 * @param defaultHandler Optional fallback for unregistered intents.
 * @param setup Handler registration DSL, run once when the contract is created.
 */
fun <I : Mvi.Intent, S : Mvi.State, E : Mvi.Event> ViewModel.contract(
    initState: S,
    contractConfig: ContractConfig = KMvi.contractConfig,
    retryPolicy: RetryPolicy<I> = KMvi.retryPolicy,
    errorHandler: FatalErrorHandler = KMvi.errorHandler,
    handleStrategy: HandleStrategy = KMvi.handleStrategy,
    hybridStrategyConfig: HybridStrategyConfig = KMvi.hybridStrategyConfig,
    groupTagSelector: GroupTagSelector<I> = GroupTagSelector.byClass(),
    defaultHandler: IntentHandler<I, S, E>? = null,
    setup: IntentHandlerScope<I, S, E>.() -> Unit = {},
): Lazy<ReactiveContract<I, S, E>> {
    return ReactiveContractLazy {
        StrategyReactiveContract(
            scope = viewModelScope,
            initState = initState,
            contractConfig = contractConfig,
            retryPolicy = retryPolicy,
            errorHandler = errorHandler,
            handleStrategy = handleStrategy,
            hybridStrategyConfig = hybridStrategyConfig,
            groupTagSelector = groupTagSelector,
            defaultHandler = defaultHandler,
        ).also { it.setupIntentHandlers(setup) }
    }
}

/**
 * Non-thread-safe lazy holder intended for single-threaded ViewModel access.
 *
 * The first access creates the contract and starts its pipeline, so it must happen on the main
 * thread. Later accesses are expected from the main thread as well; `dispatch` itself is safe to
 * call from any thread once the contract exists.
 */
internal class ReactiveContractLazy<I : Mvi.Intent, S : Mvi.State, E : Mvi.Event>(
    create: () -> ReactiveContract<I, S, E>,
) : Lazy<ReactiveContract<I, S, E>> by lazy(LazyThreadSafetyMode.NONE, create)
