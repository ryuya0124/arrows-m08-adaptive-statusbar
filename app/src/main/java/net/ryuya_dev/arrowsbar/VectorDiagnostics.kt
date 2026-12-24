package net.ryuya_dev.arrowsbar

import android.content.Context
import android.os.Looper
import android.provider.Settings
import java.io.File
import java.util.concurrent.TimeUnit

/** システムプロパティは共有メモリから読む。起動回数の設定値はワーカーで一度だけ取得する。 */
internal object ServerProperties {
    private val getter by lazy {
        runCatching { Class.forName("android.os.SystemProperties").getMethod("get", String::class.java) }.getOrNull()
    }

    fun bootSession(context: Context): Int =
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)

    fun kernelBootId(): String? = runCatching {
        File("/proc/sys/kernel/random/boot_id").readText().trim().takeIf(VectorInspection.bootIdPattern::matches)
    }.getOrNull()

    fun read(bootSession: Int): ServerGeneration? {
        if (bootSession < 0) return null
        fun property(key: String): Long? {
            val value = runCatching { getter?.invoke(null, key) as? String }.getOrNull()
                ?: if (Looper.myLooper() != Looper.getMainLooper()) {
                    runCatching {
                        val process = ProcessBuilder("/system/bin/getprop", key).start()
                        if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroyForcibly()
                        process.inputStream.bufferedReader().use { it.readLine() }
                    }.getOrNull()
                } else null
            return value?.toLongOrNull()?.takeIf { it >= 0 }
        }
        val count = property("sys.system_server.start_count") ?: return null
        val elapsed = property("sys.system_server.start_elapsed") ?: return null
        return ServerGeneration(bootSession, count, elapsed)
    }
}

/** シェルの出力は検査にのみ使い、画面には権限の判定結果だけを渡す。 */
internal enum class RootAccess(val message: Int) {
    GRANTED(R.string.root_granted),
    DENIED(R.string.root_denied),
    TIMEOUT(R.string.root_timeout),
    UNKNOWN(R.string.root_unknown);

    val unavailable get() = this == DENIED || this == TIMEOUT
}

internal data class RootResult(val access: RootAccess, val exit: Int? = null, val report: String = "") {
    companion object {
        fun parse(exit: Int, output: String): RootResult {
            val response = output.trim()
            if (response.substringBefore('\n') != "PROBE_STARTED")
                return RootResult(if (exit == 0) RootAccess.UNKNOWN else RootAccess.DENIED)
            val report = response.substringAfter('\n', "")
            if (report == "UNKNOWN root") return RootResult(RootAccess.DENIED)
            return RootResult(RootAccess.GRANTED, exit, report)
        }
    }
}

/** 管理アプリの専用ワーカーだけが検査と永続化を行う。公開プロバイダーには書き込み口を設けない。 */
internal object VectorDiagnostics {
    const val KEY = "vector_safety"
    const val BASELINE = "vector_baseline"
    val worker = BackgroundExecutors.serial("ArrowsBarVector")

    fun saved(context: Context) = context.getSharedPreferences(KEY, Context.MODE_PRIVATE).getString(KEY, null)

    // 管理画面と両ホストで初回値を共有し、プロセスが再生成されても同じ世代と比較する。
    @Synchronized
    fun baseline(context: Context, session: Int): ServerGeneration? {
        val prefs = context.getSharedPreferences(KEY, Context.MODE_PRIVATE)
        val stored = ServerGeneration.decode(prefs.getString(BASELINE, null))
        if (stored?.bootSession == session) return stored
        val current = ServerProperties.read(session) ?: return null
        val initial = VectorSafetyGate.baseline(stored, current)
        if (!prefs.edit().putString(BASELINE, initial.encode()).commit()) return null
        return initial
    }

    private fun save(context: Context, value: VectorInspection?, rootUnavailable: Boolean = false): Boolean {
        val status = if (rootUnavailable) "NO_ROOT" else "UNKNOWN"
        val encoded = value?.encode() ?: "${ServerProperties.bootSession(context)} $status"
        val persisted = context.getSharedPreferences(KEY, Context.MODE_PRIVATE)
            .edit().putString(KEY, encoded).commit()
        runCatching { context.contentResolver.notifyChange(ConfigProvider.VECTOR_URI, null) }
        return persisted
    }

    // su の許可待ちと、権限取得後の検査失敗を区別する。
    private fun shell(command: String): RootResult {
        check(Looper.myLooper() != Looper.getMainLooper())
        val script = "[ \"$(id -u)\" = 0 ] || exit 1\necho PROBE_STARTED\n$command"
        val process = try {
            ProcessBuilder("su", "-c", script).redirectError(File("/dev/null")).start()
        } catch (_: Exception) {
            return RootResult(RootAccess.DENIED)
        }
        return try {
            process.outputStream.close()
            process.inputStream.bufferedReader().use { output ->
                if (!process.waitFor(20, TimeUnit.SECONDS)) {
                    return RootResult(if (output.ready()) RootAccess.UNKNOWN else RootAccess.TIMEOUT)
                }
                RootResult.parse(process.exitValue(), output.readText())
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            RootResult(RootAccess.UNKNOWN)
        } catch (_: Exception) {
            RootResult(RootAccess.UNKNOWN)
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    fun checkRoot(): RootAccess = shell("exit 0").access

    fun inspect(context: Context, onAccess: (RootAccess) -> Unit): VectorInspection? {
        check(Looper.myLooper() != Looper.getMainLooper())
        val stored = VectorInspection.decode(saved(context))
        // 再検査中の正常判定は破棄し、カーネルの交代を確認できない限り汚染判定を保持する。
        val bootId = if (stored?.state == VectorSafetyState.CONTAMINATED) ServerProperties.kernelBootId() else null
        val pending = VectorSafetyGate.record(stored, null, bootId)
        if (!save(context, pending)) return pending
        val session = ServerProperties.bootSession(context)
        val script = context.resources.openRawResource(R.raw.vector_probe).bufferedReader().use { it.readText() }
        val result = shell(script)
        onAccess(result.access)
        val inspected = result.takeIf { it.access == RootAccess.GRANTED }?.let { (_, exit, report) ->
            VectorInspection.decode("$session $report")?.takeIf {
                when (it.state) {
                    VectorSafetyState.HEALTHY -> exit == 0 && it.generation == ServerProperties.read(session)
                    VectorSafetyState.CONTAMINATED -> exit == 2
                    else -> false
                }
            }
        }
        val verdict = VectorSafetyGate.record(pending, inspected)
        val persisted = save(context, verdict, rootUnavailable = result.access.unavailable)
        if (!persisted && verdict?.state == VectorSafetyState.HEALTHY) {
            save(context, pending)
            return pending
        }
        return verdict
    }

    /** 検査後に権限確認などで時間がかかっても、別世代のホストに終了要求を送らない。 */
    fun restartHosts(context: Context, verified: VectorInspection, onAccess: (RootAccess) -> Unit): Boolean {
        val session = ServerProperties.bootSession(context)
        val initial = baseline(context, session) ?: return false
        val state = VectorSafetyGate.state(initial, ServerProperties.read(session), verified, verified.daemon)
        if (!VectorSafetyGate.allowsHostRestart(state) || verified != VectorInspection.decode(saved(context))) return false
        val script = context.resources.openRawResource(R.raw.vector_probe).bufferedReader().use { it.readText() }
        val command = script + """
            p1=$(pidof com.fujitsu.mobile_phone.fjhome)
            p2=$(pidof com.android.systemui)
            [ "${'$'}before" = "${verified.identity}" ] && [ "$(generation)" = "${verified.identity}" ] || exit 1
            [ -n "${'$'}p1${'$'}p2" ] && kill -TERM ${'$'}p1 ${'$'}p2
        """.trimIndent()
        val (access, exit, report) = shell(command)
        onAccess(access)
        val checked = VectorInspection.decode("${verified.generation.bootSession} $report")
        if (access != RootAccess.GRANTED || checked != verified || exit != 0) {
            save(context, checked?.takeIf { it.state == VectorSafetyState.CONTAMINATED },
                access.unavailable)
            return false
        }
        return true
    }
}
