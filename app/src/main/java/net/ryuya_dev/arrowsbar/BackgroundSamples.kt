package net.ryuya_dev.arrowsbar

import kotlin.jvm.JvmStatic
import kotlin.math.max
import kotlin.math.sqrt

/** 不透明な背景ピクセルだけを判定に利用する。 */
object BackgroundSamples {
    /** 同時に参照される文字ごとに領域を分け、前回と同じ標本数なら再利用する。 */
    class Buffers {
        private val slots = ArrayList<DoubleArray>()
        fun clear() = slots.clear()
        fun acquire(index: Int, size: Int): DoubleArray {
            while (slots.size <= index) slots.add(DoubleArray(0))
            if (slots[index].size != size) slots[index] = DoubleArray(size)
            return slots[index]
        }
    }

    @JvmStatic
    fun read(
        pixels: IntArray,
        width: Int,
        height: Int,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        buffers: Buffers? = null,
        slot: Int = 0,
    ): DoubleArray {
        require(!(width <= 0 || height <= 0 || width.toLong() * height != pixels.size.toLong())) {
            "Invalid background buffer"
        }
        require(!(left < 0 || top < 0 || right > width || bottom > height)) {
            "Invalid sample bounds"
        }
        if (left >= right || top >= bottom) throw BackgroundSamples.Unavailable("Empty background")
        val area = (right - left) * (bottom - top)
        val step = max(1, (sqrt(area / 256.0)).toInt())
        val columns = (right - left - 1) / step + 1
        val rows = (bottom - top - 1) / step + 1
        val values = buffers?.acquire(slot, columns * rows) ?: DoubleArray(columns * rows)
        var count = 0
        var y: Int = top
        while (y < bottom) {
            var x: Int = left
            while (x < right) {
                val pixel: Int = pixels[y * width + x]
                if ((pixel ushr 24) < 250)
                    throw BackgroundSamples.Unavailable("Background not yet opaque")
                values[count++] = Contrast.luminance(pixel)
                x += step
            }
            y += step
        }
        return values
    }

    class Unavailable(reason: String?) : IllegalStateException(reason)
}
