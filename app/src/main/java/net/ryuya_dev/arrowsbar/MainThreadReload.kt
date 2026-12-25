package net.ryuya_dev.arrowsbar

import android.os.Handler
import android.os.Looper
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** 事前確認中だけキャンセルを許可し、開始済みの処理は呼び出し元へ結果を返すまで待つ。 */
internal object MainThreadReload {
    fun run(main: Handler, prepare: () -> Boolean = { true }, retire: () -> Boolean): Boolean {
        if (Looper.myLooper() === main.looper) return prepare() && retire()
        return await(main::post, 1500, prepare, retire)
    }

    internal fun await(
        post: (Runnable) -> Boolean,
        timeoutMs: Long,
        prepare: () -> Boolean = { true },
        retire: () -> Boolean,
    ): Boolean {
        val state = AtomicInteger(WAITING)
        val complete = CountDownLatch(1)
        var result = false
        var failure: Throwable? = null
        if (!post(Runnable {
                try {
                    if (state.get() == WAITING && prepare() && state.compareAndSet(WAITING, RUNNING)) {
                        result = retire()
                    }
                } catch (error: Throwable) {
                    failure = error
                } finally {
                    complete.countDown()
                }
            })) return false
        var interrupted = false
        try {
            val done = try {
                complete.await(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                interrupted = true
                false
            }
            if (!done) {
                if (state.compareAndSet(WAITING, CANCELLED)) return false
                interrupted = BackgroundExecutors.waitUntil { complete.await(); true } || interrupted
            }
            failure?.let { throw it }
            return result
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    private const val WAITING = 0
    private const val RUNNING = 1
    private const val CANCELLED = 2
}
