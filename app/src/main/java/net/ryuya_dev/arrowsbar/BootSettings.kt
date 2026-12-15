package net.ryuya_dev.arrowsbar

import android.content.Context

/** 自動起動設定は手動の設定反映に影響させない。 */
internal object BootSettings {
    private const val PREFERENCES = "startup"
    private const val ENABLED = "start_on_boot"

    fun enabled(context: Context): Boolean =
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getBoolean(ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        context
            .getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(ENABLED, enabled)
            .apply()
    }
}
