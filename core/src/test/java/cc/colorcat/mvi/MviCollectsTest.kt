package cc.colorcat.mvi

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestRule

@OptIn(ExperimentalCoroutinesApi::class)
class MviCollectsTest {

    @Rule @JvmField val testLog: TestRule = TestLogger()

    private data class TestState(val count: Int = 0, val label: String = "") : Mvi.State

    private sealed interface TestEvent : Mvi.Event {
        data object Done : TestEvent
        data class Message(val text: String) : TestEvent
    }

    private sealed interface TestIntent : Mvi.Intent {
        data object First : TestIntent
        data object Second : TestIntent
    }

    private class TestLifecycleOwner : LifecycleOwner {
        private val registry: LifecycleRegistry by lazy { LifecycleRegistry.createUnsafe(this) }
        override val lifecycle: Lifecycle get() = registry

        fun moveTo(state: Lifecycle.State) {
            registry.currentState = state
        }
    }

    private lateinit var mainDispatcher: TestDispatcher

    @Before
    fun setUp() {
        mainDispatcher = UnconfinedTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `collectState collects property only while started and deduplicates`() = runTest(mainDispatcher) {
        val owner = TestLifecycleOwner()
        val stateFlow = MutableStateFlow(TestState(count = 0))
        val values = mutableListOf<Int>()

        val job = stateFlow.collectState(owner) {
            collectProperty(TestState::count) { values += it }
        }

        owner.moveTo(Lifecycle.State.CREATED)
        testScheduler.runCurrent()
        assertTrue(values.isEmpty())

        owner.moveTo(Lifecycle.State.STARTED)
        testScheduler.runCurrent()
        assertEquals(listOf(0), values)

        stateFlow.value = TestState(count = 1, label = "a")
        stateFlow.value = TestState(count = 1, label = "b")
        testScheduler.runCurrent()
        assertEquals(listOf(0, 1), values)

        owner.moveTo(Lifecycle.State.CREATED)
        stateFlow.value = TestState(count = 2)
        testScheduler.runCurrent()
        assertEquals(listOf(0, 1), values)

        owner.moveTo(Lifecycle.State.STARTED)
        testScheduler.runCurrent()
        assertEquals(listOf(0, 1, 2), values)

        job.cancel()
        stateFlow.value = TestState(count = 3)
        testScheduler.runCurrent()
        assertEquals(listOf(0, 1, 2), values)
        owner.moveTo(Lifecycle.State.DESTROYED)
    }

    @Test
    fun `collectState supports whole state and per collector lifecycle state`() = runTest(mainDispatcher) {
        val owner = TestLifecycleOwner()
        val stateFlow = MutableStateFlow(TestState())
        val whole = mutableListOf<TestState>()
        val resumedOnly = mutableListOf<Int>()

        val job = stateFlow.collectState(owner) {
            collectWhole { whole += it }
            collectProperty(TestState::count, Lifecycle.State.RESUMED) { resumedOnly += it }
        }

        owner.moveTo(Lifecycle.State.CREATED)
        testScheduler.runCurrent()
        assertTrue(whole.isEmpty())
        assertTrue(resumedOnly.isEmpty())

        owner.moveTo(Lifecycle.State.STARTED)
        testScheduler.runCurrent()
        assertEquals(listOf(TestState()), whole)
        assertTrue(resumedOnly.isEmpty())

        stateFlow.value = TestState(count = 1)
        testScheduler.runCurrent()
        assertEquals(listOf(TestState(), TestState(count = 1)), whole)
        assertTrue(resumedOnly.isEmpty())

        owner.moveTo(Lifecycle.State.RESUMED)
        testScheduler.runCurrent()
        assertEquals(listOf(1), resumedOnly)

        job.cancel()
        owner.moveTo(Lifecycle.State.DESTROYED)
    }

    @Test
    fun `collectEvent filters typed events and pauses with lifecycle`() = runTest(mainDispatcher) {
        val owner = TestLifecycleOwner()
        val events = MutableSharedFlow<TestEvent>(extraBufferCapacity = 8)
        val done = mutableListOf<TestEvent.Done>()
        val messages = mutableListOf<TestEvent.Message>()
        val all = mutableListOf<TestEvent>()

        val job = events.collectEvent(owner) {
            collectTyped<TestEvent.Done> { done += it }
            collectTyped(TestEvent.Message::class, Lifecycle.State.STARTED) { messages += it }
            collectAll { all += it }
        }

        owner.moveTo(Lifecycle.State.CREATED)
        events.emit(TestEvent.Done)
        testScheduler.runCurrent()
        assertTrue(done.isEmpty())
        assertTrue(all.isEmpty())

        owner.moveTo(Lifecycle.State.STARTED)
        testScheduler.runCurrent()
        events.emit(TestEvent.Done)
        events.emit(TestEvent.Message("hi"))
        testScheduler.runCurrent()
        assertEquals(listOf(TestEvent.Done), done)
        assertEquals(listOf(TestEvent.Message("hi")), messages)
        assertEquals(listOf<TestEvent>(TestEvent.Done, TestEvent.Message("hi")), all)

        owner.moveTo(Lifecycle.State.CREATED)
        events.emit(TestEvent.Done)
        testScheduler.runCurrent()
        assertEquals(1, done.size)
        assertEquals(2, all.size)

        owner.moveTo(Lifecycle.State.STARTED)
        events.emit(TestEvent.Message("again"))
        testScheduler.runCurrent()
        assertEquals(listOf(TestEvent.Message("hi"), TestEvent.Message("again")), messages)
        assertEquals(
            listOf<TestEvent>(TestEvent.Done, TestEvent.Message("hi"), TestEvent.Message("again")),
            all,
        )

        job.cancel()
        owner.moveTo(Lifecycle.State.DESTROYED)
    }

    @Test
    fun `standalone collectProperty and collectTyped are lifecycle aware`() = runTest(mainDispatcher) {
        val owner = TestLifecycleOwner()
        val stateFlow = MutableStateFlow(TestState(count = 0))
        val eventFlow = MutableStateFlow<Mvi.Event>(TestEvent.Done)
        val counts = mutableListOf<Int>()
        val typedEvents = mutableListOf<TestEvent.Done>()

        val propertyJob = stateFlow.collectProperty(TestState::count, owner) { counts += it }
        val eventJob = eventFlow.collectTyped<TestEvent.Done>(owner) { typedEvents += it }

        owner.moveTo(Lifecycle.State.CREATED)
        testScheduler.runCurrent()
        assertTrue(counts.isEmpty())
        assertTrue(typedEvents.isEmpty())

        owner.moveTo(Lifecycle.State.STARTED)
        testScheduler.runCurrent()
        assertEquals(listOf(0), counts)
        assertEquals(listOf(TestEvent.Done), typedEvents)

        stateFlow.value = TestState(count = 1)
        eventFlow.value = TestEvent.Message("ignored")
        eventFlow.value = TestEvent.Done
        testScheduler.runCurrent()
        assertEquals(listOf(0, 1), counts)
        assertEquals(listOf(TestEvent.Done, TestEvent.Done), typedEvents)

        propertyJob.cancel()
        eventJob.cancel()
        owner.moveTo(Lifecycle.State.DESTROYED)
    }

    @Test
    fun `dispatchWithLifecycle dispatches only while started`() = runTest(mainDispatcher) {
        val owner = TestLifecycleOwner()
        val intents = MutableSharedFlow<TestIntent>(extraBufferCapacity = 8)
        val dispatched = mutableListOf<TestIntent>()

        val job = intents.dispatchWithLifecycle(owner) { dispatched += it }

        owner.moveTo(Lifecycle.State.CREATED)
        intents.emit(TestIntent.First)
        testScheduler.runCurrent()
        assertTrue(dispatched.isEmpty())

        owner.moveTo(Lifecycle.State.STARTED)
        testScheduler.runCurrent()
        intents.emit(TestIntent.First)
        testScheduler.runCurrent()
        assertEquals(listOf<TestIntent>(TestIntent.First), dispatched)

        owner.moveTo(Lifecycle.State.CREATED)
        intents.emit(TestIntent.Second)
        testScheduler.runCurrent()
        assertEquals(listOf<TestIntent>(TestIntent.First), dispatched)

        owner.moveTo(Lifecycle.State.STARTED)
        testScheduler.runCurrent()
        intents.emit(TestIntent.Second)
        testScheduler.runCurrent()
        assertEquals(listOf<TestIntent>(TestIntent.First, TestIntent.Second), dispatched)

        job.cancel()
        owner.moveTo(Lifecycle.State.DESTROYED)
    }

    @Test
    fun `lifecycle-aware collectors reject the INITIALIZED state`() = runTest(mainDispatcher) {
        val owner = TestLifecycleOwner()
        val stateFlow = MutableStateFlow(TestState())
        val intents = MutableSharedFlow<TestIntent>()

        assertThrows(IllegalArgumentException::class.java) {
            stateFlow.collectState(owner, Lifecycle.State.INITIALIZED) {
                collectProperty(TestState::count) {}
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            stateFlow.collectProperty(TestState::count, owner, Lifecycle.State.INITIALIZED) {}
        }
        assertThrows(IllegalArgumentException::class.java) {
            intents.dispatchWithLifecycle(owner, Lifecycle.State.INITIALIZED) {}
        }
    }
}
