package net.ryuya_dev.arrowsbar

/** 失敗時にも送信試行を数え、同じ休止状態での毎フレーム再送を防ぐ。 */
internal class StatusRateLimit {
    private var previous: String? = null
    private var lastAttempt = 0L

    fun allow(now: Long, state: String, force: Boolean, suppressed: Boolean): Boolean {
        if (suppressed) return false
        if (previous != null && (!force || previous == state) && now - lastAttempt < 2_000) return false
        previous = state
        lastAttempt = now
        return true
    }
}

/** 実行中の取得とは別に、最新の要求を一つだけ残す。 */
internal class LatestRequest {
    private var pending = false

    @Synchronized
    fun reserve(): Boolean {
        if (pending) return false
        pending = true
        return true
    }

    @Synchronized
    fun started() {
        pending = false
    }
}

internal class EndpointBackoff {
    private val delays = longArrayOf(3_000, 6_000, 12_000, 30_000, 60_000)
    private var index = 0

    fun next(): Long = delays[index].also { if (index < delays.lastIndex) index++ }
    fun reset() { index = 0 }
}

/** 電源とロックを別々に記録し、取得できなかった値でキャプチャを許可しない。 */
internal data class DisplayAvailability(
    val interactive: Boolean?,
    val locked: Boolean?,
    val powerSave: Boolean = false,
) {
    val pauseReason: String?
        get() = when {
            interactive == false -> "screen=off"
            interactive == null -> "screen=unknown"
            locked == true -> "locked=true"
            locked == null -> "locked=unknown"
            else -> null
        }

    val canSample get() = pauseReason == null

    // 点灯中だけ、ロック解除通知の取りこぼしや一時的な照会失敗を補う。
    fun needsRecheck(displayOn: Boolean, configured: Boolean, enabled: Boolean, stopped: Boolean) =
        !canSample && displayOn && (!configured || enabled && !stopped)
}

/** 移動中は純正バーを透明にするため、代わりに移動先の描画領域を判定する。 */
internal fun capturePauseReason(
    availability: DisplayAvailability,
    displayId: Int?,
    rotation: Int?,
    attached: Boolean,
    shown: Boolean,
    alpha: Float,
    visible: Boolean,
    top: Int,
    height: Int,
    displayHeight: Int,
    moving: Boolean,
    waitingForSurface: Boolean,
): String? = when {
    !availability.canSample -> availability.pauseReason
    !attached -> "barHidden=detached"
    displayId != 0 -> "display=${displayId ?: "missing"}"
    rotation != 0 -> "rotation=${rotation ?: "unknown"}"
    !moving && !shown -> "barHidden=notShown"
    !moving && alpha <= 0f -> "barHidden=transparent"
    !visible || height <= 0 -> "barHidden=emptyCrop"
    !moving && top != 0 -> "barHidden=offset(top=$top)"
    height >= displayHeight / 4 -> "barHidden=oversize(height=$height)"
    waitingForSurface -> "surface=waitingForOverlay"
    else -> null
}

/** 画面の向き、バーの可視性、対象の増減はそれぞれ該当するイベントで再確認する。 */
internal enum class CapturePause {
    DISPLAY, BAR, TARGETS;

    companion object {
        fun from(reason: String?): CapturePause? = when {
            reason == null -> null
            reason.startsWith("rotation=") || reason.startsWith("display=") -> DISPLAY
            reason.startsWith("barHidden=") -> BAR
            reason == "targets=0" -> TARGETS
            else -> null
        }
    }
}

/** メインスレッドで結果の順に更新し、別の段階の成功で失敗回数を消さない。 */
internal class EngineErrors {
    private var capture = 0
    private var render = 0

    fun captured() { capture = 0 }
    fun rendered() { render = 0 }
    fun failed(capturing: Boolean): Boolean = (if (capturing) ++capture else ++render) >= 5
}

/** 詳細な計測値はメモリに残し、稼働状態の遷移と定期保存だけをディスクに反映する。 */
internal class StatusPersistence {
    private var lastState: String? = null
    private var lastWrite = 0L

    fun shouldWrite(now: Long, state: String): Boolean {
        if (lastState == state && now - lastWrite < 60_000) return false
        lastState = state
        lastWrite = now
        return true
    }
}

/** スイッチの保存値や操作ロックとは独立した、ホストからの最終報告。 */
internal data class HostStatus(val text: String, val time: Long, val state: String)
