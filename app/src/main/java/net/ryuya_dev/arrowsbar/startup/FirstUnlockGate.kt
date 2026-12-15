package net.ryuya_dev.arrowsbar.startup

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.UserManager
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean

/** 初回ロック解除までユーザー領域を使う処理を遅延する。 */
internal class FirstUnlockGate {
    private val waiting = AtomicBoolean()

    fun run(context: Context, ready: () -> Unit) {
        val host = context.applicationContext ?: context
        fun unlocked() = host.getSystemService(UserManager::class.java)?.isUserUnlocked == true
        if (unlocked()) {
            ready()
            return
        }
        if (!waiting.compareAndSet(false, true)) return
        UnlockStartup(::unlocked) { check ->
                val receiverContext = host.createDeviceProtectedStorageContext()
                val receiver =
                    object : BroadcastReceiver() {
                        override fun onReceive(context: Context, intent: Intent) {
                            if (intent.action == Intent.ACTION_USER_UNLOCKED) check()
                        }
                    }
                receiverContext.registerReceiver(
                    receiver,
                    IntentFilter(Intent.ACTION_USER_UNLOCKED),
                    Context.RECEIVER_NOT_EXPORTED,
                )
                val removeListener: () -> Unit = { receiverContext.unregisterReceiver(receiver) }
                removeListener
            }
            .run {
                try {
                    ready()
                } catch (error: Throwable) {
                    Log.e("FirstUnlockGate", "Deferred initialization stopped", error)
                }
            }
    }
}
