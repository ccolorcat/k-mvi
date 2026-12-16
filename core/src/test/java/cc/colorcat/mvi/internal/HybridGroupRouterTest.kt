package cc.colorcat.mvi.internal

import cc.colorcat.mvi.HybridStrategyConfig
import cc.colorcat.mvi.KMvi
import cc.colorcat.mvi.Logger
import cc.colorcat.mvi.Mvi
import cc.colorcat.mvi.TestLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestRule
import java.util.concurrent.CopyOnWriteArrayList

class HybridGroupRouterTest {

    @Rule @JvmField val testLog: TestRule = TestLogger()

    private data class TestIntent(val tag: String, val id: Int = 0) : Mvi.Intent

    private class ErrorLogger : Logger {
        val errors = CopyOnWriteArrayList<Throwable?>()

        override fun log(priority: Int, tag: String, cause: Throwable?, message: () -> String) {
            if (priority == Logger.ERROR) errors += cause
        }
    }

    private lateinit var errorLogger: ErrorLogger

    @Before
    fun setUp() {
        errorLogger = ErrorLogger()
        KMvi.configure { KMvi.Configuration(logger = errorLogger) }
    }

    private fun router(
        handler: Flow<TestIntent>.(Any) -> Flow<Int> = { map { it.id } },
        capacity: Int = Channel.UNLIMITED,
    ): HybridGroupRouter<TestIntent, Int> {
        return HybridGroupRouter(
            config = HybridStrategyConfig(
                groupChannelCapacity = capacity,
                groupCountWarningThreshold = Int.MAX_VALUE,
            ),
            tagSelector = { it.tag },
            handler = handler,
        )
    }

    @Test
    fun `sendWithReopen treats take early abort as recoverable`() = runBlocking {
        val group = GroupChannel<TestIntent>("group", Channel.BUFFERED)
        val consumer = launch {
            group.channel.consumeAsFlow().take(1).toList()
        }

        group.channel.send(TestIntent("group", 1))
        consumer.join()

        val emitted = mutableListOf<Flow<Int>>()
        val router = router()
        with(router) {
            group.sendWithReopen(
                intent = TestIntent("group", 2),
                tag = "group",
                emit = { emitted += it },
            )
        }

        assertEquals(1, emitted.size)
        assertEquals(2, emitted.single().first())
    }

    @Test
    fun `sendWithReopen retries once on normal group close`() = runBlocking {
        val tag = "group"
        val closedGroup = GroupChannel<TestIntent>(tag, Channel.BUFFERED).apply { close(null) }
        val emitted = mutableListOf<Flow<Int>>()
        val router = router()

        with(router) {
            closedGroup.sendWithReopen(
                intent = TestIntent(tag, 1),
                tag = tag,
                emit = { emitted += it },
            )
        }

        assertEquals(1, emitted.size)
        assertEquals(1, emitted.single().first())
    }

    @Test
    fun `sendWithReopen fails when replacement also closes`() = runBlocking {
        val tag = "group"
        val closedGroup = GroupChannel<TestIntent>(tag, Channel.BUFFERED).apply { close(null) }
        val router = router(handler = { emptyFlow() })

        val thrown = assertThrows(IllegalStateException::class.java) {
            runBlocking {
                with(router) {
                    closedGroup.sendWithReopen(
                        intent = TestIntent(tag, 1),
                        tag = tag,
                        emit = { it.toList() },
                    )
                }
            }
        }

        assertTrue(thrown.message.orEmpty().contains("completed before accepting intent"))
    }

    @Test
    fun `sendWithReopen propagates exceptional group close`() = runBlocking {
        val expected = IllegalStateException("handler failure")
        val group = GroupChannel<TestIntent>("group", Channel.BUFFERED)
        group.close(expected)
        val emitted = mutableListOf<Flow<Int>>()
        val router = router()

        val thrown = assertThrows(IllegalStateException::class.java) {
            runBlocking {
                with(router) {
                    group.sendWithReopen(
                        intent = TestIntent("group", 1),
                        tag = "group",
                        emit = { emitted += it },
                    )
                }
            }
        }

        assertSame(expected, thrown)
        assertTrue(emitted.isEmpty())
    }

    @Test
    fun `sendWithReopen retries when a suspended send races with channel cancellation`() = runBlocking {
        val group = GroupChannel<TestIntent>("group", 1)
        group.channel.trySend(TestIntent("group", 0)).getOrThrow()
        val emitted = mutableListOf<Flow<Int>>()
        val router = router()

        val sending = async {
            with(router) {
                group.sendWithReopen(
                    intent = TestIntent("group", 1),
                    tag = "group",
                    emit = { emitted += it },
                )
            }
        }
        yield()
        group.channel.cancel()
        sending.await()

        assertEquals(1, emitted.size)
        assertEquals(1, emitted.single().first())
    }

    @Test
    fun `cancelling a suspended send does not reopen`() = runBlocking {
        val group = GroupChannel<TestIntent>("group", 1)
        group.channel.trySend(TestIntent("group", 0)).getOrThrow()
        val emitted = mutableListOf<Flow<Int>>()
        val router = router()

        val sending = async {
            with(router) {
                group.sendWithReopen(
                    intent = TestIntent("group", 1),
                    tag = "group",
                    emit = { emitted += it },
                )
            }
        }
        yield()
        sending.cancel(CancellationException("routing cancelled"))

        val thrown = runCatching { sending.await() }.exceptionOrNull()
        assertTrue(thrown is CancellationException)
        assertEquals("routing cancelled", thrown?.message)
        assertTrue(emitted.isEmpty())
        assertTrue(errorLogger.errors.isEmpty())
    }

    @Test
    fun `sendWithReopen does not resend after onBuffered throws`() = runBlocking {
        val throwingLogger = Logger { _, _, _, message ->
            if (message().contains("channel at")) {
                throw CancellationException("logger failed")
            }
        }
        KMvi.configure { KMvi.Configuration(logger = throwingLogger) }

        val group = GroupChannel<TestIntent>("group", 1)
        group.channel.trySend(TestIntent("group", 0)).getOrThrow()
        val emitted = mutableListOf<Flow<Int>>()
        val router = router()

        val sending = async {
            runCatching {
                with(router) {
                    group.sendWithReopen(
                        intent = TestIntent("group", 1),
                        tag = "group",
                        emit = { emitted += it },
                    )
                }
            }
        }
        yield()
        group.channel.receive()

        val outcome = sending.await()
        assertTrue(outcome.exceptionOrNull() is CancellationException)
        assertTrue(emitted.isEmpty())
    }
}
