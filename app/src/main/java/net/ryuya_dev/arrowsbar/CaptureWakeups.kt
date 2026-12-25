package net.ryuya_dev.arrowsbar

/** 消灯中はタイマーを停止し、点灯中のロック再確認とキャプチャを独立して予約する。 */
internal class CaptureWakeups(
    private val post: (Runnable, Long) -> Unit,
    private val remove: (Runnable) -> Unit,
    private val recheck: () -> Unit = {},
    private val run: () -> Unit,
) {
    var paused: CapturePause? = null
        private set
    private var closed = false
    private var waitingForWorker = false
    private val callback = Runnable { if (!closed) run() }

    private var retryPending = false
    private val retry = Runnable {
        retryPending = false
        if (!closed) recheck()
    }

    // レイアウトや配色の変更が続いても、再確認の期限を先送りしない。
    fun watchDisplay(needed: Boolean) {
        if (closed || retryPending == needed) return
        retryPending = needed
        if (needed) post(retry, 1_000L) else remove(retry)
    }

    fun request() {
        paused = null
        schedule(0)
    }

    fun wake(reason: CapturePause) {
        if (paused == reason) request()
    }

    fun schedule(delayMillis: Long?) {
        if (closed) return
        waitingForWorker = false
        remove(callback)
        if (delayMillis != null) post(callback, delayMillis)
    }

    fun afterTurn(
        available: Boolean,
        configured: Boolean,
        enabled: Boolean,
        stopped: Boolean,
        interval: Long,
        pause: CapturePause? = null,
    ) {
        paused = if (available && configured && enabled && !stopped) pause else null
        val repeat = available && (!configured || (enabled && !stopped))
        schedule(if (!repeat || paused != null) null else if (!configured) 500L else interval)
    }

    fun awaitWorker() {
        if (closed) return
        remove(callback)
        waitingForWorker = true
    }

    fun workerFinished() {
        if (!closed && waitingForWorker) request()
    }

    fun close() {
        watchDisplay(false)
        closed = true
        waitingForWorker = false
        remove(callback)
    }
}
