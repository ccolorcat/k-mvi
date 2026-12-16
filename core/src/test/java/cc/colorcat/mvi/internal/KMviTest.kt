package cc.colorcat.mvi.internal

import cc.colorcat.mvi.FatalErrorHandler
import cc.colorcat.mvi.HandleStrategy
import cc.colorcat.mvi.GroupTagSelector
import cc.colorcat.mvi.HybridStrategyConfig
import cc.colorcat.mvi.ContractConfig
import cc.colorcat.mvi.IntentQueueConfig
import cc.colorcat.mvi.KMvi
import cc.colorcat.mvi.Logger
import cc.colorcat.mvi.Mvi
import cc.colorcat.mvi.TestLogger
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestRule

class KMviTest {
    private sealed interface TestIntent : Mvi.Intent {
        data object LoadUser : TestIntent
        data object LoadPost : TestIntent
    }


    @Rule @JvmField val testLog: TestRule = TestLogger()

    @Before
    fun setUp() {
        // Full reset to defaults each test; logger replaced with a no-op to avoid Android Log.
        // Ignoring the receiver (the previous Configuration) is intentional — we want a clean slate
        // so capacity / strategy / retry changes from earlier tests cannot leak into later ones.
        KMvi.configure { KMvi.Configuration(logger = Logger { _, _, _, _ -> }) }
    }

    @Test
    fun `default configuration is accessible`() {
        val config = KMvi.Configuration(logger = Logger { _, _, _, _ -> })

        assertEquals(IntentQueueConfig.DEFAULT_CAPACITY, config.contractConfig.intentQueue.capacity)
        assertEquals(BufferOverflow.SUSPEND, config.contractConfig.intentQueue.onBufferOverflow)
        assertEquals(ContractConfig.DEFAULT_SNAPSHOT_BUFFER_CAPACITY, config.contractConfig.snapshotBufferCapacity)
        assertEquals(ContractConfig.DEFAULT_EVENT_BUFFER_CAPACITY, config.contractConfig.eventBufferCapacity)
        assertEquals(64, config.contractConfig.snapshotBufferCapacity)
        assertEquals(16, config.contractConfig.eventBufferCapacity)
        assertEquals(
            HybridStrategyConfig.DEFAULT_GROUP_COUNT_WARNING_THRESHOLD,
            config.hybridStrategyConfig.groupCountWarningThreshold,
        )
        assertEquals(256, HybridStrategyConfig.DEFAULT_GROUP_COUNT_WARNING_THRESHOLD)
        assertSame(FatalErrorHandler.Rethrow, config.errorHandler)
    }

    @Test
    fun `configure with custom values`() {
        val logs = mutableListOf<Triple<Int, String, String>>()
        val customLogger = Logger { priority, tag, _, message ->
            logs += Triple(priority, tag, message())
        }
        val customFatalErrorHandler = FatalErrorHandler { throw it }

        KMvi.configure {
            copy(
                handleStrategy = HandleStrategy.SEQUENTIAL,
                errorHandler = customFatalErrorHandler,
                logger = customLogger,
            )
        }

        assertEquals(HandleStrategy.SEQUENTIAL, KMvi.handleStrategy)
        assertSame(customFatalErrorHandler, KMvi.errorHandler)
        assertSame(customLogger, KMvi.logger)
        val configureLog = logs.single()
        assertEquals(Logger.DEBUG, configureLog.first)
        assertEquals(TAG, configureLog.second)
        assertTrue(configureLog.third.contains("handleStrategy=SEQUENTIAL"))
    }

    @Test
    fun `configure allows zero intent queue capacity`() {
        KMvi.configure {
            copy(
                contractConfig = ContractConfig(intentQueue = IntentQueueConfig(capacity = 0)),
                logger = Logger { _, _, _, _ -> },
            )
        }
    }

    @Test
    fun `configure allows CONFLATED intent queue capacity`() {
        KMvi.configure {
            copy(
                contractConfig = ContractConfig(intentQueue = IntentQueueConfig(capacity = Channel.CONFLATED)),
                logger = Logger { _, _, _, _ -> },
            )
        }
    }

    @Test
    fun `configure rejects invalid negative intent queue capacity`() {
        assertThrows(IllegalArgumentException::class.java) {
            KMvi.configure {
                copy(
                    contractConfig = ContractConfig(intentQueue = IntentQueueConfig(capacity = -3)),
                    logger = Logger { _, _, _, _ -> },
                )
            }
        }
    }

    @Test
    fun `configure allows UNLIMITED intent queue capacity`() {
        KMvi.configure {
            copy(
                contractConfig = ContractConfig(intentQueue = IntentQueueConfig(capacity = Channel.UNLIMITED)),
                logger = Logger { _, _, _, _ -> },
            )
        }
    }

    @Test
    fun `configure allows positive intent queue capacity`() {
        KMvi.configure {
            copy(
                contractConfig = ContractConfig(intentQueue = IntentQueueConfig(capacity = 128)),
                logger = Logger { _, _, _, _ -> },
            )
        }
    }

    @Test
    fun `configure rejects CONFLATED intent queue with drop overflow`() {
        assertThrows(IllegalArgumentException::class.java) {
            KMvi.configure {
                copy(
                    contractConfig = ContractConfig(intentQueue = IntentQueueConfig(
                        capacity = Channel.CONFLATED,
                        onBufferOverflow = BufferOverflow.DROP_OLDEST,
                    )),
                    logger = Logger { _, _, _, _ -> },
                )
            }
        }
    }

    @Test
    fun `configure allows Channel_BUFFERED hybrid groupChannelCapacity`() {
        KMvi.configure {
            copy(
                logger = Logger { _, _, _, _ -> },
                hybridStrategyConfig = HybridStrategyConfig(groupChannelCapacity = Channel.BUFFERED),
            )
        }
    }

    @Test
    fun `configure allows positive hybrid groupChannelCapacity`() {
        KMvi.configure {
            copy(
                logger = Logger { _, _, _, _ -> },
                hybridStrategyConfig = HybridStrategyConfig(groupChannelCapacity = 32),
            )
        }
    }

    @Test
    fun `configure allows positive hybrid groupCountWarningThreshold`() {
        KMvi.configure {
            copy(
                logger = Logger { _, _, _, _ -> },
                hybridStrategyConfig = HybridStrategyConfig(groupCountWarningThreshold = 32),
            )
        }
    }

    @Test
    fun `configure allows Int_MAX_VALUE hybrid groupCountWarningThreshold`() {
        KMvi.configure {
            copy(
                logger = Logger { _, _, _, _ -> },
                hybridStrategyConfig = HybridStrategyConfig(groupCountWarningThreshold = Int.MAX_VALUE),
            )
        }
    }

    @Test
    fun `configure rejects zero hybrid groupCountWarningThreshold`() {
        assertThrows(IllegalArgumentException::class.java) {
            KMvi.configure {
                copy(
                    logger = Logger { _, _, _, _ -> },
                    hybridStrategyConfig = HybridStrategyConfig(groupCountWarningThreshold = 0),
                )
            }
        }
    }

    @Test
    fun `configure rejects negative hybrid groupCountWarningThreshold`() {
        assertThrows(IllegalArgumentException::class.java) {
            KMvi.configure {
                copy(
                    logger = Logger { _, _, _, _ -> },
                    hybridStrategyConfig = HybridStrategyConfig(groupCountWarningThreshold = -1),
                )
            }
        }
    }

    @Test
    fun `configure allows CONFLATED hybrid groupChannelCapacity`() {
        KMvi.configure {
            copy(
                logger = Logger { _, _, _, _ -> },
                hybridStrategyConfig = HybridStrategyConfig(groupChannelCapacity = Channel.CONFLATED),
            )
        }
    }

    @Test
    fun `configure rejects invalid negative hybrid groupChannelCapacity`() {
        assertThrows(IllegalArgumentException::class.java) {
            KMvi.configure {
                copy(
                    logger = Logger { _, _, _, _ -> },
                    hybridStrategyConfig = HybridStrategyConfig(groupChannelCapacity = -3),
                )
            }
        }
    }

    @Test
    fun `configuration accepts custom hybridStrategyConfig`() {
        val hybridStrategyConfig = HybridStrategyConfig(
            groupChannelCapacity = 32,
            groupCountWarningThreshold = 128,
        )

        KMvi.configure {
            copy(
                logger = Logger { _, _, _, _ -> },
                hybridStrategyConfig = hybridStrategyConfig,
            )
        }

        assertEquals(32, KMvi.hybridStrategyConfig.groupChannelCapacity)
        assertEquals(128, KMvi.hybridStrategyConfig.groupCountWarningThreshold)
    }

    @Test
    fun `HybridStrategyConfig rejects zero groupCountWarningThreshold`() {
        assertThrows(IllegalArgumentException::class.java) {
            HybridStrategyConfig(groupCountWarningThreshold = 0)
        }
    }

    @Test
    fun `HybridStrategyConfig rejects negative groupCountWarningThreshold`() {
        assertThrows(IllegalArgumentException::class.java) {
            HybridStrategyConfig(groupCountWarningThreshold = -1)
        }
    }

    @Test
    fun `GroupTagSelector creates typed selector`() {
        val selector = GroupTagSelector<TestIntent> { intent ->
            when (intent) {
                TestIntent.LoadUser -> "user"
                TestIntent.LoadPost -> "post"
            }
        }

        assertEquals("user", selector.selectTag(TestIntent.LoadUser))
        assertEquals("post", selector.selectTag(TestIntent.LoadPost))
    }

    @Test
    fun `GroupTagSelector byClass uses runtime class`() {
        val selector = GroupTagSelector.byClass<TestIntent>()

        assertSame(TestIntent.LoadUser.javaClass, selector.selectTag(TestIntent.LoadUser))
    }

    @Test
    fun `configure can be called multiple times`() {
        val firstLogger = Logger { _, _, _, _ -> }
        val secondLogger = Logger { _, _, _, _ -> }
        KMvi.configure {
            copy(
                handleStrategy = HandleStrategy.CONCURRENT,
                logger = firstLogger,
            )
        }
        KMvi.configure {
            copy(
                handleStrategy = HandleStrategy.SEQUENTIAL,
                logger = secondLogger,
            )
        }

        assertEquals(HandleStrategy.SEQUENTIAL, KMvi.handleStrategy)
        assertSame(secondLogger, KMvi.logger)
    }

    @Test
    fun `retryPolicy default does not retry`() {
        // Default is no automatic retry: a retry re-collects the whole handler Flow and can replay
        // side effects, so retry is opt-in per app via a custom RetryPolicy. See RetryPolicy KDoc.
        val policy = KMvi.retryPolicy

        assertFalse(
            "IOException must not retry by default",
            policy.shouldRetry(TestIntent.LoadUser, 0, IOException("network")),
        )
        assertFalse(
            "RuntimeException must not retry",
            policy.shouldRetry(TestIntent.LoadUser, 0, RuntimeException("bug")),
        )
        assertFalse("Error must not retry", policy.shouldRetry(TestIntent.LoadUser, 1, Error("fatal")))
    }
}
