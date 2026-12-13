package cc.colorcat.mvi

import kotlinx.coroutines.flow.single
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestRule

class MviExtensionsTest {
    private data class TestState(val value: Int = 0) : Mvi.State
    private sealed interface TestEvent : Mvi.Event {
        data object Done : TestEvent
    }

    private sealed interface TestIntent : Mvi.Intent

    private fun interface TestChange : Mvi.PartialChange<TestState, TestEvent>

    private object Clear : TestIntent, TestChange {
        override fun apply(old: Mvi.Snapshot<TestState, TestEvent>): Mvi.Snapshot<TestState, TestEvent> {
            return old.updateState { copy(value = 0) }
        }
    }

    @Rule @JvmField val testLog: TestRule = TestLogger()

    @Test
    fun `asSingleFlow emits the partial change`() = runBlocking {
        val change = Mvi.PartialChange<TestState, TestEvent> { snapshot ->
            snapshot.updateState { copy(value = value + 1) }
        }

        val result = change.asSingleFlow().single()

        assertTrue(result === change)
    }

    @Test
    fun `asSingleFlow emits exactly one partial change`() = runBlocking {
        val change = TestChange { snapshot ->
            snapshot.withEvent(TestEvent.Done)
        }

        val results = change.asSingleFlow().toList()

        assertEquals(1, results.size)
        assertTrue(results.single() === change)
    }

    @Test
    fun `asSingleFlow supports intent that is also partial change`() = runBlocking {
        val result = Clear.asSingleFlow().single()

        assertTrue(result === Clear)
    }
}
