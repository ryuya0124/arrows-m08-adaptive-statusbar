package net.ryuya_dev.arrowsbar

import kotlin.concurrent.thread
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class BackgroundExecutorsTest {
    @Test
    fun queuedWorkStaysSerialAndWorkerReturnsAfterIdle() {
        val worker = BackgroundExecutors.serial("IdleWorkerTest", idleMillis = 20)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val complete = CountDownLatch(21)
        val order = Collections.synchronizedList(mutableListOf<Int>())
        try {
            worker.execute {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                order.add(0)
                complete.countDown()
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            for (i in 1..20) worker.execute {
                order.add(i)
                complete.countDown()
            }
            assertEquals(20, worker.queue.size)
            release.countDown()
            assertTrue(complete.await(5, TimeUnit.SECONDS))
            assertEquals((0..20).toList(), order.toList())
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (worker.poolSize != 0 && System.nanoTime() < deadline) Thread.sleep(5)
            assertEquals(0, worker.poolSize)
            val restarted = worker.submit<Boolean> { true }
            assertTrue(restarted.get(5, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            worker.shutdownNow()
        }
    }

    @Test
    fun reloadWaitsForCleanupIncludingAnAlreadyDetachedRoot() {
        val host = HostWorkers()
        val release = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val completed = CountDownLatch(1)
        val cleanup = CountDownLatch(3)
        val workers = listOf("oldRoot", "vector", "dex").map { host.track(BackgroundExecutors.serial(it)) }
        workers.first().execute {
            entered.countDown()
            release.await(3, TimeUnit.SECONDS)
        }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        var obsolete = false
        workers.first().execute { obsolete = true }
        BackgroundExecutors.shutdownAfter(workers.first()) { cleanup.countDown() }
        workers.drop(1).forEach { it.execute { cleanup.countDown() } }
        host.shutdownForReload()
        assertTrue(workers.all { it.isShutdown })
        assertTrue(host.track(BackgroundExecutors.serial("late")).isShutdown)
        var interrupted = false
        val waiter = thread {
            host.awaitShutdown()
            interrupted = Thread.currentThread().isInterrupted
            completed.countDown()
        }
        try {
            waiter.interrupt()
            assertFalse(completed.await(50, TimeUnit.MILLISECONDS))
        } finally {
            release.countDown()
            waiter.join(3000)
        }
        assertFalse(waiter.isAlive)
        assertTrue(interrupted)
        assertTrue(workers.all { it.isTerminated })
        assertEquals(0L, cleanup.count)
        assertFalse(obsolete)
    }

    @Test
    fun reloadWaitsForQueuedWorkButDoesNotLeaveTimeoutMarkers() {
        val worker = BackgroundExecutors.serial("ReloadWorkerTest")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var completed = false
        try {
            assertTrue(BackgroundExecutors.awaitIdle(worker))
            assertEquals(0, worker.poolSize)
            worker.execute {
                entered.countDown()
                release.await(2, TimeUnit.SECONDS)
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertFalse(BackgroundExecutors.awaitIdle(worker, 5))
            assertTrue(worker.queue.isEmpty())
            worker.execute { completed = true }
            release.countDown()
            assertTrue(BackgroundExecutors.awaitIdle(worker, 2000))
            assertTrue(completed)
        } finally {
            release.countDown()
            worker.shutdownNow()
        }
    }
}
