package net.ryuya_dev.arrowsbar

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** 処理を直列に実行し、待機が続いたスレッドを解放する。 */
internal object BackgroundExecutors {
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
