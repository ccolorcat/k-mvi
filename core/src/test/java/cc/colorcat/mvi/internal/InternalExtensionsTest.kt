package cc.colorcat.mvi.internal

import cc.colorcat.mvi.HybridStrategyConfig
import cc.colorcat.mvi.KMvi
import cc.colorcat.mvi.Logger
import cc.colorcat.mvi.Mvi
import cc.colorcat.mvi.TestLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flattenMerge
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestRule
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class InternalExtensionsTest {

    @Rule @JvmField val testLog: TestRule = TestLogger()

    private data class LogEntry(
        val priority: Int,
        val tag: String,
        val cause: Throwable?,
        val message: String,
    )

    private class RecordingLogger : Logger {
        private val outputLock = Any()
        val entries = CopyOnWriteArrayList<LogEntry>()

        override fun log(priority: Int, tag: String, cause: Throwable?, message: () -> String) {
            val renderedMessage = message()
            entries += LogEntry(priority, tag, cause, renderedMessage)
            synchronized(outputLock) {
                println("[MVI LOG][${priorityName(priority)}][$tag] $renderedMessage")
                cause?.printStackTrace(System.out)
            }
        }

        fun messages(priority: Int): List<String> =
            entries.filter { it.priority == priority }.map { it.message }

        private fun priorityName(priority: Int): String = when (priority) {
            Logger.VERBOSE -> "VERBOSE"
            Logger.DEBUG -> "DEBUG"
            Logger.INFO -> "INFO"
            Logger.WARN -> "WARN"
            Logger.ERROR -> "ERROR"
            Logger.ASSERT -> "ASSERT"
            else -> priority.toString()
        }
    }

    private lateinit var logs: RecordingLogger

    // --- Test intent types ---

    private interface TestIntent : Mvi.Intent {
        data object OnlyConcurrent : TestIntent, Mvi.Intent.Concurrent
        data class OnlySequential(val id: Int) : TestIntent, Mvi.Intent.Sequential
    }

    // Anonymous implementation for edge cases
    private val anonymousIntent = object : Mvi.Intent {}

    private data class TaggedIntent(val tag: String, val id: Int = 0) : Mvi.Intent

    @Before
    fun setUp() {
        logs = RecordingLogger()
        KMvi.configure { KMvi.Configuration(logger = logs) }
    }

    // --- diagnosticName ---

    @Test
    fun `diagnosticName for named intent`() {
        assertEquals(
            "cc.colorcat.mvi.internal.InternalExtensionsTest.TestIntent.OnlyConcurrent",
            TestIntent.OnlyConcurrent.diagnosticName,
        )
    }

    @Test
    fun `diagnosticName for data class intent`() {
        assertTrue(TestIntent.OnlySequential(42).diagnosticName.contains("OnlySequential"))
    }

    @Test
    fun `diagnosticName for anonymous intent`() {
        assertNotNull(anonymousIntent.diagnosticName)
        assertTrue(anonymousIntent.diagnosticName.isNotBlank())
    }

    @Test
    fun `diagnosticName does not contain sensitive data`() {
        // Should only contain class identity, not field values
        val name = TestIntent.OnlySequential(42).diagnosticName
        assertFalse(name.contains("42"))
    }

    @Test
    fun `buffered channel capacity honors valid default buffer override`() {
        assertEquals(128, resolveBufferedChannelCapacity("128"))
        assertEquals(
            Channel.UNLIMITED - 1,
            resolveBufferedChannelCapacity((Channel.UNLIMITED - 1).toString()),
        )
    }

    @Test
    fun `buffered channel capacity falls back for invalid default buffer override`() {
        assertEquals(64, resolveBufferedChannelCapacity(null))
        assertEquals(64, resolveBufferedChannelCapacity("not-a-number"))
        assertEquals(64, resolveBufferedChannelCapacity("-1"))
        assertEquals(64, resolveBufferedChannelCapacity("0"))
        assertEquals(64, resolveBufferedChannelCapacity(Channel.UNLIMITED.toString()))
    }

    @Test
    fun `recoverable group close causes are classified correctly`() {
        val noCause: Throwable? = null

        assertTrue(noCause.isRecoverableCloseCause())
        assertTrue(ClosedSendChannelException("closed").isRecoverableCloseCause())
        assertTrue(CancellationException("flow aborted").isRecoverableCloseCause())
        assertTrue(
            CancellationException(
                "channel cancelled",
                CancellationException("nested cancellation"),
            ).isRecoverableCloseCause(),
        )
        assertFalse(
            CancellationException(
                "consumer failed",
                IllegalStateException("handler failure"),
            ).isRecoverableCloseCause(),
        )
        assertFalse(IllegalStateException("unexpected failure").isRecoverableCloseCause())
    }

    @Test
    fun `sendWithReopen treats take early abort as recoverable`() = runBlocking {
        val group = GroupChannel<Int>("group", Channel.BUFFERED)
        val consumer = launch {
            group.channel.consumeAsFlow().take(1).toList()
        }

        group.channel.send(1)
        consumer.join()

        val replacement = GroupChannel<Int>("group", Channel.UNLIMITED)
        var staleCount = 0
        group.sendWithReopen(
            intent = 2,
            tag = "group",
            openReplacement = { replacement },
            onStale = { staleCount++ },
        )

        assertEquals(1, staleCount)
        assertEquals(2, replacement.channel.receive())
    }

    @Test
    fun `sendWithReopen retries once on normal group close`() = runBlocking {
        val tag = "group"
        val closedGroup = GroupChannel<String>(tag, Channel.BUFFERED).apply { close(null) }
        val replacement = GroupChannel<String>(tag, Channel.UNLIMITED)
        var staleCount = 0

        closedGroup.sendWithReopen(
            intent = "intent",
            openReplacement = { replacement },
            onStale = { staleCount++ },
            tag = tag,
        )

        assertEquals(1, staleCount)
        assertEquals("intent", replacement.channel.receive())
    }

    @Test
    fun `sendWithReopen fails when replacement also closes`() = runBlocking {
        val tag = "group"
        val closedGroup = GroupChannel<String>(tag, Channel.BUFFERED).apply { close(null) }
        val closedReplacement = GroupChannel<String>(tag, Channel.BUFFERED).apply { close(null) }
        var staleCount = 0

        val thrown = assertThrows(IllegalStateException::class.java) {
            runBlocking {
                closedGroup.sendWithReopen(
                    intent = "intent",
                    tag = tag,
                    openReplacement = { closedReplacement },
                    onStale = { staleCount++ },
                )
            }
        }

        assertEquals(1, staleCount)
        assertTrue(thrown.message.orEmpty().contains("completed before accepting intent"))
    }

    @Test
    fun `sendWithReopen propagates exceptional group close`() = runBlocking {
        val expected = IllegalStateException("handler failure")
        val group = GroupChannel<String>("group", Channel.BUFFERED)
        group.close(CancellationException("consumer failed", expected))
        var staleCount = 0

        val thrown = assertThrows(CancellationException::class.java) {
            runBlocking {
                group.sendWithReopen(
                    intent = "intent",
                    openReplacement = { error("must not reopen") },
                    onStale = { staleCount++ },
                    tag = "group",
                )
            }
        }

        assertEquals(0, staleCount)
        assertSame(expected, thrown.cause)
    }

    @Test
    fun `sendWithReopen retries when a suspended send races with channel cancellation`() = runBlocking {
        val group = GroupChannel<Int>("group", 1)
        group.channel.trySend(0).getOrThrow()
        val replacement = GroupChannel<Int>("group", Channel.UNLIMITED)
        var staleCount = 0

        val sending = async {
            group.sendWithReopen(
                intent = 1,
                openReplacement = { replacement },
                onStale = { staleCount++ },
                tag = "group",
            )
        }
        yield()
        group.channel.cancel()
        sending.await()

        assertEquals(1, staleCount)
        assertEquals(1, replacement.channel.receive())
    }

    @Test
    fun `cancelling a suspended send does not reopen or report stale`() = runBlocking {
        val group = GroupChannel<Int>("group", 1)
        group.channel.trySend(0).getOrThrow()
        val replacement = GroupChannel<Int>("group", Channel.UNLIMITED)
        var staleCount = 0

        val sending = async {
            group.sendWithReopen(
                intent = 1,
                tag = "group",
                openReplacement = { replacement },
                onStale = { staleCount++ },
            )
        }
        yield()
        sending.cancel(CancellationException("routing cancelled"))

        val thrown = runCatching { sending.await() }.exceptionOrNull()
        assertTrue(thrown is CancellationException)
        assertEquals("routing cancelled", thrown?.message)
        assertEquals(0, staleCount)
        assertTrue(replacement.channel.tryReceive().isFailure)
        assertTrue(logs.entries.none { it.priority == Logger.ERROR })
    }

    @Test
    fun `sendWithReopen does not resend after onBuffered throws`() = runBlocking {
        val throwingLogger = Logger { _, _, _, message ->
            if (message().contains("channel at")) {
                throw CancellationException("logger failed")
            }
        }
        KMvi.configure { KMvi.Configuration(logger = throwingLogger) }

        val group = GroupChannel<Int>("group", 1)
        group.channel.trySend(0).getOrThrow()
        val replacement = GroupChannel<Int>("group", Channel.UNLIMITED)
        var staleCount = 0

        val sending = async {
            runCatching {
                group.sendWithReopen(
                    intent = 1,
                    openReplacement = { replacement },
                    onStale = { staleCount++ },
                    tag = "group",
                )
            }
        }
        yield()
        group.channel.receive()

        val outcome = sending.await()
        assertTrue(outcome.exceptionOrNull() is CancellationException)
        assertEquals(0, staleCount)
        assertTrue(replacement.channel.tryReceive().isFailure)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `groupHandle reopens a group that closed before accepting the intent`() = runBlocking {
        val openedGroups = AtomicInteger()
        val handledIntents = AtomicInteger()

        val results = flow {
            emit(TaggedIntent("race", 1))
        }.groupHandle(
            config = HybridStrategyConfig(
                // RENDEZVOUS keeps the intent unbuffered, so a group that never consumes its
                // channel cannot swallow it silently: the router observes the close and reopens.
                groupChannelCapacity = Channel.RENDEZVOUS,
                groupCountWarningThreshold = Int.MAX_VALUE,
            ),
            tagSelector = { it.tag },
        ) {
            // The first group completes without consuming its channel, so it closes before the
            // router can hand the intent over; the router must reopen once and deliver exactly once.
            if (openedGroups.incrementAndGet() == 1) {
                emptyFlow<Int>()
            } else {
                map { intent ->
                    handledIntents.incrementAndGet()
                    intent.id
                }
            }
        }.flattenMerge(Int.MAX_VALUE).toList()

        assertEquals(listOf(1), results)
        assertEquals(2, openedGroups.get())
        assertEquals(1, handledIntents.get())
    }

    // --- groupHandle diagnostics ---

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `groupHandle warns only when active group count reaches doubled thresholds`() = runBlocking {
        val results = flow {
            emit(TaggedIntent("a"))
            emit(TaggedIntent("b"))
            emit(TaggedIntent("c"))
            emit(TaggedIntent("d"))
        }.groupHandle(
            config = HybridStrategyConfig(
                groupChannelCapacity = Channel.BUFFERED,
                groupCountWarningThreshold = 2,
            ),
            tagSelector = { it.tag },
        ) { tag ->
            map { "$tag:${it.tag}" }
        }.flattenMerge(Int.MAX_VALUE).toList()

        val warnings = logs.messages(Logger.WARN)
        assertEquals(listOf("a:a", "b:b", "c:c", "d:d"), results.sorted())
        assertEquals(2, warnings.size)
        assertTrue(warnings[0].contains("active groups reached 2"))
        assertTrue(warnings[0].contains("threshold=2"))
        assertTrue(
            warnings[0].contains("openedTag=tag(type=java.lang.String, hash=${Integer.toHexString("b".hashCode())})"),
        )
        assertTrue(warnings[1].contains("active groups reached 4"))
        assertTrue(warnings[1].contains("threshold=4"))
        assertTrue(
            warnings[1].contains("openedTag=tag(type=java.lang.String, hash=${Integer.toHexString("d".hashCode())})"),
        )
    }

    @Test
    fun `groupHandle removes completed groups from active count`() = runBlocking {
        val firstGroupCollected = CompletableDeferred<Unit>()
        val groupFlows = Channel<Flow<Int>>(Channel.UNLIMITED)

        val routing = launch {
            try {
                flow {
                    emit(TaggedIntent("first", 1))
                    firstGroupCollected.await()
                    emit(TaggedIntent("second", 2))
                }.groupHandle(
                    config = HybridStrategyConfig(
                        groupChannelCapacity = Channel.BUFFERED,
                        groupCountWarningThreshold = 2,
                    ),
                    tagSelector = { it.tag },
                ) {
                    map { it.id }.take(1)
                }.collect { groupFlows.send(it) }
            } finally {
                groupFlows.close()
            }
        }

        val results = mutableListOf<Int>()
        for (groupFlow in groupFlows) {
            results += groupFlow.toList()
            if (results.size == 1) firstGroupCollected.complete(Unit)
        }
        routing.join()

        assertEquals(listOf(1, 2), results)
        assertTrue(logs.messages(Logger.WARN).none { it.contains("active groups reached") })
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `groupHandle does not warn below group count threshold`() = runBlocking {
        flow {
            emit(TaggedIntent("a"))
            emit(TaggedIntent("b"))
            emit(TaggedIntent("c"))
        }.groupHandle(
            config = HybridStrategyConfig(
                groupChannelCapacity = Channel.BUFFERED,
                groupCountWarningThreshold = 4,
            ),
            tagSelector = { it.tag },
        ) {
            map { it.tag }
        }.flattenMerge(Int.MAX_VALUE).toList()

        assertTrue(logs.messages(Logger.WARN).isEmpty())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `groupHandle Int_MAX_VALUE threshold disables warnings`() = runBlocking {
        flow {
            repeat(128) { emit(TaggedIntent("tag-$it")) }
        }.groupHandle(
            config = HybridStrategyConfig(
                groupChannelCapacity = Channel.BUFFERED,
                groupCountWarningThreshold = Int.MAX_VALUE,
            ),
            tagSelector = { it.tag },
        ) {
            map { it.tag }
        }.flattenMerge(Int.MAX_VALUE).toList()

        assertTrue(logs.messages(Logger.WARN).isEmpty())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `groupHandle BUFFERED warns at 52 of default 64 capacity`() = runBlocking {
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val belowThresholdSubmitted = CompletableDeferred<Unit>()
        val submitThresholdIntent = CompletableDeferred<Unit>()

        val collection = async {
            flow {
                emit(TaggedIntent("buffered", 0))
                firstStarted.await()
                repeat(51) { emit(TaggedIntent("buffered", it + 1)) }
                belowThresholdSubmitted.complete(Unit)
                submitThresholdIntent.await()
                emit(TaggedIntent("buffered", 52))
            }.groupHandle(
                config = HybridStrategyConfig(
                    groupChannelCapacity = Channel.BUFFERED,
                    groupCountWarningThreshold = Int.MAX_VALUE,
                ),
                tagSelector = { it.tag },
            ) {
                map { intent ->
                    if (intent.id == 0) {
                        firstStarted.complete(Unit)
                        releaseFirst.await()
                    }
                    intent.id
                }
            }.flattenMerge(Int.MAX_VALUE).toList()
        }

        belowThresholdSubmitted.await()
        assertTrue(backlogWarnings().isEmpty())

        submitThresholdIntent.complete(Unit)
        withTimeout(5_000) {
            while (backlogWarnings().isEmpty()) yield()
        }

        val warning = backlogWarnings().single()
        assertTrue(warning.contains("channel at 52/64 (>=80%)"))
        assertTrue(warning.contains("groupChannelCapacity"))

        releaseFirst.complete(Unit)
        assertEquals((0..52).toList(), collection.await())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `groupHandle large bounded capacity does not overflow warning threshold`() = runBlocking {
        val results = flow {
            emit(TaggedIntent("large", 1))
        }.groupHandle(
            config = HybridStrategyConfig(
                groupChannelCapacity = 1_000_000_000,
                groupCountWarningThreshold = Int.MAX_VALUE,
            ),
            tagSelector = { it.tag },
        ) {
            map { it.id }
        }.flattenMerge(Int.MAX_VALUE).toList()

        assertEquals(listOf(1), results)
        assertTrue(monitoringWarnings().isEmpty())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `groupHandle backlog warning rearms after backlog drains`() = runBlocking {
        val firstGate = CompletableDeferred<Unit>()
        val secondGate = CompletableDeferred<Unit>()
        val startSecondBurst = CompletableDeferred<Unit>()
        val firstBurstDrained = CompletableDeferred<Unit>()
        val handled = AtomicInteger()

        val collection = async {
            flow {
                repeat(6) { emit(TaggedIntent("hot", it)) }
                startSecondBurst.await()
                repeat(6) { emit(TaggedIntent("hot", it + 6)) }
            }.groupHandle(
                config = HybridStrategyConfig(
                    groupChannelCapacity = 6,
                    groupCountWarningThreshold = Int.MAX_VALUE,
                ),
                tagSelector = { it.tag },
            ) {
                map { intent ->
                    val count = handled.incrementAndGet()
                    when (intent.id) {
                        0 -> firstGate.await()
                        6 -> secondGate.await()
                    }
                    if (count == 6) firstBurstDrained.complete(Unit)
                    intent.id
                }
            }.flattenMerge(Int.MAX_VALUE).toList()
        }

        withTimeout(5_000) {
            while (backlogWarnings().size < 1) yield()
        }
        firstGate.complete(Unit)
        firstBurstDrained.await()
        startSecondBurst.complete(Unit)
        withTimeout(5_000) {
            while (backlogWarnings().size < 2) yield()
        }
        secondGate.complete(Unit)

        val backlogWarnings = backlogWarnings()
        assertEquals((0 until 12).toList(), collection.await())
        assertEquals(2, backlogWarnings.size)
        assertTrue(backlogWarnings.all { it.contains("channel at 5/6 (>=80%)") })
        assertTrue(backlogWarnings.all { it.contains("tag(type=java.lang.String") })
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `groupHandle full warning rearms after backlog drains`() = runBlocking {
        val firstGate = CompletableDeferred<Unit>()
        val secondGate = CompletableDeferred<Unit>()
        val firstBurstDrained = CompletableDeferred<Unit>()
        val startSecondBurst = CompletableDeferred<Unit>()
        val handled = AtomicInteger()

        val collection = async {
            flow {
                repeat(3) { emit(TaggedIntent("hot", it)) }
                startSecondBurst.await()
                repeat(3) { emit(TaggedIntent("hot", it + 3)) }
            }.groupHandle(
                config = HybridStrategyConfig(
                    groupChannelCapacity = 1,
                    groupCountWarningThreshold = Int.MAX_VALUE,
                ),
                tagSelector = { it.tag },
            ) {
                map { intent ->
                    val count = handled.incrementAndGet()
                    when (intent.id) {
                        0 -> firstGate.await()
                        3 -> secondGate.await()
                    }
                    if (count == 3) firstBurstDrained.complete(Unit)
                    intent.id
                }
            }.flattenMerge(Int.MAX_VALUE).toList()
        }

        withTimeout(5_000) {
            while (fullWarnings().size < 1) yield()
        }
        firstGate.complete(Unit)
        firstBurstDrained.await()
        startSecondBurst.complete(Unit)
        withTimeout(5_000) {
            while (fullWarnings().size < 2) yield()
        }
        secondGate.complete(Unit)

        assertEquals((0..5).toList(), collection.await())
        assertEquals(2, fullWarnings().size)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `groupHandle warns and blocks unrelated groups when bounded group becomes full`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val coldHandled = CompletableDeferred<Unit>()

        val collection = async {
            flow {
                repeat(3) { emit(TaggedIntent("hot", it)) }
                emit(TaggedIntent("cold", 99))
            }.groupHandle(
                config = HybridStrategyConfig(
                    groupChannelCapacity = 1,
                    groupCountWarningThreshold = Int.MAX_VALUE,
                ),
                tagSelector = { it.tag },
            ) {
                map { intent ->
                    if (intent.id == 0) gate.await()
                    if (intent.tag == "cold") coldHandled.complete(Unit)
                    intent.id
                }
            }.flattenMerge(Int.MAX_VALUE).toList()
        }

        withTimeout(5_000) {
            while (logs.messages(Logger.WARN).none { it.contains("is FULL") }) yield()
        }
        assertFalse(coldHandled.isCompleted)
        gate.complete(Unit)

        val results = collection.await()
        assertEquals(listOf(0, 1, 2), results.filter { it != 99 })
        assertTrue(coldHandled.isCompleted)
        assertTrue(99 in results)
        val saturationWarnings = logs.messages(Logger.WARN).filter { it.contains("is FULL") }
        assertEquals(1, saturationWarnings.size)
        assertTrue(saturationWarnings.single().contains("capacity=1"))
        assertTrue(saturationWarnings.single().contains("ALL groups will be blocked"))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `groupHandle UNLIMITED does not emit percentage or full warnings`() = runBlocking {
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val allSubmitted = CompletableDeferred<Unit>()

        val collection = async {
            flow {
                emit(TaggedIntent("unlimited", 0))
                firstStarted.await()
                repeat(100) { emit(TaggedIntent("unlimited", it + 1)) }
                allSubmitted.complete(Unit)
            }.groupHandle(
                config = HybridStrategyConfig(
                    groupChannelCapacity = Channel.UNLIMITED,
                    groupCountWarningThreshold = Int.MAX_VALUE,
                ),
                tagSelector = { it.tag },
            ) {
                map { intent ->
                    if (intent.id == 0) {
                        firstStarted.complete(Unit)
                        releaseFirst.await()
                    }
                    intent.id
                }
            }.flattenMerge(Int.MAX_VALUE).toList()
        }

        allSubmitted.await()
        assertTrue(monitoringWarnings().isEmpty())
        releaseFirst.complete(Unit)
        assertEquals((0..100).toList(), collection.await())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `groupHandle RENDEZVOUS does not emit percentage or full warnings`() = runBlocking {
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val secondSendStarted = CompletableDeferred<Unit>()

        val collection = async {
            flow {
                emit(TaggedIntent("rendezvous", 0))
                firstStarted.await()
                secondSendStarted.complete(Unit)
                emit(TaggedIntent("rendezvous", 1))
            }.groupHandle(
                config = HybridStrategyConfig(
                    groupChannelCapacity = Channel.RENDEZVOUS,
                    groupCountWarningThreshold = Int.MAX_VALUE,
                ),
                tagSelector = { it.tag },
            ) {
                map { intent ->
                    if (intent.id == 0) {
                        firstStarted.complete(Unit)
                        releaseFirst.await()
                    }
                    intent.id
                }
            }.flattenMerge(Int.MAX_VALUE).toList()
        }

        secondSendStarted.await()
        yield()
        assertFalse(collection.isCompleted)
        assertTrue(monitoringWarnings().isEmpty())
        releaseFirst.complete(Unit)
        assertEquals(listOf(0, 1), collection.await())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `groupHandle CONFLATED keeps latest intent without capacity warnings`() = runBlocking {
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val allSubmitted = CompletableDeferred<Unit>()

        val collection = async {
            flow {
                emit(TaggedIntent("conflated", 0))
                firstStarted.await()
                repeat(100) { emit(TaggedIntent("conflated", it + 1)) }
                allSubmitted.complete(Unit)
            }.groupHandle(
                config = HybridStrategyConfig(
                    groupChannelCapacity = Channel.CONFLATED,
                    groupCountWarningThreshold = Int.MAX_VALUE,
                ),
                tagSelector = { it.tag },
            ) {
                map { intent ->
                    if (intent.id == 0) {
                        firstStarted.complete(Unit)
                        releaseFirst.await()
                    }
                    intent.id
                }
            }.flattenMerge(Int.MAX_VALUE).toList()
        }

        allSubmitted.await()
        assertTrue(monitoringWarnings().isEmpty())
        releaseFirst.complete(Unit)
        assertEquals(listOf(0, 100), collection.await())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `groupHandle preserves same-group order while different groups run concurrently`() = runBlocking {
        val slowStarted = CompletableDeferred<Unit>()
        val releaseSlow = CompletableDeferred<Unit>()
        val fastHandled = CompletableDeferred<Unit>()

        val collection = async {
            flow {
                emit(TaggedIntent("slow", 0))
                slowStarted.await()
                emit(TaggedIntent("fast", 100))
                emit(TaggedIntent("slow", 1))
            }.groupHandle(
                config = HybridStrategyConfig(
                    groupChannelCapacity = 4,
                    groupCountWarningThreshold = Int.MAX_VALUE,
                ),
                tagSelector = { it.tag },
            ) { tag ->
                map { intent ->
                    if (tag == "slow" && intent.id == 0) {
                        slowStarted.complete(Unit)
                        releaseSlow.await()
                    }
                    if (tag == "fast") fastHandled.complete(Unit)
                    "$tag:${intent.id}"
                }
            }.flattenMerge(Int.MAX_VALUE).toList()
        }

        withTimeout(5_000) { fastHandled.await() }
        assertFalse(releaseSlow.isCompleted)
        releaseSlow.complete(Unit)

        val results = collection.await()
        assertTrue(results.indexOf("fast:100") < results.indexOf("slow:0"))
        assertEquals(listOf("slow:0", "slow:1"), results.filter { it.startsWith("slow:") })
        assertTrue(monitoringWarnings().isEmpty())
    }

    @Test
    fun `groupHandle creates a new group after the previous handler completes`() = runBlocking {
        val firstGroupCollected = CompletableDeferred<Unit>()
        val groupFlows = Channel<Flow<Int>>(Channel.UNLIMITED)
        val openedGroups = AtomicInteger()

        val routing = launch {
            try {
                flow {
                    emit(TaggedIntent("same-tag", 1))
                    firstGroupCollected.await()
                    emit(TaggedIntent("same-tag", 2))
                }.groupHandle(
                    config = HybridStrategyConfig(
                        groupChannelCapacity = 2,
                        groupCountWarningThreshold = Int.MAX_VALUE,
                    ),
                    tagSelector = { it.tag },
                ) {
                    openedGroups.incrementAndGet()
                    map { it.id }.take(1)
                }.collect { groupFlows.send(it) }
            } finally {
                groupFlows.close()
            }
        }

        val results = mutableListOf<Int>()
        for (groupFlow in groupFlows) {
            results += groupFlow.toList()
            if (results.size == 1) firstGroupCollected.complete(Unit)
        }
        routing.join()

        assertEquals(listOf(1, 2), results)
        assertEquals(2, openedGroups.get())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `groupHandle logs complete upstream failure and propagates it`() {
        val expected = IllegalStateException("upstream exploded")

        val thrown = assertThrows(IllegalStateException::class.java) {
            runBlocking {
                flow {
                    emit(TaggedIntent("error", 1))
                    throw expected
                }.groupHandle(
                    config = HybridStrategyConfig(
                        groupChannelCapacity = 2,
                        groupCountWarningThreshold = Int.MAX_VALUE,
                    ),
                    tagSelector = { it.tag },
                ) {
                    map { it.id }
                }.flattenMerge(Int.MAX_VALUE).toList()
            }
        }

        assertEquals(expected::class, thrown::class)
        assertEquals(expected.message, thrown.message)
        val errors = logs.entries.filter { it.priority == Logger.ERROR }
        assertEquals(1, errors.size)
        assertEquals(TAG, errors.single().tag)
        assertSame(expected, errors.single().cause)
        assertEquals("groupHandle failed, upstream will be cancelled", errors.single().message)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `groupHandle propagates group handler failure`() {
        val expected = IllegalStateException("handler exploded")

        val thrown = assertThrows(IllegalStateException::class.java) {
            runBlocking {
                flow {
                    emit(TaggedIntent("handler-error", 1))
                }.groupHandle(
                    config = HybridStrategyConfig(
                        groupChannelCapacity = 1,
                        groupCountWarningThreshold = Int.MAX_VALUE,
                    ),
                    tagSelector = { it.tag },
                ) {
                    map { intent ->
                        if (intent.id == 1) throw expected
                        intent.id
                    }
                }.flattenMerge(Int.MAX_VALUE).toList()
            }
        }

        assertEquals(expected::class, thrown::class)
        assertEquals(expected.message, thrown.message)
        // kotlinx.coroutines may deliver a stack-trace-recovered copy whose cause is the original
        // exception, so identity is asserted through the cause chain instead of the thrown instance.
        assertTrue(generateSequence<Throwable>(thrown) { it.cause }.any { it === expected })
    }

    @Test
    fun `groupHandle logs and propagates Error`() {
        val expected = AssertionError("upstream error")

        val thrown = assertThrows(AssertionError::class.java) {
            runBlocking {
                flow {
                    emit(TaggedIntent("error", 1))
                }.groupHandle(
                    config = HybridStrategyConfig(
                        groupChannelCapacity = 1,
                        groupCountWarningThreshold = Int.MAX_VALUE,
                    ),
                    tagSelector = { throw expected },
                ) {
                    map { it.id }
                }.toList()
            }
        }

        assertSame(expected, thrown)
        val errors = logs.entries.filter { it.priority == Logger.ERROR }
        assertEquals(1, errors.size)
        assertSame(expected, errors.single().cause)
        assertEquals("groupHandle failed, upstream will be cancelled", errors.single().message)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `groupHandle cancellation does not log failure`() = runBlocking {
        val upstreamWaiting = CompletableDeferred<Unit>()

        val collection = launch {
            flow {
                emit(TaggedIntent("cancel", 1))
                upstreamWaiting.complete(Unit)
                awaitCancellation()
            }.groupHandle(
                config = HybridStrategyConfig(
                    groupChannelCapacity = 2,
                    groupCountWarningThreshold = Int.MAX_VALUE,
                ),
                tagSelector = { it.tag },
            ) {
                map { it.id }
            }.flattenMerge(Int.MAX_VALUE).toList()
        }

        upstreamWaiting.await()
        collection.cancelAndJoin()

        assertTrue(logs.entries.none { it.priority == Logger.ERROR })
        // Shutdown cancellation is not a dropped intent, so it must not be reported at WARN.
        assertTrue(logs.entries.none { it.priority == Logger.WARN })
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `groupHandle warns when a group handler is cancelled while routing is active`() = runBlocking {
        val collection = launch {
            flow {
                emit(TaggedIntent("cancel", 1))
                awaitCancellation() // keep routing active while the group is cancelled
            }.groupHandle(
                config = HybridStrategyConfig(
                    groupChannelCapacity = Channel.BUFFERED,
                    groupCountWarningThreshold = Int.MAX_VALUE,
                ),
                tagSelector = { it.tag },
            ) {
                map { intent: TaggedIntent ->
                    if (intent.id == 1) throw CancellationException("handler cancelled")
                    intent.id
                }
            }.flattenMerge(Int.MAX_VALUE).toList()
        }

        withTimeout(5_000) {
            while (logs.messages(Logger.WARN).none { it.contains("was cancelled and removed") }) yield()
        }
        collection.cancelAndJoin()

        val warnings = logs.messages(Logger.WARN)
        assertEquals(1, warnings.size)
        assertTrue(warnings.single().contains("dropped without retry"))
        assertTrue(warnings.single().contains("may be retried once"))
        assertTrue(logs.entries.none { it.priority == Logger.ERROR })
    }

    private fun backlogWarnings(): List<String> =
        logs.messages(Logger.WARN).filter { it.contains("HYBRID group") && it.contains(">=80%") }

    private fun fullWarnings(): List<String> =
        logs.messages(Logger.WARN).filter { it.contains("is FULL") }

    private fun monitoringWarnings(): List<String> =
        logs.messages(Logger.WARN).filter { it.contains(">=80%") || it.contains("is FULL") }
}
