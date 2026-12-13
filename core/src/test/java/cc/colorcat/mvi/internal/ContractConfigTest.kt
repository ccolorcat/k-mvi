package cc.colorcat.mvi.internal

import cc.colorcat.mvi.ContractConfig
import cc.colorcat.mvi.IntentQueueConfig
import cc.colorcat.mvi.TestLogger
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestRule

class ContractConfigTest {

    @Rule @JvmField val testLog: TestRule = TestLogger()

    @Test
    fun `defaults use expected queue and buffer capacities`() {
        val config = ContractConfig()

        assertEquals(IntentQueueConfig.DEFAULT_CAPACITY, config.intentQueue.capacity)
        assertEquals(BufferOverflow.SUSPEND, config.intentQueue.onBufferOverflow)
        assertEquals(64, config.snapshotBufferCapacity)
        assertEquals(16, config.eventBufferCapacity)
    }

    @Test
    fun `custom values are preserved`() {
        val config = ContractConfig(
            intentQueue = IntentQueueConfig(
                capacity = Channel.CONFLATED,
                onBufferOverflow = BufferOverflow.SUSPEND,
            ),
            snapshotBufferCapacity = 32,
            eventBufferCapacity = 8,
        )

        assertEquals(Channel.CONFLATED, config.intentQueue.capacity)
        assertEquals(32, config.snapshotBufferCapacity)
        assertEquals(8, config.eventBufferCapacity)
    }

    @Test
    fun `snapshot buffer capacity must be positive`() {
        assertThrows(IllegalArgumentException::class.java) {
            ContractConfig(snapshotBufferCapacity = 0)
        }
    }

    @Test
    fun `event buffer capacity must be positive`() {
        assertThrows(IllegalArgumentException::class.java) {
            ContractConfig(eventBufferCapacity = 0)
        }
    }
}
