package cc.colorcat.mvi.internal

import cc.colorcat.mvi.IntentHandler
import cc.colorcat.mvi.IntentHandlerDelegate
import cc.colorcat.mvi.IntentHandlerScope
import cc.colorcat.mvi.ContractConfig
import cc.colorcat.mvi.IntentQueueConfig
import cc.colorcat.mvi.KMvi
import cc.colorcat.mvi.Logger
import cc.colorcat.mvi.Mvi
import cc.colorcat.mvi.TestLogger
import cc.colorcat.mvi.asSingleFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestRule
import java.util.concurrent.atomic.AtomicInteger

class IntentHandlersTest {

    @Rule @JvmField val testLog: TestRule = TestLogger()

    @Before
    fun setUp() {
        // Full reset: KMvi is a process-wide singleton, so a partial `copy(...)` would leak state
        // from earlier tests (and earlier classes) into this one.
        KMvi.configure {
            KMvi.Configuration(
                contractConfig = ContractConfig(intentQueue = IntentQueueConfig(capacity = 64)),
                logger = Logger { _, _, _, _ -> },
            )
        }
    }

    private data class TestState(val value: String = "") : Mvi.State
    private sealed interface TestEvent : Mvi.Event
    private sealed interface TestIntent : Mvi.Intent {
        data object Increment : TestIntent
        data object Decrement : TestIntent
    }

    @Test
    fun `delegates to registered handler`() = runBlocking {
        val defaultHandler = IntentHandler<TestIntent, TestState, TestEvent> { emptyFlow() }
        val delegate = IntentHandlerDelegate(defaultHandler)

        delegate.register(TestIntent.Increment::class.java, IntentHandler { intent ->
            Mvi.PartialChange<TestState, TestEvent> { it.updateState { copy(value = "increment-handler") } }
                .asSingleFlow()
        })

        val result = delegate.handle(TestIntent.Increment)
        val changes = result.toList()
        assertEquals("increment-handler", changes[0].apply(Mvi.Snapshot(TestState())).state.value)
    }

    @Test
    fun `falls back to defaultHandler for unregistered type`() = runBlocking {
        var defaultCalled = false
        val defaultHandler = IntentHandler<TestIntent, TestState, TestEvent> {
            defaultCalled = true
            Mvi.PartialChange<TestState, TestEvent> { it.updateState { copy(value = "default") } }
                .asSingleFlow()
        }

        val delegate = IntentHandlerDelegate(defaultHandler)
        delegate.register(TestIntent.Increment::class.java, IntentHandler { emptyFlow() })

        val result = delegate.handle(TestIntent.Decrement)
        val changes = result.toList()
        assertTrue(defaultCalled)
        assertEquals("default", changes[0].apply(Mvi.Snapshot(TestState())).state.value)
    }

    @Test
    fun `handle with no registered handlers uses default`() = runBlocking {
        val defaultHandler = IntentHandler<TestIntent, TestState, TestEvent> {
            Mvi.PartialChange<TestState, TestEvent> { it.updateState { copy(value = "always-default") } }
                .asSingleFlow()
        }

        val delegate = IntentHandlerDelegate(defaultHandler)

        val result = delegate.handle(TestIntent.Increment)
        val changes = result.toList()
        assertEquals("always-default", changes[0].apply(Mvi.Snapshot(TestState())).state.value)
    }

    @Test
    fun `null defaultHandler produces empty flow and logs WARN for unregistered intent`() = runBlocking {
        val warns = mutableListOf<String>()
        KMvi.configure {
            copy(logger = Logger { priority, _, _, message ->
                if (priority == Logger.WARN) warns.add(message())
            })
        }

        val delegate = IntentHandlerDelegate<TestIntent, TestState, TestEvent>(defaultHandler = null)

        val changes = delegate.handle(TestIntent.Increment).toList()
        assertTrue("emptyFlow expected when no handler and no default", changes.isEmpty())
        assertEquals(1, warns.size)
        assertTrue("warn must mention diagnostic name", warns.single().contains("Increment"))
        assertTrue("warn must mention missing default handler", warns.single().contains("default handler"))
    }

    @Test
    fun `null defaultHandler is silent for intents with registered handler`() = runBlocking {
        val warns = mutableListOf<String>()
        KMvi.configure {
            copy(logger = Logger { priority, _, _, message ->
                if (priority == Logger.WARN) warns.add(message())
            })
        }

        val delegate = IntentHandlerDelegate<TestIntent, TestState, TestEvent>(defaultHandler = null)
        delegate.register(TestIntent.Increment::class.java, IntentHandler {
            Mvi.PartialChange<TestState, TestEvent> { it.updateState { copy(value = "handled") } }
                .asSingleFlow()
        })

        val changes = delegate.handle(TestIntent.Increment).toList()
        assertEquals("handled", changes.single().apply(Mvi.Snapshot(TestState())).state.value)
        assertTrue("no WARN expected for handled intent", warns.isEmpty())
    }

    @Test
    fun `single change register runs handler when returned flow is collected`() = runBlocking {
        var calls = 0
        val delegate = IntentHandlerDelegate<TestIntent, TestState, TestEvent>(defaultHandler = null)
        IntentHandlerScope(delegate).registerSingle<TestIntent.Increment> {
            calls++
            Mvi.PartialChange { snapshot -> snapshot.updateState { copy(value = "collected") } }
        }

        val changes = delegate.handle(TestIntent.Increment)
        assertEquals("handler should not run while only creating the Flow", 0, calls)

        val result = changes.toList()
        assertEquals(1, calls)
        assertEquals("collected", result.single().apply(Mvi.Snapshot(TestState())).state.value)
    }

    @Test
    fun `register replaces existing handler`() = runBlocking {
        val defaultHandler = IntentHandler<TestIntent, TestState, TestEvent> { emptyFlow() }
        val delegate = IntentHandlerDelegate(defaultHandler)

        delegate.register(TestIntent.Increment::class.java, IntentHandler {
            Mvi.PartialChange<TestState, TestEvent> { it.updateState { copy(value = "first") } }
                .asSingleFlow()
        })
        delegate.register(TestIntent.Increment::class.java, IntentHandler {
            Mvi.PartialChange<TestState, TestEvent> { it.updateState { copy(value = "second") } }
                .asSingleFlow()
        })

        val result = delegate.handle(TestIntent.Increment)
        val changes = result.toList()
        assertEquals("second", changes[0].apply(Mvi.Snapshot(TestState())).state.value)
    }

    @Test
    fun `handles multiple intents in sequence`() = runBlocking {
        val defaultHandler = IntentHandler<TestIntent, TestState, TestEvent> { emptyFlow() }
        val delegate = IntentHandlerDelegate(defaultHandler)

        delegate.register(TestIntent.Increment::class.java, IntentHandler {
            Mvi.PartialChange<TestState, TestEvent> { it.updateState { copy(value = "inc") } }
                .asSingleFlow()
        })
        delegate.register(TestIntent.Decrement::class.java, IntentHandler {
            Mvi.PartialChange<TestState, TestEvent> { it.updateState { copy(value = "dec") } }
                .asSingleFlow()
        })

        val r1 = delegate.handle(TestIntent.Increment).toList()
        val r2 = delegate.handle(TestIntent.Decrement).toList()

        assertEquals("inc", r1[0].apply(Mvi.Snapshot(TestState())).state.value)
        assertEquals("dec", r2[0].apply(Mvi.Snapshot(TestState())).state.value)
    }

    @Test
    fun `unregister removes the handler and falls back to defaultHandler`() = runBlocking {
        val defaultHandler = IntentHandler<TestIntent, TestState, TestEvent> {
            Mvi.PartialChange<TestState, TestEvent> { it.updateState { copy(value = "default") } }
                .asSingleFlow()
        }
        val delegate = IntentHandlerDelegate(defaultHandler)
        val scope = IntentHandlerScope(delegate)
        scope.register(TestIntent.Increment::class.java, IntentHandler {
            Mvi.PartialChange<TestState, TestEvent> { it.updateState { copy(value = "registered") } }
                .asSingleFlow()
        })

        assertEquals(
            "registered",
            delegate.handle(TestIntent.Increment).toList().single().apply(Mvi.Snapshot(TestState())).state.value,
        )

        scope.unregister(TestIntent.Increment::class.java)

        assertEquals(
            "default",
            delegate.handle(TestIntent.Increment).toList().single().apply(Mvi.Snapshot(TestState())).state.value,
        )
    }

    @Test
    fun `unregister of an unknown intent type is a no-op`() = runBlocking {
        val delegate = IntentHandlerDelegate<TestIntent, TestState, TestEvent>(defaultHandler = null)
        val scope = IntentHandlerScope(delegate)
        scope.registerSingle<TestIntent.Increment> {
            Mvi.PartialChange { snapshot -> snapshot.updateState { copy(value = "registered") } }
        }

        // Never registered: removing it must neither throw nor affect other handlers.
        scope.unregister(TestIntent.Decrement::class.java)
        assertEquals(
            "registered",
            delegate.handle(TestIntent.Increment).toList().single().apply(Mvi.Snapshot(TestState())).state.value,
        )

        // The reified overload removes the same exact-class registration.
        scope.unregister<TestIntent.Increment>()
        assertTrue(delegate.handle(TestIntent.Increment).toList().isEmpty())
    }

    @Test
    fun `delegate retries collection failures through RetryPolicy`() = runBlocking {
        val attempts = AtomicInteger(0)
        val delegate = IntentHandlerDelegate<TestIntent, TestState, TestEvent>(
            defaultHandler = IntentHandler {
                flow {
                    if (attempts.getAndIncrement() == 0) throw IllegalStateException("transient")
                    emit(Mvi.PartialChange<TestState, TestEvent> { it.updateState { copy(value = "retried") } })
                }
            },
            retryPolicy = { _, attempt, _ -> attempt == 0L },
        )

        val changes = delegate.handle(TestIntent.Increment).toList()

        assertEquals(2, attempts.get())
        assertEquals("retried", changes.single().apply(Mvi.Snapshot(TestState())).state.value)
    }

    @Test
    fun `delegate never offers handler cancellation to RetryPolicy`() = runBlocking {
        val cancellation = CancellationException("handler cancelled")
        var retryCalls = 0
        val delegate = IntentHandlerDelegate<TestIntent, TestState, TestEvent>(
            defaultHandler = IntentHandler {
                flow { throw cancellation }
            },
            retryPolicy = { _, _, _ ->
                retryCalls++
                true
            },
        )

        val thrown = assertThrows(HandlerCancellationException::class.java) {
            runBlocking { delegate.handle(TestIntent.Increment).toList() }
        }

        assertSame(cancellation, thrown.cancellation)
        assertEquals(0, retryCalls)
    }

    @Test
    fun `delegate unwraps a cancellation carrying a real failure`() = runBlocking {
        val failure = IllegalStateException("real failure")
        val delegate = IntentHandlerDelegate<TestIntent, TestState, TestEvent>(
            defaultHandler = IntentHandler {
                flow { throw CancellationException("handler cancelled", failure) }
            },
            retryPolicy = { _, _, _ -> false },
        )

        val thrown = assertThrows(IllegalStateException::class.java) {
            runBlocking { delegate.handle(TestIntent.Increment).toList() }
        }

        assertSame(failure, thrown)
    }
}
