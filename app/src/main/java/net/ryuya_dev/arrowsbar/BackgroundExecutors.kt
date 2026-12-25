package net.ryuya_dev.arrowsbar

import dev.ryuya.xposedkit.AutoDeoptSession
import java.util.concurrent.ExecutorService
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** 処理を直列に実行し、待機が続いたスレッドを解放する。 */
internal object BackgroundExecutors {
    val host = HostWorkers()

    fun hostSerial(name: String, idleMillis: Long = 30_000) = host.track(serial(name, idleMillis = idleMillis))

    /** 新規受付を止めた所有者が呼ぶ。処理中のタスクの後に必ず解放処理を実行する。 */
    fun shutdownAfter(worker: ThreadPoolExecutor, cleanup: Runnable) {
        worker.queue.clear()
        try {
            worker.execute(cleanup)
        } finally {
            worker.shutdown()
        }
    }

    internal fun waitUntil(done: () -> Boolean): Boolean {
        var interrupted = false
        while (true) {
            if (Thread.interrupted()) interrupted = true
            try {
                if (done()) return interrupted
            } catch (_: InterruptedException) {
                interrupted = true
            }
        }
    }

    /** 先行する直列処理が完了するまで、更新要求元でのみ待つ。 */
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

/** ホストの世代ごとに作成し、通常の画面切断とホットリロードの両方で終了を追跡する。 */
internal class HostWorkers {
    private val workers = mutableSetOf<ExecutorService>()
    private val retiring = mutableSetOf<AutoDeoptSession>()
    private var sealed = false

    @Synchronized
    fun <T : ExecutorService> track(worker: T): T {
        workers.removeAll { it.isTerminated }
        if (sealed) worker.shutdown() else workers.add(worker)
        return worker
    }

    @Synchronized
    fun retire(session: AutoDeoptSession?) {
        session ?: return
        session.requestRetire()
        retiring.removeAll { !it.isWorkerRunning }
        if (session.isWorkerRunning) retiring.add(session)
    }

    /** メインスレッドで解除タスクを投入し終えてから、新規受付を一括で閉じる。 */
    @Synchronized
    fun shutdownForReload() {
        sealed = true
        workers.forEach { it.shutdown() }
    }

    /** 更新要求を受けたワーカーだけで待つ。停止開始後の割り込みは完了後に復元する。 */
    fun awaitShutdown() {
        val (pools, sessions) = synchronized(this) {
            check(sealed)
            workers.toList() to retiring.toList()
        }
        val interrupted = BackgroundExecutors.waitUntil {
            pools.all { it.isTerminated || it.awaitTermination(1, TimeUnit.SECONDS) } &&
                sessions.all { it.awaitRetire(1_000) }
        }
        synchronized(this) {
            workers.clear()
            retiring.clear()
        }
        if (interrupted) Thread.currentThread().interrupt()
    }
}
