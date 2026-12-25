package net.ryuya_dev.arrowsbar

import kotlin.math.abs

/** ジェスチャー中の微小な丸め誤差は反転として扱わない。 */
internal object MotionProgress {
    fun direction(previous: Float, current: Float, fallback: Boolean): Boolean {
        val delta = current - previous
        return if (abs(delta) >= .003f) delta > 0f else fallback
    }

    fun remainingMs(previous: Float, current: Float, elapsed: Long): Float {
        if (elapsed !in 1..120 || !previous.isFinite() || !current.isFinite() || current <= previous) return -1f
        val speed = (current - previous) / elapsed
        return ((1f - current) / speed).coerceIn(0f, 600f)
    }

    fun inFront(visible: Boolean, alpha: Float, layer: Int, previousLayer: Int) =
        visible && alpha > .01f && layer >= previousLayer

    /** 座標だけを持つ通知では、既知のレイヤーを変更しない。明示的なゼロは有効。 */
    fun mergeLayer(previousTask: Int?, previousLayer: Int, task: Int, layer: Int?): Int =
        layer ?: if (previousTask == task) previousLayer else 0

    fun replaces(pendingTask: Int, pendingSource: MotionSource, pendingLayer: Int,
                 task: Int, source: MotionSource, layer: Int): Boolean {
        if (task != pendingTask && layer != pendingLayer) return layer > pendingLayer
        return source >= pendingSource
    }

    /** ホームが適用した切り抜きの各辺を元の画面座標に戻す。 */
    inline fun mapSurface(
        x: Float, y: Float, rootX: Int, rootY: Int,
        left: Int, top: Int, right: Int, bottom: Int, scaleX: Float, scaleY: Float,
        radius: Float, consume: (Float, Float, Float, Float, Float) -> Unit,
    ) = consume(
        coordinate(x, rootX, left, scaleX), coordinate(y, rootY, top, scaleY),
        coordinate(x, rootX, right, scaleX), coordinate(y, rootY, bottom, scaleY), radius * scaleX,
    )

    private fun coordinate(position: Float, rootOffset: Int, edge: Int, scale: Float) =
        position + rootOffset + edge * scale
}
