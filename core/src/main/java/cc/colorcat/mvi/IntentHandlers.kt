package cc.colorcat.mvi

import cc.colorcat.mvi.internal.TAG
import cc.colorcat.mvi.internal.diagnosticName
import cc.colorcat.mvi.internal.i
import cc.colorcat.mvi.internal.logger
import cc.colorcat.mvi.internal.w
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import java.util.concurrent.ConcurrentHashMap

/**
 * Turns an intent into a cold Flow of snapshot changes.
 *
 * Keep [handle] synchronous and lightweight. Put suspend, I/O, and fallible work inside the
 * returned Flow so the configured strategy and [RetryPolicy] can manage it.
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
     * same tag opens a new group.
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
 * Unhandled intents log a warning and produce no changes.
 */
internal class IntentHandlerDelegate<I : Mvi.Intent, S : Mvi.State, E : Mvi.Event>(
    private val defaultHandler: IntentHandler<I, S, E>?,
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
            return handler.handle(intent)
        }

        logger.w(TAG) {
            "Ignoring unhandled intent: ${intent.diagnosticName} (no matching registered handler, no default handler)"
        }
        return emptyFlow()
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
