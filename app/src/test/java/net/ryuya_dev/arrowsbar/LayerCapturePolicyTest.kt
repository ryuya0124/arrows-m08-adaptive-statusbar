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
}
