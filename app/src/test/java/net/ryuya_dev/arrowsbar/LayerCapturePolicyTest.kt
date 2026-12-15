package net.ryuya_dev.arrowsbar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LayerCapturePolicyTest {
    open class LegacyBuilder {
        var secure = true
        var protectedContent = true
        fun setCaptureSecureLayers(value: Boolean) { secure = value }
        fun setAllowProtected(value: Boolean) { protectedContent = value }
    }
    class NewBuilder : LegacyBuilder() {
        var secureMode = -1
        var protectedMode = -1
        fun setSecureContentPolicy(value: Int) { secureMode = value }
        fun setProtectedContentPolicy(value: Int) { protectedMode = value }
    }
    private fun configure(builder: Any) {
        protectionPolicy(builder.javaClass, "setSecureContentPolicy", "setCaptureSecureLayers").applyTo(builder)
        protectionPolicy(builder.javaClass, "setProtectedContentPolicy", "setAllowProtected").applyTo(builder)
    }
    @Test fun android16ExcludesBothTypes() {
        val builder = LegacyBuilder()
        configure(builder)
        assertFalse(builder.secure)
        assertFalse(builder.protectedContent)
    }
    @Test fun android17PrefersPolicyMethods() {
        val builder = NewBuilder()
        configure(builder)
        assertEquals(2, builder.secureMode)
        assertEquals(2, builder.protectedMode)
        assertTrue(builder.secure)
        assertTrue(builder.protectedContent)
    }
    @Test(expected = NoSuchMethodException::class)
    fun missingProtectionDoesNotContinue() = configure(Any())

    @Test fun scaledSizeAllowsOnePixelOfRoundingOnEitherAxis() {
        assertTrue(matchesScaledSize(50, 20, 100, 40))
        assertTrue(matchesScaledSize(50, 20, 101, 41))
        assertTrue(matchesScaledSize(51, 21, 101, 41))
        assertTrue(matchesScaledSize(49, 19, 100, 40))
        assertTrue(matchesScaledSize(25, 10, 100, 40, .25f))
        assertFalse(matchesScaledSize(52, 20, 101, 41))
        assertFalse(matchesScaledSize(50, 18, 100, 40))
    }

    @Test fun scaledSizeRejectsNonPositiveDimensionsEvenWithinTolerance() {
        assertFalse(matchesScaledSize(0, 1, 2, 2))
        assertFalse(matchesScaledSize(1, 0, 2, 2))
        assertFalse(matchesScaledSize(-1, 1, 1, 2))
        assertFalse(matchesScaledSize(1, -1, 2, 1))
        assertFalse(matchesScaledSize(1, 1, 0, 2))
        assertFalse(matchesScaledSize(1, 1, 2, -1))
    }

    @Test fun sampleEdgesUseActualDimensionsAndKeepTheLastPixel() {
        assertEquals(49, scaledSampleEdge(100, 101, 50, roundUp = false))
        assertEquals(50, scaledSampleEdge(101, 101, 50, roundUp = true))
        assertEquals(50, scaledSampleEdge(100, 101, 51, roundUp = false))
        assertEquals(51, scaledSampleEdge(101, 101, 51, roundUp = true))
        assertEquals(1, scaledSampleEdge(1, 101, 50, roundUp = true))
        assertEquals(0, scaledSampleEdge(-10, 101, 50, roundUp = false))
        assertEquals(50, scaledSampleEdge(110, 101, 50, roundUp = true))
        assertEquals(45_000, scaledSampleEdge(90_000, 100_000, 50_000, roundUp = true))
    }
}
