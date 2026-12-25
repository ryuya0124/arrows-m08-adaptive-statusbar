package net.ryuya_dev.arrowsbar

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences.OnSharedPreferenceChangeListener
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import net.ryuya_dev.arrowsbar.hook.Hooks
import kotlin.jvm.JvmField

/* 機密情報を含まない設定のみを公開し、各対象アプリには自身の保護状態の報告だけを許可する。 */
class ConfigProvider : ContentProvider() {
    private val persistence = StatusPersistence()
    private val endpoints = EndpointRegistry<IBinder>()
    private var deathRecipient: IBinder.DeathRecipient? = null

    private fun notifyEndpoint() {
        val uri = URI ?: return
        context?.contentResolver?.notifyChange(uri.buildUpon().appendPath("motion_endpoint").build(), null)
    }

    private fun updateEndpoint(extras: Bundle) {
        val endpoint = extras.getBinder("motion_endpoint")
        val version = extras.getLong("motion_generation")
        synchronized(endpoints) {
            val previous = endpoints.current
            if (!endpoints.update(version, endpoint)) return
            deathRecipient?.let { recipient -> runCatching { previous?.unlinkToDeath(recipient, 0) } }
            deathRecipient = null
            // 状態報告の間隔と接続の寿命を分離し、死亡通知も登録世代ごとに検証する。
            if (endpoint != null) {
                val recipient = IBinder.DeathRecipient {
                    val removed = synchronized(endpoints) {
                        endpoints.removeDead(version, endpoint) { it.isBinderAlive }.also {
                            if (it) deathRecipient = null
                        }
                    }
                    if (removed) notifyEndpoint()
                }
                try {
                    endpoint.linkToDeath(recipient, 0)
                    deathRecipient = recipient
                } catch (_: android.os.RemoteException) {
                    endpoints.update(version, null)
                }
            }
        }
        notifyEndpoint()
    }

    // SharedPreferences はリスナーを弱参照で保持するため、ここで強参照を維持する。
    private val changes: OnSharedPreferenceChangeListener =
        OnSharedPreferenceChangeListener { _, key ->
            val uri = URI ?: return@OnSharedPreferenceChangeListener
            context?.contentResolver?.notifyChange(
                if (key == null) uri else uri.buildUpon().appendPath(key).build(),
                null,
            )
        }

    override fun onCreate(): Boolean {
        val app = context ?: return false
        app.getSharedPreferences("config", 0).registerOnSharedPreferenceChangeListener(changes)
        return true
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val app = context ?: return null
        if (method == VectorDiagnostics.KEY) {
            if (!callerIs("com.android.systemui") && !callerIs("com.fujitsu.mobile_phone.fjhome"))
                throw SecurityException("Hook host required")
            val baseline = VectorDiagnostics.baseline(app, ServerProperties.bootSession(app))
            return Bundle().apply {
                putString(VectorDiagnostics.BASELINE, baseline?.encode())
                putString(VectorDiagnostics.KEY, VectorDiagnostics.saved(app))
            }
        }
        if (method == "config") {
            val p = app.getSharedPreferences("config", 0)
            val b = Bundle()
            for (key in
                arrayOf<String>(
                    "enabled",
                    "clock",
                    "notifications",
                    "signals",
                    "battery",
                    "debug",
                    "fixed",
                    "motion",
                )) b.putBoolean(
                key,
                p.getBoolean(
                    key,
                    key == "clock" ||
                        key == "notifications" ||
                        key == "signals" ||
                        key == "battery" ||
                        key == "motion",
                ),
            )
            b.putInt("hz", p.getInt("hz", 10))
            b.putBoolean(BatteryIconOnly.KEY, p.getBoolean(BatteryIconOnly.KEY, false))
            b.putBoolean(BatteryIconOnly.QUICK_PANEL_KEY, p.getBoolean(BatteryIconOnly.QUICK_PANEL_KEY, false))
            b.putInt(
                "fade_ms",
                ColorFade.clampDuration(p.getInt("fade_ms", ColorFade.DEFAULT_DURATION_MS)),
            )
            b.putString(
                ColorGrouping.KEY,
                ColorGrouping.fromPreference(p.getString(ColorGrouping.KEY, null)).preference,
            )
            b.putString(
                NotificationIconStyle.KEY,
                NotificationIconStyle.fromPreference(p.getString(NotificationIconStyle.KEY, null)).preference,
            )
            b.putString("algorithm", p.getString("algorithm", "robust"))
            b.putDouble("hysteresis", p.getFloat("hysteresis", .15f).toDouble())
            val mayReadToken = Binder.getCallingUid() == Process.myUid() ||
                callerIs("com.android.systemui") || callerIs("com.fujitsu.mobile_phone.fjhome")
            b.putString("guard_reset_token", if (mayReadToken) p.getString("guard_reset_token", "") else "")
            return b
        }
        if (method == "motion_endpoint") {
            if (!callerIs("com.fujitsu.mobile_phone.fjhome"))
                throw SecurityException("FjHome required")
            val bundle = Bundle()
            val endpoint = endpoints.current
            if (endpoint != null && endpoint.isBinderAlive())
                bundle.putBinder("motion_endpoint", endpoint)
            return bundle
        }
        if (method == "release_motion") {
            if (!callerIs("com.android.systemui")) throw SecurityException("SystemUI required")
            require(extras != null && !extras.containsKey("motion_endpoint"))
            updateEndpoint(extras)
            return Bundle.EMPTY
        }
        if (method == "status" || method == "guard_status") {
            val system = callerIs("com.android.systemui")
            val launcher: Boolean =
                method == "guard_status" && callerIs("com.fujitsu.mobile_phone.fjhome")
            if (!system && !launcher) throw SecurityException("Hook host required")
            if (!system && extras != null && extras.containsKey("motion_endpoint"))
                throw SecurityException("SystemUI required to register motion endpoint")
            if (system && extras != null && extras.containsKey("motion_generation")) {
                updateEndpoint(extras)
            }
            if (method == "guard_status") {
                requireNotNull(extras) { "Guard status required" }
                val blocked = extras.getBoolean("blocked")
                app.getSharedPreferences(if (system) "guard" else "guard_launcher", 0)
                    .edit()
                    .putBoolean("blocked", blocked)
                    .putInt("count", extras.getInt("count"))
                    .putString("cause", extras.getString("cause", ""))
                    .apply()
                if (blocked)
                    app.getSharedPreferences("config", 0)
                        .edit()
                        .putBoolean("enabled", false)
                        .apply()
                return Bundle.EMPTY
            }
            val status = HostStatus(arg.orEmpty(), System.currentTimeMillis(), extras?.getString("engine_state").orEmpty())
            synchronized(persistence) {
                latest = status
                if (persistence.shouldWrite(SystemClock.elapsedRealtime(), status.state)) {
                    app.getSharedPreferences("status", 0).edit()
                        .putString("text", status.text)
                        .putLong("time", status.time)
                        .putString("state", status.state)
                        .apply()
                }
            }
            return Bundle.EMPTY
        }
        throw IllegalArgumentException(method)
    }

    private fun callerIs(expected: String): Boolean =
        context?.packageManager?.getPackagesForUid(Binder.getCallingUid())?.contains(expected) == true

    override fun query(
        u: Uri,
        p: Array<String?>?,
        s: String?,
        a: Array<String?>?,
        o: String?,
    ): Cursor? {
        return null
    }

    override fun getType(u: Uri): String? {
        return null
    }

    override fun insert(u: Uri, v: ContentValues?): Uri? {
        throw UnsupportedOperationException()
    }

    override fun delete(u: Uri, s: String?, a: Array<String?>?): Int {
        throw UnsupportedOperationException()
    }

    override fun update(u: Uri, v: ContentValues?, s: String?, a: Array<String?>?): Int {
        throw UnsupportedOperationException()
    }

    companion object {
        @Volatile private var latest: HostStatus? = null

        internal fun status(context: Context): HostStatus {
            latest?.let { return it }
            val saved = context.getSharedPreferences("status", Context.MODE_PRIVATE)
            return HostStatus(saved.getString("text", "").orEmpty(), saved.getLong("time", 0),
                saved.getString("state", "").orEmpty())
        }

        @JvmField val URI: Uri? = Uri.parse("content://net.ryuya_dev.arrowsbar.config")
        internal val VECTOR_URI = URI!!.buildUpon().appendPath(VectorDiagnostics.KEY).build()
    }
}

/** モジュールの更新や停止で呼び出し側まで終了しないようにする。 */
internal object ConfigProviderClient {
    // 解除が遅れてもワーカーに旧エンジンやウィンドウの参照を残さない。
    fun releaseMotion(context: Context, registration: Bundle): Runnable {
        val host = context.applicationContext ?: context
        return Runnable {
            runCatching { call(host, "release_motion", extras = registration) }.onFailure(Hooks::log)
        }
    }

    fun call(context: Context, method: String, arg: String? = null, extras: Bundle? = null): Bundle? =
        if (RuntimeHealthGuard.bypassed) null
        else context.contentResolver.acquireUnstableContentProviderClient(ConfigProvider.URI!!)
            ?.use { if (RuntimeHealthGuard.bypassed) null else it.call(method, arg, extras) }
}
