package net.ryuya_dev.arrowsbar

/** 通知ドットの純正の透明度と最新のテーマ色を保持する。 */
internal class IconDecorTint(private var nativeColor: Int) {
    private var adaptiveColor: Int? = null

    fun nativeChanged(color: Int): Int {
        nativeColor = color
        return current()
    }

    fun apply(color: Int): Int {
        adaptiveColor = color
        return current()
    }

    fun restore(): Int {
        adaptiveColor = null
        return nativeColor
    }

    fun current(): Int {
        val adaptive = adaptiveColor ?: return nativeColor
        val alpha = (nativeColor ushr 24) * (adaptive ushr 24) / 255
        return (adaptive and 0x00ffffff) or (alpha shl 24)
    }
}
