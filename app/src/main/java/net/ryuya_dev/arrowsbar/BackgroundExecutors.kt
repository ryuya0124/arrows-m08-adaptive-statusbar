package net.ryuya_dev.arrowsbar

import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** 処理を直列に実行し、待機が続いたスレッドを解放する。 */
internal object BackgroundExecutors {
    /** メインスレッドが新規投入を止めている間に、先行する直列処理の完了だけを待つ。 */
    fun awaitIdle(worker: ThreadPoolExecutor, timeoutMs: Long = 150): Boolean {
        if (worker.poolSize == 0 && worker.queue.isEmpty()) return true
        val reached = CountDownLatch(1)
        val marker = Runnable { reached.countDown() }
        return try {
            worker.execute(marker)
            reached.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        } catch (_: RejectedExecutionException) {
            false
        } finally {
            worker.remove(marker)
        }
    }

    fun serial(
        name: String,
        daemon: Boolean = false,
        idleMillis: Long = 30_000,
    ): ThreadPoolExecutor =
        ThreadPoolExecutor(
                1,
                1,
                idleMillis,
                TimeUnit.MILLISECONDS,
                LinkedBlockingQueue<Runnable>(),
                { task -> Thread(task, name).apply { isDaemon = daemon } },
            )
            .apply { allowCoreThreadTimeOut(true) }
}
