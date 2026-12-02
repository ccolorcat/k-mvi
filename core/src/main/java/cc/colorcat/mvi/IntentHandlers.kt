package cc.colorcat.mvi

import cc.colorcat.mvi.internal.TAG
import cc.colorcat.mvi.internal.diagnosticName
import cc.colorcat.mvi.internal.i
import cc.colorcat.mvi.internal.logger
import cc.colorcat.mvi.internal.w
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import java.util.concurrent.ConcurrentHashMap

/**
 * A handler that processes an intent and produces a flow of partial state changes.
 *
 * IntentHandler is the core mechanism for transforming user actions or system events
 * (represented as [Mvi.Intent]) into state changes (represented as [Mvi.PartialChange]).
 *
 * ## Key Characteristics
 *
 * - **Flow Boundary**: Async work, cancellation, and emissions happen inside the returned [Flow]
 * - **Synchronous Construction**: [handle] should only build and return the Flow, not do expensive work first
 * - **Multiple Emissions**: Supports multiple state updates over time for a single intent
 * - **Type-Safe**: Strongly typed with Intent, State, and Event generics
 *
 * ## Typical Pattern
 *
 * ```
 * Intent → IntentHandler.handle() → Flow<PartialChange> → State Updates
 * ```
 *
 * ## Recommended: Defer Fallible Work to the Flow
 *
 * Treat [handle] as a **cold Flow factory**. It should return immediately; put validation,
 * request preparation, network/database access, and any other code that may throw inside
 * `flow { ... }`:
 *
 * ```kotlin
 * val loadDataHandler = IntentHandler<LoadDataIntent, MyState, MyEvent> { intent ->
 *     flow {
 *         emit(Mvi.PartialChange { it.updateState { copy(loading = true) } })
 *         val data = repository.loadData(intent.id)
 *         emit(Mvi.PartialChange { snapshot ->
 *             snapshot.updateState { copy(loading = false, data = data) }
 *         })
 *     }
 * }
 * ```
 *
 * Strategy-based contracts attach [RetryPolicy] to the returned Flow. An exception thrown
 * while that Flow is being collected can therefore be evaluated by the policy. Code executed
 * before the Flow is returned is outside that retry boundary:
 *
 * ```kotlin
 * // Avoid: prepareRequest runs synchronously before RetryPolicy is attached.
 * val handler = IntentHandler<LoadDataIntent, MyState, MyEvent> { intent ->
 *     val request = repository.prepareRequest(intent.id)
 *     flow {
 *         val data = request.execute()
 *         emit(Mvi.PartialChange { it.updateState { copy(data = data) } })
 *     }
 * }
 * ```
 *
 * A retry collects the same cold Flow again from the beginning. Work and [Mvi.PartialChange]
 * emissions before the failure may therefore run again; keep pre-failure operations idempotent
 * or handle their recovery explicitly inside the Flow.
 *
 * ## Cancellation and Timeouts
 *
 * A [kotlinx.coroutines.CancellationException] escaping the returned Flow is never offered to
 * [RetryPolicy]. If the contract scope is still active, K-MVI treats it as a terminal pipeline
 * failure: the intent queue is cancelled, in-flight sibling handlers are cancelled, and the error
 * reaches [FatalErrorHandler]. Cancellation caused by normal contract-scope shutdown bypasses the
 * fatal handler.
 *
 * Convert an expected per-intent timeout before it escapes, for example with
 * [kotlinx.coroutines.withTimeoutOrNull], and emit an appropriate state/event result. Do not catch
 * every [kotlinx.coroutines.CancellationException], because doing so can swallow lifecycle or
 * parent-scope cancellation.
 *
 * ## Usage Examples
 *
 * ### Simple Handler (Single State Change)
 *
 * ```kotlin
 * val clearHandler = IntentHandler<ClearIntent, MyState, MyEvent> { intent ->
 *     flowOf(Mvi.PartialChange { snapshot ->
 *         snapshot.updateState { copy(data = emptyList()) }
 *     })
 * }
 * ```
 *
 * @param I The intent type this handler processes
 * @param S The state type
 * @param E The event type
 * @see Mvi.Intent
 * @see Mvi.PartialChange
 * @see IntentHandlerRegistry
 */
fun interface IntentHandler<I : Mvi.Intent, S : Mvi.State, E : Mvi.Event> {
    /**
     * Handles the given intent and produces a flow of partial state changes.
     *
     * This method is called when an intent needs to be processed. It can:
     * - Build a Flow that performs async operations (network, database, etc.)
     * - Build a Flow that emits multiple state changes over time
     * - Build a Flow that emits events alongside state changes
     *
     * Keep this method synchronous and lightweight. Expensive, fallible, or suspend work must be
     * placed inside the returned Flow so [HandleStrategy] and [RetryPolicy] can control the
     * complete lifecycle of each intent. See "Recommended: Defer Fallible Work to the Flow"
     * in [IntentHandler].
     *
     * Cancellation exceptions escaping the returned Flow are not retried. While the contract scope
     * is active they terminate the contract through [FatalErrorHandler]; see "Cancellation and
     * Timeouts" in [IntentHandler].
     *
     * @param intent The intent to handle
     * @return A flow of partial changes to be applied to the current state
     */
    fun handle(intent: I): Flow<Mvi.PartialChange<S, E>>
}


/**
 * A registry for managing intent handlers dynamically.
 *
 * IntentHandlerRegistry allows you to register and unregister handlers for specific
 * intent types at runtime. This is useful for:
 * - Modular architecture where different modules handle different intents
 * - Dynamic feature loading/unloading
 * - Testing with mock handlers
 *
 * ## Usage Pattern
 *
 * ```kotlin
 * // Register a simple handler (single state change)
 * registry.register(LoadDataIntent::class.java, IntentHandler { intent ->
 *     flow {
 *         emit(
 *             Mvi.PartialChange { snapshot ->
 *                 snapshot.updateState { copy(selectedId = intent.id) }
 *             },
 *         )
 *     }
 * })
 *
 * // Register a complex handler (flow of changes) - Java style
 * registry.register(RefreshIntent::class.java, IntentHandler { intent ->
 *     flow {
 *         emit(Mvi.PartialChange { it.updateState { copy(loading = true) } })
 *         // ... more changes
 *     }
 * })
 *
 * // Unregister when no longer needed
 * registry.unregister(LoadDataIntent::class.java)
 * ```
 *
 * ## Thread Safety
 *
 * Implementations should ensure thread-safe access to the registry, as registration
 * and intent handling may occur on different threads/coroutines.
 *
 * @param I The base intent type
 * @param S The state type
 * @param E The event type
 * @see IntentHandler
 */
interface IntentHandlerRegistry<I : Mvi.Intent, S : Mvi.State, E : Mvi.Event> {
    /**
     * Registers an intent handler for the specified intent type.
     *
     * When an intent of type [T] is processed, the registered handler will be invoked.
     * If a handler is already registered for this type, it will be replaced.
     *
     * **Note**: Handler lookup uses exact class matching ([Class] equality). Registering
     * a handler for a base class will **not** trigger for subclass dispatches — the
     * subclass falls back to [defaultHandler]. Register handlers per concrete intent
     * type, or use [defaultHandler] with a `when` expression for polymorphic dispatch.
     *
     * @param T The specific intent type to handle (must be a subtype of [I])
     * @param intentType The class of the intent type to register
     * @param handler The handler that will process intents of this type
     */
    fun <T : I> register(intentType: Class<T>, handler: IntentHandler<T, S, E>)

    /**
     * Unregisters the handler for the specified intent type.
     *
     * After unregistration, intents of this type will fall back to the default handler
     * (if available). If no handler is registered for this type, this method has no effect.
     *
     * @param intentType The class of the intent type to unregister
     */
    fun unregister(intentType: Class<out I>)
}


/**
 * Default implementation of [IntentHandlerRegistry] and [IntentHandler].
 *
 * This internal class provides a thread-safe registry that manages intent handlers
 * and dispatches intents to the appropriate handler. If no handler is registered
 * for a specific intent type, it falls back to the [defaultHandler].
 *
 * ## Implementation Details
 *
 * - Uses [java.util.concurrent.ConcurrentHashMap] for thread-safe handler storage
 * - Provides fallback mechanism via [defaultHandler]
 * - Logs a warning only when no handler is registered for an intent **and** no
 *   [defaultHandler] is supplied (the framework treats this as a likely misconfiguration).
 *   When a non-null [defaultHandler] is supplied (the centralized-handler pattern),
 *   fallback dispatch emits no WARN, but still records the normal INFO handling log — see
 *   `LoginViewModel` in the sample app.
 * - Logs all intent handling (INFO level) to help users track processing state
 *
 * ## Intent Handling Logs
 *
 * Intent handling is logged at INFO level so users can see which handler accepted each intent.
 * These logs are especially useful when diagnosing delayed sequential work or HYBRID groups where
 * one tag may be waiting while unrelated tags continue processing.
 *
 * ## Performance Considerations
 *
 * - Logs use lambda syntax for lazy evaluation: `logger.i(TAG) { ... }`
 * - Only class names are logged, not full intent data (avoiding sensitive info leakage)
 * - Log level can be adjusted in production if needed
 *
 * @param I The base intent type
 * @param S The state type
 * @param E The event type
 * @param defaultHandler The fallback handler used when no specific handler is registered for an
 *   intent's exact class. Pass `null` to indicate "no fallback": unhandled intents are then
 *   logged at WARN and produce no state change. Pass a non-null handler for the centralized
 *   dispatch pattern — fallback emits no WARN, but is recorded at INFO like registered handling.
 * @see HandleStrategy
 * @see Mvi.Intent.Concurrent
 * @see Mvi.Intent.Sequential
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
        // Exact class match only — see IntentHandlerRegistry.register KDoc.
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
 * A typed DSL scope for registering intent handlers with single-type-parameter ergonomics.
 *
 * This scope wraps an [IntentHandlerRegistry] and exposes `reified` [register]/[unregister]
 * helpers that take **only** the intent type as an explicit type argument. The state ([S]) and
 * event ([E]) types are fixed by the scope itself, so they never have to be repeated at the call
 * site:
 *
 * ```kotlin
 * register<Intent.Increment> { intent -> /* ... */ }   // ✅ one type argument
 * ```
 *
 * ## Why a scope instead of plain extensions
 *
 * A `reified` extension on [IntentHandlerRegistry] must declare `S` and `E` as its own type
 * parameters, because the receiver type `IntentHandlerRegistry<in I, S, E>` mentions them. Kotlin
 * requires explicit type arguments to be **all-or-nothing**, so the natural
 * `register<Intent.Increment> { ... }` would not compile — callers were forced to either spell out
 * all three types (`register<Intent.Increment, State, Event> { ... }`) or fall back to lambda
 * parameter inference (`register { intent: Intent.Increment -> ... }`). Binding `S`/`E` to this
 * scope leaves the intent type as the only free type parameter, restoring the intuitive form.
 *
 * ## Usage
 *
 * ```kotlin
 * // Single PartialChange — concise reified form
 * register<Intent.Increment> { intent ->
 *     Mvi.PartialChange { it.updateState { copy(count = count + 1) } }
 * }
 *
 * // Flow of PartialChange — reified form, SAM-converted to IntentHandler
 * register<Intent.Refresh> { intent ->
 *     flow {
 *         emit(Mvi.PartialChange { it.updateState { copy(loading = true) } })
 *         // ... more changes
 *     }
 * }
 *
 * // Java-style / explicit Class form is also available
 * register(Intent.Reset::class.java, IntentHandler { /* ... */ })
 *
 * unregister<Intent.Increment>()
 * ```
 *
 * @param I The base intent type accepted by the underlying registry
 * @param S The state type
 * @param E The event type
 * @see IntentHandlerRegistry
 * @see IntentHandler
 */
@JvmInline
value class IntentHandlerScope<I : Mvi.Intent, S : Mvi.State, E : Mvi.Event>(
    @PublishedApi internal val registry: IntentHandlerRegistry<I, S, E>,
) {
    /**
     * Registers a simple handler that maps an intent to a single [Mvi.PartialChange].
     *
     * The change is wrapped in a cold, single-emission [Flow], so [handler] runs only when the
     * intent is actually processed (when the flow is collected), not at registration time.
     *
     * ```kotlin
     * register<LoadDataIntent> { intent ->
     *     Mvi.PartialChange { it.updateState { copy(selectedId = intent.id) } }
     * }
     * ```
     *
     * @param T The concrete intent type to handle (a subtype of [I])
     * @param handler Maps the intent to a single partial change
     */
    inline fun <reified T : I> register(noinline handler: (intent: T) -> Mvi.PartialChange<S, E>) {
        registry.register(T::class.java) { intent ->
            flow { emit(handler(intent)) }
        }
    }

    /**
     * Registers a handler that produces a [Flow] of [Mvi.PartialChange] for an intent type.
     *
     * Use this form when an intent yields multiple state changes over time or performs async work.
     *
     * ```kotlin
     * register<RefreshIntent>(IntentHandler { intent ->
     *     flow {
     *         emit(Mvi.PartialChange { it.updateState { copy(loading = true) } })
     *         // ... more changes
     *     }
     * })
     * ```
     *
     * @param T The concrete intent type to handle (a subtype of [I])
     * @param handler The handler producing a flow of partial changes
     */
    inline fun <reified T : I> register(handler: IntentHandler<T, S, E>) {
        registry.register(T::class.java, handler)
    }

    /**
     * Registers a handler for an explicitly provided intent [Class].
     *
     * This is the Java-friendly / non-`reified` form, delegating to
     * [IntentHandlerRegistry.register].
     *
     * @param T The concrete intent type to handle (a subtype of [I])
     * @param intentType The class of the intent type to register
     * @param handler The handler that will process intents of this type
     */
    fun <T : I> register(intentType: Class<T>, handler: IntentHandler<T, S, E>) {
        registry.register(intentType, handler)
    }

    /**
     * Unregisters the handler for the reified intent type [T].
     *
     * ```kotlin
     * unregister<LoadDataIntent>()
     * ```
     *
     * @param T The intent type to unregister
     */
    inline fun <reified T : I> unregister() {
        registry.unregister(T::class.java)
    }

    /**
     * Unregisters the handler for an explicitly provided intent [Class].
     *
     * @param intentType The class of the intent type to unregister
     */
    fun unregister(intentType: Class<out I>) {
        registry.unregister(intentType)
    }
}

/**
 * Retries [block] with exponential backoff until it succeeds or exhausts [maxAttempts].
 *
 * This is the recommended way to retry **inside** a handler Flow, wrapping only the fallible
 * source (network call, database read, etc.):
 *
 * ```kotlin
 * register<Intent.Refresh> { intent ->
 *     flow {
 *         emit(Mvi.PartialChange { it.updateState { copy(loading = true) } })
 *         val data = retryWithBackoff { repository.refresh(intent.id) }
 *         emit(Mvi.PartialChange { it.updateState { copy(loading = false, data = data) } })
 *     }
 * }
 * ```
 *
 * Retrying here — before the [Mvi.PartialChange] is emitted — guarantees each change is applied
 * exactly once, unlike the framework-level [RetryPolicy], which replays the whole handler Flow
 * and therefore re-applies changes emitted before the failure. Use this pattern whenever your
 * reducers are not idempotent.
 *
 * ## Cancellation
 *
 * [CancellationException] is never retried and always propagates. Expected per-intent timeouts
 * should be converted *inside* [block] (e.g. with [kotlinx.coroutines.withTimeoutOrNull]) — a
 * [CancellationException] escaping a handler Flow while the contract scope is active is fatal
 * by design.
 *
 * @param maxAttempts Maximum number of invocations of [block], including the first. Must be >= 1.
 * @param initialDelayMillis Delay before the second attempt; doubles on each subsequent retry.
 * @param factor Multiplier applied to the delay after each failed attempt. Must be >= 1.
 * @param shouldRetry Invoked with the caught [Throwable] of a failed attempt; return `false` to
 *   fail fast (rethrows it). Not invoked for [CancellationException], which always propagates.
 * @param block The fallible operation to retry.
 * @throws Throwable The last failure when [maxAttempts] is exhausted or when [shouldRetry]
 *   rejects the failure.
 */
suspend fun <T> retryWithBackoff(
    maxAttempts: Int = 3,
    initialDelayMillis: Long = 100,
    factor: Double = 2.0,
    shouldRetry: (Throwable) -> Boolean = { true },
    block: suspend () -> T,
): T {
    require(maxAttempts >= 1) { "maxAttempts must be >= 1, was $maxAttempts" }
    require(factor >= 1.0) { "factor must be >= 1.0, was $factor" }
    require(initialDelayMillis >= 0) { "initialDelayMillis must be non-negative, was $initialDelayMillis" }
    var delayMillis = initialDelayMillis
    repeat(maxAttempts - 1) {
        try {
            return block()
        } catch (t: Throwable) {
            if (t is CancellationException || !shouldRetry(t)) throw t
        }
        delay(delayMillis)
        delayMillis = (delayMillis * factor).toLong()
    }
    return block()
}
