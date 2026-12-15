package net.ryuya_dev.arrowsbar

import android.app.Application
import android.content.Context
import android.os.UserManager
import androidx.appcompat.app.AppCompatDelegate
import com.google.android.material.color.DynamicColors
import com.google.android.material.color.DynamicColorsOptions
import kotlin.jvm.JvmStatic

class ArrowsBarApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        FrameworkServiceConnection.register(this)
        ArrowsBarApplication.applyTheme(this)
        val options = DynamicColorsOptions.Builder()
            .setPrecondition { _, _ -> isMaterialYouEnabled(this) }
            .build()
        DynamicColors.applyToActivitiesIfAvailable(this, options)
    }

    companion object {
        @JvmStatic
        fun applyTheme(context: Context) {
            if (
                (context
                    .getSystemService<UserManager?>(UserManager::class.java)
                    ?.isUserUnlocked() != true)
            )
                return
            AppCompatDelegate.setDefaultNightMode(
                context
                    .getSharedPreferences("config", Context.MODE_PRIVATE)
                    .getInt("ui_theme", AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM),
            )
        }
    }
}
