package net.ryuya_dev.arrowsbar

import android.content.Context
import android.os.UserManager
import kotlin.jvm.JvmStatic

/** 初回解除までユーザー設定に触れず、無効化と保護状態を維持する。 */
object Startup {
    @JvmStatic
    fun restore(context: Context, fromBoot: Boolean = true) {
        if (
            (context.getSystemService<UserManager?>(UserManager::class.java)?.isUserUnlocked() !=
                true)
        )
            return
        if (fromBoot && !BootSettings.enabled(context)) return
        context.getSharedPreferences("config", Context.MODE_PRIVATE)
        ArrowsBarApplication.applyTheme(context)
        context.getContentResolver().notifyChange(ConfigProvider.URI!!, null)
    }
}
