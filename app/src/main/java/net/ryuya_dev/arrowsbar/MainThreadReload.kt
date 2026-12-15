package net.ryuya_dev.arrowsbar

import android.os.Handler
import android.os.Looper
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** メインスレッドで停止処理を開始できない場合は更新を見送る。 */
internal object MainThreadReload {
    fun run(main: Handler, retire: () -> Boolean): Boolean {
        if (Looper.myLooper() === main.looper) return retire()
        return await(main::post, 1500, retire)
    }

    internal fun await(post: (Runnable) -> Boolean, timeoutMs: Long, retire: () -> Boolean): Boolean {
        val state = AtomicInteger(WAITING)
        val complete = CountDownLatch(1)
        var result = false
        var failure: Throwable? = null
        if (!post(Runnable {
                if (!state.compareAndSet(WAITING, RUNNING)) return@Runnable
                try {
                    result = retire()
                } catch (error: Throwable) {
                    failure = error
                } finally {
                    complete.countDown()
                }
            })) return false
        try {
            if (!complete.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                // 開始済みなら停止処理だけを完了させ、次世代への引き継ぎは許可しない。
                state.compareAndSet(WAITING, CANCELLED)
                return false
            }
        } catch (_: InterruptedException) {
            state.compareAndSet(WAITING, CANCELLED)
            Thread.currentThread().interrupt()
            return false
        }
        failure?.let { throw it }
        return result
    }

    private const val WAITING = 0
    private const val RUNNING = 1
    private const val CANCELLED = 2
}
