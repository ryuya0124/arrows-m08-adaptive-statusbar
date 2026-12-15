package net.ryuya_dev.arrowsbar

import org.junit.Assert.*
import org.junit.Test

open class StatusBarElementsTest {
    @Test
    open fun ongoingActivityChipKeepsItsBackgroundAndNativeColorsAsOneElement() {
        assertTrue(
            StatusBarElements.isCompoundIndicator(
                "com.android.systemui.statusbar.phone.TouchInterceptFrameLayout",
                "ongoing_activity_chip",
            )
        )
        assertFalse(
            StatusBarElements.isCompoundIndicator("android.widget.ImageView", "status_icon")
        )
        assertFalse(StatusBarElements.isCompoundIndicator("android.widget.TextView", "clock"))
    }

    @Test
    open fun existingAndroid16CapsulesStillKeepTheirCompleteRendering() {
        assertTrue(
            StatusBarElements.isCompoundIndicator("android.widget.FrameLayout", "ongoing_capsule")
        )
        assertTrue(StatusBarElements.isCompoundIndicator("com.android.systemui.OngoingChip", ""))
        assertFalse(
            StatusBarElements.isCompoundIndicator("android.widget.FrameLayout", "status_bar")
        )
    }

}
