package net.ryuya_dev.arrowsbar

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Test

class SettingsUiFormatterTest {
    @Test
    fun batterySummaryIdentifiesEachIndependentSelection() {
        assertEquals(R.string.battery_hidden_none, SettingsUiFormatter.batterySummary(false, false))
        assertEquals(R.string.battery_hidden_bar, SettingsUiFormatter.batterySummary(true, false))
        assertEquals(R.string.battery_hidden_panel, SettingsUiFormatter.batterySummary(false, true))
        assertEquals(R.string.battery_hidden_both, SettingsUiFormatter.batterySummary(true, true))
    }

    @Test
    fun advancedSummaryIncludesAllValuesAndRespectsLocalizedOrder() {
        assertEquals(
            "110 ms · 30 Hz · 低コントラスト優先 · 抑制 15%",
            SettingsUiFormatter.advancedSummary(
                Locale.JAPAN, "%1\$d ms · %2\$d Hz · %3\$s · 抑制 %4\$d%%",
                110, 30, "低コントラスト優先", 15,
            ),
        )
        assertEquals(
            "Median · 5 Hz · 0 ms · 50%",
            SettingsUiFormatter.advancedSummary(
                Locale.US, "%3\$s · %2\$d Hz · %1\$d ms · %4\$d%%", 0, 5, "Median", 50,
            ),
        )
    }

    @Test
    fun eachGroupingHasItsOwnExplanation() {
        assertEquals(R.string.grouping_characters_note, SettingsUiFormatter.groupingNote(ColorGrouping.CHARACTERS))
        assertEquals(R.string.grouping_parts_note, SettingsUiFormatter.groupingNote(ColorGrouping.PARTS))
        assertEquals(R.string.color_grouping_note, SettingsUiFormatter.groupingNote(ColorGrouping.AUTO))
    }

    @Test fun languageSelectionUsesTheLanguageOfRegionalTags() {
        val tags = listOf("", "ja", "en")
        assertEquals(0, resolveLanguageIndex("", tags))
        assertEquals(1, resolveLanguageIndex("ja", tags))
        assertEquals(1, resolveLanguageIndex("ja-JP", tags))
        assertEquals(2, resolveLanguageIndex("en", tags))
        assertEquals(2, resolveLanguageIndex("en-US", tags))
        assertEquals(0, resolveLanguageIndex("fr-FR", tags))
    }
}
