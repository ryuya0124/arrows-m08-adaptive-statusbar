package net.ryuya_dev.arrowsbar

internal object BatteryIconOnlyPolicy {
    enum class Surface { STATUS_BAR, QUICK_PANEL, EXCLUDED }

    private val panelIds = setOf(
        "batteryRemainingIcon", "shade_header_system_icons", "hover_system_icons_container",
        "split_shade_status_bar", "qs_header", "quick_status_bar_header", "quick_qs_status_icons",
        "qs_frame", "quick_settings_container",
    )

    /** 自身からルートまでを確認し、常時表示や外部画面を最優先で除外する。 */
    fun classifySurface(ids: List<String>, classes: List<String>): Surface = when {
        classes.any { it.contains("CliBatteryMeterView") || it.contains("Aod", true) } ||
            ids.any { it.contains("aod_", true) } -> Surface.EXCLUDED
        ids.any { it in panelIds } -> Surface.QUICK_PANEL
        ids.firstOrNull() == "battery" -> Surface.STATUS_BAR
        else -> Surface.EXCLUDED
    }
}
