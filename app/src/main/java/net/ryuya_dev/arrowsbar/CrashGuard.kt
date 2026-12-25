package net.ryuya_dev.arrowsbar

import android.app.ActivityManager
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Process
import android.os.SystemClock
import android.os.UserManager
import android.provider.Settings.Global
import android.util.AtomicFile
import dev.ryuya.xposedkit.CancelHandle
import dev.ryuya.xposedkit.UnlockGate
import net.ryuya_dev.arrowsbar.hook.Hooks
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.ArrayList
import java.util.Properties
import kotlin.jvm.JvmStatic

/** 応答なしと通信例外を同じ失敗として扱い、保護状態を最大三回まで報告する。 */
internal fun reportGuardStatus(
    stopped: () -> Boolean,
    retryDelay: () -> Unit,
    send: () -> Any?,
) {
    repeat(3) { attempt ->
        if (stopped()) return
        try {
            checkNotNull(send()) { "Guard status provider unavailable" }
            return
        } catch (error: Throwable) {
            if (attempt == 2) Hooks.log("ArrowsBar: guard status unavailable: $error")
            else retryDelay()
        }
    }
}

/** 配色フックを登録する前に、異常終了の履歴を確認する。 */
class CrashGuard private constructor(context: Context) {
    private val context: Context
    private val file: AtomicFile
    private val generation = SystemClock.elapsedRealtimeNanos()
    private val reports = BackgroundExecutors.hostSerial("ArrowsBarGuardReport", idleMillis = 10_000)

    private val receiverLock = Any()
    private var unlockHandle: CancelHandle? = null
    @Volatile private var retired: Boolean = false

    internal fun retire() {
        val handle = synchronized(receiverLock) {
            retired = true
            unlockHandle.also { unlockHandle = null }
        }
        try {
            handle?.cancel()
        } finally {
            reports.shutdown()
        }
    }

    private var state: CrashLoopState = CrashLoopState()
    private var armed: Boolean = false

    init {
        this.context = context
        val device = context.createDeviceProtectedStorageContext()
        file = AtomicFile(File(device.getFilesDir(), "arrowsbar-crash-guard.properties"))
    }

    /** 状態の変更とディスクへの確定を直列化する。呼び出し元は世代を再確認してから登録する。 */
    internal fun arm(main: Handler, done: (Result<Boolean>) -> Unit) {
        persistence.execute {
            if (retired) return@execute
            val result = runCatching {
                if (state.blocked) return@runCatching false
                if (!armed) {
                    state.arm(Process.myPid(), System.currentTimeMillis())
                    try {
                        save()
                        armed = true
                    } catch (error: Throwable) {
                        state.disarm(Process.myPid())
                        throw error
                    }
                }
                true
            }
            main.post { if (!retired) done(result) }
        }
    }

    fun disarm() = persistence.execute {
        if (!armed) return@execute
        armed = false
        state.disarm(Process.myPid())
        try {
            save()
        } catch (error: Throwable) {
            state.stop("guard_error", System.currentTimeMillis())
            try {
                save()
            } catch (ignored: Throwable) {}
            publishWhenUnlocked()
            Hooks.log("ArrowsBar: guard disarm failed: " + error)
        }
    }

    fun initializationFailed(error: Throwable?) = persistence.execute {
        if (armed) {
            armed = false
            state.disarm(Process.myPid())
        }
        val tripped = state.recordInitializationFailure(System.currentTimeMillis(), "hook_initialization")
        try {
            save()
        } catch (ignored: Throwable) {}
        publishWhenUnlocked()
        Hooks.log(
            "ArrowsBar: hook initialization failed (count=${state.crashes.size}/${CrashLoopState.LIMIT}, blocked=$tripped): $error",
        )
    }

    @Throws(IOException::class)
    private fun save() {
        var output: FileOutputStream? = null
        try {
            output = file.startWrite()
            state.encode().store(output, "arrows Adaptive Bar crash protection")
            file.finishWrite(output)
        } catch (error: Throwable) {
            if (output != null) file.failWrite(output)
            throw IOException("Could not persist crash guard", error)
        }
    }

    private fun publishWhenUnlocked() {
        synchronized(receiverLock) {
            if (retired || unlockHandle != null) return
            // 登録中の同期通知でも、完了した待機を再び保持しないようにする。
            unlockHandle = CancelHandle.NO_OP
        }
        val handle = try {
            UnlockGate.whenUnlocked(context) {
                synchronized(receiverLock) {
                    unlockHandle = null
                    if (!retired) persistence.execute { if (!retired) publish() }
                }
            }
        } catch (error: Throwable) {
            synchronized(receiverLock) { unlockHandle = null }
            Hooks.log("ArrowsBar: unlock receiver registration failed: $error")
            return
        }
        val cancelled = synchronized(receiverLock) {
            if (!retired && unlockHandle === CancelHandle.NO_OP) unlockHandle = handle
            retired
        }
        if (cancelled) handle.cancel()
    }

    private fun publish() {
        val result = Bundle()
        // 新規エンジンがまだなくても更新前のホーム接続を無効化する。
        if (context.packageName == "com.android.systemui") result.putLong("motion_generation", generation)
        result.putBoolean("blocked", state.blocked)
        result.putInt("count", state.crashes.size)
        result.putString("cause", state.cause)
        if (reports.isShutdown) return
        runCatching {
            reports.execute(
                Runnable { report(context, result) { retired } },
            )
        }
    }

    companion object {
        private val persistence = BackgroundExecutors.hostSerial("ArrowsBarGuardStorage")

        private fun report(context: Context, data: Bundle, stopped: () -> Boolean) {
            reportGuardStatus(
                stopped = { stopped() || RuntimeHealthGuard.bypassed },
                retryDelay = { SystemClock.sleep(1_000) },
            ) { ConfigProviderClient.call(context, "guard_status", null, data) }
        }

        internal fun openAsync(context: Context, reloading: Boolean, done: (Result<CrashGuard>) -> Unit) {
            persistence.execute { done(runCatching { open(context, reloading) }) }
        }

        private fun open(context: Context, reloading: Boolean): CrashGuard {
            val guard = CrashGuard(context)
            try {
                if (
                    guard.file.getBaseFile().exists() ||
                        File(guard.file.getBaseFile().getPath() + ".bak").exists()
                ) {
                    if (guard.file.getBaseFile().length() > 16384)
                        throw IOException("Guard file bounds")
                    val p = Properties()
                    guard.file.openRead().use { input ->
                        p.load(input)
                    }
                    guard.state = CrashLoopState.decode(p)
                }
                var reset: String = ""
                if (
                    (context
                        .getSystemService<UserManager?>(UserManager::class.java)
                        ?.isUserUnlocked() == true)
                ) {
                    try {
                        val config = ConfigProviderClient.call(context, "config", null, null)
                        if (config != null) reset = config.getString("guard_reset_token", "")
                    } catch (ignored: Throwable) {
                    }
                }
                val boot = Global.getInt(context.getContentResolver(), Global.BOOT_COUNT, -1)
                val exits = ArrayList<CrashLoopState.Exit?>()
                for (exit in
                    context
                        .getSystemService<ActivityManager?>(ActivityManager::class.java)
                        ?.getHistoricalProcessExitReasons(context.getPackageName(), 0, 32)
                        .orEmpty()) {
                    if (context.getPackageName() == exit.getProcessName())
                        exits.add(
                            CrashLoopState.Exit(
                                exit.getPid(),
                                exit.getTimestamp(),
                                exit.getReason(),
                                exit.getStatus(),
                                exit.getImportance(),
                                exit.getDescription(),
                            ),
                        )
                }
                val now = System.currentTimeMillis()
                val hostVersion = runCatching {
                    context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode
                }.getOrDefault(0L)
                guard.state.observe(now, boot, reset, exits, BuildConfig.VERSION_CODE, hostVersion,
                    continuingPid = if (reloading) Process.myPid() else null)
                if (!guard.state.blocked) {
                    guard.state.arm(Process.myPid(), now)
                    guard.armed = true
                }
                guard.save()
            } catch (error: Throwable) {
                guard.state.stop("guard_error", System.currentTimeMillis())
                try {
                    guard.save()
                } catch (ignored: Throwable) {}
                Hooks.log("ArrowsBar: guard failed closed: " + error)
            }
            guard.publishWhenUnlocked()
            Hooks.log(
                ("ArrowsBar: crash guard " +
                    (if (guard.state.blocked) "BLOCKED " + guard.state.cause
                    else if (guard.armed) "armed" else "idle") +
                    "; recent crashes=" +
                    guard.state.crashes.size),
            )
            return guard
        }

        @JvmStatic
        fun failClosed(context: Context, error: Throwable?) {
            val app = context.applicationContext ?: context
            Hooks.log("ArrowsBar: guard unavailable; hooks not installed: " + error)
            persistence.execute {
                val data = Bundle()
                data.putBoolean("blocked", true)
                data.putString("cause", "guard_error")
                report(app, data) { false }
            }
        }
    }
}
