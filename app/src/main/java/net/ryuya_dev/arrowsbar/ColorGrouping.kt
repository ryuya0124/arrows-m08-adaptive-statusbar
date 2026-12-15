package net.ryuya_dev.arrowsbar

/** 保存済みの配色単位を復元する。 */
internal enum class ColorGrouping(val preference: String) {
    CHARACTERS("characters"),
    PARTS("parts"),
    AUTO("auto");

    companion object {
        const val KEY = "color_grouping"

        fun fromPreference(value: String?): ColorGrouping =
            entries.firstOrNull { it.preference == value } ?: CHARACTERS
    }
}
