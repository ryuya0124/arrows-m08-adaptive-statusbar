package net.ryuya_dev.arrowsbar

import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class RuntimeHealthGuardTest {
    private val normal = HealthSample(
        availableKiB = 1024 * 1024, descriptors = 300, descriptorLimit = 1000, heapRatio = .4,
    )

    private fun stopped(sample: HealthSample) = HealthPolicy().apply { observe(sample, 0) }.stopped

    @Test fun memoryThresholdsAndMissingSwap() {
        assertFalse(stopped(HealthSample()))
        assertFalse(stopped(normal.copy(availableKiB = 256 * 1024)))
        assertTrue(stopped(normal.copy(availableKiB = 256 * 1024 - 1)))
        assertTrue(stopped(normal.copy(lowMemory = true)))
        assertFalse(stopped(normal.copy(swapFreeRatio = .01)))
        val low = normal.copy(availableKiB = 400 * 1024)
        assertFalse(stopped(low.copy(swapFreeRatio = .15)))
        assertTrue(stopped(low.copy(swapFreeRatio = .149)))
        val policy = HealthPolicy()
        policy.observe(low, 0)
        assertTrue(policy.pressure)
        assertEquals(2L, policy.delaySeconds)
        policy.observe(normal, 2000)
        assertFalse(policy.pressure)
        assertEquals(10L, policy.delaySeconds)
    }

    @Test fun descriptorSurgeRequiresBothConditions() {
        fun surge(start: Int, end: Int): Boolean {
            val policy = HealthPolicy()
            policy.observe(normal.copy(descriptors = start), 0)
            policy.observe(normal.copy(descriptors = end), 10_000)
            return policy.stopped
        }
        assertFalse(surge(300, 600))
        assertFalse(surge(346, 601))
        assertTrue(surge(345, 601))
        assertFalse(stopped(normal.copy(descriptors = 800)))
        assertTrue(stopped(normal.copy(descriptors = 801)))
        assertFalse(stopped(normal.copy(descriptors = 801, descriptorLimit = null)))
        assertTrue(stopped(HealthSample(exhausted = true)))
        assertEquals(32768L, descriptorLimit("Max open files            32768   32768   files"))
        assertNull(descriptorLimit("Max open files    unlimited    unlimited    files"))
        assertTrue(isDescriptorExhaustion(IOException(IOException("open failed: EMFILE"))))
        assertTrue(isDescriptorExhaustion(IOException("Too many open files")))
        assertFalse(isDescriptorExhaustion(IOException("Permission denied")))
    }

    @Test fun heapRequiresThreeConsecutiveHighSamples() {
        val policy = HealthPolicy()
        val high = normal.copy(heapRatio = .921)
        policy.observe(high, 0)
        policy.observe(high, 2000)
        policy.observe(normal.copy(heapRatio = .92), 4000)
        policy.observe(high, 6000)
        policy.observe(high, 8000)
        assertFalse(policy.stopped)
        policy.observe(high, 10_000)
        assertTrue(policy.stopped)
    }

    @Test fun missingOrUnhealthySamplesRestartRecoveryWindow() {
        val policy = HealthPolicy()
        policy.observe(normal.copy(lowMemory = true), 0)
        policy.observe(normal, 2000)
        policy.observe(normal.copy(descriptors = null), 30_000)
        policy.observe(normal, 32_000)
        policy.observe(normal.copy(availableKiB = 1024 * 1024 - 1), 62_000)
        policy.observe(normal, 64_000)
        policy.observe(normal, 93_999)
        assertTrue(policy.stopped)
        policy.observe(normal, 94_000)
        assertFalse(policy.stopped)
        assertEquals(10L, policy.delaySeconds)
    }
}
