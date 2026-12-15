package net.ryuya_dev.arrowsbar.startup

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** 登録中の解除も含め、初回ロック解除を一度だけ通知する。 */
internal class UnlockStartup(
    private val isUnlocked: () -> Boolean,
    private val subscribe: (() -> Unit) -> (() -> Unit),
) {
    fun run(ready: () -> Unit) {
        if (isUnlocked()) {
            ready()
            return
        }
        val completed = AtomicBoolean()
        val disposed = AtomicBoolean()
        val unsubscribe = AtomicReference<(() -> Unit)?>(null)
        fun dispose() {
            val action = unsubscribe.get() ?: return
            if (disposed.compareAndSet(false, true)) action()
        }
        fun check() {
            if (isUnlocked() && completed.compareAndSet(false, true)) {
                dispose()
                ready()
            }
        }
        unsubscribe.set(subscribe(::check))
        // 解除確認とリスナー登録の間の取りこぼしを防ぐ。
        if (completed.get()) dispose() else check()
    }
}
