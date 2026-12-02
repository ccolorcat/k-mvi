package cc.colorcat.mvi.internal

import cc.colorcat.mvi.DispatchResult
import cc.colorcat.mvi.FatalErrorHandler
import cc.colorcat.mvi.GroupTagSelector
import cc.colorcat.mvi.HandleStrategy
import cc.colorcat.mvi.HybridStrategyConfig
import cc.colorcat.mvi.IntentHandler
import cc.colorcat.mvi.IntentQueueConfig
import cc.colorcat.mvi.IntentTransformer
import cc.colorcat.mvi.KMvi
import cc.colorcat.mvi.Logger
import cc.colorcat.mvi.Mvi
import cc.colorcat.mvi.RetryPolicy
import cc.colorcat.mvi.TestLogger
import cc.colorcat.mvi.asSingleFlow
import cc.colorcat.mvi.strategyTransformer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestRule
import java.io.IOException
import java.util.Collections
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.EmptyCoroutineContext

@OptIn(ExperimentalCoroutinesApi::class)
class ReactiveContractImplTest {

    @Rule
    @JvmField
    val testLog: TestRule = TestLogger()

    private data class TestState(
        val count: Int = 0,
        val data: String? = null,
    ) : Mvi.State

    private sealed interface TestEvent : Mvi.Event {
        data object Updated : TestEvent
        data class Message(val text: String) : TestEvent
    }

    private sealed interface TestIntent : Mvi.Intent {
        data object Increment : TestIntent
        data object Decrement : TestIntent
        data class SetData(val value: String) : TestIntent
    }

    @Before
    fun setUp() {
        KMvi.configure {
            copy(
                intentQueueConfig = IntentQueueConfig(capacity = 64),
                logger = Logger { _, _, _, _ -> },
            )
        }
    }

    @After
    fun tearDown() {
        KMvi.configure { this }
    }

    private lateinit var testScope: CoroutineScope
    private lateinit var testExecutor: ExecutorService

    @Before
    fun setUpScope() {
        testExecutor = Executors.newFixedThreadPool(2) { r ->
            Thread(r, "mvi-test").also { it.isDaemon = true }
        }
        testScope = CoroutineScope(testExecutor.asCoroutineDispatcher() + SupervisorJob())
    }

    @After
    fun tearDownScope() {
        testScope.cancel()
        testExecutor.shutdown()
    }

    private fun recordingFatalHandler(target: CompletableDeferred<Throwable>): FatalErrorHandler {
        return FatalErrorHandler { error ->
            target.complete(error)
            throw error
        }
    }

    // --- Basic dispatch → stateFlow ---

    @Test
    fun `dispatch updates stateFlow`() = runBlocking {
        val contract = CoreReactiveContract(
            scope = testScope,
            initState = TestState(),
            intentQueueConfig = IntentQueueConfig(capacity = 64),
            errorHandler = FatalErrorHandler.Rethrow,
            transformer = strategyTransformer(
                handleStrategy = HandleStrategy.CONCURRENT,
                hybridStrategyConfig = HybridStrategyConfig(),
                groupTagSelector = GroupTagSelector.byClass(),
                handler = IntentHandler<TestIntent, TestState, TestEvent> {
                    Mvi.PartialChange<TestState, TestEvent> {
                        it.updateState {
                            if (this is TestState) copy(count = count + 1)
                            else this
                        }
                    }.asSingleFlow()
                },
                retryPolicy = { _, _, _ -> false },
            ),
        )

        assertEquals(0, contract.stateFlow.value.count)

        assertEquals(DispatchResult.Submitted, contract.dispatch(TestIntent.Increment))
        val state = contract.stateFlow.first { it.count == 1 }
        assertEquals(1, state.count)
    }

    @Test
    fun `dispatch multiple intents accumulate state`() = runBlocking {
        val contract = CoreReactiveContract(
            scope = testScope,
            initState = TestState(),
            intentQueueConfig = IntentQueueConfig(capacity = 64),
            errorHandler = FatalErrorHandler.Rethrow,
            transformer = strategyTransformer(
                handleStrategy = HandleStrategy.SEQUENTIAL,
                hybridStrategyConfig = HybridStrategyConfig(),
                groupTagSelector = GroupTagSelector.byClass(),
                handler = IntentHandler<TestIntent, TestState, TestEvent> {
                    Mvi.PartialChange<TestState, TestEvent> { it.updateState { copy(count = count + 1) } }
                        .asSingleFlow()
                },
                retryPolicy = { _, _, _ -> false },
            ),
        )

        contract.dispatch(TestIntent.Increment)
        contract.dispatch(TestIntent.Increment)
        contract.dispatch(TestIntent.Increment)

        val state = contract.stateFlow.first { it.count == 3 }
        assertEquals(3, state.count)
    }

    @Test
    fun `state from intent dispatched before external collection is not lost on multithreaded scope`() = runBlocking {
        // testScope is backed by a 2-thread pool. snapshots is started lazily by stateFlow's
        // (eager, permanent) stateIn subscriber, so the shared upstream begins consuming intents
        // only after that subscriber has attached — the replay=0 SharedFlow can no longer drop the
        // first snapshot regardless of dispatcher. The intent below is dispatched before any
        // external stateFlow collector, so its state must still be observable.
        val contract = CoreReactiveContract(
            scope = testScope,
            initState = TestState(),
            intentQueueConfig = IntentQueueConfig(capacity = 64),
            errorHandler = FatalErrorHandler.Rethrow,
            transformer = strategyTransformer(
                handleStrategy = HandleStrategy.CONCURRENT,
                hybridStrategyConfig = HybridStrategyConfig(),
                groupTagSelector = GroupTagSelector.byClass(),
                handler = IntentHandler<TestIntent, TestState, TestEvent> {
                    Mvi.PartialChange<TestState, TestEvent> {
                        it.updateState { if (this is TestState) copy(count = count + 1) else this }
                    }.asSingleFlow()
                },
                retryPolicy = { _, _, _ -> false },
            ),
        )

        assertEquals(DispatchResult.Submitted, contract.dispatch(TestIntent.Increment))

        val state = withTimeout(2_000) { contract.stateFlow.first { it.count == 1 } }
        assertEquals(1, state.count)
    }

    @Test
    fun `PartialChange apply exception invokes fatalErrorHandler and terminates pipeline`() = runBlocking {
        val fatal = CompletableDeferred<Throwable>()
        val failed = CompletableDeferred<Throwable>()
        val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
            failed.complete(throwable)
        }
        val contractJob = Job()
        contractJob.invokeOnCompletion { cause ->
            if (cause != null) failed.complete(cause)
        }
        val contractScope = CoroutineScope(contractJob + exceptionHandler)
        val contract = CoreReactiveContract(
            scope = contractScope,
            initState = TestState(),
            intentQueueConfig = IntentQueueConfig(capacity = 64),
            errorHandler = recordingFatalHandler(fatal),
            transformer = strategyTransformer(
                handleStrategy = HandleStrategy.SEQUENTIAL,
                hybridStrategyConfig = HybridStrategyConfig(),
                groupTagSelector = GroupTagSelector.byClass(),
                handler = IntentHandler<TestIntent, TestState, TestEvent> {
                    Mvi.PartialChange<TestState, TestEvent> {
                        throw IllegalStateException("bad reducer")
                    }.asSingleFlow()
                },
                retryPolicy = { _, _, _ -> false },
            ),
        )

        try {
            contract.dispatch(TestIntent.Increment)

            val fatalError = withTimeout(1_000) { fatal.await() }
            assertTrue(fatalError is IllegalStateException)
            assertEquals("bad reducer", fatalError.message)

            val thrown = withTimeout(1_000) { failed.await() }
            assertTrue(thrown is IllegalStateException)
            assertEquals(fatalError, thrown)
            assertEquals(TestState(), contract.stateFlow.value)
        } finally {
            contractScope.cancel()
        }
    }

    @Test
    fun `active handler cancellation invokes fatalErrorHandler and makes contract unavailable`() = runBlocking {
        val fatal = CompletableDeferred<Throwable>()
        val contractScope = CoroutineScope(SupervisorJob())
        val contract = CoreReactiveContract(
            scope = contractScope,
            initState = TestState(),
            intentQueueConfig = IntentQueueConfig(capacity = 64),
            errorHandler = recordingFatalHandler(fatal),
            transformer = strategyTransformer(
                handleStrategy = HandleStrategy.SEQUENTIAL,
                hybridStrategyConfig = HybridStrategyConfig(),
                groupTagSelector = GroupTagSelector.byClass(),
                handler = IntentHandler<TestIntent, TestState, TestEvent> {
                    flow {
                        withTimeout(1) { awaitCancellation() }
                    }
                },
                retryPolicy = { _, _, _ -> false },
            ),
        )

        try {
            assertEquals(DispatchResult.Submitted, contract.dispatch(TestIntent.Increment))

            val fatalError = withTimeout(1_000) { fatal.await() }
            assertTrue(fatalError is TimeoutCancellationException)
            assertTrue(contractScope.isActive)
            assertEquals(DispatchResult.Unavailable, contract.dispatch(TestIntent.Decrement))
            assertEquals(TestState(), contract.stateFlow.value)
        } finally {
            contractScope.cancel()
        }
    }

    @Test
    fun `transformer completing while scope active invokes fatalErrorHandler`() = runBlocking {
        val fatal = CompletableDeferred<Throwable>()
        // SupervisorJob keeps the contract scope active after the sharing coroutine fails;
        // the exception handler consumes the expected FatalErrorHandler rethrow in this test.
        val contractScope = CoroutineScope(SupervisorJob() + CoroutineExceptionHandler { _, _ -> })
        val contract = CoreReactiveContract<TestIntent, TestState, TestEvent>(
            scope = contractScope,
            initState = TestState(),
            intentQueueConfig = IntentQueueConfig(capacity = 64),
            errorHandler = recordingFatalHandler(fatal),
            // A transformer that terminates while the scope is active would otherwise leave a
            // zombie contract; the pipeline must detect this and route it to the fatal handler.
            transformer = IntentTransformer { emptyFlow() },
        )

        try {
            val fatalError = withTimeout(1_000) { fatal.await() }
            assertTrue(fatalError is IllegalStateException)
            assertTrue(fatalError.message.orEmpty().contains("IntentTransformer completed"))
            assertTrue(contractScope.isActive)
            // Queue is closed: dispatch no longer silently reports Submitted (the zombie symptom).
            assertEquals(DispatchResult.Unavailable, contract.dispatch(TestIntent.Increment))
        } finally {
            contractScope.cancel()
        }
    }

    @Test
    fun `parent scope cancellation does not invoke fatalErrorHandler`() = runBlocking {
        val fatal = CompletableDeferred<Throwable>()
        val started = CompletableDeferred<Unit>()
        val contractJob = Job()
        val contractScope = CoroutineScope(contractJob)
        val contract = CoreReactiveContract(
            scope = contractScope,
            initState = TestState(),
            intentQueueConfig = IntentQueueConfig(capacity = 64),
            errorHandler = recordingFatalHandler(fatal),
            transformer = strategyTransformer(
                handleStrategy = HandleStrategy.SEQUENTIAL,
                hybridStrategyConfig = HybridStrategyConfig(),
                groupTagSelector = GroupTagSelector.byClass(),
                handler = IntentHandler<TestIntent, TestState, TestEvent> {
                    flow {
                        started.complete(Unit)
                        awaitCancellation()
                    }
                },
                retryPolicy = { _, _, _ -> false },
            ),
        )

        assertEquals(DispatchResult.Submitted, contract.dispatch(TestIntent.Increment))
        withTimeout(1_000) { started.await() }

        contractJob.cancel()
        contractJob.join()

        assertFalse(fatal.isCompleted)
        assertEquals(DispatchResult.Unavailable, contract.dispatch(TestIntent.Decrement))
    }

    @Test
    fun `transient handler failure is retried per intent and recovers without fatal`() = runBlocking {
        val fatal = CompletableDeferred<Throwable>()
        val retryCauses = Collections.synchronizedList(mutableListOf<Throwable>())
        val attempts = AtomicInteger(0)
        val contract = CoreReactiveContract(
            scope = testScope,
            initState = TestState(),
            intentQueueConfig = IntentQueueConfig(capacity = 64),
            errorHandler = recordingFatalHandler(fatal),
            transformer = strategyTransformer(
                handleStrategy = HandleStrategy.SEQUENTIAL,
                hybridStrategyConfig = HybridStrategyConfig(),
                groupTagSelector = GroupTagSelector.byClass(),
                retryPolicy = { intent, attempt, cause ->
                    retryCauses += cause
                    intent is TestIntent.Increment && attempt == 0L
                },
                handler = IntentHandler<TestIntent, TestState, TestEvent> { intent ->
                    flow {
                        if (intent == TestIntent.Increment && attempts.getAndIncrement() == 0) {
                            throw IllegalStateException("temporary handler failure")
                        }
                        emit(Mvi.PartialChange<TestState, TestEvent> { it.updateState { copy(count = 1) } })
                    }
                },
            ),
        )

        contract.dispatch(TestIntent.Increment)
        val state = contract.stateFlow.first { it.count == 1 }
        assertEquals(1, state.count)
        assertFalse(fatal.isCompleted)
        assertEquals("temporary handler failure", retryCauses.single().message)
    }

    @Test
    fun `handler exception after per-intent retry gives up invokes fatalErrorHandler`() = runBlocking {
        val fatal = CompletableDeferred<Throwable>()
        val attempts = AtomicInteger(0)
        val failed = CompletableDeferred<Throwable>()
        val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
            failed.complete(throwable)
        }
        val contractJob = Job()
        contractJob.invokeOnCompletion { cause ->
            if (cause != null) failed.complete(cause)
        }
        val contractScope = CoroutineScope(contractJob + exceptionHandler)
        val contract = CoreReactiveContract(
            scope = contractScope,
            initState = TestState(),
            intentQueueConfig = IntentQueueConfig(capacity = 64),
            errorHandler = recordingFatalHandler(fatal),
            transformer = strategyTransformer(
                handleStrategy = HandleStrategy.SEQUENTIAL,
                hybridStrategyConfig = HybridStrategyConfig(),
                groupTagSelector = GroupTagSelector.byClass(),
                retryPolicy = { _, attempt, _ -> attempt < 2L },
                handler = IntentHandler<TestIntent, TestState, TestEvent> {
                    flow {
                        attempts.incrementAndGet()
                        throw IllegalStateException("permanent handler failure")
                    }
                },
            ),
        )

        try {
            contract.dispatch(TestIntent.Increment)

            val fatalError = withTimeout(1_000) { fatal.await() }
            assertTrue(fatalError is IllegalStateException)
            assertEquals("permanent handler failure", fatalError.message)
            assertEquals(3, attempts.get()) // initial run + 2 retries, then give up

            val thrown = withTimeout(1_000) { failed.await() }
            assertTrue(thrown is IllegalStateException)
            assertEquals(fatalError, thrown)
            assertEquals(TestState(), contract.stateFlow.value)
        } finally {
            contractScope.cancel()
        }
    }

    @Test
    fun `per contract fatalErrorHandler overrides global fatalErrorHandler`() = runBlocking {
        val globalFatal = CompletableDeferred<Throwable>()
        val localFatal = CompletableDeferred<Throwable>()
        val failed = CompletableDeferred<Throwable>()
        KMvi.configure {
            copy(errorHandler = recordingFatalHandler(globalFatal))
        }
        val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
            failed.complete(throwable)
        }
        val contractJob = Job()
        contractJob.invokeOnCompletion { cause ->
            if (cause != null) failed.complete(cause)
        }
        val contractScope = CoroutineScope(contractJob + exceptionHandler)
        val contract = CoreReactiveContract(
            scope = contractScope,
            initState = TestState(),
            intentQueueConfig = IntentQueueConfig(capacity = 64),
            errorHandler = recordingFatalHandler(localFatal),
            transformer = strategyTransformer(
                handleStrategy = HandleStrategy.SEQUENTIAL,
                hybridStrategyConfig = HybridStrategyConfig(),
                groupTagSelector = GroupTagSelector.byClass(),
                handler = IntentHandler<TestIntent, TestState, TestEvent> {
                    Mvi.PartialChange<TestState, TestEvent> {
                        throw IllegalStateException("local reducer failure")
                    }.asSingleFlow()
                },
                retryPolicy = { _, _, _ -> false },
            ),
        )

        try {
            contract.dispatch(TestIntent.Increment)

            val fatalError = withTimeout(1_000) { localFatal.await() }
            assertEquals("local reducer failure", fatalError.message)
            assertFalse(globalFatal.isCompleted)
            withTimeout(1_000) { failed.await() }
            Unit
        } finally {
            contractScope.cancel()
        }
    }


    @Test
    fun `initial state is correct`() = runBlocking {
        val contract = CoreReactiveContract(
            scope = testScope,
            initState = TestState(count = 99, data = "init"),
            intentQueueConfig = IntentQueueConfig(capacity = 64),
            errorHandler = FatalErrorHandler.Rethrow,
            transformer = strategyTransformer(
                handleStrategy = HandleStrategy.CONCURRENT,
                hybridStrategyConfig = HybridStrategyConfig(),
                groupTagSelector = GroupTagSelector.byClass(),
                handler = IntentHandler<TestIntent, TestState, TestEvent> { emptyFlow() },
                retryPolicy = { _, _, _ -> false },
            ),
        )

        assertEquals(99, contract.stateFlow.value.count)
        assertEquals("init", contract.stateFlow.value.data)
    }

    @Test
    fun `invalid intentQueueConfig capacity throws`() {
        assertThrows(IllegalArgumentException::class.java) {
            CoreReactiveContract(
                scope = testScope,
                initState = TestState(),
                intentQueueConfig = IntentQueueConfig(capacity = -3),
                errorHandler = FatalErrorHandler.Rethrow,
                transformer = strategyTransformer(
                    handleStrategy = HandleStrategy.CONCURRENT,
                    hybridStrategyConfig = HybridStrategyConfig(),
                    groupTagSelector = GroupTagSelector.byClass(),
                    handler = IntentHandler<TestIntent, TestState, TestEvent> { emptyFlow() },
                    retryPolicy = { _, _, _ -> false },
                ),
            )
        }
    }

    @Test
    fun `scope without Job throws`() {
        val scopeWithoutJob = object : CoroutineScope {
            override val coroutineContext = EmptyCoroutineContext
        }
        val error = assertThrows(IllegalArgumentException::class.java) {
            CoreReactiveContract(
                scope = scopeWithoutJob,
                initState = TestState(),
                intentQueueConfig = IntentQueueConfig(capacity = 64),
                errorHandler = FatalErrorHandler.Rethrow,
                transformer = strategyTransformer(
                    handleStrategy = HandleStrategy.CONCURRENT,
                    hybridStrategyConfig = HybridStrategyConfig(),
                    groupTagSelector = GroupTagSelector.byClass(),
                    handler = IntentHandler<TestIntent, TestState, TestEvent> { emptyFlow() },
                    retryPolicy = { _, _, _ -> false },
                ),
            )
        }
        assertTrue(error.message.orEmpty().contains("scope must contain a Job"))
    }

    // --- eventFlow ---
    //
    // IMPORTANT: eventFlow uses WhileSubscribed(5000), so events emitted
    // before any subscriber connects are LOST.  Always subscribe BEFORE
    // dispatching intents that produce events.

    @Test
    fun `dispatch produces events`() = runTest(UnconfinedTestDispatcher()) {
        // Use a local scope backed by UnconfinedTestDispatcher so that every coroutine
        // launched by shareIn (WhileSubscribed) runs eagerly — the upstream subscription
        // to `snapshots` is fully established before dispatch() is called.
        val contractScope = CoroutineScope(UnconfinedTestDispatcher() + SupervisorJob())
        val contract = CoreReactiveContract(
            scope = contractScope,
            initState = TestState(),
            intentQueueConfig = IntentQueueConfig(capacity = 64),
            errorHandler = FatalErrorHandler.Rethrow,
            transformer = strategyTransformer(
                handleStrategy = HandleStrategy.CONCURRENT,
                hybridStrategyConfig = HybridStrategyConfig(),
                groupTagSelector = GroupTagSelector.byClass(),
                handler = IntentHandler<TestIntent, TestState, TestEvent> {
                    Mvi.PartialChange<TestState, TestEvent> { it.withEvent(TestEvent.Updated) }.asSingleFlow()
                },
                retryPolicy = { _, _, _ -> false },
            ),
        )

        try {
            // async runs eagerly on UnconfinedTestDispatcher: by the time this line returns,
            // eventFlow.collect has been entered and WhileSubscribed's upstream coroutine
            // (also on UnconfinedTestDispatcher) has subscribed to snapshots.  No yield() needed.
            val eventDeferred = async { contract.eventFlow.first { it is TestEvent.Updated } }

            contract.dispatch(TestIntent.Increment)
            assertTrue(eventDeferred.await() is TestEvent.Updated)
        } finally {
            contractScope.cancel()
        }
    }

    @Test
    fun `eventFlow emits different event types`() = runTest(UnconfinedTestDispatcher()) {
        val contractScope = CoroutineScope(UnconfinedTestDispatcher() + SupervisorJob())
        val contract = CoreReactiveContract(
            scope = contractScope,
            initState = TestState(),
            intentQueueConfig = IntentQueueConfig(capacity = 64),
            errorHandler = FatalErrorHandler.Rethrow,
            transformer = strategyTransformer(
                handleStrategy = HandleStrategy.CONCURRENT,
                hybridStrategyConfig = HybridStrategyConfig(),
                groupTagSelector = GroupTagSelector.byClass(),
                handler = IntentHandler<TestIntent, TestState, TestEvent> {
                    Mvi.PartialChange<TestState, TestEvent> { it.withEvent(TestEvent.Message("hello")) }
                        .asSingleFlow()
                },
                retryPolicy = { _, _, _ -> false },
            ),
        )

        try {
            val eventDeferred = async { contract.eventFlow.first { it is TestEvent.Message } }

            contract.dispatch(TestIntent.Increment)
            val event = eventDeferred.await()
            assertEquals("hello", (event as TestEvent.Message).text)
        } finally {
            contractScope.cancel()
        }
    }

    @Test
    fun `eventFlow drops oldest events when the event channel is congested`() = runBlocking {
        val totalEvents = 500
        val contract = CoreReactiveContract(
            scope = testScope,
            initState = TestState(),
            intentQueueConfig = IntentQueueConfig(capacity = 64),
            eventBufferCapacity = 8,
            errorHandler = FatalErrorHandler.Rethrow,
            transformer = strategyTransformer(
                handleStrategy = HandleStrategy.CONCURRENT,
                hybridStrategyConfig = HybridStrategyConfig(),
                groupTagSelector = GroupTagSelector.byClass(),
                handler = IntentHandler<TestIntent, TestState, TestEvent> {
                    flow {
                        repeat(totalEvents) { index ->
                            emit(
                                Mvi.PartialChange<TestState, TestEvent> {
                                    it.updateWith(TestEvent.Message("$index")) {
                                        copy(count = count + 1)
                                    }
                                },
                            )
                        }
                    }
                },
                retryPolicy = { _, _, _ -> false },
            ),
        )
        val received = mutableListOf<Int>()

        // Start collecting only AFTER a slow collector gate so that events accumulate in the
        // event channel first, then drain slower than production.
        val collectorStarted = CompletableDeferred<Unit>()
        val collector = launch {
            collectorStarted.complete(Unit)
            contract.eventFlow.collect { event ->
                received += (event as TestEvent.Message).text.toInt()
                delay(2)
            }
        }

        try {
            delay(50)
            contract.dispatch(TestIntent.Increment)
            withTimeout(5_000) {
                contract.stateFlow.first { it.count == totalEvents }
            }
            delay(totalEvents * 2L + 500L)

            assertTrue("collector should receive at least one event", received.isNotEmpty())
            assertTrue(
                "slow event collector should miss some events when the event channel drops oldest; " +
                    "received ${received.size} of $totalEvents",
                received.size < totalEvents,
            )
        } finally {
            collector.cancel()
        }
    }

    @Test
    fun `eventFlow retains events produced before the first collector subscribes`() = runBlocking {
        // Events are split into the dedicated event channel BEFORE the snapshot buffer, so
        // events produced with no collector active are retained (up to capacity) and delivered
        // when the next collector arrives — instead of being lost immediately.
        val contract = CoreReactiveContract(
            scope = testScope,
            initState = TestState(),
            intentQueueConfig = IntentQueueConfig(capacity = 64),
            errorHandler = FatalErrorHandler.Rethrow,
            transformer = strategyTransformer(
                handleStrategy = HandleStrategy.CONCURRENT,
                hybridStrategyConfig = HybridStrategyConfig(),
                groupTagSelector = GroupTagSelector.byClass(),
                handler = IntentHandler<TestIntent, TestState, TestEvent> {
                    Mvi.PartialChange<TestState, TestEvent> {
                        it.updateWith(TestEvent.Updated) { copy(count = count + 1) }
                    }.asSingleFlow()
                },
                retryPolicy = { _, _, _ -> false },
            ),
        )

        try {
            // Dispatch BEFORE any eventFlow collector exists, and wait until the pipeline has
            // applied the change (so the event has been split into the event channel).
            assertEquals(DispatchResult.Submitted, contract.dispatch(TestIntent.Increment))
            withTimeout(5_000) { contract.stateFlow.first { it.count == 1 } }

            // The event was retained by the channel and is delivered to the late collector.
            val event = withTimeout(5_000) { contract.eventFlow.first() }
            assertTrue(event is TestEvent.Updated)
        } finally {
            testScope.launch { contract.eventFlow.collect { } }
        }
    }

    @Test
    fun `event channel overflow drops the oldest retained event`() = runBlocking {
        // Capacity 2: with no collector subscribed, only the newest 2 events are retained.
        val contract = CoreReactiveContract(
            scope = testScope,
            initState = TestState(),
            intentQueueConfig = IntentQueueConfig(capacity = 64),
            eventBufferCapacity = 2,
            errorHandler = FatalErrorHandler.Rethrow,
            transformer = strategyTransformer(
                handleStrategy = HandleStrategy.CONCURRENT,
                hybridStrategyConfig = HybridStrategyConfig(),
                groupTagSelector = GroupTagSelector.byClass(),
                handler = IntentHandler<TestIntent, TestState, TestEvent> {
                    flow {
                        emit(Mvi.PartialChange<TestState, TestEvent> { it.updateWith(TestEvent.Message("first")) { copy(count = count + 1) } })
                        emit(Mvi.PartialChange<TestState, TestEvent> { it.updateWith(TestEvent.Message("second")) { copy(count = count + 1) } })
                        emit(Mvi.PartialChange<TestState, TestEvent> { it.updateWith(TestEvent.Message("third")) { copy(count = count + 1) } })
                    }
                },
                retryPolicy = { _, _, _ -> false },
            ),
        )

        try {
            contract.dispatch(TestIntent.Increment)
            withTimeout(5_000) { contract.stateFlow.first { it.count == 3 } }

            // DROP_OLDEST with capacity 2: "third" displaced "first"; a late collector sees
            // the newest retained events, not the oldest ones.
            val events = mutableListOf<String>()
            withTimeout(5_000) {
                contract.eventFlow.take(2).collect { events += (it as TestEvent.Message).text }
            }
            assertEquals(listOf("second", "third"), events)
        } finally {
            testScope.launch { contract.eventFlow.collect { } }
        }
    }

    @Test
    fun `fatal pipeline failure closes the event channel and rejects further dispatch`() = runBlocking {
        val fatal = CompletableDeferred<Throwable>()
        val contractScope = CoroutineScope(SupervisorJob() + CoroutineExceptionHandler { _, _ -> })
        val contract = CoreReactiveContract(
            scope = contractScope,
            initState = TestState(),
            intentQueueConfig = IntentQueueConfig(capacity = 64),
            errorHandler = recordingFatalHandler(fatal),
            transformer = strategyTransformer(
                handleStrategy = HandleStrategy.SEQUENTIAL,
                hybridStrategyConfig = HybridStrategyConfig(),
                groupTagSelector = GroupTagSelector.byClass(),
                handler = IntentHandler<TestIntent, TestState, TestEvent> {
                    flow {
                        emit(Mvi.PartialChange<TestState, TestEvent> { it.updateWith(TestEvent.Updated) { copy(count = count + 1) } })
                        throw IllegalStateException("boom")
                    }
                },
                retryPolicy = { _, _, _ -> false },
            ),
        )

        try {
            contract.dispatch(TestIntent.Increment)
            val fatalError = withTimeout(1_000) { fatal.await() }
            assertTrue(fatalError is IllegalStateException)
            // Both queues are terminal after the fatal path: dispatch is rejected, and events
            // still queued at the moment of failure are not guaranteed to be delivered (the
            // event channel is cancelled alongside the intent queue).
            assertEquals(DispatchResult.Unavailable, contract.dispatch(TestIntent.Increment))
            withTimeout(5_000) { contract.stateFlow.first { it.count == 1 } }
            Unit
        } finally {
            contractScope.cancel()
        }
    }

    // --- StrategyReactiveContract ---

    @Test
    fun `StrategyReactiveContract dispatches correctly`() = runBlocking {
        val contract = StrategyReactiveContract(
            scope = testScope,
            initState = TestState(),
            intentQueueConfig = IntentQueueConfig(capacity = 64),
            retryPolicy = { _, _, _ -> false },
            errorHandler = FatalErrorHandler.Rethrow,
            handleStrategy = HandleStrategy.CONCURRENT,
            hybridStrategyConfig = HybridStrategyConfig(),
            defaultHandler = IntentHandler<TestIntent, TestState, TestEvent> {
                Mvi.PartialChange<TestState, TestEvent> { it.updateState { copy(count = count + 1) } }
                    .asSingleFlow()
            },
        )

        contract.dispatch(TestIntent.Increment)
        val state = contract.stateFlow.first { it.count == 1 }
        assertEquals(1, state.count)
    }

    @Test
    fun `StrategyReactiveContract with registered handler`() = runBlocking {
        val contract = StrategyReactiveContract(
            scope = testScope,
            initState = TestState(),
            intentQueueConfig = IntentQueueConfig(capacity = 64),
            retryPolicy = { _, _, _ -> false },
            errorHandler = FatalErrorHandler.Rethrow,
            handleStrategy = HandleStrategy.CONCURRENT,
            hybridStrategyConfig = HybridStrategyConfig(),
            defaultHandler = IntentHandler<TestIntent, TestState, TestEvent> { emptyFlow() },
        )

        contract.setupIntentHandlers {
            register(
                TestIntent.Increment::class.java,
                IntentHandler<TestIntent.Increment, TestState, TestEvent> {
                    Mvi.PartialChange<TestState, TestEvent> { it.updateState { copy(data = "handled") } }
                        .asSingleFlow()
                },
            )
        }

        contract.dispatch(TestIntent.Increment)
        val state = contract.stateFlow.first { it.data == "handled" }
        assertEquals("handled", state.data)
    }

    @Test
    fun `unregistered intent falls back to default handler`() = runBlocking {
        var defaultHit = false
        val contract = StrategyReactiveContract(
            scope = testScope,
            initState = TestState(),
            intentQueueConfig = IntentQueueConfig(capacity = 64),
            retryPolicy = { _, _, _ -> false },
            errorHandler = FatalErrorHandler.Rethrow,
            handleStrategy = HandleStrategy.CONCURRENT,
            hybridStrategyConfig = HybridStrategyConfig(),
            defaultHandler = IntentHandler<TestIntent, TestState, TestEvent> {
                defaultHit = true
                Mvi.PartialChange<TestState, TestEvent> { it.updateState { copy(data = "default") } }
                    .asSingleFlow()
            },
        )

        contract.setupIntentHandlers {
            register(TestIntent.Increment::class.java, IntentHandler { emptyFlow() })
        }

        contract.dispatch(TestIntent.Decrement)
        val state = contract.stateFlow.first { it.data == "default" }
        assertTrue(defaultHit)
        assertEquals("default", state.data)
    }

    // --- Scope cancel ---

    @Test
    fun `dispatch after scope cancel logs warning`() = runBlocking {
        val contract = CoreReactiveContract(
            scope = testScope,
            initState = TestState(),
            intentQueueConfig = IntentQueueConfig(capacity = 64),
            errorHandler = FatalErrorHandler.Rethrow,
            transformer = strategyTransformer(
                handleStrategy = HandleStrategy.CONCURRENT,
                hybridStrategyConfig = HybridStrategyConfig(),
                groupTagSelector = GroupTagSelector.byClass(),
                handler = IntentHandler<TestIntent, TestState, TestEvent> { emptyFlow() },
                retryPolicy = RetryPolicy { _, _, _ -> false },
            ),
        )

        testScope.cancel()
        assertEquals(DispatchResult.Unavailable, contract.dispatch(TestIntent.Increment))
        assertEquals(0, contract.stateFlow.value.count)
    }

    @Test
    fun `dispatch logs warning when intent queue is full`() = runBlocking {
        val messages = Collections.synchronizedList(mutableListOf<String>())
        KMvi.configure {
            copy(
                intentQueueConfig = IntentQueueConfig(capacity = 0),
                logger = Logger { _, _, _, message -> messages += message() },
            )
        }
        val contract = CoreReactiveContract(
            scope = testScope,
            initState = TestState(),
            intentQueueConfig = IntentQueueConfig(capacity = 0),
            errorHandler = FatalErrorHandler.Rethrow,
            transformer = strategyTransformer(
                handleStrategy = HandleStrategy.SEQUENTIAL,
                hybridStrategyConfig = HybridStrategyConfig(),
                groupTagSelector = GroupTagSelector.byClass(),
                handler = IntentHandler<TestIntent, TestState, TestEvent> {
                    flow { awaitCancellation() }
                },
                retryPolicy = RetryPolicy { _, _, _ -> false },
            ),
        )

        val results = List(200) {
            contract.dispatch(TestIntent.Increment)
        }

        assertTrue(
            "expected at least one intent queue full warning, got $messages",
            messages.any { it.startsWith("Intent queue full") },
        )
        assertTrue(
            "expected at least one Full result, got $results",
            results.any { it == DispatchResult.Full },
        )
    }

    @Test
    fun `RENDEZVOUS intentQueueConfig does not buffer pending intents`() = runBlocking {
        val messages = Collections.synchronizedList(mutableListOf<String>())
        KMvi.configure {
            copy(
                intentQueueConfig = IntentQueueConfig(capacity = Channel.RENDEZVOUS),
                logger = Logger { _, _, _, message -> messages += message() },
            )
        }
        val started = Collections.synchronizedList(mutableListOf<TestIntent>())
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val contract = CoreReactiveContract(
            scope = testScope,
            initState = TestState(),
            intentQueueConfig = IntentQueueConfig(capacity = Channel.RENDEZVOUS),
            errorHandler = FatalErrorHandler.Rethrow,
            transformer = strategyTransformer(
                handleStrategy = HandleStrategy.SEQUENTIAL,
                hybridStrategyConfig = HybridStrategyConfig(),
                groupTagSelector = GroupTagSelector.byClass(),
                handler = IntentHandler<TestIntent, TestState, TestEvent> { intent ->
                    flow {
                        started += intent
                        if (intent == TestIntent.SetData("0")) {
                            firstStarted.complete(Unit)
                            releaseFirst.await()
                        }
                        emit(
                            Mvi.PartialChange<TestState, TestEvent> { snapshot ->
                                snapshot.updateState { copy(data = (intent as TestIntent.SetData).value) }
                            },
                        )
                    }
                },
                retryPolicy = { _, _, _ -> false },
            ),
        )

        withTimeout(5_000) {
            while (!firstStarted.isCompleted) {
                contract.dispatch(TestIntent.SetData("0"))
                delay(1)
            }
        }

        messages.clear()
        val blockedResults = listOf(
            contract.dispatch(TestIntent.SetData("1")),
            contract.dispatch(TestIntent.SetData("2")),
            contract.dispatch(TestIntent.SetData("3")),
        )

        releaseFirst.complete(Unit)
        contract.stateFlow.first { it.data == "0" }
        delay(100)

        assertEquals(listOf(TestIntent.SetData("0")), started.toList())
        assertEquals(listOf(DispatchResult.Full, DispatchResult.Full, DispatchResult.Full), blockedResults)
        assertTrue(
            "expected full warnings for unbuffered rendezvous queue, got $messages",
            messages.any { it.startsWith("Intent queue full") },
        )
    }

    @Test
    fun `CONFLATED intentQueueConfig keeps latest pending intent`() = runBlocking {
        val started = Collections.synchronizedList(mutableListOf<TestIntent>())
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val contract = CoreReactiveContract(
            scope = testScope,
            initState = TestState(),
            intentQueueConfig = IntentQueueConfig(capacity = Channel.CONFLATED),
            errorHandler = FatalErrorHandler.Rethrow,
            transformer = strategyTransformer(
                handleStrategy = HandleStrategy.SEQUENTIAL,
                hybridStrategyConfig = HybridStrategyConfig(),
                groupTagSelector = GroupTagSelector.byClass(),
                handler = IntentHandler<TestIntent, TestState, TestEvent> { intent ->
                    flow {
                        started += intent
                        if (intent == TestIntent.SetData("0")) {
                            firstStarted.complete(Unit)
                            releaseFirst.await()
                        }
                        emit(
                            Mvi.PartialChange<TestState, TestEvent> { snapshot ->
                                snapshot.updateState { copy(data = (intent as TestIntent.SetData).value) }
                            },
                        )
                    }
                },
                retryPolicy = { _, _, _ -> false },
            ),
        )

        contract.dispatch(TestIntent.SetData("0"))
        withTimeout(5_000) {
            firstStarted.await()
        }

        assertEquals(DispatchResult.Submitted, contract.dispatch(TestIntent.SetData("1")))
        assertEquals(DispatchResult.Submitted, contract.dispatch(TestIntent.SetData("2")))
        assertEquals(DispatchResult.Submitted, contract.dispatch(TestIntent.SetData("3")))

        releaseFirst.complete(Unit)

        val state = contract.stateFlow.first { it.data == "3" }
        assertEquals("3", state.data)
        assertEquals(listOf(TestIntent.SetData("0"), TestIntent.SetData("3")), started.toList())
    }

    @Test
    fun `DROP_LATEST intentQueueConfig returns Submitted even when latest intent is dropped`() = runBlocking {
        val started = Collections.synchronizedList(mutableListOf<TestIntent>())
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val contract = CoreReactiveContract(
            scope = testScope,
            initState = TestState(),
            intentQueueConfig = IntentQueueConfig(
                capacity = 1,
                onBufferOverflow = BufferOverflow.DROP_LATEST,
            ),
            errorHandler = FatalErrorHandler.Rethrow,
            transformer = strategyTransformer(
                handleStrategy = HandleStrategy.SEQUENTIAL,
                hybridStrategyConfig = HybridStrategyConfig(),
                groupTagSelector = GroupTagSelector.byClass(),
                handler = IntentHandler<TestIntent, TestState, TestEvent> { intent ->
                    flow {
                        started += intent
                        if (intent == TestIntent.SetData("0")) {
                            firstStarted.complete(Unit)
                            releaseFirst.await()
                        }
                        emit(
                            Mvi.PartialChange<TestState, TestEvent> { snapshot ->
                                snapshot.updateState { copy(data = (intent as TestIntent.SetData).value) }
                            },
                        )
                    }
                },
                retryPolicy = { _, _, _ -> false },
            ),
        )

        assertEquals(DispatchResult.Submitted, contract.dispatch(TestIntent.SetData("0")))
        withTimeout(5_000) {
            firstStarted.await()
        }

        assertEquals(DispatchResult.Submitted, contract.dispatch(TestIntent.SetData("1")))
        assertEquals(DispatchResult.Submitted, contract.dispatch(TestIntent.SetData("2")))

        releaseFirst.complete(Unit)
        val state = contract.stateFlow.first { it.data == "1" }
        delay(100)

        assertEquals("1", state.data)
        assertEquals(listOf(TestIntent.SetData("0"), TestIntent.SetData("1")), started.toList())
    }

    @Test
    fun `DROP_OLDEST intentQueueConfig returns Submitted even when older intent is dropped`() = runBlocking {
        val started = Collections.synchronizedList(mutableListOf<TestIntent>())
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val contract = CoreReactiveContract(
            scope = testScope,
            initState = TestState(),
            intentQueueConfig = IntentQueueConfig(
                capacity = 1,
                onBufferOverflow = BufferOverflow.DROP_OLDEST,
            ),
            errorHandler = FatalErrorHandler.Rethrow,
            transformer = strategyTransformer(
                handleStrategy = HandleStrategy.SEQUENTIAL,
                hybridStrategyConfig = HybridStrategyConfig(),
                groupTagSelector = GroupTagSelector.byClass(),
                handler = IntentHandler<TestIntent, TestState, TestEvent> { intent ->
                    flow {
                        started += intent
                        if (intent == TestIntent.SetData("0")) {
                            firstStarted.complete(Unit)
                            releaseFirst.await()
                        }
                        emit(
                            Mvi.PartialChange<TestState, TestEvent> { snapshot ->
                                snapshot.updateState { copy(data = (intent as TestIntent.SetData).value) }
                            },
                        )
                    }
                },
                retryPolicy = { _, _, _ -> false },
            ),
        )

        assertEquals(DispatchResult.Submitted, contract.dispatch(TestIntent.SetData("0")))
        withTimeout(5_000) {
            firstStarted.await()
        }

        assertEquals(DispatchResult.Submitted, contract.dispatch(TestIntent.SetData("1")))
        assertEquals(DispatchResult.Submitted, contract.dispatch(TestIntent.SetData("2")))

        releaseFirst.complete(Unit)
        val state = contract.stateFlow.first { it.data == "2" }
        delay(100)

        assertEquals("2", state.data)
        assertEquals(listOf(TestIntent.SetData("0"), TestIntent.SetData("2")), started.toList())
    }

    @Test
    fun `scope cancel while intent queue has buffered intents does not process pending intents`() = runBlocking {
        val started = Collections.synchronizedList(mutableListOf<TestIntent>())
        val contract = CoreReactiveContract(
            scope = testScope,
            initState = TestState(),
            intentQueueConfig = IntentQueueConfig(capacity = Channel.UNLIMITED),
            errorHandler = FatalErrorHandler.Rethrow,
            transformer = strategyTransformer(
                handleStrategy = HandleStrategy.SEQUENTIAL,
                hybridStrategyConfig = HybridStrategyConfig(),
                groupTagSelector = GroupTagSelector.byClass(),
                handler = IntentHandler<TestIntent, TestState, TestEvent> { intent ->
                    flow {
                        started += intent
                        awaitCancellation()
                    }
                },
                retryPolicy = { _, _, _ -> false },
            ),
        )

        repeat(200) {
            contract.dispatch(TestIntent.SetData("$it"))
        }
        withTimeout(5_000) {
            while (started.isEmpty()) {
                delay(1)
            }
        }

        testScope.cancel()
        assertEquals(DispatchResult.Unavailable, contract.dispatch(TestIntent.Increment))

        assertEquals("only the blocking first intent should start before cancellation", 1, started.size)
        assertEquals(0, contract.stateFlow.value.count)
    }

    @Test
    fun `synchronous handle exception bypasses retry and is fatal`() = runBlocking {
        val fatal = CompletableDeferred<Throwable>()
        val attempts = AtomicInteger(0)
        val contractScope = CoroutineScope(Job() + CoroutineExceptionHandler { _, _ -> })
        val contract = CoreReactiveContract(
            scope = contractScope,
            initState = TestState(),
            intentQueueConfig = IntentQueueConfig(capacity = 64),
            errorHandler = recordingFatalHandler(fatal),
            transformer = strategyTransformer(
                handleStrategy = HandleStrategy.SEQUENTIAL,
                hybridStrategyConfig = HybridStrategyConfig(),
                groupTagSelector = GroupTagSelector.byClass(),
                // Permissive policy would retry everything IF the failure reached retryWhen.
                retryPolicy = { _, _, _ -> true },
                handler = IntentHandler<TestIntent, TestState, TestEvent> {
                    attempts.incrementAndGet()
                    throw IllegalStateException("synchronous handle failure")
                },
            ),
        )

        try {
            contract.dispatch(TestIntent.Increment)
            val fatalError = withTimeout(1_000) { fatal.await() }
            assertTrue(fatalError is IllegalStateException)
            assertEquals("synchronous handle failure", fatalError.message)
            // handle() threw before returning the Flow, so retryWhen never saw it: exactly one call.
            assertEquals(1, attempts.get())
        } finally {
            contractScope.cancel()
        }
    }

    @Test
    fun `retry replays partial changes emitted before the failure`() = runBlocking {
        val fatal = CompletableDeferred<Throwable>()
        val attempts = AtomicInteger(0)
        val contract = CoreReactiveContract(
            scope = testScope,
            initState = TestState(),
            intentQueueConfig = IntentQueueConfig(capacity = 64),
            errorHandler = recordingFatalHandler(fatal),
            transformer = strategyTransformer(
                handleStrategy = HandleStrategy.SEQUENTIAL,
                hybridStrategyConfig = HybridStrategyConfig(),
                groupTagSelector = GroupTagSelector.byClass(),
                // Opt in: retry the first failure of this intent's flow.
                retryPolicy = { _, attempt, _ -> attempt == 0L },
                handler = IntentHandler<TestIntent, TestState, TestEvent> {
                    flow {
                        emit(Mvi.PartialChange<TestState, TestEvent> { it.updateState { copy(count = count + 1) } })
                        if (attempts.getAndIncrement() == 0) throw IllegalStateException("boom")
                    }
                },
            ),
        )

        contract.dispatch(TestIntent.Increment)
        // Non-idempotent change is applied once per collection: initial attempt + one retry = 2.
        val state = contract.stateFlow.first { it.count == 2 }
        assertEquals(2, state.count)
        assertEquals(2, attempts.get())
        assertFalse(fatal.isCompleted)
    }

    @Test
    fun `source level retry inside handler emits exactly once`() = runBlocking {
        val fatal = CompletableDeferred<Throwable>()
        val ioAttempts = AtomicInteger(0)
        val emissions = AtomicInteger(0)
        val contract = CoreReactiveContract(
            scope = testScope,
            initState = TestState(),
            intentQueueConfig = IntentQueueConfig(capacity = 64),
            errorHandler = recordingFatalHandler(fatal),
            transformer = strategyTransformer(
                handleStrategy = HandleStrategy.SEQUENTIAL,
                hybridStrategyConfig = HybridStrategyConfig(),
                groupTagSelector = GroupTagSelector.byClass(),
                // Framework retry disabled; the handler retries only its fallible source.
                retryPolicy = { _, _, _ -> false },
                handler = IntentHandler<TestIntent, TestState, TestEvent> {
                    flow {
                        val value = flow {
                            if (ioAttempts.getAndIncrement() < 2) throw IOException("transient")
                            emit(42)
                        }.retryWhen { cause, attempt -> attempt < 3L && cause is IOException }.first()
                        emissions.incrementAndGet()
                        emit(Mvi.PartialChange<TestState, TestEvent> { it.updateState { copy(count = value) } })
                    }
                },
            ),
        )

        contract.dispatch(TestIntent.Increment)
        val state = contract.stateFlow.first { it.count == 42 }
        assertEquals(42, state.count)
        assertEquals(3, ioAttempts.get()) // 2 transient failures + 1 success
        assertEquals(1, emissions.get()) // emitted exactly once despite retries
        assertFalse(fatal.isCompleted)
    }
}
