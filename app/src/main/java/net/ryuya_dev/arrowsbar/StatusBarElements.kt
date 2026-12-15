package net.ryuya_dev.arrowsbar


/** 独自の背景を持つ複合表示は純正色のまま一体として扱う。 */
object StatusBarElements {
    fun isCompoundIndicator(className: String, resourceName: String): Boolean {
        return className.contains("OngoingChip") ||
            resourceName.contains("capsule") ||
            resourceName == "ongoing_activity_chip"
    }
}
