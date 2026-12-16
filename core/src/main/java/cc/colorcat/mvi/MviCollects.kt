package cc.colorcat.mvi

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.reflect.KClass
import kotlin.reflect.KProperty1

/**
 * Collects multiple properties or the whole state under one lifecycle-aware supervisor.
 *
 * Collection is active while the lifecycle is at least [state]. Collectors are independent and
 * exceptions are not swallowed.
 */
fun <S : Mvi.State> Flow<S>.collectState(
    owner: LifecycleOwner,
    state: Lifecycle.State = Lifecycle.State.STARTED,
    collector: StateCollector<S>.() -> Unit,
): Job {
    requireSupportedLifecycleState(state)
    return StateCollector(this, owner, state).apply(collector).job
}

/**
 * DSL scope for state collectors sharing one supervisor and lifecycle.
 */
class StateCollector<S : Mvi.State> internal constructor(
    private val flow: Flow<S>,
    private val owner: LifecycleOwner,
    private val state: Lifecycle.State,
) {
    internal val job: Job = SupervisorJob(owner.lifecycleScope.coroutineContext[Job])

    /**
     * Collects [property] while the lifecycle is at least the default state.
     */
    fun <A> collectProperty(
        property: KProperty1<S, A>,
        block: suspend (A) -> Unit,
    ): Job = collectProperty(property, state, block)

    /**
     * Collects [property] while the lifecycle is at least [state].
     */
    fun <A> collectProperty(
        property: KProperty1<S, A>,
        state: Lifecycle.State,
        block: suspend (A) -> Unit,
    ): Job {
        return flow.map { property.get(it) }
            .distinctUntilChanged()
            .launchWithLifecycle(owner, state, job, block)
    }

    /**
     * Collects the whole state while the lifecycle is at least the default state.
     */
    fun collectWhole(block: suspend (S) -> Unit): Job = collectWhole(state, block)

    /**
     * Collects the whole state while the lifecycle is at least [state].
     */
    fun collectWhole(state: Lifecycle.State, block: suspend (S) -> Unit): Job {
        return flow.distinctUntilChanged()
            .launchWithLifecycle(owner, state, job, block)
    }
}

/**
 * Collects one state property with lifecycle awareness and deduplication.
 */
fun <S : Mvi.State, A> Flow<S>.collectProperty(
    property: KProperty1<S, A>,
    owner: LifecycleOwner,
    state: Lifecycle.State = Lifecycle.State.STARTED,
    context: CoroutineContext = EmptyCoroutineContext,
    block: suspend (A) -> Unit,
): Job {
    return map { property.get(it) }
        .distinctUntilChanged()
        .launchWithLifecycle(owner, state, context, block)
}

/**
 * Collects typed or all events under one lifecycle-aware supervisor.
 *
 * Collection starts only after the lifecycle reaches [state]. [Contract.eventFlow] has no replay
 * and may drop events, so dispatch only after the collector is active.
 */
fun <E : Mvi.Event> Flow<E>.collectEvent(
    owner: LifecycleOwner,
    state: Lifecycle.State = Lifecycle.State.STARTED,
    collector: EventCollector<E>.() -> Unit,
): Job {
    requireSupportedLifecycleState(state)
    return EventCollector(this, owner, state).apply(collector).job
}

/**
 * DSL scope for event collectors sharing one supervisor and lifecycle.
 */
class EventCollector<E : Mvi.Event> internal constructor(
    private val flow: Flow<E>,
    private val owner: LifecycleOwner,
    @PublishedApi
    internal val state: Lifecycle.State,
) {
    internal val job: Job = SupervisorJob(owner.lifecycleScope.coroutineContext[Job])

    /**
     * Collects events of type [A] while the lifecycle is at least the default state.
     */
    inline fun <reified A : E> collectTyped(
        noinline block: suspend (A) -> Unit,
    ): Job = collectTyped(state, block)

    /**
     * Collects events of type [A] while the lifecycle is at least [state].
     */
    inline fun <reified A : E> collectTyped(
        state: Lifecycle.State,
        noinline block: suspend (A) -> Unit,
    ): Job = collectTyped(A::class, state, block)

    /**
     * KClass-based variant for runtime type selection.
     */
    @Suppress("UNCHECKED_CAST")
    fun <A : E> collectTyped(
        clazz: KClass<A>,
        state: Lifecycle.State,
        block: suspend (A) -> Unit,
    ): Job {
        return flow
            .filter { clazz.isInstance(it) }
            .map { it as A }
            .launchWithLifecycle(owner, state, job, block)
    }

    /**
     * Collects all events while the lifecycle is at least the default state.
     */
    fun collectAll(block: suspend (E) -> Unit): Job = collectAll(state, block)

    /**
     * Collects all events while the lifecycle is at least [state].
     */
    fun collectAll(state: Lifecycle.State, block: suspend (E) -> Unit): Job {
        return flow.launchWithLifecycle(owner, state, job, block)
    }
}

/**
 * Collects events of type [E] with lifecycle awareness.
 */
inline fun <reified E : Mvi.Event> Flow<Mvi.Event>.collectTyped(
    owner: LifecycleOwner,
    state: Lifecycle.State = Lifecycle.State.STARTED,
    context: CoroutineContext = EmptyCoroutineContext,
    crossinline block: suspend (E) -> Unit,
): Job = filterIsInstance<E>().launchWithLifecycle(owner, state, context, block)

/**
 * Dispatches intents while the lifecycle is at least [state].
 */
fun <I : Mvi.Intent> Flow<I>.dispatchWithLifecycle(
    owner: LifecycleOwner,
    state: Lifecycle.State = Lifecycle.State.STARTED,
    dispatch: (I) -> Unit,
): Job {
    requireSupportedLifecycleState(state)
    return owner.lifecycleScope.launch {
        owner.repeatOnLifecycle(state) {
            collect { dispatch(it) }
        }
    }
}

/**
 * Collects this flow while [owner]'s lifecycle is at least [state].
 */
inline fun <T> Flow<T>.launchWithLifecycle(
    owner: LifecycleOwner,
    state: Lifecycle.State = Lifecycle.State.STARTED,
    context: CoroutineContext = EmptyCoroutineContext,
    crossinline block: suspend (T) -> Unit,
): Job {
    requireSupportedLifecycleState(state)
    return owner.lifecycleScope.launch(context) {
        owner.repeatOnLifecycle(state) {
            this@launchWithLifecycle.collect { block(it) }
        }
    }
}

@PublishedApi
internal fun requireSupportedLifecycleState(state: Lifecycle.State) {
    require(state != Lifecycle.State.INITIALIZED) {
        "Lifecycle.State.INITIALIZED cannot be used; pass CREATED or a later state."
    }
}
