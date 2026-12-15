package net.ryuya_dev.arrowsbar

import net.ryuya_dev.arrowsbar.BatteryIconOnlyPolicy.Surface
import org.junit.Assert.assertEquals
import org.junit.Test

class BatteryIconOnlyPolicyTest {
    private fun surface(vararg ids: String, owner: String = "BatteryMeterView") =
        BatteryIconOnlyPolicy.classifySurface(ids.toList(), listOf("BatteryMeterView", owner))

    @Test fun statusAndKeyguardUseBarPreference() {
        for (owner in listOf("PhoneStatusBarView", "KeyguardStatusBarView")) {
            assertEquals(Surface.STATUS_BAR, surface("battery", "system_icons", owner = owner))
        }
        assertEquals(Surface.EXCLUDED, surface("unknown", "battery"))
    }

    @Test fun panelIncludesDedicatedBatteryAndSharedBatteryUnderAllHeaders() {
        assertEquals(Surface.QUICK_PANEL, surface("batteryRemainingIcon"))
        for (id in listOf("shade_header_system_icons", "hover_system_icons_container",
            "split_shade_status_bar", "qs_header", "quick_status_bar_header",
            "quick_qs_status_icons", "qs_frame", "quick_settings_container")) {
            assertEquals(id, Surface.QUICK_PANEL, surface("battery", "", id))
        }
    }

    @Test fun excludedAncestorsWinOverBothPreferences() {
        assertEquals(Surface.EXCLUDED, surface("battery", "qs_header", "aod_icons"))
        assertEquals(Surface.EXCLUDED, surface("battery", owner = "CliBatteryMeterView"))
        assertEquals(Surface.EXCLUDED, surface("batteryRemainingIcon", owner = "AodContainer"))
    }

    @Test fun adaptiveBackgroundKeepsOnlyNativeAlpha() {
        assertEquals(0x40123456, BatteryAdapter.background(0xff123456.toInt(), 0x40abcdef))
        assertEquals(0xffffff, BatteryAdapter.background(-1, 0))
    }
}
