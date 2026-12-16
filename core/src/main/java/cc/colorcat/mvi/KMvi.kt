package cc.colorcat.mvi

import cc.colorcat.mvi.internal.TAG
import cc.colorcat.mvi.internal.d

/**
 * Decides whether a failed handler Flow should be re-collected.
 *
 * Retry is per intent. A retry replays the Flow from the start, including changes already applied
 * and events already emitted. [kotlinx.coroutines.CancellationException] is never offered to this
 * policy. Escaping cancellation while the contract is active is fatal under
 * [HandleStrategy.CONCURRENT] and [HandleStrategy.SEQUENTIAL]; under [HandleStrategy.HYBRID] it is
 * handled as a recoverable group completion (logged at WARN): accepted intents may be dropped and an
 * intent not yet accepted may be retried once by the router. A [kotlinx.coroutines.CancellationException]
 * whose cause chain ends in a non-cancellation exception is unwrapped to that failure and takes the
 * fatal path under every strategy.
 */
fun interface RetryPolicy<in I : Mvi.Intent> {
    fun shouldRetry(intent: I, attempt: Long, cause: Throwable): Boolean
}

/**
 * Global configuration for K-MVI.
 *
 * Call [configure] once during application startup. Configuration is not thread-safe.
 */
object KMvi {
    // Volatile provides cross-thread visibility for readers in Flow pipelines. configure() still
    // performs a non-atomic read-modify-write and must not be called concurrently.
    @Volatile
    private var config: Configuration = Configuration()

    internal val logger: Logger
        get() = config.logger

    internal val handleStrategy: HandleStrategy
        get() = config.handleStrategy

    internal val retryPolicy: RetryPolicy<Mvi.Intent>
        get() = config.retryPolicy

    internal val errorHandler: FatalErrorHandler
        get() = config.errorHandler

    internal val contractConfig: ContractConfig
        get() = config.contractConfig

    internal val hybridStrategyConfig: HybridStrategyConfig
        get() = config.hybridStrategyConfig

    /**
     * Replaces the global configuration using [transform].
     *
     * Not thread-safe; call once from the main thread during application initialization.
     */
    fun configure(transform: Configuration.() -> Configuration) {
        config = config.transform()
        logger.d(TAG) { "configure: $config" }
    }

    /**
     * Global K-MVI configuration.
     *
     * @property contractConfig Per-contract queue and buffer settings.
     * @property handleStrategy Intent handling strategy; defaults to [HandleStrategy.HYBRID].
     * @property hybridStrategyConfig HYBRID runtime settings.
     * @property retryPolicy Per-intent retry policy; defaults to no retry.
     * @property errorHandler Terminal failure handler.
     * @property logger Logger implementation; defaults to WARN threshold.
     */
    data class Configuration(
        val contractConfig: ContractConfig = ContractConfig(),
        val handleStrategy: HandleStrategy = HandleStrategy.HYBRID,
        val hybridStrategyConfig: HybridStrategyConfig = HybridStrategyConfig(),
        val retryPolicy: RetryPolicy<Mvi.Intent> = RetryPolicy { _, _, _ -> false },
        val errorHandler: FatalErrorHandler = FatalErrorHandler.Rethrow,
        val logger: Logger = Logger(),
    ) {
        override fun toString(): String {
            return "Configuration(" +
                "contractConfig=$contractConfig, " +
                "handleStrategy=$handleStrategy, " +
                "hybridStrategyConfig=$hybridStrategyConfig" +
                ")"
        }
    }
}
