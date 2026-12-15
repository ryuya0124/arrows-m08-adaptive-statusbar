package net.ryuya_dev.arrowsbar

import android.content.Context
import android.util.Log
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import java.util.concurrent.atomic.AtomicBoolean

/** 設定アプリから API 102 の接続を確認する。 */
object FrameworkServiceConnection {
    private const val TAG = "ArrowsBarBinder"
    private val registered = AtomicBoolean()
    private val worker by lazy {
        BackgroundExecutors.serial("XposedServiceMetadata", daemon = true)
    }

    fun register(context: Context) {
        if (!registered.compareAndSet(false, true)) return
        val applicationId = context.packageName
        XposedServiceHelper.registerListener(
            object : XposedServiceHelper.OnServiceListener {
                override fun onServiceBind(service: XposedService) {
                    // サービスへの問い合わせで接続通知の応答を遅らせない。
                    worker.execute {
                        try {
                            val api = service.apiVersion
                            val framework = service.frameworkName
                            val version = service.frameworkVersionCode
                            Log.i(
                                TAG,
                                "CONNECTED $applicationId api=$api framework=$framework version=$version",
                            )
                        } catch (error: RuntimeException) {
                            Log.w(TAG, "METADATA_UNAVAILABLE $applicationId", error)
                        }
                    }
                }

                override fun onServiceDied(service: XposedService) {
                    Log.w(TAG, "DISCONNECTED $applicationId")
                }
            },
        )
    }
}
