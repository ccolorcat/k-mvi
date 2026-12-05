package cc.colorcat.mvi.internal

import cc.colorcat.mvi.ContractConfig
import cc.colorcat.mvi.DispatchResult
import cc.colorcat.mvi.FatalErrorHandler
import cc.colorcat.mvi.GroupTagSelector
import cc.colorcat.mvi.HandleStrategy
import cc.colorcat.mvi.HybridStrategyConfig
import cc.colorcat.mvi.IntentHandler
import cc.colorcat.mvi.IntentHandlerDelegate
import cc.colorcat.mvi.IntentHandlerScope
import cc.colorcat.mvi.IntentTransformer
import cc.colorcat.mvi.Mvi
import cc.colorcat.mvi.ReactiveContract
import cc.colorcat.mvi.RetryPolicy
import cc.colorcat.mvi.strategyTransformer
import cc.colorcat.mvi.toPartialChange
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.scan
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.stateIn

/**
 * Core contract pipeline:
 * `intent channel -> transformer -> scan -> snapshot buffer -> state/event flows`.
 *
 * Transformation and accumulation run on [Dispatchers.Default]. A transformer must stay open for
 * the contract lifetime; normal completion while the scope is active is fatal.
 */
internal open class CoreReactiveContract<I : Mvi.Intent, S : Mvi.State, E : Mvi.Event>(
    scope: CoroutineScope,
    initState: S,
    contractConfig: ContractConfig,
    errorHandler: FatalErrorHandler,
    transformer: IntentTransformer<I, S, E>,
) : ReactiveContract<I, S, E> {
    private val scopeJob = requireNotNull(scope.coroutineContext[Job]) {
        "CoreReactiveContract scope must contain a Job."
    }

    /**
     * Single-consumer dispatch queue, closed when the scope ends or the pipeline fails.
     */
    private val intentsChannel = Channel<I>(
        capacity = contractConfig.intentQueue.capacity,
        onBufferOverflow = contractConfig.intentQueue.onBufferOverflow,
    ).also { channel ->
        scopeJob.invokeOnCompletion {
            channel.close()
        }
    }

    /**
     * Shared snapshots. `flowOn(Default)` and `buffer(DROP_OLDEST)` fuse into one buffer.
     *
     * Sharing is lazy; [stateFlow] is the eager permanent subscriber. Failures close the intent queue
     * and are routed to [FatalErrorHandler].
     */
    private val snapshots: SharedFlow<Mvi.Snapshot<S, E>> = intentsChannel.receiveAsFlow()
        .toPartialChange(transformer)
        .scan(Mvi.Snapshot<S, E>(initState)) { oldSnapshot, partialChange ->
            partialChange.apply(oldSnapshot)
        }
        .onCompletion { cause ->
            // Normal completion is valid only when the contract scope is ending.
            if (cause == null && scopeJob.isActive) {
                throw IllegalStateException(
                    "IntentTransformer completed while the contract scope is still active. " +
                        "A transformer must keep its PartialChange flow open for the contract " +
                        "lifetime; cancel the scope to shut the contract down instead.",
                )
            }
        }
        .catch { cause ->
            if (cause is CancellationException && !scopeJob.isActive) throw cause

            intentsChannel.cancel()
            logger.e(TAG, cause) { "MVI pipeline failed." }
            errorHandler.handle(cause)
        }
        .flowOn(Dispatchers.Default)
        .buffer(
            capacity = contractConfig.snapshotBufferCapacity,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
        .shareIn(scope, SharingStarted.Lazily, 0)

    /**
     * Persistent, conflated state derived from snapshots.
     */
    override val stateFlow: StateFlow<S> = snapshots.map { it.state }
        .stateIn(scope, SharingStarted.Eagerly, initState)

    /**
     * Best-effort event stream. No replay; uses a bounded `DROP_OLDEST` buffer and stops extraction
     * five seconds after the last collector leaves.
     */
    override val eventFlow: Flow<E> = snapshots.mapNotNull { it.event }
        .buffer(
            capacity = contractConfig.eventBufferCapacity,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
        .shareIn(scope, SharingStarted.WhileSubscribed(stopTimeoutMillis = 5_000), 0)

    /**
     * Non-blocking enqueue. [DispatchResult.Submitted] only confirms queue submission.
     */
    override fun dispatch(intent: I): DispatchResult {
        if (!scopeJob.isActive) {
            logger.w(TAG) { "Contract unavailable, intent discarded: ${intent.diagnosticName}" }
            return DispatchResult.Unavailable
        }

        val result = intentsChannel.trySend(intent)
        return when {
            result.isSuccess -> DispatchResult.Submitted
            !scopeJob.isActive || result.isClosed -> {
                logger.w(TAG, result.exceptionOrNull()) {
                    "Contract unavailable, intent discarded: ${intent.diagnosticName}"
                }
                DispatchResult.Unavailable
            }

            else -> {
                logger.w(TAG) { "Intent queue full, intent discarded: ${intent.diagnosticName}" }
                DispatchResult.Full
            }
        }
    }
}

/**
 * Handler-based [CoreReactiveContract] backed by [strategyTransformer].
 */
internal class StrategyReactiveContract<I : Mvi.Intent, S : Mvi.State, E : Mvi.Event> private constructor(
    scope: CoroutineScope,
    initState: S,
    contractConfig: ContractConfig,
    retryPolicy: RetryPolicy<I>,
    errorHandler: FatalErrorHandler,
    handleStrategy: HandleStrategy,
    hybridStrategyConfig: HybridStrategyConfig,
    groupTagSelector: GroupTagSelector<I>,
    private val delegate: IntentHandlerDelegate<I, S, E>,
) : CoreReactiveContract<I, S, E>(
    scope = scope,
    initState = initState,
    contractConfig = contractConfig,
    errorHandler = errorHandler,
    transformer = strategyTransformer(handleStrategy, hybridStrategyConfig, groupTagSelector, delegate, retryPolicy),
) {
    constructor(
        scope: CoroutineScope,
        initState: S,
        contractConfig: ContractConfig,
        retryPolicy: RetryPolicy<I>,
        errorHandler: FatalErrorHandler,
        handleStrategy: HandleStrategy,
        hybridStrategyConfig: HybridStrategyConfig,
        groupTagSelector: GroupTagSelector<I> = GroupTagSelector.byClass(),
        defaultHandler: IntentHandler<I, S, E>?,
    ) : this(
        scope = scope,
        initState = initState,
        contractConfig = contractConfig,
        retryPolicy = retryPolicy,
        errorHandler = errorHandler,
        handleStrategy = handleStrategy,
        hybridStrategyConfig = hybridStrategyConfig,
        groupTagSelector = groupTagSelector,
        delegate = IntentHandlerDelegate(defaultHandler),
    )

    /**
     * Implementation hook for the public `ViewModel.contract(...)` setup DSL.
     */
    internal fun setupIntentHandlers(setup: IntentHandlerScope<I, S, E>.() -> Unit) {
        IntentHandlerScope(delegate).apply(setup)
    }
}
