package net.ryuya_dev.arrowsbar

import java.util.Locale

internal enum class NotificationIconStyle(val preference: String) {
    LETTERS("letters"),
    MONOCHROME("monochrome");

    companion object {
        const val KEY = "notification_icon_style"

        fun fromPreference(value: String?): NotificationIconStyle =
            entries.firstOrNull { it.preference == value } ?: LETTERS
    }
}

internal object NotificationIconMask {
    const val SAMPLE_SIZE = 32

    fun needsReplacement(pixels: IntArray): Boolean {
        require(pixels.size == SAMPLE_SIZE * SAMPLE_SIZE)
        var opaque = 0
        var opaqueCenter = 0
        val colors = HashSet<Int>()
        for (i in pixels.indices) {
            val pixel = pixels[i]
            if (pixel ushr 24 < 224) continue
            opaque++
            val row = i / SAMPLE_SIZE
            val column = i % SAMPLE_SIZE
            if (row in 8..23 && column in 8..23) opaqueCenter++
            if (colors.size < 4) colors.add(pixel and 0x00F0F0F0)
        }
        return opaque * 100 >= pixels.size * 72 && opaqueCenter >= 240 && colors.size >= 4
    }

    fun monochrome(pixels: IntArray): Boolean {
        val tones = IntArray(256)
        var opaque = 0
        for (pixel in pixels) {
            if (pixel ushr 24 < 224) continue
            tones[gray(pixel)]++
            opaque++
        }
        fun percentile(percent: Int): Int {
            var remaining = opaque * percent / 100
            for (tone in tones.indices) {
                remaining -= tones[tone]
                if (remaining < 0) return tone
            }
            return 255
        }
        val dark = percentile(8)
        val light = maxOf(percentile(94), dark + 32)
        var visible = 0
        var maxAlpha = 0
        for (index in pixels.indices) {
            val pixel = pixels[index]
            val tone = ((gray(pixel) - dark) * 255 / (light - dark)).coerceIn(0, 255)
            val alpha = ((pixel ushr 24) * tone + 127) / 255
            if (alpha > 0) visible++
            maxAlpha = maxOf(maxAlpha, alpha)
            pixels[index] = (alpha shl 24) or 0x00ffffff
        }
        return visible > 0 && maxAlpha > 0
    }

    private fun gray(rgb: Int): Int =
        (54 * ((rgb shr 16) and 255) + 183 * ((rgb shr 8) and 255) + 19 * (rgb and 255)) shr 8

    fun glyph(label: CharSequence): String? {
        val name = label.toString().trim()
        val firstWord = name.takeWhile { it.isLetterOrDigit() }
        if (firstWord.length in 2..3 && firstWord.all { it in 'A'..'Z' }) return firstWord
        var index = 0
        while (index < name.length) {
            val codePoint = name.codePointAt(index)
            if (Character.isLetterOrDigit(codePoint)) {
                return String(Character.toChars(codePoint)).uppercase(Locale.ROOT)
            }
            index += Character.charCount(codePoint)
        }
        return null
    }
}
