package net.ryuya_dev.arrowsbar

import java.util.Locale

/** 表示文の選択と、ロケールに応じた数値の整形をまとめる。 */
internal object SettingsUiFormatter {
    fun batterySummary(statusBar: Boolean, quickPanel: Boolean): Int =
        when {
            statusBar && quickPanel -> R.string.battery_hidden_both
            statusBar -> R.string.battery_hidden_bar
            quickPanel -> R.string.battery_hidden_panel
            else -> R.string.battery_hidden_none
        }

    fun groupingNote(grouping: ColorGrouping): Int =
        when (grouping) {
            ColorGrouping.CHARACTERS -> R.string.grouping_characters_note
            ColorGrouping.PARTS -> R.string.grouping_parts_note
            ColorGrouping.AUTO -> R.string.color_grouping_note
        }

    fun advancedSummary(
        locale: Locale,
        format: String,
        fadeMs: Int,
        rateHz: Int,
        algorithm: String,
        suppression: Int,
    ): String = String.format(locale, format, fadeMs, rateHz, algorithm, suppression)
}
