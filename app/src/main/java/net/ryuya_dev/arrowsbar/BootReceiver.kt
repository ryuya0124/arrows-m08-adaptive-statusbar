package net.ryuya_dev.arrowsbar

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** 自動起動では画面を開かず、クラッシュ保護状態も維持する。 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        if (context == null || intent == null) return
        val action = intent.getAction()
        if (
            Intent.ACTION_BOOT_COMPLETED == action ||
                Intent.ACTION_LOCKED_BOOT_COMPLETED == action ||
                Intent.ACTION_MY_PACKAGE_REPLACED == action
        )
            Startup.restore(context, action != Intent.ACTION_MY_PACKAGE_REPLACED)
    }
}
