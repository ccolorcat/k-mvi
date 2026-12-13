package cc.colorcat.mvi

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestRule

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
}
