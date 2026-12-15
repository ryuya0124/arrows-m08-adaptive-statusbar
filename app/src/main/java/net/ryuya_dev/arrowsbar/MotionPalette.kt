package net.ryuya_dev.arrowsbar

import kotlin.jvm.JvmStatic

/** 移動元が消えるまでは従来の配色を維持する。 */
object MotionPalette {
    @JvmStatic
    fun choose(
        handedOff: Boolean,
        opening: Boolean,
        opacity: MotionTiming.Opacity,
    ): MotionPalette.Source? {
        if (!handedOff || (opening && opacity.fixed > .05f)) return MotionPalette.Source.FROZEN
        if (opening) return MotionPalette.Source.WINDOW
        return if (opacity.fixed > .01f && opacity.moving < .2f) MotionPalette.Source.SCREEN
        else MotionPalette.Source.WINDOW
    }

    enum class Source {
        FROZEN,
        WINDOW,
        SCREEN,
    }
}
