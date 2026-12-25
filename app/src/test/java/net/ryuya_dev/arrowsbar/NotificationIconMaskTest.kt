package net.ryuya_dev.arrowsbar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationIconMaskTest {
    @Test fun opaqueArtworkLosesItsDetails() {
        val artwork = IntArray(1024) { 0xff000000.toInt() or ((it % 8) * 0x101010) }
        assertTrue(NotificationIconMask.needsReplacement(artwork))
    }

    @Test fun properGlyphAndSolidMonochromeArePreserved() {
        val glyph = IntArray(1024) { if (it % 32 in 12..19) -1 else 0 }
        assertFalse(NotificationIconMask.needsReplacement(glyph))
        assertFalse(NotificationIconMask.needsReplacement(IntArray(1024) { -1 }))
    }

    @Test fun monochromePreservesTransparencyAndVisibleToneDifferences() {
        val pixels = intArrayOf(0x00000000, 0xff000000.toInt(), 0xff808080.toInt(), 0xffffffff.toInt(),
            0x80ffffff.toInt())
        assertTrue(NotificationIconMask.monochrome(pixels))
        assertEquals(0, pixels[0] ushr 24)
        assertEquals(0, pixels[1] ushr 24)
        assertTrue(pixels[2] ushr 24 in 100..160)
        assertEquals(255, pixels[3] ushr 24)
        assertEquals(128, pixels[4] ushr 24)
        assertTrue(pixels.all { it and 0xffffff == 0xffffff })
    }

    @Test fun whiteEighthPercentileKeepsTheOriginalDrawable() {
        val pixels = IntArray(1024) { if (it < 64) 0xff000000.toInt() or (it * 0x010101) else -1 }
        assertTrue(NotificationIconMask.needsReplacement(pixels))
        assertFalse(NotificationIconMask.monochrome(pixels))
        assertTrue(pixels.all { it ushr 24 == 0 })
    }

    @Test fun shortAcronymsAndLocalLabelsGiveReadableGlyphs() {
        assertEquals("NTE", NotificationIconMask.glyph("NTE: Neverness"))
        assertEquals("連", NotificationIconMask.glyph("連絡先"))
        assertEquals("G", NotificationIconMask.glyph("  Game Studio  "))
    }
}
