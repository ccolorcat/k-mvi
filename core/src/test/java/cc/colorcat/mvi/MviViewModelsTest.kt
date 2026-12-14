package cc.colorcat.mvi

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestRule
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/**
 * Covers the public `ViewModel.contract(...)` factories: lazy creation, `setup` running once, and
 * the default parameters taken from [KMvi].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MviViewModelsTest {

    @Rule @JvmField val testLog: TestRule = TestLogger()

    private data class TestState(val count: Int = 0) : Mvi.State
    private sealed interface TestEvent : Mvi.Event
    private sealed interface TestIntent : Mvi.Intent {
        data object Increment : TestIntent
        data object Fail : TestIntent
    }

    private class CountingViewModel : ViewModel() {
        var setupCount: Int = 0
            private set

        val contract: ReactiveContract<TestIntent, TestState, TestEvent> by contract<TestIntent, TestState, TestEvent>(
            initState = TestState(),
            setup = {
                setupCount++
                registerSingle<TestIntent.Increment> {
                    Mvi.PartialChange<TestState, TestEvent> { snapshot ->
                        snapshot.updateState { copy(count = count + 1) }
                    }
                }
            },
        )
    }

    private class TransformerViewModel : ViewModel() {
        val contract: ReactiveContract<TestIntent, TestState, TestEvent> by contract<TestIntent, TestState, TestEvent>(
            initState = TestState(),
            transformer = IntentTransformer { intents ->
                intents.map { intent ->
                    when (intent) {
                        TestIntent.Increment -> Mvi.PartialChange<TestState, TestEvent> { snapshot ->
                            snapshot.updateState { copy(count = count + 1) }
                        }

                        TestIntent.Fail -> Mvi.PartialChange<TestState, TestEvent> { snapshot -> snapshot }
                    }
                }
            },
        )
    }

    private class DefaultsViewModel : ViewModel() {
        val attempts = AtomicInteger(0)

        val contract: ReactiveContract<TestIntent, TestState, TestEvent> by contract<TestIntent, TestState, TestEvent>(
            initState = TestState(),
            setup = {
                register(
                    TestIntent.Increment::class.java,
                    IntentHandler { _ ->
                        flow {
                            if (attempts.getAndIncrement() == 0) throw IOException("transient")
                            emit(
                                Mvi.PartialChange<TestState, TestEvent> { snapshot ->
                                    snapshot.updateState { copy(count = count + 1) }
                                },
                            )
                        }
                    },
                )
                register(
                    TestIntent.Fail::class.java,
                    IntentHandler { _ ->
                        flow<Mvi.PartialChange<TestState, TestEvent>> {
                            throw IllegalStateException("fatal")
                        }
                    },
                )
            },
        )
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        KMvi.configure { KMvi.Configuration(logger = Logger { _, _, _, _ -> }) }
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        KMvi.configure { KMvi.Configuration(logger = Logger { _, _, _, _ -> }) }
    }

    @Test
    fun `contract is created on first access and setup runs once`() = runBlocking {
        val viewModel = CountingViewModel()
        assertEquals("the contract must not be created before first access", 0, viewModel.setupCount)

        val contract = viewModel.contract
        assertEquals(1, viewModel.setupCount)
        assertSame("repeated access must return the same contract", contract, viewModel.contract)
        assertEquals("setup must not run again", 1, viewModel.setupCount)

        assertEquals(DispatchResult.Submitted, contract.dispatch(TestIntent.Increment))
        val state = withTimeout(5_000) { contract.stateFlow.first { it.count == 1 } }
        assertEquals(1, state.count)

        viewModel.viewModelScope.cancel()
    }

    @Test
    fun `transformer contract is created on first access and processes intents`() = runBlocking {
        val viewModel = TransformerViewModel()
        val contract = viewModel.contract

        assertEquals(DispatchResult.Submitted, contract.dispatch(TestIntent.Increment))
        val state = withTimeout(5_000) { contract.stateFlow.first { it.count == 1 } }
        assertEquals(1, state.count)

        viewModel.viewModelScope.cancel()
    }

    @Test
    fun `handler contract uses KMvi retryPolicy and errorHandler defaults`() = runBlocking {
        val fatal = CompletableDeferred<Throwable>()
        KMvi.configure {
            copy(
                retryPolicy = RetryPolicy { _, attempt, _ -> attempt == 0L },
                errorHandler = FatalErrorHandler { error -> fatal.complete(error) },
                logger = Logger { _, _, _, _ -> },
            )
        }
        val viewModel = DefaultsViewModel()
        val contract = viewModel.contract

        assertEquals(DispatchResult.Submitted, contract.dispatch(TestIntent.Increment))
        val state = withTimeout(5_000) { contract.stateFlow.first { it.count == 1 } }
        assertEquals(1, state.count)
        assertEquals(2, viewModel.attempts.get())
        assertTrue("transient failure must recover without fatal handler", !fatal.isCompleted)

        assertEquals(DispatchResult.Submitted, contract.dispatch(TestIntent.Fail))
        val error = withTimeout(5_000) { fatal.await() }
        assertTrue(error is IllegalStateException)
        assertEquals(DispatchResult.Unavailable, contract.dispatch(TestIntent.Increment))

        viewModel.viewModelScope.cancel()
    }
}
