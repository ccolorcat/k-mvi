package cc.colorcat.mvi

import cc.colorcat.mvi.internal.HandlerCancellationException
import cc.colorcat.mvi.internal.TAG
import cc.colorcat.mvi.internal.diagnosticName
import cc.colorcat.mvi.internal.i
import cc.colorcat.mvi.internal.logger
import cc.colorcat.mvi.internal.nonCancellationCauseOrNull
import cc.colorcat.mvi.internal.w
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.retryWhen
import java.util.concurrent.ConcurrentHashMap

/**
 * Turns an intent into a cold Flow of snapshot changes.
 *
 * Keep [handle] synchronous and lightweight. Put suspend, I/O, and fallible work inside the
 * returned Flow so retry handling and the configured strategy can manage it.
 */
fun interface IntentHandler<I : Mvi.Intent, S : Mvi.State, E : Mvi.Event> {
    /**
     * Returns the changes produced by [intent].
     *
     * Exceptions thrown while constructing the Flow bypass [RetryPolicy]; collection-time exceptions
     * may be retried. Cancellation is never retried. Escaping cancellation is fatal while the contract
     * scope is active under [HandleStrategy.CONCURRENT] and [HandleStrategy.SEQUENTIAL]. Under
     * [HandleStrategy.HYBRID] it is treated as a recoverable group completion instead: intents
     * already accepted by that group (in flight or buffered) are dropped, an intent not yet accepted
     * may be retried once on the replacement group, a WARN is logged, and the next intent for the
     * same tag opens a new group. A [kotlinx.coroutines.CancellationException] whose cause chain
     * contains a non-cancellation failure is unwrapped to that failure and reaches the fatal path
     * under every strategy; convert expected timeouts inside the handler, for example with
     * `withTimeoutOrNull`.
     */
    fun handle(intent: I): Flow<Mvi.PartialChange<S, E>>
}

/**
 * Registry used by the contract setup DSL.
 *
 * Lookup is by exact runtime class. The framework implementation is internal.
 */
interface IntentHandlerRegistry<I : Mvi.Intent, S : Mvi.State, E : Mvi.Event> {
    /**
     * Registers [handler] for the exact [intentType], replacing any previous handler.
     */
    fun <T : I> register(intentType: Class<T>, handler: IntentHandler<T, S, E>)

    /**
     * Removes the handler registered for [intentType], if any.
     */
    fun unregister(intentType: Class<out I>)
}

/**
 * Thread-safe handler registry with an optional default fallback.
 *
 * Handler execution, including [RetryPolicy] handling, happens here so strategies only schedule the
 * returned changes. Unhandled intents log a warning and produce no changes.
 */
internal class IntentHandlerDelegate<I : Mvi.Intent, S : Mvi.State, E : Mvi.Event>(
    private val defaultHandler: IntentHandler<I, S, E>?,
    private val retryPolicy: RetryPolicy<I> = RetryPolicy { _, _, _ -> false },
) : IntentHandlerRegistry<I, S, E>, IntentHandler<I, S, E> {
    private val handlers = ConcurrentHashMap<Class<*>, IntentHandler<*, S, E>>()

    override fun <T : I> register(intentType: Class<T>, handler: IntentHandler<T, S, E>) {
        handlers[intentType] = handler
    }

    override fun unregister(intentType: Class<out I>) {
        handlers.remove(intentType)
    }

    override fun handle(intent: I): Flow<Mvi.PartialChange<S, E>> {
        @Suppress("UNCHECKED_CAST")
        val registered = handlers[intent.javaClass] as IntentHandler<I, S, E>?
        val handler = registered ?: defaultHandler
        if (handler != null) {
            logger.i(TAG) {
                if (registered != null) {
                    "Handling intent with registered handler: ${intent.diagnosticName}"
                } else {
                    "Handling intent with default handler: ${intent.diagnosticName}"
                }
            }
            return execute(handler, intent)
        }

        logger.w(TAG) {
            "Ignoring unhandled intent: ${intent.diagnosticName} (no matching registered handler, no default handler)"
        }
        return emptyFlow()
    }

    private fun execute(handler: IntentHandler<I, S, E>, intent: I): Flow<Mvi.PartialChange<S, E>> {
        return flow {
            // Construction exceptions bypass RetryPolicy, matching IntentHandler.handle's contract.
            val changes = handler.handle(intent)
            emitAll(
                changes.retryWhen { cause, attempt ->
                    cause !is CancellationException && retryPolicy.shouldRetry(intent, attempt, cause)
                },
            )
        }.catch { cause ->
            if (cause is CancellationException && currentCoroutineContext().isActive) {
                val failure = cause.nonCancellationCauseOrNull()
                // A cancellation wrapping a real failure is a failure; surface that failure.
                if (failure != null) throw failure
                throw HandlerCancellationException(cause)
            }
            throw cause
        }
    }
}

/**
 * Setup DSL for registering handlers by reified intent type.
 */
@JvmInline
value class IntentHandlerScope<I : Mvi.Intent, S : Mvi.State, E : Mvi.Event>(
    @PublishedApi internal val registry: IntentHandlerRegistry<I, S, E>,
) {
    /**
     * Registers a handler that returns one [Mvi.PartialChange].
     */
    inline fun <reified T : I> registerSingle(noinline handler: (intent: T) -> Mvi.PartialChange<S, E>) {
        registry.register(T::class.java) { intent ->
            flow { emit(handler(intent)) }
        }
    }

    /**
     * Registers a handler that returns a [Flow] of changes.
     */
    inline fun <reified T : I> register(handler: IntentHandler<T, S, E>) {
        registry.register(T::class.java, handler)
    }

    /**
     * Registers a handler using an explicit intent [Class].
     */
    fun <T : I> register(intentType: Class<T>, handler: IntentHandler<T, S, E>) {
        registry.register(intentType, handler)
    }

    /**
     * Removes the handler registered for [T].
     */
    inline fun <reified T : I> unregister() {
        registry.unregister(T::class.java)
    }

    /**
     * Removes the handler registered for [intentType].
     */
    fun unregister(intentType: Class<out I>) {
        registry.unregister(intentType)
    }
}
